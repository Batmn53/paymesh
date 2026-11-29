package com.paymesh.ledger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.paymesh.contracts.common.IdempotencyHeaders;
import com.paymesh.ledger.domain.Account;
import com.paymesh.ledger.domain.AccountType;
import com.paymesh.ledger.repository.LedgerInvariantRepository;
import com.paymesh.ledger.service.AccountService;
import com.paymesh.ledger.service.TransferService;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;

@AutoConfigureMockMvc
@SpringBootTest(properties = {
		"spring.datasource.hikari.maximum-pool-size=4",
		"spring.datasource.hikari.connection-timeout=350",
		"ledger.tx.lock-timeout=2s"
})
class IdempotencyPoolSaturationIntegrationTest extends AbstractLedgerIntegrationTest {

	@Autowired
	private MockMvc mockMvc;

	@Autowired
	private AccountService accountService;

	@Autowired
	private TransferService transferService;

	@Autowired
	private LedgerInvariantRepository invariantRepository;

	@Test
	void saturatingPoolWithSameKeyDuplicatesYieldsOriginal201OrRetryable503WithSingleLedgerEffect() throws Exception {
		Account funding = accountService.createAccount("pool-fund-" + UUID.randomUUID(), "USD", AccountType.SYSTEM_FUNDING, true);
		Account source = accountService.createAccount("pool-src-" + UUID.randomUUID(), "USD", AccountType.WALLET, false);
		Account dest = accountService.createAccount("pool-dst-" + UUID.randomUUID(), "USD", AccountType.MERCHANT, false);
		transferService.fund(funding.id(), source.id(), "USD", 50_000L, "init-pool-sat", null);

		String sharedKey = "pool-sat-key-" + UUID.randomUUID();
		String refId = "pool-sat-ref-" + UUID.randomUUID();
		String payload = """
				{"sourceAccountId":"%s","destinationAccountId":"%s","currency":"USD","amountMinor":2500,"referenceId":"%s"}
				""".formatted(source.id(), dest.id(), refId);

		int requests = 40; // 10x Hikari maximum-pool-size (4)
		CountDownLatch destLockHeld = new CountDownLatch(1);
		CountDownLatch releaseDestLock = new CountDownLatch(1);
		CyclicBarrier barrier = new CyclicBarrier(requests);

		AtomicInteger okCount = new AtomicInteger();
		AtomicInteger retryable503Count = new AtomicInteger();
		Set<String> observedTxIds = new HashSet<>();

		try (ExecutorService lockPool = Executors.newSingleThreadExecutor();
				ExecutorService requestPool = Executors.newFixedThreadPool(requests)) {

			Future<Void> lockHolder = lockPool.submit(() -> {
				try (Connection conn = openAppConnection()) {
					conn.setAutoCommit(false);
					try (PreparedStatement ps = conn.prepareStatement("SELECT id FROM accounts WHERE id = ? FOR UPDATE")) {
						ps.setObject(1, dest.id());
						try (ResultSet rs = ps.executeQuery()) {
							assertTrue(rs.next());
						}
					}
					destLockHeld.countDown();
					assertTrue(releaseDestLock.await(15, TimeUnit.SECONDS));
					conn.rollback();
				}
				return null;
			});

			assertTrue(destLockHeld.await(10, TimeUnit.SECONDS));

			List<Callable<Outcome>> tasks = new ArrayList<>(requests);
			for (int i = 0; i < requests; i++) {
				tasks.add(() -> {
					barrier.await(15, TimeUnit.SECONDS);
					MvcResult result = mockMvc.perform(post("/api/v1/transfers")
									.header(IdempotencyHeaders.HEADER_IDEMPOTENCY_KEY, sharedKey)
									.contentType(MediaType.APPLICATION_JSON)
									.content(payload))
							.andReturn();
					int httpStatus = result.getResponse().getStatus();
					return new Outcome(httpStatus, result.getResponse().getContentAsString());
				});
			}

			List<Future<Outcome>> futures = new ArrayList<>(requests);
			for (Callable<Outcome> task : tasks) {
				futures.add(requestPool.submit(task));
			}

			// Keep dest locked longer than Hikari connection-timeout (350ms) so the pool genuinely saturates,
			// but shorter than ledger.tx.lock-timeout (2s) so the winner commits once released.
			Thread.sleep(600);
			releaseDestLock.countDown();
			lockHolder.get(15, TimeUnit.SECONDS);

			for (Future<Outcome> future : futures) {
				Outcome o = future.get(30, TimeUnit.SECONDS);
				if (o.status() == 201) {
					okCount.incrementAndGet();
					String txId = o.body().replaceAll(".*\"transactionId\":\"([^\"]+)\".*", "$1");
					observedTxIds.add(txId);
				} else if (o.status() == 503) {
					retryable503Count.incrementAndGet();
					assertTrue(o.body().contains("DB_POOL_TIMEOUT") || o.body().contains("LOCK_TIMEOUT"),
							"Expected retryable 503 errorCode, got: " + o.body());
				} else {
					throw new AssertionError("Unexpected HTTP status " + o.status() + ": " + o.body());
				}
			}
		}

		assertTrue(okCount.get() >= 1, "Expected at least one winning 201 response");
		assertTrue(retryable503Count.get() >= 1, "Expected at least one pool-saturated 503 response");
		assertEquals(requests, okCount.get() + retryable503Count.get());
		assertEquals(1, observedTxIds.size(), "All 201 responses must return the identical transactionId");
		String expectedTxId = observedTxIds.iterator().next();

		// Retrying the same key after the burst replays the exact original 201 result
		MvcResult replay = mockMvc.perform(post("/api/v1/transfers")
						.header(IdempotencyHeaders.HEADER_IDEMPOTENCY_KEY, sharedKey)
						.contentType(MediaType.APPLICATION_JSON)
						.content(payload))
				.andExpect(status().isCreated())
				.andExpect(header().string(IdempotencyHeaders.HEADER_IDEMPOTENCY_REPLAYED, "true"))
				.andReturn();
		assertTrue(replay.getResponse().getContentAsString().contains(expectedTxId));

		try (Connection conn = openAppConnection();
				PreparedStatement ps = conn.prepareStatement("SELECT COUNT(*) FROM journal_transactions WHERE reference_id = ?")) {
			ps.setString(1, refId);
			try (ResultSet rs = ps.executeQuery()) {
				rs.next();
				assertEquals(1, rs.getInt(1), "PostgreSQL must contain strictly 1 transfer transaction");
			}
		}
		assertEquals(47_500L, accountService.getAccount(source.id()).balanceMinor());
		assertEquals(2_500L, accountService.getAccount(dest.id()).balanceMinor());
		assertTrue(invariantRepository.verifyInvariants().balanced());
	}

	private record Outcome(int status, String body) {
	}
}
