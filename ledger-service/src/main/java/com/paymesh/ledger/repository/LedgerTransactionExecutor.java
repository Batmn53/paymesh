package com.paymesh.ledger.repository;

import com.paymesh.ledger.domain.LedgerExceptions.LedgerBusinessRuleException;
import com.paymesh.ledger.domain.LedgerExceptions.LedgerTransientException;
import io.micrometer.core.instrument.MeterRegistry;
import java.sql.SQLException;
import java.sql.SQLTimeoutException;
import java.sql.SQLTransientConnectionException;
import java.util.concurrent.ThreadLocalRandom;
import java.util.function.Supplier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.dao.DeadlockLoserDataAccessException;
import org.springframework.jdbc.CannotGetJdbcConnectionException;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;
import org.springframework.transaction.CannotCreateTransactionException;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionCallback;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Executes ledger write units inside PostgreSQL READ COMMITTED transactions with
 * local lock/statement timeouts and whole-transaction retry strictly for deadlocks (40P01).
 */
@Component
public class LedgerTransactionExecutor {

	private static final Logger log = LoggerFactory.getLogger(LedgerTransactionExecutor.class);

	private static final String SQLSTATE_DEADLOCK = "40P01";
	private static final String SQLSTATE_LOCK_TIMEOUT = "55P03";
	private static final String SQLSTATE_NUMERIC_OVERFLOW = "22003";

	private final TransactionTemplate transactionTemplate;
	private final JdbcClient jdbcClient;
	private final MeterRegistry meterRegistry;
	private final String lockTimeout;
	private final String statementTimeout;
	private final int deadlockMaxAttempts;
	private final long deadlockBackoffBaseMs;
	private final long deadlockBackoffJitterMs;

	public LedgerTransactionExecutor(
			PlatformTransactionManager transactionManager,
			JdbcClient jdbcClient,
			MeterRegistry meterRegistry,
			@Value("${ledger.tx.lock-timeout:2s}") String lockTimeout,
			@Value("${ledger.tx.statement-timeout:5s}") String statementTimeout,
			@Value("${ledger.tx.deadlock-max-attempts:3}") int deadlockMaxAttempts,
			@Value("${ledger.tx.deadlock-backoff-base-ms:20}") long deadlockBackoffBaseMs,
			@Value("${ledger.tx.deadlock-backoff-jitter-ms:20}") long deadlockBackoffJitterMs
	) {
		this.transactionTemplate = new TransactionTemplate(transactionManager);
		this.transactionTemplate.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
		this.transactionTemplate.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRED);
		this.jdbcClient = jdbcClient;
		this.meterRegistry = meterRegistry;
		this.lockTimeout = lockTimeout;
		this.statementTimeout = statementTimeout;
		this.deadlockMaxAttempts = Math.max(1, deadlockMaxAttempts);
		this.deadlockBackoffBaseMs = Math.max(0L, deadlockBackoffBaseMs);
		this.deadlockBackoffJitterMs = Math.max(0L, deadlockBackoffJitterMs);
	}

	public <T> T execute(String operation, Supplier<T> work) {
		if (TransactionSynchronizationManager.isActualTransactionActive()) {
			try {
				return work.get();
			} catch (RuntimeException ex) {
				if (SQLSTATE_NUMERIC_OVERFLOW.equals(findSqlState(ex))) {
					throw new LedgerBusinessRuleException(
							"BALANCE_OVERFLOW",
							"Monetary arithmetic overflow during " + operation,
							ex
					);
				}
				throw ex;
			}
		}
		return executeWithStatus(operation, status -> work.get());
	}

	public <T> T executeWithStatus(String operation, TransactionCallback<T> work) {
		for (int attempt = 1; attempt <= deadlockMaxAttempts; attempt++) {
			try {
				return transactionTemplate.execute(status -> {
					jdbcClient.sql("SELECT set_config('lock_timeout', :lockTimeout, true)")
							.param("lockTimeout", lockTimeout)
							.query(String.class)
							.single();
					jdbcClient.sql("SELECT set_config('statement_timeout', :statementTimeout, true)")
							.param("statementTimeout", statementTimeout)
							.query(String.class)
							.single();
					return work.doInTransaction(status);
				});
			} catch (RuntimeException ex) {
				if (isDeadlock(ex)) {
					meterRegistry.counter("ledger.tx.deadlocks.total", "operation", operation).increment();
					log.atWarn()
							.setMessage("PostgreSQL deadlock detected during ledger transaction")
							.addKeyValue("deadlockDetected", true)
							.addKeyValue("operation", operation)
							.addKeyValue("attempt", attempt)
							.addKeyValue("maxAttempts", deadlockMaxAttempts)
							.addKeyValue("sqlState", SQLSTATE_DEADLOCK)
							.log();
					if (attempt < deadlockMaxAttempts) {
						sleepBeforeRetry(attempt);
						continue;
					}
					throw new LedgerTransientException(
							"DEADLOCK_RETRY_EXHAUSTED",
							"Database deadlock persisted after " + deadlockMaxAttempts + " attempts for " + operation,
							ex
					);
				}

				if (isLockTimeout(ex)) {
					meterRegistry.counter("ledger.tx.lock_timeouts.total", "operation", operation).increment();
					log.atWarn()
							.setMessage("PostgreSQL lock timeout reached during ledger transaction")
							.addKeyValue("lockTimeout", true)
							.addKeyValue("operation", operation)
							.addKeyValue("sqlState", SQLSTATE_LOCK_TIMEOUT)
							.log();
					throw new LedgerTransientException(
							"LOCK_TIMEOUT",
							"Timed out waiting for row lock during " + operation,
							ex
					);
				}

				if (isPoolTimeout(ex)) {
					meterRegistry.counter("ledger.tx.pool_timeouts.total", "operation", operation).increment();
					log.atWarn()
							.setMessage("Database connection pool timeout reached during ledger transaction")
							.addKeyValue("dbPoolTimeout", true)
							.addKeyValue("operation", operation)
							.log();
					throw new LedgerTransientException(
							"DB_POOL_TIMEOUT",
							"Timed out acquiring database connection during " + operation,
							ex
					);
				}

				if (SQLSTATE_NUMERIC_OVERFLOW.equals(findSqlState(ex))) {
					throw new LedgerBusinessRuleException(
							"BALANCE_OVERFLOW",
							"Monetary arithmetic overflow during " + operation,
							ex
					);
				}

				throw ex;
			}
		}
		throw new IllegalStateException("Unreachable deadlock retry state");
	}

	public static boolean isPoolTimeout(Throwable ex) {
		Throwable cur = ex;
		boolean sawConnAcquireFailure = false;
		while (cur != null) {
			if (cur instanceof CannotGetJdbcConnectionException || cur instanceof CannotCreateTransactionException) {
				sawConnAcquireFailure = true;
			}
			if (cur instanceof SQLTransientConnectionException || cur instanceof SQLTimeoutException) {
				return true;
			}
			cur = cur.getCause();
		}
		return sawConnAcquireFailure;
	}

	public static boolean isDeadlock(Throwable ex) {
		if (SQLSTATE_DEADLOCK.equals(findSqlState(ex))) {
			return true;
		}
		Throwable cur = ex;
		while (cur != null) {
			if (cur instanceof DeadlockLoserDataAccessException) {
				return true;
			}
			cur = cur.getCause();
		}
		return false;
	}

	public static boolean isLockTimeout(Throwable ex) {
		return SQLSTATE_LOCK_TIMEOUT.equals(findSqlState(ex));
	}

	public static String findSqlState(Throwable ex) {
		Throwable cur = ex;
		while (cur != null) {
			if (cur instanceof SQLException sqlEx && sqlEx.getSQLState() != null) {
				return sqlEx.getSQLState();
			}
			cur = cur.getCause();
		}
		return null;
	}

	private void sleepBeforeRetry(int attempt) {
		long jitter = deadlockBackoffJitterMs == 0 ? 0 : ThreadLocalRandom.current().nextLong(deadlockBackoffJitterMs + 1);
		long sleepMs = (deadlockBackoffBaseMs * attempt) + jitter;
		if (sleepMs <= 0) {
			return;
		}
		try {
			Thread.sleep(sleepMs);
		} catch (InterruptedException interrupted) {
			Thread.currentThread().interrupt();
			throw new LedgerTransientException("DEADLOCK_RETRY_INTERRUPTED", "Interrupted during deadlock retry backoff", interrupted);
		}
	}
}
