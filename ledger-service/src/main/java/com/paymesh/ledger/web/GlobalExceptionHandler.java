package com.paymesh.ledger.web;

import com.paymesh.contracts.common.CorrelationIds;
import com.paymesh.ledger.service.AccountService.AccountConflictException;
import com.paymesh.ledger.service.AccountService.AccountNotFoundException;
import org.slf4j.MDC;
import org.springframework.http.HttpStatus;
import org.springframework.http.ProblemDetail;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.web.bind.MethodArgumentNotValidException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.method.annotation.MethodArgumentTypeMismatchException;

@RestControllerAdvice
public class GlobalExceptionHandler {

	@ExceptionHandler(AccountNotFoundException.class)
	ProblemDetail handleNotFound(AccountNotFoundException ex) {
		return problem(HttpStatus.NOT_FOUND, "Account Not Found", ex.getMessage());
	}

	@ExceptionHandler(AccountConflictException.class)
	ProblemDetail handleConflict(AccountConflictException ex) {
		return problem(HttpStatus.CONFLICT, "Account Conflict", ex.getMessage());
	}

	@ExceptionHandler({
			IllegalArgumentException.class,
			MethodArgumentNotValidException.class,
			MethodArgumentTypeMismatchException.class,
			HttpMessageNotReadableException.class
	})
	ProblemDetail handleBadRequest(Exception ex) {
		return problem(HttpStatus.BAD_REQUEST, "Invalid Request", ex.getMessage());
	}

	private static ProblemDetail problem(HttpStatus status, String title, String detail) {
		ProblemDetail pd = ProblemDetail.forStatusAndDetail(status, detail);
		pd.setTitle(title);
		String correlationId = MDC.get(CorrelationIds.MDC_CORRELATION_ID);
		if (correlationId != null) {
			pd.setProperty(CorrelationIds.MDC_CORRELATION_ID, correlationId);
		}
		return pd;
	}
}

