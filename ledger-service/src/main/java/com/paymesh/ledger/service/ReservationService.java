package com.paymesh.ledger.service;

import static com.paymesh.ledger.service.AccountLockSupport.requireActive;
import static com.paymesh.ledger.service.AccountLockSupport.requireCurrency;
import static com.paymesh.ledger.service.AccountLockSupport.requireNotClosed;
import static com.paymesh.ledger.service.AccountLockSupport.requireSufficientFunds;
import static com.paymesh.ledger.service.AccountLockSupport.safeAdd;
import static com.paymesh.ledger.service.AccountLockSupport.safeSubtract;

import com.paymesh.contracts.common.CurrencyCode;
import com.paymesh.ledger.domain.Account;
import com.paymesh.ledger.domain.AccountType;
import com.paymesh.ledger.domain.EntryDirection;
import com.paymesh.ledger.domain.LedgerExceptions.LedgerBusinessRuleException;
import com.paymesh.ledger.domain.LedgerExceptions.LedgerConflictException;
import com.paymesh.ledger.domain.LedgerExceptions.LedgerNotFoundException;
import com.paymesh.ledger.domain.LedgerExceptions.LedgerValidationException;
import com.paymesh.ledger.domain.Reservation;
import com.paymesh.ledger.domain.ReservationStatus;
import com.paymesh.ledger.domain.TransactionType;
import com.paymesh.ledger.repository.AccountRepository;
import com.paymesh.ledger.repository.JournalRepository;
import com.paymesh.ledger.repository.JournalRepository.NewEntry;
import com.paymesh.ledger.repository.LedgerTransactionExecutor;
import com.paymesh.ledger.repository.ReservationRepository;
import com.paymesh.ledger.repository.ReservationRepository.LockedReservation;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class ReservationService {

	private static final Logger log = LoggerFactory.getLogger(ReservationService.class);

	private final AccountLockSupport accountLockSupport;
	private final AccountRepository accountRepository;
	private final JournalRepository journalRepository;
	private final ReservationRepository reservationRepository;
	private final LedgerTransactionExecutor txExecutor;

	public ReservationService(
			AccountLockSupport accountLockSupport,
			AccountRepository accountRepository,
			JournalRepository journalRepository,
			ReservationRepository reservationRepository,
			LedgerTransactionExecutor txExecutor
	) {
		this.accountLockSupport = accountLockSupport;
		this.accountRepository = accountRepository;
		this.journalRepository = journalRepository;
		this.reservationRepository = reservationRepository;
		this.txExecutor = txExecutor;
	}

	public Reservation reserve(
			String reservationKey,
			String sagaId,
			UUID sourceAccountId,
			UUID escrowAccountId,
			UUID destinationAccountId,
			String currency,
			long amountMinor,
			Instant expiresAt
	) {
		if (reservationKey == null || reservationKey.isBlank()) {
			throw new LedgerValidationException("INVALID_RESERVATION_KEY", "reservationKey must not be blank");
		}
		if (sagaId == null || sagaId.isBlank()) {
			throw new LedgerValidationException("INVALID_SAGA_ID", "sagaId must not be blank");
		}
		if (sourceAccountId == null || escrowAccountId == null || destinationAccountId == null) {
			throw new LedgerValidationException("INVALID_ACCOUNT_ID", "source, escrow, and destination IDs are required");
		}
		if (sourceAccountId.equals(escrowAccountId)
				|| destinationAccountId.equals(escrowAccountId)
				|| sourceAccountId.equals(destinationAccountId)) {
			throw new LedgerValidationException(
					"SAME_ACCOUNT_RESERVATION",
					"source, escrow, and destination accounts must be pairwise distinct"
			);
		}
		if (amountMinor <= 0) {
			throw new LedgerValidationException("INVALID_AMOUNT", "amountMinor must be positive");
		}
		if (expiresAt == null) {
			throw new LedgerValidationException("INVALID_EXPIRY", "expiresAt must not be null");
		}
		String normalizedCurrency = CurrencyCode.validate(currency);
		String normalizedKey = reservationKey.trim();
		String normalizedSagaId = sagaId.trim();

		return txExecutor.execute("reserve", () -> {
			Instant dbNow = reservationRepository.currentDbTime();
			if (!expiresAt.isAfter(dbNow)) {
				throw new LedgerValidationException("INVALID_EXPIRY", "expiresAt must be in the future");
			}

			Map<UUID, Account> accounts = accountLockSupport.lockAll(
					List.of(sourceAccountId, escrowAccountId, destinationAccountId)
			);
			Account source = accounts.get(sourceAccountId);
			Account escrow = accounts.get(escrowAccountId);
			Account dest = accounts.get(destinationAccountId);

			if (escrow.accountType() != AccountType.ESCROW) {
				throw new LedgerBusinessRuleException(
						"INVALID_ACCOUNT_TYPE",
						"Holding account must be ESCROW, got " + escrow.accountType()
				);
			}
			if ((source.accountType() != AccountType.WALLET && source.accountType() != AccountType.MERCHANT)
					|| (dest.accountType() != AccountType.WALLET && dest.accountType() != AccountType.MERCHANT)) {
				throw new LedgerBusinessRuleException(
						"INVALID_ACCOUNT_TYPE",
						"Source and destination accounts must be WALLET or MERCHANT"
				);
			}

			requireActive(source);
			requireActive(escrow);
			requireActive(dest);
			requireCurrency(source, normalizedCurrency);
			requireCurrency(escrow, normalizedCurrency);
			requireCurrency(dest, normalizedCurrency);
			requireSufficientFunds(source, amountMinor);

			safeSubtract(source.balanceMinor(), amountMinor, source.id());
			safeAdd(escrow.balanceMinor(), amountMinor, escrow.id());

			accountRepository.updateBalanceAndVersion(source.id(), -amountMinor, source.version());
			accountRepository.updateBalanceAndVersion(escrow.id(), amountMinor, escrow.version());

			UUID reserveTxId = UUID.randomUUID();
			journalRepository.insertTransaction(
					reserveTxId,
					normalizedCurrency,
					TransactionType.RESERVE,
					normalizedSagaId,
					"Reserve for " + normalizedKey,
					null
			);
			journalRepository.insertEntries(List.of(
					new NewEntry(UUID.randomUUID(), reserveTxId, source.id(), normalizedCurrency, EntryDirection.DEBIT, amountMinor),
					new NewEntry(UUID.randomUUID(), reserveTxId, escrow.id(), normalizedCurrency, EntryDirection.CREDIT, amountMinor)
			));

			Reservation created = reservationRepository.insert(
					UUID.randomUUID(),
					normalizedKey,
					normalizedSagaId,
					source.id(),
					escrow.id(),
					dest.id(),
					normalizedCurrency,
					amountMinor,
					reserveTxId,
					expiresAt
			);
			log.atInfo()
					.setMessage("Created ledger reservation")
					.addKeyValue("reservationId", created.id().toString())
					.addKeyValue("reservationKey", created.reservationKey())
					.addKeyValue("reserveTxId", reserveTxId.toString())
					.addKeyValue("amountMinor", amountMinor)
					.log();
			return created;
		});
	}

	public Reservation capture(UUID reservationId, String referenceId) {
		String effectiveRef = (referenceId == null || referenceId.isBlank())
				? "res-capture-" + reservationId
				: referenceId.trim();

		return txExecutor.execute("capture", () -> {
			LockedReservation locked = reservationRepository.lockByIdWithExpiryCheck(reservationId)
					.orElseThrow(() -> new LedgerNotFoundException(
							"RESERVATION_NOT_FOUND",
							"Reservation not found: " + reservationId
					));
			Reservation reservation = locked.reservation();
			if (reservation.status() != ReservationStatus.RESERVED) {
				throw new LedgerConflictException(
						"RESERVATION_STATE_CONFLICT",
						"Reservation " + reservationId + " is already " + reservation.status()
				);
			}
			if (locked.expiredInDb()) {
				throw new LedgerBusinessRuleException(
						"RESERVATION_EXPIRED",
						"Reservation " + reservationId + " expired at " + reservation.expiresAt()
				);
			}

			Map<UUID, Account> accounts = accountLockSupport.lockAll(
					List.of(reservation.escrowAccountId(), reservation.destinationAccountId())
			);
			Account escrow = accounts.get(reservation.escrowAccountId());
			Account dest = accounts.get(reservation.destinationAccountId());

			requireActive(escrow);
			requireActive(dest);
			requireCurrency(escrow, reservation.currency());
			requireCurrency(dest, reservation.currency());
			requireSufficientFunds(escrow, reservation.amountMinor());

			safeSubtract(escrow.balanceMinor(), reservation.amountMinor(), escrow.id());
			safeAdd(dest.balanceMinor(), reservation.amountMinor(), dest.id());

			accountRepository.updateBalanceAndVersion(escrow.id(), -reservation.amountMinor(), escrow.version());
			accountRepository.updateBalanceAndVersion(dest.id(), reservation.amountMinor(), dest.version());

			UUID captureTxId = UUID.randomUUID();
			journalRepository.insertTransaction(
					captureTxId,
					reservation.currency(),
					TransactionType.CAPTURE,
					effectiveRef,
					"Capture reservation " + reservationId,
					null
			);
			journalRepository.insertEntries(List.of(
					new NewEntry(UUID.randomUUID(), captureTxId, escrow.id(), reservation.currency(), EntryDirection.DEBIT, reservation.amountMinor()),
					new NewEntry(UUID.randomUUID(), captureTxId, dest.id(), reservation.currency(), EntryDirection.CREDIT, reservation.amountMinor())
			));

			Reservation captured = reservationRepository.markResolved(
					reservation.id(),
					ReservationStatus.CAPTURED,
					captureTxId,
					reservation.version()
			);
			log.atInfo()
					.setMessage("Captured ledger reservation")
					.addKeyValue("reservationId", captured.id().toString())
					.addKeyValue("resolutionTxId", captureTxId.toString())
					.log();
			return captured;
		});
	}

	public Reservation release(UUID reservationId, String referenceId) {
		String effectiveRef = (referenceId == null || referenceId.isBlank())
				? "res-release-" + reservationId
				: referenceId.trim();

		return txExecutor.execute("release", () -> {
			LockedReservation locked = reservationRepository.lockByIdWithExpiryCheck(reservationId)
					.orElseThrow(() -> new LedgerNotFoundException(
							"RESERVATION_NOT_FOUND",
							"Reservation not found: " + reservationId
					));
			Reservation reservation = locked.reservation();
			if (reservation.status() != ReservationStatus.RESERVED) {
				throw new LedgerConflictException(
						"RESERVATION_STATE_CONFLICT",
						"Reservation " + reservationId + " is already " + reservation.status()
				);
			}

			Map<UUID, Account> accounts = accountLockSupport.lockAll(
					List.of(reservation.escrowAccountId(), reservation.sourceAccountId())
			);
			Account escrow = accounts.get(reservation.escrowAccountId());
			Account source = accounts.get(reservation.sourceAccountId());

			requireActive(escrow);
			// RELEASE may credit a FROZEN source account so expired/failed holds never trap funds,
			// but nothing may touch a CLOSED account.
			requireNotClosed(source);
			requireCurrency(escrow, reservation.currency());
			requireCurrency(source, reservation.currency());
			requireSufficientFunds(escrow, reservation.amountMinor());

			safeSubtract(escrow.balanceMinor(), reservation.amountMinor(), escrow.id());
			safeAdd(source.balanceMinor(), reservation.amountMinor(), source.id());

			accountRepository.updateBalanceAndVersion(escrow.id(), -reservation.amountMinor(), escrow.version());
			accountRepository.updateBalanceAndVersion(source.id(), reservation.amountMinor(), source.version());

			UUID releaseTxId = UUID.randomUUID();
			journalRepository.insertTransaction(
					releaseTxId,
					reservation.currency(),
					TransactionType.RELEASE,
					effectiveRef,
					"Release reservation " + reservationId,
					reservation.reserveTxId()
			);
			journalRepository.insertEntries(List.of(
					new NewEntry(UUID.randomUUID(), releaseTxId, escrow.id(), reservation.currency(), EntryDirection.DEBIT, reservation.amountMinor()),
					new NewEntry(UUID.randomUUID(), releaseTxId, source.id(), reservation.currency(), EntryDirection.CREDIT, reservation.amountMinor())
			));

			Reservation released = reservationRepository.markResolved(
					reservation.id(),
					ReservationStatus.RELEASED,
					releaseTxId,
					reservation.version()
			);
			log.atInfo()
					.setMessage("Released ledger reservation")
					.addKeyValue("reservationId", released.id().toString())
					.addKeyValue("resolutionTxId", releaseTxId.toString())
					.log();
			return released;
		});
	}

	@Transactional(readOnly = true)
	public Reservation getReservation(UUID id) {
		return reservationRepository.findById(id)
				.orElseThrow(() -> new LedgerNotFoundException("RESERVATION_NOT_FOUND", "Reservation not found: " + id));
	}
}
