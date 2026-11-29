package com.paymesh.ledger.repository;

import com.paymesh.ledger.domain.LedgerExceptions.LedgerConflictException;
import com.paymesh.ledger.domain.Reservation;
import com.paymesh.ledger.domain.ReservationStatus;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.Optional;
import java.util.UUID;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

@Repository
public class ReservationRepository {

	private static final String RESERVATION_COLUMNS = """
			id, reservation_key, saga_id, source_account_id, escrow_account_id,
			destination_account_id, currency, amount_minor, status, reserve_tx_id,
			resolution_tx_id, expires_at, version, created_at, updated_at
			""";

	private final JdbcClient jdbcClient;

	public ReservationRepository(JdbcClient jdbcClient) {
		this.jdbcClient = jdbcClient;
	}

	public Reservation insert(
			UUID id,
			String reservationKey,
			String sagaId,
			UUID sourceAccountId,
			UUID escrowAccountId,
			UUID destinationAccountId,
			String currency,
			long amountMinor,
			UUID reserveTxId,
			Instant expiresAt
	) {
		try {
			return jdbcClient.sql("""
					INSERT INTO ledger_reservations (
					    id, reservation_key, saga_id, source_account_id, escrow_account_id,
					    destination_account_id, currency, amount_minor, status, reserve_tx_id, expires_at
					) VALUES (
					    :id, :reservationKey, :sagaId, :sourceAccountId, :escrowAccountId,
					    :destinationAccountId, :currency, :amountMinor, 'RESERVED', :reserveTxId, :expiresAt
					)
					RETURNING\s""" + RESERVATION_COLUMNS)
					.param("id", id)
					.param("reservationKey", reservationKey)
					.param("sagaId", sagaId)
					.param("sourceAccountId", sourceAccountId)
					.param("escrowAccountId", escrowAccountId)
					.param("destinationAccountId", destinationAccountId)
					.param("currency", currency)
					.param("amountMinor", amountMinor)
					.param("reserveTxId", reserveTxId)
					.param("expiresAt", Timestamp.from(expiresAt))
					.query(ReservationRepository::mapRow)
					.single();
		} catch (DuplicateKeyException ex) {
			throw new LedgerConflictException(
					"RESERVATION_KEY_CONFLICT",
					"Reservation already exists for reservationKey=" + reservationKey,
					ex
			);
		}
	}

	public Optional<Reservation> findById(UUID id) {
		return jdbcClient.sql("SELECT " + RESERVATION_COLUMNS + " FROM ledger_reservations WHERE id = :id")
				.param("id", id)
				.query(ReservationRepository::mapRow)
				.optional();
	}

	public Optional<Reservation> lockById(UUID id) {
		return jdbcClient.sql("SELECT " + RESERVATION_COLUMNS + " FROM ledger_reservations WHERE id = :id FOR UPDATE")
				.param("id", id)
				.query(ReservationRepository::mapRow)
				.optional();
	}

	public boolean isExpiredAtClockTimestamp(UUID id) {
		Boolean expired = jdbcClient.sql("""
				SELECT (expires_at <= clock_timestamp())
				FROM ledger_reservations
				WHERE id = :id
				""")
				.param("id", id)
				.query(Boolean.class)
				.single();
		return Boolean.TRUE.equals(expired);
	}

	public Reservation markResolved(
			UUID id,
			ReservationStatus newStatus,
			UUID resolutionTxId,
			long expectedVersion
	) {
		return jdbcClient.sql("""
				UPDATE ledger_reservations
				SET status = :status,
				    resolution_tx_id = :resolutionTxId,
				    version = version + 1,
				    updated_at = now()
				WHERE id = :id
				  AND status = 'RESERVED'
				  AND version = :expectedVersion
				RETURNING\s""" + RESERVATION_COLUMNS)
				.param("status", newStatus.name())
				.param("resolutionTxId", resolutionTxId)
				.param("id", id)
				.param("expectedVersion", expectedVersion)
				.query(ReservationRepository::mapRow)
				.optional()
				.orElseThrow(() -> new LedgerConflictException(
						"RESERVATION_STATE_CONFLICT",
						"Reservation " + id + " could not transition to " + newStatus + " at version " + expectedVersion
				));
	}

	public Instant currentDbTime() {
		return jdbcClient.sql("SELECT clock_timestamp()")
				.query((rs, rowNum) -> rs.getObject(1, OffsetDateTime.class).toInstant())
				.single();
	}

	private static Reservation mapRow(ResultSet rs, int rowNum) throws SQLException {
		return new Reservation(
				rs.getObject("id", UUID.class),
				rs.getString("reservation_key"),
				rs.getString("saga_id"),
				rs.getObject("source_account_id", UUID.class),
				rs.getObject("escrow_account_id", UUID.class),
				rs.getObject("destination_account_id", UUID.class),
				rs.getString("currency").trim(),
				rs.getLong("amount_minor"),
				ReservationStatus.valueOf(rs.getString("status")),
				rs.getObject("reserve_tx_id", UUID.class),
				rs.getObject("resolution_tx_id", UUID.class),
				rs.getObject("expires_at", OffsetDateTime.class).toInstant(),
				rs.getLong("version"),
				rs.getObject("created_at", OffsetDateTime.class).toInstant(),
				rs.getObject("updated_at", OffsetDateTime.class).toInstant()
		);
	}
}
