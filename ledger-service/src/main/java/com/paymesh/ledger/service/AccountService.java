package com.paymesh.ledger.service;

import com.paymesh.contracts.common.CurrencyCode;
import com.paymesh.ledger.domain.Account;
import com.paymesh.ledger.domain.AccountStatus;
import com.paymesh.ledger.domain.AccountType;
import com.paymesh.ledger.domain.LedgerExceptions.LedgerBusinessRuleException;
import com.paymesh.ledger.domain.LedgerExceptions.LedgerConflictException;
import com.paymesh.ledger.domain.LedgerExceptions.LedgerNotFoundException;
import com.paymesh.ledger.repository.AccountRepository;
import com.paymesh.ledger.repository.LedgerTransactionExecutor;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class AccountService {

	private static final Logger log = LoggerFactory.getLogger(AccountService.class);

	private final AccountRepository accountRepository;
	private final LedgerTransactionExecutor txExecutor;

	public AccountService(AccountRepository accountRepository, LedgerTransactionExecutor txExecutor) {
		this.accountRepository = accountRepository;
		this.txExecutor = txExecutor;
	}

	public Account createAccount(String externalId, String currency, AccountType accountType, Boolean allowOverdraft) {
		if (externalId == null || externalId.isBlank()) {
			throw new IllegalArgumentException("externalId must not be blank");
		}
		String normalizedExternalId = externalId.trim();
		String normalizedCurrency = CurrencyCode.validate(currency);
		boolean effectiveOverdraft = resolveOverdraftSetting(accountType, allowOverdraft);

		return txExecutor.execute("account_create", () -> {
			UUID accountId = UUID.randomUUID();
			try {
				Account created = accountRepository.insert(
						accountId,
						normalizedExternalId,
						normalizedCurrency,
						accountType,
						effectiveOverdraft
				);
				log.atInfo()
						.setMessage("Created ledger account")
						.addKeyValue("accountId", created.id().toString())
						.addKeyValue("externalId", created.externalId())
						.addKeyValue("accountType", created.accountType().name())
						.addKeyValue("currency", created.currency())
						.log();
				return created;
			} catch (DuplicateKeyException ex) {
				throw new AccountConflictException("Account already exists for externalId=" + normalizedExternalId, ex);
			}
		});
	}

	@Transactional(readOnly = true)
	public Account getAccount(UUID id) {
		return accountRepository.findById(id)
				.orElseThrow(() -> new AccountNotFoundException("Account not found: " + id));
	}

	public Account updateStatus(UUID id, AccountStatus targetStatus, Long expectedStatusVersion) {
		if (targetStatus == null) {
			throw new IllegalArgumentException("status must not be null");
		}
		return txExecutor.execute("account_status_update", () -> {
			Account account = accountRepository.lockById(id)
					.orElseThrow(() -> new LedgerNotFoundException("ACCOUNT_NOT_FOUND", "Account not found: " + id));

			if (expectedStatusVersion != null && account.statusVersion() != expectedStatusVersion) {
				throw new LedgerConflictException(
						"STATUS_VERSION_CONFLICT",
						"Account " + id + " statusVersion=" + account.statusVersion()
								+ " does not match expectedStatusVersion=" + expectedStatusVersion
				);
			}

			if (account.status() == AccountStatus.CLOSED) {
				throw new LedgerBusinessRuleException(
						"ACCOUNT_INACTIVE",
						"CLOSED account " + id + " is terminal and cannot transition to " + targetStatus
				);
			}

			if (account.status() == targetStatus) {
				return account;
			}

			if (targetStatus == AccountStatus.CLOSED && account.balanceMinor() != 0) {
				throw new LedgerBusinessRuleException(
						"NON_ZERO_CLOSE_BALANCE",
						"Cannot close account " + id + " with non-zero balance " + account.balanceMinor()
				);
			}

			Account updated = accountRepository.updateStatus(id, targetStatus, account.version());
			log.atInfo()
					.setMessage("Updated account status")
					.addKeyValue("accountId", id.toString())
					.addKeyValue("previousStatus", account.status().name())
					.addKeyValue("newStatus", updated.status().name())
					.addKeyValue("statusVersion", updated.statusVersion())
					.log();
			return updated;
		});
	}

	private static boolean resolveOverdraftSetting(AccountType accountType, Boolean requestedOverdraft) {
		if (accountType == AccountType.SYSTEM_FUNDING) {
			if (Boolean.FALSE.equals(requestedOverdraft)) {
				throw new IllegalArgumentException("SYSTEM_FUNDING accounts must allow overdraft");
			}
			return true;
		}
		if (accountType == AccountType.ESCROW) {
			if (Boolean.TRUE.equals(requestedOverdraft)) {
				throw new IllegalArgumentException("ESCROW accounts cannot allow overdraft");
			}
			return false;
		}
		return Boolean.TRUE.equals(requestedOverdraft);
	}

	public static final class AccountConflictException extends RuntimeException {
		public AccountConflictException(String message, Throwable cause) {
			super(message, cause);
		}
	}

	public static final class AccountNotFoundException extends RuntimeException {
		public AccountNotFoundException(String message) {
			super(message);
		}
	}
}
