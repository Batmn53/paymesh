package com.paymesh.ledger.repository;

import com.paymesh.ledger.domain.EntryDirection;
import com.paymesh.ledger.domain.JournalEntry;
import com.paymesh.ledger.domain.JournalTransaction;
import com.paymesh.ledger.domain.LedgerExceptions.LedgerConflictException;
import com.paymesh.ledger.domain.TransactionType;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

@Repository
public class JournalRepository {

	private final JdbcClient jdbcClient;

	public JournalRepository(JdbcClient jdbcClient) {
		this.jdbcClient = jdbcClient;
	}

	public record NewEntry(
			UUID id,
			UUID transactionId,
			UUID accountId,
			String currency,
			EntryDirection direction,
			long amountMinor
	) {
	}

	private record TxHeader(
			UUID id,
			String currency,
			TransactionType txType,
			String referenceId,
			String description,
			UUID reversalOfTxId,
			Instant createdAt
	) {
	}

	public JournalTransaction insertTransaction(
			UUID id,
			String currency,
			TransactionType txType,
			String referenceId,
			String description,
			UUID reversalOfTxId
	) {
		try {
			TxHeader header = jdbcClient.sql("""
					INSERT INTO journal_transactions (id, currency, tx_type, reference_id, description, reversal_of_tx_id)
					VALUES (:id, :currency, :txType, :referenceId, :description, :reversalOfTxId)
					RETURNING id, currency, tx_type, reference_id, description, reversal_of_tx_id, created_at
					""")
					.param("id", id)
					.param("currency", currency)
					.param("txType", txType.name())
					.param("referenceId", referenceId)
					.param("description", description)
					.param("reversalOfTxId", reversalOfTxId)
					.query(JournalRepository::mapHeader)
					.single();

			return new JournalTransaction(
					header.id(),
					header.currency(),
					header.txType(),
					header.referenceId(),
					header.description(),
					header.reversalOfTxId(),
					header.createdAt(),
					List.of()
			);
		} catch (DuplicateKeyException ex) {
			throw new LedgerConflictException(
					"ALREADY_REVERSED",
					"Transaction " + reversalOfTxId + " has already been reversed",
					ex
			);
		}
	}

	public List<JournalEntry> insertEntries(List<NewEntry> entries) {
		List<JournalEntry> persisted = new ArrayList<>(entries.size());
		for (NewEntry entry : entries) {
			JournalEntry saved = jdbcClient.sql("""
					INSERT INTO journal_entries (id, transaction_id, account_id, currency, direction, amount_minor)
					VALUES (:id, :transactionId, :accountId, :currency, :direction, :amountMinor)
					RETURNING id, transaction_id, account_id, currency, direction, amount_minor, created_at
					""")
					.param("id", entry.id())
					.param("transactionId", entry.transactionId())
					.param("accountId", entry.accountId())
					.param("currency", entry.currency())
					.param("direction", entry.direction().name())
					.param("amountMinor", entry.amountMinor())
					.query(JournalRepository::mapEntry)
					.single();
			persisted.add(saved);
		}
		return persisted;
	}

	public Optional<JournalTransaction> findByIdWithEntries(UUID id) {
		Optional<TxHeader> headerOpt = jdbcClient.sql("""
				SELECT id, currency, tx_type, reference_id, description, reversal_of_tx_id, created_at
				FROM journal_transactions
				WHERE id = :id
				""")
				.param("id", id)
				.query(JournalRepository::mapHeader)
				.optional();

		if (headerOpt.isEmpty()) {
			return Optional.empty();
		}

		TxHeader header = headerOpt.get();
		List<JournalEntry> entries = jdbcClient.sql("""
				SELECT id, transaction_id, account_id, currency, direction, amount_minor, created_at
				FROM journal_entries
				WHERE transaction_id = :txId
				ORDER BY created_at ASC, id ASC
				""")
				.param("txId", id)
				.query(JournalRepository::mapEntry)
				.list();

		return Optional.of(new JournalTransaction(
				header.id(),
				header.currency(),
				header.txType(),
				header.referenceId(),
				header.description(),
				header.reversalOfTxId(),
				header.createdAt(),
				entries
		));
	}

	public boolean existsReversalFor(UUID originalTxId) {
		Boolean exists = jdbcClient.sql("""
				SELECT EXISTS (
				    SELECT 1 FROM journal_transactions WHERE reversal_of_tx_id = :originalTxId
				)
				""")
				.param("originalTxId", originalTxId)
				.query(Boolean.class)
				.single();
		return Boolean.TRUE.equals(exists);
	}

	private static TxHeader mapHeader(ResultSet rs, int rowNum) throws SQLException {
		return new TxHeader(
				rs.getObject("id", UUID.class),
				rs.getString("currency").trim(),
				TransactionType.valueOf(rs.getString("tx_type")),
				rs.getString("reference_id"),
				rs.getString("description"),
				rs.getObject("reversal_of_tx_id", UUID.class),
				rs.getObject("created_at", OffsetDateTime.class).toInstant()
		);
	}

	private static JournalEntry mapEntry(ResultSet rs, int rowNum) throws SQLException {
		return new JournalEntry(
				rs.getObject("id", UUID.class),
				rs.getObject("transaction_id", UUID.class),
				rs.getObject("account_id", UUID.class),
				rs.getString("currency").trim(),
				EntryDirection.valueOf(rs.getString("direction")),
				rs.getLong("amount_minor"),
				rs.getObject("created_at", OffsetDateTime.class).toInstant()
		);
	}
}
