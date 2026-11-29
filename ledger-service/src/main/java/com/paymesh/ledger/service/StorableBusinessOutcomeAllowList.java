package com.paymesh.ledger.service;

import com.paymesh.ledger.domain.LedgerExceptions.IdempotencyPayloadMismatchException;
import com.paymesh.ledger.domain.LedgerExceptions.LedgerBusinessRuleException;
import com.paymesh.ledger.domain.LedgerExceptions.LedgerConflictException;
import com.paymesh.ledger.domain.LedgerExceptions.LedgerNotFoundException;
import com.paymesh.ledger.domain.LedgerExceptions.LedgerTransientException;
import com.paymesh.ledger.domain.LedgerExceptions.LedgerValidationException;
import com.paymesh.ledger.repository.LedgerTransactionExecutor;
import com.paymesh.ledger.service.AccountService.AccountConflictException;
import com.paymesh.ledger.service.AccountService.AccountNotFoundException;
import java.util.Optional;
import java.util.Set;
import org.springframework.dao.DataAccessException;
import org.springframework.http.HttpStatus;

/**
 * Explicit allow-list of deterministic business outcomes permitted to be persisted in idempotency_records.
 * Deadlocks (40P01), lock timeouts (55P03), pool timeouts, unknown SQL/data errors, and validation errors
 * are explicitly excluded so they always remain retryable.
 */
public final class StorableBusinessOutcomeAllowList {

	public static final Set<String> STORABLE_NOT_FOUND_CODES = Set.of(
			"ACCOUNT_NOT_FOUND",
			"TRANSACTION_NOT_FOUND",
			"RESERVATION_NOT_FOUND"
	);

	public static final Set<String> STORABLE_CONFLICT_CODES = Set.of(
			"ALREADY_REVERSED",
			"RESERVATION_KEY_CONFLICT",
			"RESERVATION_STATE_CONFLICT",
			"STATUS_VERSION_CONFLICT",
			"ACCOUNT_CONFLICT"
	);

	public static final Set<String> STORABLE_BUSINESS_RULE_CODES = Set.of(
			"INSUFFICIENT_FUNDS",
			"ACCOUNT_INACTIVE",
			"CURRENCY_MISMATCH",
			"INVALID_ACCOUNT_TYPE",
			"REVERSAL_NOT_ALLOWED",
			"RESERVATION_EXPIRED",
			"NON_ZERO_CLOSE_BALANCE",
			"BALANCE_OVERFLOW"
	);

	private StorableBusinessOutcomeAllowList() {
	}

	public static Optional<StorableFailure> classify(Throwable ex) {
		if (ex == null) {
			return Optional.empty();
		}
		if (LedgerTransactionExecutor.isDeadlock(ex)
				|| LedgerTransactionExecutor.isLockTimeout(ex)
				|| LedgerTransactionExecutor.isPoolTimeout(ex)
				|| ex instanceof DataAccessException
				|| ex instanceof LedgerTransientException
				|| ex instanceof LedgerValidationException
				|| ex instanceof IdempotencyPayloadMismatchException) {
			return Optional.empty();
		}
		if (ex instanceof AccountNotFoundException) {
			return Optional.of(new StorableFailure(
					HttpStatus.NOT_FOUND,
					"Resource Not Found",
					"ACCOUNT_NOT_FOUND",
					ex.getMessage()
			));
		}
		if (ex instanceof LedgerNotFoundException e && STORABLE_NOT_FOUND_CODES.contains(e.errorCode())) {
			return Optional.of(new StorableFailure(
					HttpStatus.NOT_FOUND,
					"Resource Not Found",
					e.errorCode(),
					e.getMessage()
			));
		}
		if (ex instanceof AccountConflictException) {
			return Optional.of(new StorableFailure(
					HttpStatus.CONFLICT,
					"Conflict",
					"ACCOUNT_CONFLICT",
					ex.getMessage()
			));
		}
		if (ex instanceof LedgerConflictException e && STORABLE_CONFLICT_CODES.contains(e.errorCode())) {
			return Optional.of(new StorableFailure(
					HttpStatus.CONFLICT,
					"Conflict",
					e.errorCode(),
					e.getMessage()
			));
		}
		if (ex instanceof LedgerBusinessRuleException e && STORABLE_BUSINESS_RULE_CODES.contains(e.errorCode())) {
			return Optional.of(new StorableFailure(
					HttpStatus.UNPROCESSABLE_ENTITY,
					"Business Rule Violation",
					e.errorCode(),
					e.getMessage()
			));
		}
		return Optional.empty();
	}

	public record StorableFailure(
			HttpStatus status,
			String title,
			String errorCode,
			String detail
	) {
	}
}
