package com.paymesh.ledger.service;

import com.paymesh.contracts.common.CorrelationIds;
import com.paymesh.contracts.common.IdempotencyHeaders;
import com.paymesh.ledger.domain.IdempotencyOperation;
import com.paymesh.ledger.domain.IdempotencyRecord;
import com.paymesh.ledger.domain.LedgerExceptions.IdempotencyPayloadMismatchException;
import com.paymesh.ledger.repository.IdempotencyRepository;
import com.paymesh.ledger.repository.LedgerTransactionExecutor;
import com.paymesh.ledger.service.RedisIdempotencyCache.CachedEntry;
import com.paymesh.ledger.service.StorableBusinessOutcomeAllowList.StorableFailure;
import io.micrometer.core.instrument.MeterRegistry;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Duration;
import java.util.Optional;
import java.util.function.Supplier;
import org.slf4j.MDC;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.MediaType;
import org.springframework.http.ProblemDetail;
import org.springframework.http.ResponseEntity;
import org.springframework.stereotype.Service;
import tools.jackson.databind.ObjectMapper;

/**
 * Coordinates Redis fast-path lookups with PostgreSQL-authoritative advisory locks,
 * same-transaction idempotency persistence, and savepoint-isolated storable rejections.
 */
@Service
public class IdempotencyService {

	private final CanonicalRequestHasher requestHasher;
	private final RedisIdempotencyCache redisCache;
	private final IdempotencyRepository idempotencyRepository;
	private final LedgerTransactionExecutor txExecutor;
	private final ObjectMapper objectMapper;
	private final MeterRegistry meterRegistry;
	private final Duration postgresTtl;

	public IdempotencyService(
			CanonicalRequestHasher requestHasher,
			RedisIdempotencyCache redisCache,
			IdempotencyRepository idempotencyRepository,
			LedgerTransactionExecutor txExecutor,
			ObjectMapper objectMapper,
			MeterRegistry meterRegistry,
			@Value("${ledger.idempotency.postgres-ttl:24h}") Duration postgresTtl
	) {
		this.requestHasher = requestHasher;
		this.redisCache = redisCache;
		this.idempotencyRepository = idempotencyRepository;
		this.txExecutor = txExecutor;
		this.objectMapper = objectMapper;
		this.meterRegistry = meterRegistry;
		this.postgresTtl = postgresTtl;
	}

	public ResponseEntity<String> execute(
			String callerId,
			IdempotencyOperation operation,
			String idempotencyKey,
			String pathTarget,
			Object canonicalPayload,
			Supplier<IdempotencyExecution<?>> domainWork
	) {
		String requestHash = requestHasher.hash(operation, pathTarget, canonicalPayload);

		Optional<CachedEntry> cached = redisCache.getIfValidAndMatching(
				callerId, operation, idempotencyKey, requestHash
		);
		if (cached.isPresent()) {
			CachedEntry entry = cached.get();
			return toResponseEntity(
					entry.responseStatus(),
					entry.locationHeader(),
					entry.responseBody(),
					true
			);
		}

		Outcome outcome = txExecutor.executeWithStatus(
				"idempotent_" + operation.name().toLowerCase(),
				status -> {
					idempotencyRepository.acquireAdvisoryXactLock(callerId, operation, idempotencyKey);
					idempotencyRepository.deleteIfExpired(callerId, operation, idempotencyKey);

					Optional<IdempotencyRecord> existing = idempotencyRepository.findLive(
							callerId, operation, idempotencyKey
					);
					if (existing.isPresent()) {
						IdempotencyRecord record = existing.get();
						if (!MessageDigest.isEqual(
								record.requestHash().getBytes(StandardCharsets.UTF_8),
								requestHash.getBytes(StandardCharsets.UTF_8))) {
							throw new IdempotencyPayloadMismatchException(
									"Idempotency-Key '" + idempotencyKey
											+ "' was already used with a different request payload for " + operation
							);
						}
						meterRegistry.counter(
								"ledger.idempotency.postgres.replays.total",
								"operation", operation.name()
						).increment();
						return new Outcome(record, true);
					}

					Object savepoint = status.createSavepoint();
					try {
						IdempotencyExecution<?> execution = domainWork.get();
						String responseJson = objectMapper.writeValueAsString(execution.body());
						status.releaseSavepoint(savepoint);
						IdempotencyRecord saved = idempotencyRepository.insert(
								callerId,
								operation,
								idempotencyKey,
								requestHash,
								execution.status(),
								execution.locationHeader(),
								responseJson,
								postgresTtl
						);
						return new Outcome(saved, false);
					} catch (RuntimeException ex) {
						Optional<StorableFailure> allowListed = StorableBusinessOutcomeAllowList.classify(ex);
						if (allowListed.isEmpty()) {
							// Non-allowlisted errors (deadlocks, lock/pool timeouts, validation errors, SQL errors)
							// must roll back completely and remain retryable.
							throw ex;
						}

						status.rollbackToSavepoint(savepoint);
						status.releaseSavepoint(savepoint);

						StorableFailure failure = allowListed.get();
						ProblemDetail pd = ProblemDetail.forStatusAndDetail(failure.status(), failure.detail());
						pd.setTitle(failure.title());
						pd.setProperty("errorCode", failure.errorCode());
						String correlationId = MDC.get(CorrelationIds.MDC_CORRELATION_ID);
						if (correlationId != null) {
							pd.setProperty(CorrelationIds.MDC_CORRELATION_ID, correlationId);
						}
						String errorJson = objectMapper.writeValueAsString(pd);
						IdempotencyRecord savedFailure = idempotencyRepository.insert(
								callerId,
								operation,
								idempotencyKey,
								requestHash,
								failure.status().value(),
								null,
								errorJson,
								postgresTtl
						);
						return new Outcome(savedFailure, false);
					}
				}
		);

		redisCache.putAfterCommit(outcome.record());
		return toResponseEntity(
				outcome.record().responseStatus(),
				outcome.record().locationHeader(),
				outcome.record().responseBody(),
				outcome.replayed()
		);
	}

	private static ResponseEntity<String> toResponseEntity(
			int status,
			String locationHeader,
			String responseBody,
			boolean replayed
	) {
		ResponseEntity.BodyBuilder builder = ResponseEntity.status(status)
				.contentType(status >= 400 ? MediaType.APPLICATION_PROBLEM_JSON : MediaType.APPLICATION_JSON)
				.header(IdempotencyHeaders.HEADER_IDEMPOTENCY_REPLAYED, Boolean.toString(replayed));
		if (locationHeader != null && !locationHeader.isBlank()) {
			builder.location(URI.create(locationHeader));
		}
		return builder.body(responseBody);
	}

	public record IdempotencyExecution<T>(int status, String locationHeader, T body) {
	}

	private record Outcome(IdempotencyRecord record, boolean replayed) {
	}
}
