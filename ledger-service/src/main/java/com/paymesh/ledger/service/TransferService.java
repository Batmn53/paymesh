package com.paymesh.ledger.service;

import static com.paymesh.ledger.service.AccountLockSupport.requireActive;
import static com.paymesh.ledger.service.AccountLockSupport.requireCurrency;
import static com.paymesh.ledger.service.AccountLockSupport.requireNotClosed;
import static com.paymesh.ledger.service.AccountLockSupport.requireSufficientFunds;
import static com.paymesh.ledger.service.AccountLockSupport.safeAdd;
import static com.paymesh.ledger.service.AccountLockSupport.safeSubtract;

import com.paymesh.contracts.common.CurrencyCode;
import com.paymesh.ledger.domain.Account;
import com.paymesh.ledger.domain.AccountStatus;
import com.paymesh.ledger.domain.AccountType;
import com.paymesh.ledger.domain.EntryDirection;
import com.paymesh.ledger.domain.JournalEntry;
import com.paymesh.ledger.domain.JournalTransaction;
import com.paymesh.ledger.domain.LedgerExceptions.LedgerBusinessRuleException;
import com.paymesh.ledger.domain.LedgerExceptions.LedgerConflictException;
import com.paymesh.ledger.domain.LedgerExceptions.LedgerNotFoundException;
import com.paymesh.ledger.domain.LedgerExceptions.LedgerValidationException;
import com.paymesh.ledger.domain.TransactionType;
import com.paymesh.ledger.repository.AccountRepository;
import com.paymesh.ledger.repository.JournalRepository;
import com.paymesh.ledger.repository.JournalRepository.NewEntry;
import com.paymesh.ledger.repository.LedgerTransactionExecutor;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class TransferService {

	private static final Logger log = LoggerFactory.getLogger(TransferService.class);

	private final AccountLockSupport accountLockSupport;
	private final AccountRepository accountRepository;
	private final JournalRepository journalRepository;
	private final LedgerTransactionExecutor txExecutor;

	public TransferService(
			AccountLockSupport accountLockSupport,
			AccountRepository accountRepository,
			JournalRepository journalRepository,
			LedgerTransactionExecutor txExecutor
	) {
		this.accountLockSupport = accountLockSupport;
		this.accountRepository = accountRepository;
		this.journalRepository = journalRepository;
		this.txExecutor = txExecutor;
	}

	public JournalTransaction fund(
			UUID fundingAccountId,
			UUID destinationAccountId,
			String currency,
			long amountMinor,
			String referenceId,
			String description
	) {
		validateTwoLegInputs(fundingAccountId, destinationAccountId, amountMinor, referenceId);
		String normalizedCurrency = CurrencyCode.validate(currency);
		String normalizedRef = referenceId.trim();

		return txExecutor.execute("funding", () -> {
			Map<UUID, Account> accounts = accountLockSupport.lockAll(List.of(fundingAccountId, destinationAccountId));
			Account funding = accounts.get(fundingAccountId);
			Account dest = accounts.get(destinationAccountId);

			if (funding.accountType() != AccountType.SYSTEM_FUNDING) {
				throw new LedgerBusinessRuleException(
						"INVALID_ACCOUNT_TYPE",
						"Funding source account must be SYSTEM_FUNDING, got " + funding.accountType()
				);
			}
			if (dest.accountType() != AccountType.WALLET && dest.accountType() != AccountType.MERCHANT) {
				throw new LedgerBusinessRuleException(
						"INVALID_ACCOUNT_TYPE",
						"Funding destination account must be WALLET or MERCHANT, got " + dest.accountType()
				);
			}

			return postTwoLegMovement(
					TransactionType.FUNDING,
					funding,
					dest,
					normalizedCurrency,
					amountMinor,
					normalizedRef,
					description
			);
		});
	}

	public JournalTransaction transfer(
			UUID sourceAccountId,
			UUID destinationAccountId,
			String currency,
			long amountMinor,
			String referenceId,
			String description
	) {
		validateTwoLegInputs(sourceAccountId, destinationAccountId, amountMinor, referenceId);
		String normalizedCurrency = CurrencyCode.validate(currency);
		String normalizedRef = referenceId.trim();

		return txExecutor.execute("transfer", () -> {
			Map<UUID, Account> accounts = accountLockSupport.lockAll(List.of(sourceAccountId, destinationAccountId));
			Account source = accounts.get(sourceAccountId);
			Account dest = accounts.get(destinationAccountId);

			requireStandardCustomerAccount(source, "source");
			requireStandardCustomerAccount(dest, "destination");

			return postTwoLegMovement(
					TransactionType.TRANSFER,
					source,
					dest,
					normalizedCurrency,
					amountMinor,
					normalizedRef,
					description
			);
		});
	}

	public JournalTransaction reverse(UUID originalTransactionId, String referenceId, String description) {
		if (originalTransactionId == null) {
			throw new LedgerValidationException("INVALID_TRANSACTION_ID", "originalTransactionId must not be null");
		}
		if (referenceId == null || referenceId.isBlank()) {
			throw new LedgerValidationException("INVALID_REFERENCE_ID", "referenceId must not be blank");
		}
		String normalizedRef = referenceId.trim();

		return txExecutor.execute("reversal", () -> {
			JournalTransaction original = journalRepository.findByIdWithEntries(originalTransactionId)
					.orElseThrow(() -> new LedgerNotFoundException(
							"TRANSACTION_NOT_FOUND",
							"Transaction not found: " + originalTransactionId
					));

			if (original.txType() != TransactionType.FUNDING
					&& original.txType() != TransactionType.TRANSFER
					&& original.txType() != TransactionType.CAPTURE) {
				throw new LedgerBusinessRuleException(
						"REVERSAL_NOT_ALLOWED",
						"Transaction type " + original.txType() + " cannot be reversed via /reversals"
				);
			}

			if (journalRepository.existsReversalFor(originalTransactionId)) {
				throw new LedgerConflictException(
						"ALREADY_REVERSED",
						"Transaction " + originalTransactionId + " has already been reversed"
				);
			}

			Map<UUID, Long> netDeltas = new LinkedHashMap<>();
			for (JournalEntry entry : original.entries()) {
				long signedDelta = entry.direction() == EntryDirection.DEBIT
						? entry.amountMinor()
						: -entry.amountMinor();
				netDeltas.merge(entry.accountId(), signedDelta, (a, b) -> safeAdd(a, b, entry.accountId()));
			}

			Map<UUID, Account> lockedAccounts = accountLockSupport.lockAll(netDeltas.keySet());
			for (JournalEntry entry : original.entries()) {
				Account account = lockedAccounts.get(entry.accountId());
				requireNotClosed(account);
				requireCurrency(account, original.currency());
				EntryDirection reversedDirection = entry.direction() == EntryDirection.DEBIT
						? EntryDirection.CREDIT
						: EntryDirection.DEBIT;
				if (account.status() == AccountStatus.FROZEN && reversedDirection == EntryDirection.DEBIT) {
					throw new LedgerBusinessRuleException(
							"ACCOUNT_INACTIVE",
							"FROZEN account " + account.id() + " cannot be debited during reversal"
					);
				}
			}

			for (Map.Entry<UUID, Long> deltaEntry : netDeltas.entrySet()) {
				UUID accountId = deltaEntry.getKey();
				long netDelta = deltaEntry.getValue();
				Account account = lockedAccounts.get(accountId);
				if (netDelta < 0) {
					requireSufficientFunds(account, -netDelta);
				}
				safeAdd(account.balanceMinor(), netDelta, accountId);
			}

			for (Map.Entry<UUID, Long> deltaEntry : netDeltas.entrySet()) {
				long netDelta = deltaEntry.getValue();
				if (netDelta != 0) {
					Account account = lockedAccounts.get(deltaEntry.getKey());
					accountRepository.updateBalanceAndVersion(account.id(), netDelta, account.version());
				}
			}

			UUID reversalTxId = UUID.randomUUID();
			JournalTransaction header = journalRepository.insertTransaction(
					reversalTxId,
					original.currency(),
					TransactionType.REVERSAL,
					normalizedRef,
					description,
					original.id()
			);

			List<NewEntry> reversedEntries = new ArrayList<>(original.entries().size());
			for (JournalEntry origEntry : original.entries()) {
				EntryDirection reversedDirection = origEntry.direction() == EntryDirection.DEBIT
						? EntryDirection.CREDIT
						: EntryDirection.DEBIT;
				reversedEntries.add(new NewEntry(
						UUID.randomUUID(),
						reversalTxId,
						origEntry.accountId(),
						origEntry.currency(),
						reversedDirection,
						origEntry.amountMinor()
				));
			}

			List<JournalEntry> persistedEntries = journalRepository.insertEntries(reversedEntries);
			log.atInfo()
					.setMessage("Posted reversal transaction")
					.addKeyValue("transactionId", reversalTxId.toString())
					.addKeyValue("reversalOfTransactionId", original.id().toString())
					.addKeyValue("currency", original.currency())
					.log();
			return new JournalTransaction(
					header.id(),
					header.currency(),
					header.txType(),
					header.referenceId(),
					header.description(),
					header.reversalOfTxId(),
					header.createdAt(),
					persistedEntries
			);
		});
	}

	@Transactional(readOnly = true)
	public JournalTransaction getTransaction(UUID id) {
		return journalRepository.findByIdWithEntries(id)
				.orElseThrow(() -> new LedgerNotFoundException("TRANSACTION_NOT_FOUND", "Transaction not found: " + id));
	}

	private JournalTransaction postTwoLegMovement(
			TransactionType txType,
			Account debitAccount,
			Account creditAccount,
			String currency,
			long amountMinor,
			String referenceId,
			String description
	) {
		requireActive(debitAccount);
		requireActive(creditAccount);
		requireCurrency(debitAccount, currency);
		requireCurrency(creditAccount, currency);
		requireSufficientFunds(debitAccount, amountMinor);

		safeSubtract(debitAccount.balanceMinor(), amountMinor, debitAccount.id());
		safeAdd(creditAccount.balanceMinor(), amountMinor, creditAccount.id());

		accountRepository.updateBalanceAndVersion(debitAccount.id(), -amountMinor, debitAccount.version());
		accountRepository.updateBalanceAndVersion(creditAccount.id(), amountMinor, creditAccount.version());

		UUID txId = UUID.randomUUID();
		JournalTransaction header = journalRepository.insertTransaction(
				txId,
				currency,
				txType,
				referenceId,
				description,
				null
		);

		List<JournalEntry> entries = journalRepository.insertEntries(List.of(
				new NewEntry(UUID.randomUUID(), txId, debitAccount.id(), currency, EntryDirection.DEBIT, amountMinor),
				new NewEntry(UUID.randomUUID(), txId, creditAccount.id(), currency, EntryDirection.CREDIT, amountMinor)
		));

		log.atInfo()
				.setMessage("Posted ledger transaction")
				.addKeyValue("transactionId", txId.toString())
				.addKeyValue("txType", txType.name())
				.addKeyValue("currency", currency)
				.addKeyValue("amountMinor", amountMinor)
				.log();

		return new JournalTransaction(
				header.id(),
				header.currency(),
				header.txType(),
				header.referenceId(),
				header.description(),
				header.reversalOfTxId(),
				header.createdAt(),
				entries
		);
	}

	private static void validateTwoLegInputs(
			UUID sourceId,
			UUID destId,
			long amountMinor,
			String referenceId
	) {
		if (sourceId == null || destId == null) {
			throw new LedgerValidationException("INVALID_ACCOUNT_ID", "Source and destination account IDs are required");
		}
		if (sourceId.equals(destId)) {
			throw new LedgerValidationException(
					"SAME_ACCOUNT_TRANSFER",
					"Source and destination accounts must be distinct"
			);
		}
		if (amountMinor <= 0) {
			throw new LedgerValidationException("INVALID_AMOUNT", "amountMinor must be positive");
		}
		if (referenceId == null || referenceId.isBlank()) {
			throw new LedgerValidationException("INVALID_REFERENCE_ID", "referenceId must not be blank");
		}
	}

	private static void requireStandardCustomerAccount(Account account, String role) {
		if (account.accountType() != AccountType.WALLET && account.accountType() != AccountType.MERCHANT) {
			throw new LedgerBusinessRuleException(
					"INVALID_ACCOUNT_TYPE",
					"Transfer " + role + " account must be WALLET or MERCHANT, got " + account.accountType()
			);
		}
	}
}
