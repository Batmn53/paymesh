package com.paymesh.ledger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.paymesh.ledger.domain.LedgerExceptions.IdempotencyPayloadMismatchException;
import com.paymesh.ledger.domain.LedgerExceptions.LedgerBusinessRuleException;
import com.paymesh.ledger.domain.LedgerExceptions.LedgerConflictException;
import com.paymesh.ledger.domain.LedgerExceptions.LedgerNotFoundException;
import com.paymesh.ledger.domain.LedgerExceptions.LedgerTransientException;
import com.paymesh.ledger.domain.LedgerExceptions.LedgerValidationException;
import com.paymesh.ledger.service.AccountService.AccountConflictException;
import com.paymesh.ledger.service.AccountService.AccountNotFoundException;
import com.paymesh.ledger.service.StorableBusinessOutcomeAllowList;
import com.paymesh.ledger.service.StorableBusinessOutcomeAllowList.StorableFailure;
import java.sql.SQLException;
import java.sql.SQLTransientConnectionException;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DeadlockLoserDataAccessException;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.CannotGetJdbcConnectionException;
import org.springframework.jdbc.UncategorizedSQLException;

class StorableBusinessOutcomeAllowListTest {

	@Test
	void allowsDeterministicBusinessOutcomes() {
		StorableFailure insufficientFunds = StorableBusinessOutcomeAllowList.classify(
				new LedgerBusinessRuleException("INSUFFICIENT_FUNDS", "low balance")).orElseThrow();
		assertEquals(HttpStatus.UNPROCESSABLE_ENTITY, insufficientFunds.status());
		assertEquals("INSUFFICIENT_FUNDS", insufficientFunds.errorCode());

		StorableFailure expired = StorableBusinessOutcomeAllowList.classify(
				new LedgerBusinessRuleException("RESERVATION_EXPIRED", "expired")).orElseThrow();
		assertEquals(HttpStatus.UNPROCESSABLE_ENTITY, expired.status());

		StorableFailure alreadyReversed = StorableBusinessOutcomeAllowList.classify(
				new LedgerConflictException("ALREADY_REVERSED", "reversed")).orElseThrow();
		assertEquals(HttpStatus.CONFLICT, alreadyReversed.status());

		StorableFailure txNotFound = StorableBusinessOutcomeAllowList.classify(
				new LedgerNotFoundException("TRANSACTION_NOT_FOUND", "missing")).orElseThrow();
		assertEquals(HttpStatus.NOT_FOUND, txNotFound.status());

		StorableFailure acctConflict = StorableBusinessOutcomeAllowList.classify(
				new AccountConflictException("dup", new RuntimeException())).orElseThrow();
		assertEquals(HttpStatus.CONFLICT, acctConflict.status());
		assertEquals("ACCOUNT_CONFLICT", acctConflict.errorCode());

		StorableFailure acctNotFound = StorableBusinessOutcomeAllowList.classify(
				new AccountNotFoundException("missing")).orElseThrow();
		assertEquals(HttpStatus.NOT_FOUND, acctNotFound.status());
		assertEquals("ACCOUNT_NOT_FOUND", acctNotFound.errorCode());
	}

	@Test
	void neverStoresDeadlocksTimeoutsUnknownSqlErrorsOrValidationErrors() {
		assertTrue(StorableBusinessOutcomeAllowList.classify(
				new DeadlockLoserDataAccessException("deadlock", new SQLException("deadlock", "40P01"))).isEmpty());
		assertTrue(StorableBusinessOutcomeAllowList.classify(
				new UncategorizedSQLException("op", "sql", new SQLException("lock timeout", "55P03"))).isEmpty());
		assertTrue(StorableBusinessOutcomeAllowList.classify(
				new UncategorizedSQLException("op", "sql", new SQLException("unknown", "XX000"))).isEmpty());
		assertTrue(StorableBusinessOutcomeAllowList.classify(
				new CannotGetJdbcConnectionException("pool timeout", new SQLTransientConnectionException("timeout"))).isEmpty());
		assertTrue(StorableBusinessOutcomeAllowList.classify(
				new LedgerTransientException("LOCK_TIMEOUT", "timeout", new RuntimeException())).isEmpty());
		assertTrue(StorableBusinessOutcomeAllowList.classify(
				new LedgerValidationException("INVALID_AMOUNT", "must be positive")).isEmpty());
		assertTrue(StorableBusinessOutcomeAllowList.classify(
				new IdempotencyPayloadMismatchException("mismatch")).isEmpty());
		assertTrue(StorableBusinessOutcomeAllowList.classify(
				new LedgerBusinessRuleException("UNLISTED_CODE", "not in allow-list")).isEmpty());
		assertTrue(StorableBusinessOutcomeAllowList.classify(
				new IllegalStateException("unexpected runtime crash")).isEmpty());
	}
}
