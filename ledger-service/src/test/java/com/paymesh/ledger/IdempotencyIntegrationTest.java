package com.paymesh.ledger;

import static org.hamcrest.Matchers.is;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.reset;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.paymesh.contracts.common.IdempotencyHeaders;
import com.paymesh.ledger.domain.Account;
import com.paymesh.ledger.domain.AccountType;
import com.paymesh.ledger.domain.IdempotencyOperation;
import com.paymesh.ledger.repository.IdempotencyRepository;
import com.paymesh.ledger.repository.JournalRepository;
import com.paymesh.ledger.repository.LedgerInvariantRepository;
import com.paymesh.ledger.service.AccountService;
import com.paymesh.ledger.service.RedisIdempotencyCache;
import com.paymesh.ledger.service.TransferService;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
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
import java.util.stream.Collectors;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.dao.DeadlockLoserDataAccessException;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.http.MediaType;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;

@AutoConfigureMockMvc
class IdempotencyIntegrationTest extends AbstractLedgerIntegrationTest {

	@Autowired
	private MockMvc mockMvc;

	@Autowired
	private AccountService accountService;

	@Autowired
	private TransferService transferService;

	@Autowired
	private LedgerInvariantRepository invariantRepository;

	@Autowired
	private IdempotencyRepository idempotencyRepository;

	@Autowired
	private StringRedisTemplate redisTemplate;

	@MockitoSpyBean
	private JournalRepository journalRepository;

	@MockitoSpyBean
	private RedisIdempotencyCache redisIdempotencyCache;

	@Test
	void replaysAllSixRequiredAndTwoOptionalWriteEndpointsWithoutDuplicateLedgerEffects() throws Exception {
		// Missing / invalid Idempotency-Key returns 400 with stable errorCodes across endpoints
		mockMvc.perform(post("/api/v1/transfers")
						.contentType(MediaType.APPLICATION_JSON)
						.content("{\"sourceAccountId\":\"%s\",\"destinationAccountId\":\"%s\",\"currency\":\"USD\",\"amountMinor\":100,\"referenceId\":\"no-key\"}"
								.formatted(UUID.randomUUID(), UUID.randomUUID())))
				.andExpect(status().isBadRequest())
				.andExpect(jsonPath("$.errorCode", is("MISSING_IDEMPOTENCY_KEY")));

		mockMvc.perform(post("/api/v1/funding")
						.header(IdempotencyHeaders.HEADER_IDEMPOTENCY_KEY, "invalid key!")
						.contentType(MediaType.APPLICATION_JSON)
						.content("{\"fundingAccountId\":\"%s\",\"destinationAccountId\":\"%s\",\"currency\":\"USD\",\"amountMinor\":100,\"referenceId\":\"bad-key\"}"
								.formatted(UUID.randomUUID(), UUID.randomUUID())))
				.andExpect(status().isBadRequest())
				.andExpect(jsonPath("$.errorCode", is("INVALID_IDEMPOTENCY_KEY")));

		// Optional account creation & status update with Idempotency-Key
		String acctKey = "acct-create-" + UUID.randomUUID();
		String extId = "idem-ext-" + UUID.randomUUID();
		String acctBody = """
				{"externalId":"%s","currency":"USD","accountType":"WALLET"}
				""".formatted(extId);

		MvcResult firstAcct = mockMvc.perform(post("/api/v1/accounts")
						.header(IdempotencyHeaders.HEADER_IDEMPOTENCY_KEY, acctKey)
						.contentType(MediaType.APPLICATION_JSON)
						.content(acctBody))
				.andExpect(status().isCreated())
				.andExpect(header().string(IdempotencyHeaders.HEADER_IDEMPOTENCY_REPLAYED, "false"))
				.andReturn();
		MvcResult replayAcct = mockMvc.perform(post("/api/v1/accounts")
						.header(IdempotencyHeaders.HEADER_IDEMPOTENCY_KEY, acctKey)
						.contentType(MediaType.APPLICATION_JSON)
						.content(acctBody))
				.andExpect(status().isCreated())
				.andExpect(header().string(IdempotencyHeaders.HEADER_IDEMPOTENCY_REPLAYED, "true"))
				.andReturn();
		assertEquals(firstAcct.getResponse().getContentAsString(), replayAcct.getResponse().getContentAsString());
		assertEquals(firstAcct.getResponse().getHeader("Location"), replayAcct.getResponse().getHeader("Location"));
		UUID aliceId = UUID.fromString(firstAcct.getResponse().getContentAsString().replaceAll(".*\"id\":\"([^\"]+)\".*", "$1"));

		String statusKey = "acct-status-" + UUID.randomUUID();
		mockMvc.perform(patch("/api/v1/accounts/{id}/status", aliceId)
						.header(IdempotencyHeaders.HEADER_IDEMPOTENCY_KEY, statusKey)
						.contentType(MediaType.APPLICATION_JSON)
						.content("{\"status\":\"FROZEN\",\"expectedStatusVersion\":0}"))
				.andExpect(status().isOk())
				.andExpect(header().string(IdempotencyHeaders.HEADER_IDEMPOTENCY_REPLAYED, "false"))
				.andExpect(jsonPath("$.status", is("FROZEN")));
		mockMvc.perform(patch("/api/v1/accounts/{id}/status", aliceId)
						.header(IdempotencyHeaders.HEADER_IDEMPOTENCY_KEY, statusKey)
						.contentType(MediaType.APPLICATION_JSON)
						.content("{\"status\":\"FROZEN\",\"expectedStatusVersion\":0}"))
				.andExpect(status().isOk())
				.andExpect(header().string(IdempotencyHeaders.HEADER_IDEMPOTENCY_REPLAYED, "true"))
				.andExpect(jsonPath("$.status", is("FROZEN")));

		accountService.updateStatus(aliceId, com.paymesh.ledger.domain.AccountStatus.ACTIVE, 1L);

		Account funding = accountService.createAccount("ep-fund-" + UUID.randomUUID(), "USD", AccountType.SYSTEM_FUNDING, true);
		Account escrow = accountService.createAccount("ep-esc-" + UUID.randomUUID(), "USD", AccountType.ESCROW, false);
		Account merchant = accountService.createAccount("ep-merch-" + UUID.randomUUID(), "USD", AccountType.MERCHANT, false);

		// 1. FUNDING replay
		String fundKey = "ep-fund-k-" + UUID.randomUUID();
		String fundRef = "ep-fund-ref-" + UUID.randomUUID();
		String fundPayload = """
				{"fundingAccountId":"%s","destinationAccountId":"%s","currency":"USD","amountMinor":10000,"referenceId":"%s"}
				""".formatted(funding.id(), aliceId, fundRef);
		assertReplayMatches(post("/api/v1/funding").header(IdempotencyHeaders.HEADER_IDEMPOTENCY_KEY, fundKey)
				.contentType(MediaType.APPLICATION_JSON).content(fundPayload), 201);
		assertEquals(1, countTransactionsByRef(fundRef));

		// 2. TRANSFER replay
		String xferKey = "ep-xfer-k-" + UUID.randomUUID();
		String xferRef = "ep-xfer-ref-" + UUID.randomUUID();
		String xferPayload = """
				{"sourceAccountId":"%s","destinationAccountId":"%s","currency":"USD","amountMinor":2500,"referenceId":"%s"}
				""".formatted(aliceId, merchant.id(), xferRef);
		String xferJson = assertReplayMatches(post("/api/v1/transfers").header(IdempotencyHeaders.HEADER_IDEMPOTENCY_KEY, xferKey)
				.contentType(MediaType.APPLICATION_JSON).content(xferPayload), 201);
		assertEquals(1, countTransactionsByRef(xferRef));
		UUID xferTxId = UUID.fromString(xferJson.replaceAll(".*\"transactionId\":\"([^\"]+)\".*", "$1"));

		// 3. REVERSAL replay
		String revKey = "ep-rev-k-" + UUID.randomUUID();
		String revRef = "ep-rev-ref-" + UUID.randomUUID();
		assertReplayMatches(post("/api/v1/transactions/{id}/reversals", xferTxId)
				.header(IdempotencyHeaders.HEADER_IDEMPOTENCY_KEY, revKey)
				.contentType(MediaType.APPLICATION_JSON)
				.content("{\"referenceId\":\"%s\"}".formatted(revRef)), 201);
		assertEquals(1, countTransactionsByRef(revRef));

		// 4 & 5. CREATE_RESERVATION + CAPTURE_RESERVATION replay
		String resKey = "ep-res-k-" + UUID.randomUUID();
		String sagaCap = "ep-saga-cap-" + UUID.randomUUID();
		String resPayload = """
				{"reservationKey":"%s","sagaId":"%s","sourceAccountId":"%s","escrowAccountId":"%s","destinationAccountId":"%s","currency":"USD","amountMinor":3000,"expiresAt":"%s"}
				""".formatted("rk-" + UUID.randomUUID(), sagaCap, aliceId, escrow.id(), merchant.id(),
				Instant.now().plusSeconds(300));
		String resJson = assertReplayMatches(post("/api/v1/reservations").header(IdempotencyHeaders.HEADER_IDEMPOTENCY_KEY, resKey)
				.contentType(MediaType.APPLICATION_JSON).content(resPayload), 201);
		assertEquals(1, countTransactionsByRef(sagaCap));
		UUID resCapId = UUID.fromString(resJson.replaceAll(".*\"id\":\"([^\"]+)\".*", "$1"));

		String capKey = "ep-cap-k-" + UUID.randomUUID();
		String capRef = "ep-cap-ref-" + UUID.randomUUID();
		assertReplayMatches(post("/api/v1/reservations/{id}/capture", resCapId)
				.header(IdempotencyHeaders.HEADER_IDEMPOTENCY_KEY, capKey)
				.contentType(MediaType.APPLICATION_JSON)
				.content("{\"referenceId\":\"%s\"}".formatted(capRef)), 200);
		assertEquals(1, countTransactionsByRef(capRef));

		// 6. RELEASE_RESERVATION replay
		String resRelJson = mockMvc.perform(post("/api/v1/reservations")
						.header(IdempotencyHeaders.HEADER_IDEMPOTENCY_KEY, "ep-res2-k-" + UUID.randomUUID())
						.contentType(MediaType.APPLICATION_JSON)
						.content("""
								{"reservationKey":"%s","sagaId":"%s","sourceAccountId":"%s","escrowAccountId":"%s","destinationAccountId":"%s","currency":"USD","amountMinor":1000,"expiresAt":"%s"}
								""".formatted("rk2-" + UUID.randomUUID(), "saga2-" + UUID.randomUUID(),
								aliceId, escrow.id(), merchant.id(), Instant.now().plusSeconds(300))))
				.andExpect(status().isCreated())
				.andReturn()
				.getResponse()
				.getContentAsString();
		UUID resRelId = UUID.fromString(resRelJson.replaceAll(".*\"id\":\"([^\"]+)\".*", "$1"));

		String relKey = "ep-rel-k-" + UUID.randomUUID();
		String relRef = "ep-rel-ref-" + UUID.randomUUID();
		assertReplayMatches(post("/api/v1/reservations/{id}/release", resRelId)
				.header(IdempotencyHeaders.HEADER_IDEMPOTENCY_KEY, relKey)
				.contentType(MediaType.APPLICATION_JSON)
				.content("{\"referenceId\":\"%s\"}".formatted(relRef)), 200);
		assertEquals(1, countTransactionsByRef(relRef));

		// Verify final balances: alice 10_000 - 3_000 (captured) = 7_000; merchant 3_000; escrow 0
		assertEquals(7_000L, accountService.getAccount(aliceId).balanceMinor());
		assertEquals(3_000L, accountService.getAccount(merchant.id()).balanceMinor());
		assertEquals(0L, accountService.getAccount(escrow.id()).balanceMinor());
		assertTrue(invariantRepository.verifyInvariants().balanced());
	}

	@Test
	void concurrentSameKeyRequestsProduceExactlyOneLedgerEffect() throws Exception {
		Account funding = accountService.createAccount("conc-fund-" + UUID.randomUUID(), "USD", AccountType.SYSTEM_FUNDING, true);
		Account source = accountService.createAccount("conc-src-" + UUID.randomUUID(), "USD", AccountType.WALLET, false);
		Account dest = accountService.createAccount("conc-dst-" + UUID.randomUUID(), "USD", AccountType.MERCHANT, false);

		transferService.fund(funding.id(), source.id(), "USD", 50_000L, "init-conc-idem", null);

		int threads = 20;
		String sharedKey = "conc-shared-" + UUID.randomUUID();
		String refId = "conc-ref-" + UUID.randomUUID();
		String payload = """
				{"sourceAccountId":"%s","destinationAccountId":"%s","currency":"USD","amountMinor":1200,"referenceId":"%s"}
				""".formatted(source.id(), dest.id(), refId);

		CyclicBarrier barrier = new CyclicBarrier(threads);
		List<Callable<String>> tasks = new ArrayList<>(threads);
		for (int i = 0; i < threads; i++) {
			tasks.add(() -> {
				barrier.await(15, TimeUnit.SECONDS);
				MvcResult res = mockMvc.perform(post("/api/v1/transfers")
								.header(IdempotencyHeaders.HEADER_IDEMPOTENCY_KEY, sharedKey)
								.header(IdempotencyHeaders.HEADER_CALLER_ID, "conc-client")
								.contentType(MediaType.APPLICATION_JSON)
								.content(payload))
						.andExpect(status().isCreated())
						.andReturn();
				return res.getResponse().getContentAsString().replaceAll(".*\"transactionId\":\"([^\"]+)\".*", "$1");
			});
		}

		List<String> txIds = new ArrayList<>(threads);
		try (ExecutorService pool = Executors.newFixedThreadPool(threads)) {
			List<Future<String>> futures = pool.invokeAll(tasks, 30, TimeUnit.SECONDS);
			for (Future<String> f : futures) {
				txIds.add(f.get());
			}
		}

		Set<String> distinctTxIds = txIds.stream().collect(Collectors.toSet());
		assertEquals(1, distinctTxIds.size(), "All 20 concurrent duplicates must receive the identical transactionId");
		assertEquals(1, countTransactionsByRef(refId));
		assertEquals(2, countEntriesForTx(UUID.fromString(distinctTxIds.iterator().next())));
		assertEquals(1, countIdempotencyRecords("conc-client", IdempotencyOperation.TRANSFER, sharedKey));
		assertEquals(48_800L, accountService.getAccount(source.id()).balanceMinor());
		assertEquals(1_200L, accountService.getAccount(dest.id()).balanceMinor());
		assertTrue(invariantRepository.verifyInvariants().balanced());
	}

	@Test
	void replaysCommittedResultAfterPostCommitLossAndAllowsRetryAfterPreCommitFailure() throws Exception {
		Account funding = accountService.createAccount("crash-fund-" + UUID.randomUUID(), "USD", AccountType.SYSTEM_FUNDING, true);
		Account source = accountService.createAccount("crash-src-" + UUID.randomUUID(), "USD", AccountType.WALLET, false);
		Account dest = accountService.createAccount("crash-dst-" + UUID.randomUUID(), "USD", AccountType.MERCHANT, false);
		transferService.fund(funding.id(), source.id(), "USD", 20_000L, "init-crash", null);

		// Case A: Response lost right after PostgreSQL commit (simulated on post-commit Redis step)
		String lostKey = "lost-after-commit-" + UUID.randomUUID();
		String lostRef = "lost-ref-" + UUID.randomUUID();
		String lostPayload = """
				{"sourceAccountId":"%s","destinationAccountId":"%s","currency":"USD","amountMinor":3000,"referenceId":"%s"}
				""".formatted(source.id(), dest.id(), lostRef);

		doThrow(new RuntimeException("simulated network drop after PostgreSQL commit"))
				.when(redisIdempotencyCache).putAfterCommit(any());
		try {
			assertThrows(Exception.class, () -> mockMvc.perform(post("/api/v1/transfers")
					.header(IdempotencyHeaders.HEADER_IDEMPOTENCY_KEY, lostKey)
					.contentType(MediaType.APPLICATION_JSON)
					.content(lostPayload)));
		} finally {
			reset(redisIdempotencyCache);
		}

		// Commit already succeeded in PostgreSQL: 1 ledger tx + 1 idempotency record exist even though client lost response
		assertEquals(1, countTransactionsByRef(lostRef));
		assertEquals(1, countIdempotencyRecords(IdempotencyHeaders.DEFAULT_CALLER_ID, IdempotencyOperation.TRANSFER, lostKey));

		MvcResult replayed = mockMvc.perform(post("/api/v1/transfers")
						.header(IdempotencyHeaders.HEADER_IDEMPOTENCY_KEY, lostKey)
						.contentType(MediaType.APPLICATION_JSON)
						.content(lostPayload))
				.andExpect(status().isCreated())
				.andExpect(header().string(IdempotencyHeaders.HEADER_IDEMPOTENCY_REPLAYED, "true"))
				.andReturn();
		assertEquals(1, countTransactionsByRef(lostRef));
		assertEquals(17_000L, accountService.getAccount(source.id()).balanceMinor());
		assertEquals(3_000L, accountService.getAccount(dest.id()).balanceMinor());
		assertTrue(replayed.getResponse().getContentAsString().contains("\"transactionId\""));

		// Case B: Runtime failure BEFORE commit rolls back both ledger and idempotency record; retry succeeds cleanly
		String preFailKey = "pre-commit-fail-" + UUID.randomUUID();
		String preFailRef = "pre-fail-ref-" + UUID.randomUUID();
		String preFailPayload = """
				{"sourceAccountId":"%s","destinationAccountId":"%s","currency":"USD","amountMinor":2000,"referenceId":"%s"}
				""".formatted(source.id(), dest.id(), preFailRef);

		doThrow(new IllegalStateException("simulated JVM crash before commit"))
				.when(journalRepository).insertEntries(any());
		try {
			assertThrows(Exception.class, () -> mockMvc.perform(post("/api/v1/transfers")
					.header(IdempotencyHeaders.HEADER_IDEMPOTENCY_KEY, preFailKey)
					.contentType(MediaType.APPLICATION_JSON)
					.content(preFailPayload)));
		} finally {
			reset(journalRepository);
		}

		assertEquals(0, countTransactionsByRef(preFailRef));
		assertEquals(0, countIdempotencyRecords(IdempotencyHeaders.DEFAULT_CALLER_ID, IdempotencyOperation.TRANSFER, preFailKey));
		String expectedRedisKey = redisIdempotencyCache.buildRedisKey(
				IdempotencyHeaders.DEFAULT_CALLER_ID, IdempotencyOperation.TRANSFER, preFailKey);
		assertFalse(Boolean.TRUE.equals(redisTemplate.hasKey(expectedRedisKey)));

		mockMvc.perform(post("/api/v1/transfers")
						.header(IdempotencyHeaders.HEADER_IDEMPOTENCY_KEY, preFailKey)
						.contentType(MediaType.APPLICATION_JSON)
						.content(preFailPayload))
				.andExpect(status().isCreated())
				.andExpect(header().string(IdempotencyHeaders.HEADER_IDEMPOTENCY_REPLAYED, "false"));

		assertEquals(1, countTransactionsByRef(preFailRef));
		assertEquals(1, countIdempotencyRecords(IdempotencyHeaders.DEFAULT_CALLER_ID, IdempotencyOperation.TRANSFER, preFailKey));
		assertEquals(15_000L, accountService.getAccount(source.id()).balanceMinor());
		assertEquals(5_000L, accountService.getAccount(dest.id()).balanceMinor());
	}

	@Test
	void deadlockInsideSavepointRetriesOrFailsAs503AndIsNeverStoredAsBusinessOutcome() throws Exception {
		Account funding = accountService.createAccount("dl-sp-fund-" + UUID.randomUUID(), "USD", AccountType.SYSTEM_FUNDING, true);
		Account source = accountService.createAccount("dl-sp-src-" + UUID.randomUUID(), "USD", AccountType.WALLET, false);
		Account dest = accountService.createAccount("dl-sp-dst-" + UUID.randomUUID(), "USD", AccountType.MERCHANT, false);
		transferService.fund(funding.id(), source.id(), "USD", 10_000L, "init-dl-sp", null);

		// Sub-case A: 40P01 deadlock on attempt 1 inside savepoint retries outer transaction and succeeds
		String keyRetryOk = "dl-sp-ok-" + UUID.randomUUID();
		String refRetryOk = "dl-sp-ref-ok-" + UUID.randomUUID();
		AtomicInteger insertCalls = new AtomicInteger();

		doAnswer(inv -> {
			if (insertCalls.incrementAndGet() == 1) {
				throw new DeadlockLoserDataAccessException(
						"simulated deadlock inside savepoint",
						new SQLException("deadlock detected", "40P01")
				);
			}
			return inv.callRealMethod();
		}).when(journalRepository).insertEntries(any());

		try {
			mockMvc.perform(post("/api/v1/transfers")
							.header(IdempotencyHeaders.HEADER_IDEMPOTENCY_KEY, keyRetryOk)
							.contentType(MediaType.APPLICATION_JSON)
							.content("""
									{"sourceAccountId":"%s","destinationAccountId":"%s","currency":"USD","amountMinor":1000,"referenceId":"%s"}
									""".formatted(source.id(), dest.id(), refRetryOk)))
					.andExpect(status().isCreated())
					.andExpect(header().string(IdempotencyHeaders.HEADER_IDEMPOTENCY_REPLAYED, "false"));
		} finally {
			reset(journalRepository);
		}
		assertEquals(2, insertCalls.get());
		assertEquals(1, countTransactionsByRef(refRetryOk));
		assertEquals(1, countIdempotencyRecords(IdempotencyHeaders.DEFAULT_CALLER_ID, IdempotencyOperation.TRANSFER, keyRetryOk));

		// Sub-case B: 40P01 deadlock exhausted across all attempts inside savepoint -> 503, 0 stored rows, still retryable!
		String keyExhausted = "dl-sp-exh-" + UUID.randomUUID();
		String refExhausted = "dl-sp-ref-exh-" + UUID.randomUUID();
		String payloadExhausted = """
				{"sourceAccountId":"%s","destinationAccountId":"%s","currency":"USD","amountMinor":2000,"referenceId":"%s"}
				""".formatted(source.id(), dest.id(), refExhausted);

		doThrow(new DeadlockLoserDataAccessException(
				"persistent simulated deadlock inside savepoint",
				new SQLException("deadlock detected", "40P01")))
				.when(journalRepository).insertEntries(any());

		try {
			mockMvc.perform(post("/api/v1/transfers")
							.header(IdempotencyHeaders.HEADER_IDEMPOTENCY_KEY, keyExhausted)
							.contentType(MediaType.APPLICATION_JSON)
							.content(payloadExhausted))
					.andExpect(status().isServiceUnavailable())
					.andExpect(jsonPath("$.errorCode", is("DEADLOCK_RETRY_EXHAUSTED")));
		} finally {
			reset(journalRepository);
		}

		assertEquals(0, countTransactionsByRef(refExhausted));
		assertEquals(0, countIdempotencyRecords(IdempotencyHeaders.DEFAULT_CALLER_ID, IdempotencyOperation.TRANSFER, keyExhausted));

		// Retrying with the exact same Idempotency-Key now executes and commits once
		mockMvc.perform(post("/api/v1/transfers")
						.header(IdempotencyHeaders.HEADER_IDEMPOTENCY_KEY, keyExhausted)
						.contentType(MediaType.APPLICATION_JSON)
						.content(payloadExhausted))
				.andExpect(status().isCreated())
				.andExpect(header().string(IdempotencyHeaders.HEADER_IDEMPOTENCY_REPLAYED, "false"));

		assertEquals(1, countTransactionsByRef(refExhausted));
		assertEquals(1, countIdempotencyRecords(IdempotencyHeaders.DEFAULT_CALLER_ID, IdempotencyOperation.TRANSFER, keyExhausted));
		assertEquals(7_000L, accountService.getAccount(source.id()).balanceMinor());
		assertEquals(3_000L, accountService.getAccount(dest.id()).balanceMinor());
	}

	@Test
	void storesAllowListedBusinessRejectionsButKeepsLockTimeoutRetryable() throws Exception {
		Account funding = accountService.createAccount("out-fund-" + UUID.randomUUID(), "USD", AccountType.SYSTEM_FUNDING, true);
		Account source = accountService.createAccount("out-src-" + UUID.randomUUID(), "USD", AccountType.WALLET, false);
		Account dest = accountService.createAccount("out-dst-" + UUID.randomUUID(), "USD", AccountType.MERCHANT, false);

		// 1. Deterministic business rejection (INSUFFICIENT_FUNDS) IS stored against the key
		String nsfKey = "nsf-stored-" + UUID.randomUUID();
		String nsfRef = "nsf-ref-" + UUID.randomUUID();
		String nsfPayload = """
				{"sourceAccountId":"%s","destinationAccountId":"%s","currency":"USD","amountMinor":500,"referenceId":"%s"}
				""".formatted(source.id(), dest.id(), nsfRef);

		mockMvc.perform(post("/api/v1/transfers")
						.header(IdempotencyHeaders.HEADER_IDEMPOTENCY_KEY, nsfKey)
						.contentType(MediaType.APPLICATION_JSON)
						.content(nsfPayload))
				.andExpect(status().isUnprocessableEntity())
				.andExpect(header().string(IdempotencyHeaders.HEADER_IDEMPOTENCY_REPLAYED, "false"))
				.andExpect(jsonPath("$.errorCode", is("INSUFFICIENT_FUNDS")));

		// Even after funding source, replaying the failed key still returns the original 422 rejection (no surprise debit)
		transferService.fund(funding.id(), source.id(), "USD", 5_000L, "topup-after-nsf", null);

		mockMvc.perform(post("/api/v1/transfers")
						.header(IdempotencyHeaders.HEADER_IDEMPOTENCY_KEY, nsfKey)
						.contentType(MediaType.APPLICATION_JSON)
						.content(nsfPayload))
				.andExpect(status().isUnprocessableEntity())
				.andExpect(header().string(IdempotencyHeaders.HEADER_IDEMPOTENCY_REPLAYED, "true"))
				.andExpect(jsonPath("$.errorCode", is("INSUFFICIENT_FUNDS")));
		assertEquals(0, countTransactionsByRef(nsfRef));

		// Using a fresh Idempotency-Key executes the transfer cleanly
		mockMvc.perform(post("/api/v1/transfers")
						.header(IdempotencyHeaders.HEADER_IDEMPOTENCY_KEY, "nsf-new-" + UUID.randomUUID())
						.contentType(MediaType.APPLICATION_JSON)
						.content(nsfPayload))
				.andExpect(status().isCreated())
				.andExpect(header().string(IdempotencyHeaders.HEADER_IDEMPOTENCY_REPLAYED, "false"));
		assertEquals(1, countTransactionsByRef(nsfRef));

		// 2. Transient 503 LOCK_TIMEOUT is NOT stored and remains retryable with the SAME key
		String ltKey = "lt-retry-" + UUID.randomUUID();
		String ltRef = "lt-ref-" + UUID.randomUUID();
		String ltPayload = """
				{"sourceAccountId":"%s","destinationAccountId":"%s","currency":"USD","amountMinor":1000,"referenceId":"%s"}
				""".formatted(source.id(), dest.id(), ltRef);

		CountDownLatch lockAcquired = new CountDownLatch(1);
		CountDownLatch releaseLock = new CountDownLatch(1);
		try (ExecutorService pool = Executors.newSingleThreadExecutor()) {
			Future<Void> holder = pool.submit(() -> {
				try (Connection conn = openAppConnection()) {
					conn.setAutoCommit(false);
					try (PreparedStatement ps = conn.prepareStatement("SELECT id FROM accounts WHERE id = ? FOR UPDATE")) {
						ps.setObject(1, source.id());
						try (ResultSet rs = ps.executeQuery()) {
							assertTrue(rs.next());
						}
					}
					lockAcquired.countDown();
					assertTrue(releaseLock.await(15, TimeUnit.SECONDS));
					conn.rollback();
				}
				return null;
			});

			assertTrue(lockAcquired.await(10, TimeUnit.SECONDS));
			try {
				mockMvc.perform(post("/api/v1/transfers")
								.header(IdempotencyHeaders.HEADER_IDEMPOTENCY_KEY, ltKey)
								.contentType(MediaType.APPLICATION_JSON)
								.content(ltPayload))
						.andExpect(status().isServiceUnavailable())
						.andExpect(jsonPath("$.errorCode", is("LOCK_TIMEOUT")));
			} finally {
				releaseLock.countDown();
			}
			holder.get(15, TimeUnit.SECONDS);
		}

		assertEquals(0, countTransactionsByRef(ltRef));
		assertEquals(0, countIdempotencyRecords(IdempotencyHeaders.DEFAULT_CALLER_ID, IdempotencyOperation.TRANSFER, ltKey));

		mockMvc.perform(post("/api/v1/transfers")
						.header(IdempotencyHeaders.HEADER_IDEMPOTENCY_KEY, ltKey)
						.contentType(MediaType.APPLICATION_JSON)
						.content(ltPayload))
				.andExpect(status().isCreated())
				.andExpect(header().string(IdempotencyHeaders.HEADER_IDEMPOTENCY_REPLAYED, "false"));
		assertEquals(1, countTransactionsByRef(ltRef));
		assertEquals(3_500L, accountService.getAccount(source.id()).balanceMinor());
		assertEquals(1_500L, accountService.getAccount(dest.id()).balanceMinor());
	}

	@Test
	void enforcesCanonicalPayloadMismatchCallerAndOperationScopingAndDbLifecycleRules() throws Exception {
		Account funding = accountService.createAccount("scope-fund-" + UUID.randomUUID(), "USD", AccountType.SYSTEM_FUNDING, true);
		Account source = accountService.createAccount("scope-src-" + UUID.randomUUID(), "USD", AccountType.WALLET, false);
		Account dest = accountService.createAccount("scope-dst-" + UUID.randomUUID(), "USD", AccountType.MERCHANT, false);
		transferService.fund(funding.id(), source.id(), "USD", 10_000L, "init-scope", null);

		String key = "scope-key-" + UUID.randomUUID();
		String ref = "scope-ref-" + UUID.randomUUID();

		String first = mockMvc.perform(post("/api/v1/transfers")
						.header(IdempotencyHeaders.HEADER_IDEMPOTENCY_KEY, key)
						.header(IdempotencyHeaders.HEADER_CALLER_ID, "caller-a")
						.contentType(MediaType.APPLICATION_JSON)
						.content("""
								{
								  "sourceAccountId": "%s",
								  "destinationAccountId": "%s",
								  "currency": "USD",
								  "amountMinor": 1000,
								  "referenceId": "%s"
								}
								""".formatted(source.id(), dest.id(), ref)))
				.andExpect(status().isCreated())
				.andReturn()
				.getResponse()
				.getContentAsString();

		// Reordered JSON fields & whitespace produce the SAME canonical hash and replay 201
		String reordered = mockMvc.perform(post("/api/v1/transfers")
						.header(IdempotencyHeaders.HEADER_IDEMPOTENCY_KEY, key)
						.header(IdempotencyHeaders.HEADER_CALLER_ID, "caller-a")
						.contentType(MediaType.APPLICATION_JSON)
						.content("""
								{"referenceId":"%s","amountMinor":1000,"currency":"USD","destinationAccountId":"%s","sourceAccountId":"%s"}
								""".formatted(ref, dest.id(), source.id())))
				.andExpect(status().isCreated())
				.andExpect(header().string(IdempotencyHeaders.HEADER_IDEMPOTENCY_REPLAYED, "true"))
				.andReturn()
				.getResponse()
				.getContentAsString();
		assertEquals(first, reordered);

		// Different amountMinor for same (caller-a, TRANSFER, key) -> 422 IDEMPOTENCY_PAYLOAD_MISMATCH
		mockMvc.perform(post("/api/v1/transfers")
						.header(IdempotencyHeaders.HEADER_IDEMPOTENCY_KEY, key)
						.header(IdempotencyHeaders.HEADER_CALLER_ID, "caller-a")
						.contentType(MediaType.APPLICATION_JSON)
						.content("""
								{"sourceAccountId":"%s","destinationAccountId":"%s","currency":"USD","amountMinor":1001,"referenceId":"%s"}
								""".formatted(source.id(), dest.id(), ref)))
				.andExpect(status().isUnprocessableEntity())
				.andExpect(jsonPath("$.errorCode", is("IDEMPOTENCY_PAYLOAD_MISMATCH")));

		// Same key + same payload under caller-b executes independently
		mockMvc.perform(post("/api/v1/transfers")
						.header(IdempotencyHeaders.HEADER_IDEMPOTENCY_KEY, key)
						.header(IdempotencyHeaders.HEADER_CALLER_ID, "caller-b")
						.contentType(MediaType.APPLICATION_JSON)
						.content("""
								{"sourceAccountId":"%s","destinationAccountId":"%s","currency":"USD","amountMinor":1000,"referenceId":"%s"}
								""".formatted(source.id(), dest.id(), ref)))
				.andExpect(status().isCreated())
				.andExpect(header().string(IdempotencyHeaders.HEADER_IDEMPOTENCY_REPLAYED, "false"));
		assertEquals(2, countTransactionsByRef(ref));

		// DB trigger rules tested directly as non-owner role ledger_app:
		try (Connection conn = openAppConnection(); Statement stmt = conn.createStatement()) {
			assertThrows(SQLException.class, () ->
					stmt.executeUpdate("UPDATE idempotency_records SET response_status = 499 WHERE idempotency_key = '" + key + "'"));
			assertThrows(SQLException.class, () ->
					stmt.executeUpdate("DELETE FROM idempotency_records WHERE idempotency_key = '" + key + "'"));
			assertThrows(SQLException.class, () ->
					stmt.execute("TRUNCATE TABLE idempotency_records"));
		}

		// Expired record can be purged cleanly via deleteExpiredBatch after TTL elapses
		String expKey = "exp-key-" + UUID.randomUUID();
		idempotencyRepository.insert(
				"expiry-tester",
				IdempotencyOperation.TRANSFER,
				expKey,
				"0".repeat(64),
				201,
				null,
				"{}",
				Duration.ofMillis(30)
		);
		Thread.sleep(60);
		assertTrue(idempotencyRepository.deleteExpiredBatch(100) >= 1);
		assertEquals(0, countIdempotencyRecords("expiry-tester", IdempotencyOperation.TRANSFER, expKey));
	}

	private String assertReplayMatches(
			org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder requestBuilder,
			int expectedStatus
	) throws Exception {
		MvcResult first = mockMvc.perform(requestBuilder)
				.andExpect(status().is(expectedStatus))
				.andExpect(header().string(IdempotencyHeaders.HEADER_IDEMPOTENCY_REPLAYED, "false"))
				.andReturn();
		MvcResult replay = mockMvc.perform(requestBuilder)
				.andExpect(status().is(expectedStatus))
				.andExpect(header().string(IdempotencyHeaders.HEADER_IDEMPOTENCY_REPLAYED, "true"))
				.andReturn();
		assertEquals(first.getResponse().getContentAsString(), replay.getResponse().getContentAsString());
		assertEquals(first.getResponse().getHeader("Location"), replay.getResponse().getHeader("Location"));
		return first.getResponse().getContentAsString();
	}

	private int countTransactionsByRef(String referenceId) throws SQLException {
		try (Connection conn = openAppConnection();
				PreparedStatement ps = conn.prepareStatement("SELECT COUNT(*) FROM journal_transactions WHERE reference_id = ?")) {
			ps.setString(1, referenceId);
			try (ResultSet rs = ps.executeQuery()) {
				rs.next();
				return rs.getInt(1);
			}
		}
	}

	private int countEntriesForTx(UUID txId) throws SQLException {
		try (Connection conn = openAppConnection();
				PreparedStatement ps = conn.prepareStatement("SELECT COUNT(*) FROM journal_entries WHERE transaction_id = ?")) {
			ps.setObject(1, txId);
			try (ResultSet rs = ps.executeQuery()) {
				rs.next();
				return rs.getInt(1);
			}
		}
	}

	private int countIdempotencyRecords(String callerId, IdempotencyOperation op, String key) throws SQLException {
		try (Connection conn = openAppConnection();
				PreparedStatement ps = conn.prepareStatement(
						"SELECT COUNT(*) FROM idempotency_records WHERE caller_id = ? AND operation = ? AND idempotency_key = ?")) {
			ps.setString(1, callerId);
			ps.setString(2, op.name());
			ps.setString(3, key);
			try (ResultSet rs = ps.executeQuery()) {
				rs.next();
				return rs.getInt(1);
			}
		}
	}
}
