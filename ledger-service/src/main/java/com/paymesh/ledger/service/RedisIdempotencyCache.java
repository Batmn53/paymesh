package com.paymesh.ledger.service;

import com.paymesh.ledger.domain.IdempotencyOperation;
import com.paymesh.ledger.domain.IdempotencyRecord;
import com.paymesh.ledger.repository.IdempotencyRepository;
import io.micrometer.core.instrument.MeterRegistry;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Duration;
import java.time.Instant;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Component;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.ObjectMapper;

/**
 * Post-commit Redis read-through / write-through fast path for idempotency responses.
 * PostgreSQL remains the sole authority: Redis failures, timeouts, flushes, or stale entries
 * safely fall back to PostgreSQL without degrading ledger correctness.
 */
@Component
public class RedisIdempotencyCache {

	private static final Logger log = LoggerFactory.getLogger(RedisIdempotencyCache.class);

	private final StringRedisTemplate redisTemplate;
	private final ObjectMapper objectMapper;
	private final IdempotencyRepository idempotencyRepository;
	private final MeterRegistry meterRegistry;
	private final Duration redisTtl;
	private final AtomicReference<UUID> cachedInstanceId = new AtomicReference<>();

	public RedisIdempotencyCache(
			StringRedisTemplate redisTemplate,
			ObjectMapper objectMapper,
			IdempotencyRepository idempotencyRepository,
			MeterRegistry meterRegistry,
			@Value("${ledger.idempotency.redis-ttl:1h}") Duration redisTtl
	) {
		this.redisTemplate = redisTemplate;
		this.objectMapper = objectMapper;
		this.idempotencyRepository = idempotencyRepository;
		this.meterRegistry = meterRegistry;
		this.redisTtl = redisTtl;
	}

	public Optional<CachedEntry> getIfValidAndMatching(
			String callerId,
			IdempotencyOperation operation,
			String idempotencyKey,
			String incomingRequestHash
	) {
		String redisKey;
		try {
			redisKey = buildRedisKey(callerId, operation, idempotencyKey);
		} catch (Exception ex) {
			meterRegistry.counter("ledger.idempotency.redis.errors.total", "op", "instance_id").increment();
			log.atWarn()
					.setMessage("Failed to resolve ledger instance ID before Redis lookup; falling back to PostgreSQL")
					.addKeyValue("error", ex.getMessage())
					.log();
			return Optional.empty();
		}

		try {
			String rawJson = redisTemplate.opsForValue().get(redisKey);
			if (rawJson == null) {
				meterRegistry.counter("ledger.idempotency.redis.misses.total").increment();
				return Optional.empty();
			}

			CachedEntry entry = objectMapper.readValue(rawJson, CachedEntry.class);
			if (entry == null
					|| entry.expiresAt() == null
					|| !entry.expiresAt().isAfter(Instant.now())
					|| entry.requestHash() == null
					|| entry.responseBody() == null
					|| !MessageDigest.isEqual(
							entry.requestHash().getBytes(StandardCharsets.UTF_8),
							incomingRequestHash.getBytes(StandardCharsets.UTF_8))) {
				meterRegistry.counter("ledger.idempotency.redis.stale_or_mismatch.total").increment();
				safeDelete(redisKey);
				return Optional.empty();
			}

			meterRegistry.counter("ledger.idempotency.redis.hits.total").increment();
			return Optional.of(entry);
		} catch (JacksonException ex) {
			meterRegistry.counter("ledger.idempotency.redis.errors.total", "op", "deserialize").increment();
			log.atWarn()
					.setMessage("Corrupt idempotency cache payload in Redis; falling back to PostgreSQL")
					.addKeyValue("operation", operation.name())
					.addKeyValue("error", ex.getMessage())
					.log();
			safeDelete(redisKey);
			return Optional.empty();
		} catch (Exception ex) {
			meterRegistry.counter("ledger.idempotency.redis.errors.total", "op", "get").increment();
			log.atWarn()
					.setMessage("Redis fast-path read failed; falling back to PostgreSQL")
					.addKeyValue("operation", operation.name())
					.addKeyValue("error", ex.getMessage())
					.log();
			return Optional.empty();
		}
	}

	public void putAfterCommit(IdempotencyRecord record) {
		Duration remaining = Duration.between(Instant.now(), record.expiresAt());
		if (remaining.isZero() || remaining.isNegative() || redisTtl.isZero() || redisTtl.isNegative()) {
			return;
		}
		Duration effectiveTtl = remaining.compareTo(redisTtl) < 0 ? remaining : redisTtl;
		if (effectiveTtl.toMillis() <= 0) {
			return;
		}

		try {
			String redisKey = buildRedisKey(record.callerId(), record.operation(), record.idempotencyKey());
			CachedEntry entry = new CachedEntry(
					record.requestHash(),
					record.responseStatus(),
					record.locationHeader(),
					record.responseBody(),
					record.expiresAt()
			);
			String json = objectMapper.writeValueAsString(entry);
			redisTemplate.opsForValue().set(redisKey, json, effectiveTtl);
		} catch (Exception ex) {
			meterRegistry.counter("ledger.idempotency.redis.errors.total", "op", "put").increment();
			log.atWarn()
					.setMessage("Redis fast-path write failed after PostgreSQL commit; ignoring")
					.addKeyValue("operation", record.operation().name())
					.addKeyValue("error", ex.getMessage())
					.log();
		}
	}

	public String buildRedisKey(String callerId, IdempotencyOperation operation, String idempotencyKey) {
		return "paymesh:ledger:" + resolveInstanceId() + ":idem:"
				+ callerId + ":" + operation.name() + ":" + idempotencyKey;
	}

	private UUID resolveInstanceId() {
		UUID current = cachedInstanceId.get();
		if (current != null) {
			return current;
		}
		UUID fetched = idempotencyRepository.fetchInstanceId();
		cachedInstanceId.compareAndSet(null, fetched);
		return cachedInstanceId.get();
	}

	private void safeDelete(String redisKey) {
		try {
			redisTemplate.delete(redisKey);
		} catch (Exception ex) {
			meterRegistry.counter("ledger.idempotency.redis.errors.total", "op", "delete").increment();
		}
	}

	public record CachedEntry(
			String requestHash,
			int responseStatus,
			String locationHeader,
			String responseBody,
			Instant expiresAt
	) {
	}
}
