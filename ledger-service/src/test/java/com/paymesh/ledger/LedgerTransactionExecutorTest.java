package com.paymesh.ledger;

import static org.hamcrest.Matchers.is;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.paymesh.ledger.domain.LedgerExceptions.LedgerTransientException;
import com.paymesh.ledger.repository.LedgerTransactionExecutor;
import com.paymesh.ledger.web.GlobalExceptionHandler;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.sql.SQLException;
import java.sql.SQLTransientConnectionException;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.dao.CannotAcquireLockException;
import org.springframework.dao.DeadlockLoserDataAccessException;
import org.springframework.jdbc.CannotGetJdbcConnectionException;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.core.simple.JdbcClient.MappedQuerySpec;
import org.springframework.jdbc.core.simple.JdbcClient.StatementSpec;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionStatus;
import org.springframework.transaction.support.SimpleTransactionStatus;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

@ExtendWith(OutputCaptureExtension.class)
class LedgerTransactionExecutorTest {

	@Test
	void retriesDeadlockUpToMaxAttemptsAndLogsEachDeadlock(CapturedOutput output) {
		SimpleMeterRegistry meters = new SimpleMeterRegistry();
		LedgerTransactionExecutor executor = newExecutor(meters, 3);
		AtomicInteger attempts = new AtomicInteger();

		String result = executor.execute("test_op", () -> {
			int n = attempts.incrementAndGet();
			if (n < 3) {
				throw new DeadlockLoserDataAccessException("deadlock", new SQLException("deadlock detected", "40P01"));
			}
			return "ok";
		});

		assertEquals("ok", result);
		assertEquals(3, attempts.get());
		assertEquals(2.0, meters.counter("ledger.tx.deadlocks.total", "operation", "test_op").count());
		assertTrue(output.getOut().contains("PostgreSQL deadlock detected during ledger transaction"));
	}

	@Test
	void throws503WhenDeadlockRetriesExhausted() {
		SimpleMeterRegistry meters = new SimpleMeterRegistry();
		LedgerTransactionExecutor executor = newExecutor(meters, 3);
		AtomicInteger attempts = new AtomicInteger();

		LedgerTransientException ex = assertThrows(LedgerTransientException.class, () ->
				executor.execute("test_exhaust", () -> {
					attempts.incrementAndGet();
					throw new DeadlockLoserDataAccessException("deadlock", new SQLException("deadlock", "40P01"));
				}));

		assertEquals("DEADLOCK_RETRY_EXHAUSTED", ex.errorCode());
		assertEquals(3, attempts.get());
		assertEquals(3.0, meters.counter("ledger.tx.deadlocks.total", "operation", "test_exhaust").count());
	}

	@Test
	void failsFastWithoutRetryOnLockTimeout55P03AndPoolTimeout() {
		SimpleMeterRegistry meters = new SimpleMeterRegistry();
		LedgerTransactionExecutor executor = newExecutor(meters, 3);

		AtomicInteger lockTimeoutAttempts = new AtomicInteger();
		LedgerTransientException lockEx = assertThrows(LedgerTransientException.class, () ->
				executor.execute("test_lock_timeout", () -> {
					lockTimeoutAttempts.incrementAndGet();
					throw new CannotAcquireLockException("lock timeout", new SQLException("canceling statement due to lock timeout", "55P03"));
				}));
		assertEquals("LOCK_TIMEOUT", lockEx.errorCode());
		assertEquals(1, lockTimeoutAttempts.get());
		assertEquals(1.0, meters.counter("ledger.tx.lock_timeouts.total", "operation", "test_lock_timeout").count());

		AtomicInteger poolAttempts = new AtomicInteger();
		LedgerTransientException poolEx = assertThrows(LedgerTransientException.class, () ->
				executor.execute("test_pool_timeout", () -> {
					poolAttempts.incrementAndGet();
					throw new CannotGetJdbcConnectionException(
							"HikariPool-1 - Connection is not available",
							new SQLTransientConnectionException("timed out waiting for connection")
					);
				}));
		assertEquals("DB_POOL_TIMEOUT", poolEx.errorCode());
		assertEquals(1, poolAttempts.get());
		assertEquals(1.0, meters.counter("ledger.tx.pool_timeouts.total", "operation", "test_pool_timeout").count());
	}

	@Test
	void mapsPoolTimeoutAndTransientExceptionsToHttp503() throws Exception {
		MockMvc mockMvc = MockMvcBuilders
				.standaloneSetup(new PoolTimeoutStubController())
				.setControllerAdvice(new GlobalExceptionHandler())
				.build();

		mockMvc.perform(get("/test/pool-timeout"))
				.andExpect(status().isServiceUnavailable())
				.andExpect(jsonPath("$.errorCode", is("DB_POOL_TIMEOUT")));

		mockMvc.perform(get("/test/lock-timeout"))
				.andExpect(status().isServiceUnavailable())
				.andExpect(jsonPath("$.errorCode", is("LOCK_TIMEOUT")));
	}

	@RestController
	private static final class PoolTimeoutStubController {
		@GetMapping("/test/pool-timeout")
		String poolTimeout() {
			throw new CannotGetJdbcConnectionException(
					"HikariPool-1 - Connection is not available",
					new SQLTransientConnectionException("pool timeout")
			);
		}

		@GetMapping("/test/lock-timeout")
		String lockTimeout() {
			throw new LedgerTransientException("LOCK_TIMEOUT", "lock wait exceeded", null);
		}
	}

	@SuppressWarnings("unchecked")
	private static LedgerTransactionExecutor newExecutor(SimpleMeterRegistry meters, int maxAttempts) {
		PlatformTransactionManager txManager = mock(PlatformTransactionManager.class);
		TransactionStatus txStatus = new SimpleTransactionStatus();
		when(txManager.getTransaction(any())).thenReturn(txStatus);

		JdbcClient jdbcClient = mock(JdbcClient.class);
		StatementSpec stmtSpec = mock(StatementSpec.class);
		MappedQuerySpec<String> querySpec = mock(MappedQuerySpec.class);
		when(jdbcClient.sql(any(String.class))).thenReturn(stmtSpec);
		when(stmtSpec.param(any(String.class), any())).thenReturn(stmtSpec);
		when(stmtSpec.query(String.class)).thenReturn(querySpec);
		when(querySpec.single()).thenReturn("2s");

		return new LedgerTransactionExecutor(txManager, jdbcClient, meters, "2s", "5s", maxAttempts, 0L, 0L);
	}
}
