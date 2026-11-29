package com.paymesh.ledger;

import static org.hamcrest.Matchers.is;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.paymesh.contracts.common.IdempotencyHeaders;
import com.paymesh.ledger.domain.Account;
import com.paymesh.ledger.domain.AccountType;
import com.paymesh.ledger.domain.IdempotencyOperation;
import com.paymesh.ledger.repository.LedgerInvariantRepository;
import com.paymesh.ledger.service.AccountService;
import com.paymesh.ledger.service.RedisIdempotencyCache;
import com.paymesh.ledger.service.TransferService;
import io.micrometer.core.instrument.MeterRegistry;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.time.Duration;
import java.time.Instant;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestMethodOrder;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.data.redis.connection.RedisConnection;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.http.MediaType;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.utility.DockerImageName;
import tools.jackson.databind.ObjectMapper;

@AutoConfigureMockMvc
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class RedisIdempotencyResilienceIntegrationTest extends AbstractLedgerIntegrationTest {

	@SuppressWarnings("resource")
	static final GenericContainer<?> ISOLATED_REDIS = new GenericContainer<>(
			DockerImageName.parse("redis:7.4.2-alpine3.21")
	)
			.withExposedPorts(6379);

	static {
		ISOLATED_REDIS.start();
	}

	@DynamicPropertySource
	static void overrideRedisProperties(DynamicPropertyRegistry registry) {
		registry.add("spring.data.redis.host", ISOLATED_REDIS::getHost);
		registry.add("spring.data.redis.port", () -> ISOLATED_REDIS.getMappedPort(6379));
	}

	@Autowired
	private MockMvc mockMvc;

	@Autowired
	private AccountService accountService;

	@Autowired
	private TransferService transferService;

	@Autowired
	private StringRedisTemplate redisTemplate;

	@Autowired
	private RedisIdempotencyCache redisCache;

	@Autowired
	private ObjectMapper objectMapper;

	@Autowired
	private MeterRegistry meterRegistry;

	@Autowired
	private LedgerInvariantRepository invariantRepository;

	@AfterEach
	void ensureRedisUnpaused() {
		try {
			if (ISOLATED_REDIS.isRunning()) {
				var inspect = ISOLATED_REDIS.getDockerClient().inspectContainerCmd(ISOLATED_REDIS.getContainerId()).exec();
				if (Boolean.TRUE.equals(inspect.getState().getPaused())) {
					ISOLATED_REDIS.getDockerClient().unpauseContainerCmd(ISOLATED_REDIS.getContainerId()).exec();
				}
			}
		} catch (Exception ignored) {
		}
	}

	@Test
	@Order(1)
	void survivesRedisFlushAndStaleCorruptEntriesUsingPostgreSqlAuthority() throws Exception {
		Account funding = accountService.createAccount("r-fl-fund-" + UUID.randomUUID(), "USD", AccountType.SYSTEM_FUNDING, true);
		Account source = accountService.createAccount("r-fl-src-" + UUID.randomUUID(), "USD", AccountType.WALLET, false);
		Account dest = accountService.createAccount("r-fl-dst-" + UUID.randomUUID(), "USD", AccountType.MERCHANT, false);
		transferService.fund(funding.id(), source.id(), "USD", 10_000L, "init-r-fl", null);

		String key = "r-flush-key-" + UUID.randomUUID();
		String ref = "r-flush-ref-" + UUID.randomUUID();
		String payload = """
				{"sourceAccountId":"%s","destinationAccountId":"%s","currency":"USD","amountMinor":1500,"referenceId":"%s"}
				""".formatted(source.id(), dest.id(), ref);

		MvcResult first = mockMvc.perform(post("/api/v1/transfers")
						.header(IdempotencyHeaders.HEADER_IDEMPOTENCY_KEY, key)
						.contentType(MediaType.APPLICATION_JSON)
						.content(payload))
				.andExpect(status().isCreated())
				.andExpect(header().string(IdempotencyHeaders.HEADER_IDEMPOTENCY_REPLAYED, "false"))
				.andReturn();

		// Flush Redis completely -> replay falls back to PostgreSQL authority and repopulates Redis
		double pgReplaysBefore = countPostgresReplays();
		try (RedisConnection conn = redisTemplate.getRequiredConnectionFactory().getConnection()) {
			conn.serverCommands().flushAll();
		}

		MvcResult afterFlush = mockMvc.perform(post("/api/v1/transfers")
						.header(IdempotencyHeaders.HEADER_IDEMPOTENCY_KEY, key)
						.contentType(MediaType.APPLICATION_JSON)
						.content(payload))
				.andExpect(status().isCreated())
				.andExpect(header().string(IdempotencyHeaders.HEADER_IDEMPOTENCY_REPLAYED, "true"))
				.andReturn();
		assertEquals(first.getResponse().getContentAsString(), afterFlush.getResponse().getContentAsString());
		assertEquals(pgReplaysBefore + 1.0, countPostgresReplays());

		String redisKey = redisCache.buildRedisKey(IdempotencyHeaders.DEFAULT_CALLER_ID, IdempotencyOperation.TRANSFER, key);

		// Inject corrupt JSON into Redis -> ignored cleanly in favor of PostgreSQL authority
		redisTemplate.opsForValue().set(redisKey, "{corrupt-not-json", Duration.ofMinutes(10));
		MvcResult afterCorrupt = mockMvc.perform(post("/api/v1/transfers")
						.header(IdempotencyHeaders.HEADER_IDEMPOTENCY_KEY, key)
						.contentType(MediaType.APPLICATION_JSON)
						.content(payload))
				.andExpect(status().isCreated())
				.andExpect(header().string(IdempotencyHeaders.HEADER_IDEMPOTENCY_REPLAYED, "true"))
				.andReturn();
		assertEquals(first.getResponse().getContentAsString(), afterCorrupt.getResponse().getContentAsString());

		// Inject expired Redis entry -> ignored cleanly in favor of PostgreSQL authority
		String expiredEntry = objectMapper.writeValueAsString(new RedisIdempotencyCache.CachedEntry(
				"f".repeat(64),
				201,
				null,
				"{\"bogus\":true}",
				Instant.now().minusSeconds(30)
		));
		redisTemplate.opsForValue().set(redisKey, expiredEntry, Duration.ofMinutes(10));
		MvcResult afterExpiredCache = mockMvc.perform(post("/api/v1/transfers")
						.header(IdempotencyHeaders.HEADER_IDEMPOTENCY_KEY, key)
						.contentType(MediaType.APPLICATION_JSON)
						.content(payload))
				.andExpect(status().isCreated())
				.andExpect(header().string(IdempotencyHeaders.HEADER_IDEMPOTENCY_REPLAYED, "true"))
				.andReturn();
		assertEquals(first.getResponse().getContentAsString(), afterExpiredCache.getResponse().getContentAsString());

		// Inject mismatched-hash stale entry for a new key -> Redis does NOT reject; PostgreSQL executes cleanly
		String staleKey = "r-stale-mismatch-" + UUID.randomUUID();
		String staleRef = "r-stale-ref-" + UUID.randomUUID();
		String staleRedisKey = redisCache.buildRedisKey(IdempotencyHeaders.DEFAULT_CALLER_ID, IdempotencyOperation.TRANSFER, staleKey);
		redisTemplate.opsForValue().set(staleRedisKey, objectMapper.writeValueAsString(new RedisIdempotencyCache.CachedEntry(
				"0".repeat(64),
				201,
				null,
				"{\"stale\":true}",
				Instant.now().plusSeconds(600)
		)), Duration.ofMinutes(10));

		mockMvc.perform(post("/api/v1/transfers")
						.header(IdempotencyHeaders.HEADER_IDEMPOTENCY_KEY, staleKey)
						.contentType(MediaType.APPLICATION_JSON)
						.content("""
								{"sourceAccountId":"%s","destinationAccountId":"%s","currency":"USD","amountMinor":500,"referenceId":"%s"}
								""".formatted(source.id(), dest.id(), staleRef)))
				.andExpect(status().isCreated())
				.andExpect(header().string(IdempotencyHeaders.HEADER_IDEMPOTENCY_REPLAYED, "false"));

		assertEquals(1, countTransactionsByRef(ref));
		assertEquals(1, countTransactionsByRef(staleRef));
		assertTrue(invariantRepository.verifyInvariants().balanced());
	}

	@Test
	@Order(2)
	void staysHealthyAndCorrectWhenRedisIsPausedAndUnpaused() throws Exception {
		Account funding = accountService.createAccount("r-p-fund-" + UUID.randomUUID(), "USD", AccountType.SYSTEM_FUNDING, true);
		Account source = accountService.createAccount("r-p-src-" + UUID.randomUUID(), "USD", AccountType.WALLET, false);
		Account dest = accountService.createAccount("r-p-dst-" + UUID.randomUUID(), "USD", AccountType.MERCHANT, false);
		transferService.fund(funding.id(), source.id(), "USD", 10_000L, "init-r-pause", null);

		String key = "r-pause-key-" + UUID.randomUUID();
		String ref = "r-pause-ref-" + UUID.randomUUID();
		String payload = """
				{"sourceAccountId":"%s","destinationAccountId":"%s","currency":"USD","amountMinor":2000,"referenceId":"%s"}
				""".formatted(source.id(), dest.id(), ref);

		// Pause Redis container (simulates hung Redis TCP sockets exceeding 150ms command timeout)
		ISOLATED_REDIS.getDockerClient().pauseContainerCmd(ISOLATED_REDIS.getContainerId()).exec();

		// Readiness probe remains UP when Redis is paused
		mockMvc.perform(get("/actuator/health/readiness"))
				.andExpect(status().isOk())
				.andExpect(jsonPath("$.status", is("UP")));

		MvcResult created = mockMvc.perform(post("/api/v1/transfers")
						.header(IdempotencyHeaders.HEADER_IDEMPOTENCY_KEY, key)
						.contentType(MediaType.APPLICATION_JSON)
						.content(payload))
				.andExpect(status().isCreated())
				.andExpect(header().string(IdempotencyHeaders.HEADER_IDEMPOTENCY_REPLAYED, "false"))
				.andReturn();

		MvcResult replayWhilePaused = mockMvc.perform(post("/api/v1/transfers")
						.header(IdempotencyHeaders.HEADER_IDEMPOTENCY_KEY, key)
						.contentType(MediaType.APPLICATION_JSON)
						.content(payload))
				.andExpect(status().isCreated())
				.andExpect(header().string(IdempotencyHeaders.HEADER_IDEMPOTENCY_REPLAYED, "true"))
				.andReturn();

		assertEquals(created.getResponse().getContentAsString(), replayWhilePaused.getResponse().getContentAsString());
		assertEquals(1, countTransactionsByRef(ref));

		// Unpause Redis -> service recovers automatically and serves fast-path hits on subsequent writes/replays
		ISOLATED_REDIS.getDockerClient().unpauseContainerCmd(ISOLATED_REDIS.getContainerId()).exec();

		String recoveredKey = "r-rec-key-" + UUID.randomUUID();
		String recoveredRef = "r-rec-ref-" + UUID.randomUUID();
		String recoveredPayload = """
				{"sourceAccountId":"%s","destinationAccountId":"%s","currency":"USD","amountMinor":500,"referenceId":"%s"}
				""".formatted(source.id(), dest.id(), recoveredRef);

		MvcResult recFirst = mockMvc.perform(post("/api/v1/transfers")
						.header(IdempotencyHeaders.HEADER_IDEMPOTENCY_KEY, recoveredKey)
						.contentType(MediaType.APPLICATION_JSON)
						.content(recoveredPayload))
				.andExpect(status().isCreated())
				.andReturn();

		double redisHitsBefore = countRedisHits();
		MvcResult recReplay = mockMvc.perform(post("/api/v1/transfers")
						.header(IdempotencyHeaders.HEADER_IDEMPOTENCY_KEY, recoveredKey)
						.contentType(MediaType.APPLICATION_JSON)
						.content(recoveredPayload))
				.andExpect(status().isCreated())
				.andExpect(header().string(IdempotencyHeaders.HEADER_IDEMPOTENCY_REPLAYED, "true"))
				.andReturn();
		assertEquals(recFirst.getResponse().getContentAsString(), recReplay.getResponse().getContentAsString());
		assertEquals(redisHitsBefore + 1.0, countRedisHits());
		assertEquals(1, countTransactionsByRef(recoveredRef));
	}

	@Test
	@Order(3)
	void staysHealthyAndCorrectWhenRedisIsStoppedCompletely() throws Exception {
		Account funding = accountService.createAccount("r-dn-fund-" + UUID.randomUUID(), "USD", AccountType.SYSTEM_FUNDING, true);
		Account source = accountService.createAccount("r-dn-src-" + UUID.randomUUID(), "USD", AccountType.WALLET, false);
		Account dest = accountService.createAccount("r-dn-dst-" + UUID.randomUUID(), "USD", AccountType.MERCHANT, false);
		transferService.fund(funding.id(), source.id(), "USD", 10_000L, "init-r-down", null);

		ISOLATED_REDIS.stop();

		mockMvc.perform(get("/actuator/health/readiness"))
				.andExpect(status().isOk())
				.andExpect(jsonPath("$.status", is("UP")));

		String key = "r-down-key-" + UUID.randomUUID();
		String ref = "r-down-ref-" + UUID.randomUUID();
		String payload = """
				{"sourceAccountId":"%s","destinationAccountId":"%s","currency":"USD","amountMinor":1250,"referenceId":"%s"}
				""".formatted(source.id(), dest.id(), ref);

		MvcResult first = mockMvc.perform(post("/api/v1/transfers")
						.header(IdempotencyHeaders.HEADER_IDEMPOTENCY_KEY, key)
						.contentType(MediaType.APPLICATION_JSON)
						.content(payload))
				.andExpect(status().isCreated())
				.andExpect(header().string(IdempotencyHeaders.HEADER_IDEMPOTENCY_REPLAYED, "false"))
				.andReturn();

		MvcResult replay = mockMvc.perform(post("/api/v1/transfers")
						.header(IdempotencyHeaders.HEADER_IDEMPOTENCY_KEY, key)
						.contentType(MediaType.APPLICATION_JSON)
						.content(payload))
				.andExpect(status().isCreated())
				.andExpect(header().string(IdempotencyHeaders.HEADER_IDEMPOTENCY_REPLAYED, "true"))
				.andReturn();

		assertEquals(first.getResponse().getContentAsString(), replay.getResponse().getContentAsString());
		assertEquals(1, countTransactionsByRef(ref));
		assertEquals(8_750L, accountService.getAccount(source.id()).balanceMinor());
		assertEquals(1_250L, accountService.getAccount(dest.id()).balanceMinor());
		assertTrue(invariantRepository.verifyInvariants().balanced());
	}

	private double countRedisHits() {
		var counter = meterRegistry.find("ledger.idempotency.redis.hits.total").counter();
		return counter == null ? 0.0 : counter.count();
	}

	private double countPostgresReplays() {
		return meterRegistry.find("ledger.idempotency.postgres.replays.total")
				.counters()
				.stream()
				.mapToDouble(c -> c.count())
				.sum();
	}

	private int countTransactionsByRef(String referenceId) throws Exception {
		try (Connection conn = openAppConnection();
				PreparedStatement ps = conn.prepareStatement("SELECT COUNT(*) FROM journal_transactions WHERE reference_id = ?")) {
			ps.setString(1, referenceId);
			try (ResultSet rs = ps.executeQuery()) {
				rs.next();
				return rs.getInt(1);
			}
		}
	}
}
