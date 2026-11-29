package com.paymesh.ledger.repository;

import com.paymesh.ledger.domain.IdempotencyOperation;
import com.paymesh.ledger.domain.IdempotencyRecord;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Duration;
import java.time.OffsetDateTime;
import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

/**
 * PostgreSQL authority for idempotency keys, advisory serialization locks, and instance metadata.
 */
@Repository
public class IdempotencyRepository {

	private final JdbcClient jdbcClient;

	public IdempotencyRepository(JdbcClient jdbcClient) {
		this.jdbcClient = jdbcClient;
	}

	public UUID fetchInstanceId() {
		return jdbcClient.sql("SELECT instance_id FROM ledger_instance_metadata WHERE id = 1")
				.query(UUID.class)
				.single();
	}

	public void acquireAdvisoryXactLock(String callerId, IdempotencyOperation operation, String idempotencyKey) {
		String lockScopeKey = callerId + "|" + operation.name() + "|" + idempotencyKey;
		jdbcClient.sql("SELECT pg_advisory_xact_lock(hashtextextended(:lockKey, 0))::text")
				.param("lockKey", lockScopeKey)
				.query(String.class)
				.single();
	}

	public int deleteIfExpired(String callerId, IdempotencyOperation operation, String idempotencyKey) {
		return jdbcClient.sql("""
				DELETE FROM idempotency_records
				 WHERE caller_id = :callerId
				   AND operation = :operation
				   AND idempotency_key = :idempotencyKey
				   AND expires_at <= clock_timestamp()
				""")
				.param("callerId", callerId)
				.param("operation", operation.name())
				.param("idempotencyKey", idempotencyKey)
				.update();
	}

	public Optional<IdempotencyRecord> findLive(String callerId, IdempotencyOperation operation, String idempotencyKey) {
		return jdbcClient.sql("""
				SELECT caller_id, operation, idempotency_key, request_hash,
				       response_status, location_header, response_body, created_at, expires_at
				  FROM idempotency_records
				 WHERE caller_id = :callerId
				   AND operation = :operation
				   AND idempotency_key = :idempotencyKey
				   AND expires_at > clock_timestamp()
				""")
				.param("callerId", callerId)
				.param("operation", operation.name())
				.param("idempotencyKey", idempotencyKey)
				.query(this::mapRecord)
				.optional();
	}

	public IdempotencyRecord insert(
			String callerId,
			IdempotencyOperation operation,
			String idempotencyKey,
			String requestHash,
			int responseStatus,
			String locationHeader,
			String responseBody,
			Duration postgresTtl
	) {
		long ttlMillis = Math.max(1L, postgresTtl.toMillis());
		return jdbcClient.sql("""
				INSERT INTO idempotency_records (
				    caller_id, operation, idempotency_key, request_hash,
				    response_status, location_header, response_body, created_at, expires_at
				)
				VALUES (
				    :callerId, :operation, :idempotencyKey, :requestHash,
				    :responseStatus, :locationHeader, :responseBody,
				    clock_timestamp(),
				    clock_timestamp() + (:ttlMillis * interval '1 millisecond')
				)
				RETURNING caller_id, operation, idempotency_key, request_hash,
				          response_status, location_header, response_body, created_at, expires_at
				""")
				.param("callerId", callerId)
				.param("operation", operation.name())
				.param("idempotencyKey", idempotencyKey)
				.param("requestHash", requestHash)
				.param("responseStatus", responseStatus)
				.param("locationHeader", locationHeader)
				.param("responseBody", responseBody)
				.param("ttlMillis", ttlMillis)
				.query(this::mapRecord)
				.single();
	}

	public int deleteExpiredBatch(int batchSize) {
		int boundedBatch = Math.max(1, batchSize);
		return jdbcClient.sql("""
				DELETE FROM idempotency_records
				 WHERE ctid IN (
				     SELECT ctid
				       FROM idempotency_records
				      WHERE expires_at <= clock_timestamp()
				      LIMIT :batchSize
				 )
				""")
				.param("batchSize", boundedBatch)
				.update();
	}

	private IdempotencyRecord mapRecord(ResultSet rs, int rowNum) throws SQLException {
		return new IdempotencyRecord(
				rs.getString("caller_id"),
				IdempotencyOperation.valueOf(rs.getString("operation")),
				rs.getString("idempotency_key"),
				rs.getString("request_hash"),
				rs.getInt("response_status"),
				rs.getString("location_header"),
				rs.getString("response_body"),
				rs.getObject("created_at", OffsetDateTime.class).toInstant(),
				rs.getObject("expires_at", OffsetDateTime.class).toInstant()
		);
	}
}
