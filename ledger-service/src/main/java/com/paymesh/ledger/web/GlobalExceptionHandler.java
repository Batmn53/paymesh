package com.paymesh.ledger.web;

import com.paymesh.contracts.common.CorrelationIds;
import com.paymesh.contracts.common.IdempotencyHeaders;
import com.paymesh.ledger.domain.LedgerExceptions.IdempotencyPayloadMismatchException;
import com.paymesh.ledger.domain.LedgerExceptions.LedgerBusinessRuleException;
import com.paymesh.ledger.domain.LedgerExceptions.LedgerConflictException;
import com.paymesh.ledger.domain.LedgerExceptions.LedgerNotFoundException;
import com.paymesh.ledger.domain.LedgerExceptions.LedgerTransientException;
import com.paymesh.ledger.domain.LedgerExceptions.LedgerValidationException;
import com.paymesh.ledger.repository.LedgerTransactionExecutor;
import com.paymesh.ledger.service.AccountService.AccountConflictException;
import com.paymesh.ledger.service.AccountService.AccountNotFoundException;
import org.slf4j.MDC;
import org.springframework.http.HttpStatus;
import org.springframework.http.ProblemDetail;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.jdbc.CannotGetJdbcConnectionException;
import org.springframework.transaction.CannotCreateTransactionException;
import org.springframework.web.bind.MethodArgumentNotValidException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.method.annotation.MethodArgumentTypeMismatchException;

@RestControllerAdvice
public class GlobalExceptionHandler {

	@ExceptionHandler({AccountNotFoundException.class, LedgerNotFoundException.class})
	ProblemDetail handleNotFound(RuntimeException ex) {
		String code = ex instanceof LedgerNotFoundException e ? e.errorCode() : "ACCOUNT_NOT_FOUND";
		return problem(HttpStatus.NOT_FOUND, "Resource Not Found", code, ex.getMessage());
	}

	@ExceptionHandler({AccountConflictException.class, LedgerConflictException.class})
	ProblemDetail handleConflict(RuntimeException ex) {
		String code = ex instanceof LedgerConflictException e ? e.errorCode() : "ACCOUNT_CONFLICT";
		return problem(HttpStatus.CONFLICT, "Conflict", code, ex.getMessage());
	}

	@ExceptionHandler({LedgerBusinessRuleException.class, IdempotencyPayloadMismatchException.class})
	ProblemDetail handleBusinessRule(RuntimeException ex) {
		String errorCode = ex instanceof IdempotencyPayloadMismatchException e
				? e.errorCode()
				: ((LedgerBusinessRuleException) ex).errorCode();
		return problem(HttpStatus.UNPROCESSABLE_ENTITY, "Business Rule Violation", errorCode, ex.getMessage());
	}

	@ExceptionHandler(LedgerTransientException.class)
	ProblemDetail handleTransient(LedgerTransientException ex) {
		return problem(HttpStatus.SERVICE_UNAVAILABLE, "Service Temporarily Unavailable", ex.errorCode(), ex.getMessage());
	}

	@ExceptionHandler({CannotGetJdbcConnectionException.class, CannotCreateTransactionException.class})
	ProblemDetail handlePoolTimeout(RuntimeException ex) {
		if (LedgerTransactionExecutor.isPoolTimeout(ex)) {
			return problem(
					HttpStatus.SERVICE_UNAVAILABLE,
					"Database Connection Pool Timeout",
					"DB_POOL_TIMEOUT",
					"Database connection pool timed out"
			);
		}
		return problem(HttpStatus.INTERNAL_SERVER_ERROR, "Transaction Error", "TRANSACTION_FAILURE", ex.getMessage());
	}

	@ExceptionHandler({LedgerValidationException.class, IdempotencyHeaders.InvalidHeaderException.class})
	ProblemDetail handleLedgerValidation(RuntimeException ex) {
		String errorCode = ex instanceof IdempotencyHeaders.InvalidHeaderException e
				? e.errorCode()
				: ((LedgerValidationException) ex).errorCode();
		return problem(HttpStatus.BAD_REQUEST, "Invalid Request", errorCode, ex.getMessage());
	}

	@ExceptionHandler({
			IllegalArgumentException.class,
			MethodArgumentNotValidException.class,
			MethodArgumentTypeMismatchException.class,
			HttpMessageNotReadableException.class
	})
	ProblemDetail handleBadRequest(Exception ex) {
		return problem(HttpStatus.BAD_REQUEST, "Invalid Request", "VALIDATION_ERROR", ex.getMessage());
	}

	private static ProblemDetail problem(HttpStatus status, String title, String errorCode, String detail) {
		ProblemDetail pd = ProblemDetail.forStatusAndDetail(status, detail);
		pd.setTitle(title);
		pd.setProperty("errorCode", errorCode);
		String correlationId = MDC.get(CorrelationIds.MDC_CORRELATION_ID);
		if (correlationId != null) {
			pd.setProperty(CorrelationIds.MDC_CORRELATION_ID, correlationId);
		}
		return pd;
	}
}
