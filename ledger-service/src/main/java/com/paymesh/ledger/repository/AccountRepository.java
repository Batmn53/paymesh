package com.paymesh.ledger.repository;

import com.paymesh.ledger.domain.Account;
import com.paymesh.ledger.domain.AccountStatus;
import com.paymesh.ledger.domain.AccountType;
import com.paymesh.ledger.domain.LedgerExceptions.LedgerConflictException;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.OffsetDateTime;
import java.util.Collection;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

@Repository
public class AccountRepository {

	private static final String ACCOUNT_COLUMNS = """
			id, external_id, currency, account_type, status, allow_overdraft,
			balance_minor, version, status_version, created_at, updated_at
			""";

	private final JdbcClient jdbcClient;

	public AccountRepository(JdbcClient jdbcClient) {
		this.jdbcClient = jdbcClient;
	}

	public Account insert(
			UUID id,
			String externalId,
			String currency,
			AccountType accountType,
			boolean allowOverdraft
	) {
		return jdbcClient.sql("""
				INSERT INTO accounts (id, external_id, currency, account_type, allow_overdraft)
				VALUES (:id, :externalId, :currency, :accountType, :allowOverdraft)
				RETURNING\s""" + ACCOUNT_COLUMNS)
				.param("id", id)
				.param("externalId", externalId)
				.param("currency", currency)
				.param("accountType", accountType.name())
				.param("allowOverdraft", allowOverdraft)
				.query(AccountRepository::mapRow)
				.single();
	}

	public Optional<Account> findById(UUID id) {
		return jdbcClient.sql("SELECT " + ACCOUNT_COLUMNS + " FROM accounts WHERE id = :id")
				.param("id", id)
				.query(AccountRepository::mapRow)
				.optional();
	}

	public Optional<Account> lockById(UUID id) {
		return jdbcClient.sql("SELECT " + ACCOUNT_COLUMNS + " FROM accounts WHERE id = :id FOR UPDATE")
				.param("id", id)
				.query(AccountRepository::mapRow)
				.optional();
	}

	public List<Account> lockByIdsOrdered(Collection<UUID> ids) {
		if (ids.isEmpty()) {
			return List.of();
		}
		return jdbcClient.sql("SELECT " + ACCOUNT_COLUMNS + " FROM accounts WHERE id IN (:ids) ORDER BY id ASC FOR UPDATE")
				.param("ids", ids)
				.query(AccountRepository::mapRow)
				.list();
	}

	public Account updateBalanceAndVersion(UUID id, long deltaMinor, long expectedVersion) {
		return jdbcClient.sql("""
				UPDATE accounts
				SET balance_minor = balance_minor + :delta,
				    version = version + 1,
				    updated_at = now()
				WHERE id = :id AND version = :expectedVersion
				RETURNING\s""" + ACCOUNT_COLUMNS)
				.param("delta", deltaMinor)
				.param("id", id)
				.param("expectedVersion", expectedVersion)
				.query(AccountRepository::mapRow)
				.optional()
				.orElseThrow(() -> new LedgerConflictException(
						"OPTIMISTIC_LOCK_CONFLICT",
						"Account balance update conflicted for account " + id + " at version " + expectedVersion
				));
	}

	public Account updateStatus(UUID id, AccountStatus newStatus, long expectedVersion) {
		return jdbcClient.sql("""
				UPDATE accounts
				SET status = :status,
				    version = version + 1,
				    updated_at = now()
				WHERE id = :id AND version = :expectedVersion
				RETURNING\s""" + ACCOUNT_COLUMNS)
				.param("status", newStatus.name())
				.param("id", id)
				.param("expectedVersion", expectedVersion)
				.query(AccountRepository::mapRow)
				.optional()
				.orElseThrow(() -> new LedgerConflictException(
						"OPTIMISTIC_LOCK_CONFLICT",
						"Account status update conflicted for account " + id + " at version " + expectedVersion
				));
	}

	private static Account mapRow(ResultSet rs, int rowNum) throws SQLException {
		return new Account(
				rs.getObject("id", UUID.class),
				rs.getString("external_id"),
				rs.getString("currency").trim(),
				AccountType.valueOf(rs.getString("account_type")),
				AccountStatus.valueOf(rs.getString("status")),
				rs.getBoolean("allow_overdraft"),
				rs.getLong("balance_minor"),
				rs.getLong("version"),
				rs.getLong("status_version"),
				rs.getObject("created_at", OffsetDateTime.class).toInstant(),
				rs.getObject("updated_at", OffsetDateTime.class).toInstant()
		);
	}
}
