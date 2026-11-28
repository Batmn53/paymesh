package com.paymesh.ledger.repository;

import com.paymesh.ledger.domain.Account;
import com.paymesh.ledger.domain.AccountStatus;
import com.paymesh.ledger.domain.AccountType;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.OffsetDateTime;
import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

@Repository
public class AccountRepository {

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
				RETURNING id, external_id, currency, account_type, status, allow_overdraft,
				          balance_minor, version, created_at, updated_at
				""")
				.param("id", id)
				.param("externalId", externalId)
				.param("currency", currency)
				.param("accountType", accountType.name())
				.param("allowOverdraft", allowOverdraft)
				.query(AccountRepository::mapRow)
				.single();
	}

	public Optional<Account> findById(UUID id) {
		return jdbcClient.sql("""
				SELECT id, external_id, currency, account_type, status, allow_overdraft,
				       balance_minor, version, created_at, updated_at
				FROM accounts
				WHERE id = :id
				""")
				.param("id", id)
				.query(AccountRepository::mapRow)
				.optional();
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
				rs.getObject("created_at", OffsetDateTime.class).toInstant(),
				rs.getObject("updated_at", OffsetDateTime.class).toInstant()
		);
	}
}
