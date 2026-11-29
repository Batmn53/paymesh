package com.paymesh.ledger.repository;

import com.paymesh.ledger.domain.LedgerIntegrityReport;
import java.math.BigInteger;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

/**
 * Read-only SQL checks verifying double-entry ledger invariants across the entire database.
 * Uses PostgreSQL NUMERIC / Java BigInteger for cross-transaction aggregate sums so totals
 * remain exact even when individual accounts hold values near BIGINT limits.
 */
@Repository
public class LedgerInvariantRepository {

	private final JdbcClient jdbcClient;

	public LedgerInvariantRepository(JdbcClient jdbcClient) {
		this.jdbcClient = jdbcClient;
	}

	public LedgerIntegrityReport verifyInvariants() {
		return jdbcClient.sql("""
				WITH tx_totals AS (
				    SELECT t.id,
				           COUNT(e.id) AS entry_count,
				           COALESCE(SUM(CASE WHEN e.direction = 'DEBIT' THEN e.amount_minor ELSE 0 END), 0) AS debit_sum,
				           COALESCE(SUM(CASE WHEN e.direction = 'CREDIT' THEN e.amount_minor ELSE 0 END), 0) AS credit_sum
				    FROM journal_transactions t
				    LEFT JOIN journal_entries e ON e.transaction_id = t.id
				    GROUP BY t.id
				),
				account_journal_totals AS (
				    SELECT a.id,
				           a.balance_minor::NUMERIC AS balance_minor_num,
				           COALESCE(SUM(
				               CASE
				                   WHEN e.direction = 'CREDIT' THEN e.amount_minor::NUMERIC
				                   WHEN e.direction = 'DEBIT' THEN -(e.amount_minor::NUMERIC)
				                   ELSE 0
				               END
				           ), 0) AS journal_net_minor
				    FROM accounts a
				    LEFT JOIN journal_entries e ON e.account_id = a.id
				    GROUP BY a.id, a.balance_minor
				),
				escrow_reservation_totals AS (
				    SELECT a.id,
				           a.balance_minor::NUMERIC AS balance_minor_num,
				           COALESCE(SUM(r.amount_minor::NUMERIC) FILTER (WHERE r.status = 'RESERVED'), 0) AS reserved_sum
				    FROM accounts a
				    LEFT JOIN ledger_reservations r ON r.escrow_account_id = a.id
				    WHERE a.account_type = 'ESCROW'
				    GROUP BY a.id, a.balance_minor
				),
				entry_totals AS (
				    SELECT COALESCE(SUM(CASE WHEN direction = 'DEBIT' THEN amount_minor ELSE 0 END), 0) AS total_debits,
				           COALESCE(SUM(CASE WHEN direction = 'CREDIT' THEN amount_minor ELSE 0 END), 0) AS total_credits
				    FROM journal_entries
				)
				SELECT
				    (SELECT COUNT(*) FROM tx_totals
				     WHERE entry_count < 2 OR debit_sum <= 0 OR debit_sum <> credit_sum) AS unbalanced_transactions,
				    (SELECT COUNT(*) FROM account_journal_totals
				     WHERE balance_minor_num <> journal_net_minor) AS mismatched_account_balances,
				    (SELECT COUNT(*) FROM escrow_reservation_totals
				     WHERE balance_minor_num <> reserved_sum) AS mismatched_escrow_balances,
				    (SELECT COALESCE(SUM(balance_minor), 0) FROM accounts) AS global_balance_sum_minor,
				    et.total_debits AS total_debit_minor,
				    et.total_credits AS total_credit_minor
				FROM entry_totals et
				""")
				.query((rs, rowNum) -> {
					long unbalancedTransactions = rs.getLong("unbalanced_transactions");
					long mismatchedAccountBalances = rs.getLong("mismatched_account_balances");
					long mismatchedEscrowBalances = rs.getLong("mismatched_escrow_balances");
					BigInteger globalBalanceSumMinor = rs.getBigDecimal("global_balance_sum_minor").toBigIntegerExact();
					BigInteger totalDebitMinor = rs.getBigDecimal("total_debit_minor").toBigIntegerExact();
					BigInteger totalCreditMinor = rs.getBigDecimal("total_credit_minor").toBigIntegerExact();
					boolean balanced = unbalancedTransactions == 0
							&& mismatchedAccountBalances == 0
							&& mismatchedEscrowBalances == 0
							&& globalBalanceSumMinor.signum() == 0
							&& totalDebitMinor.equals(totalCreditMinor);
					return new LedgerIntegrityReport(
							unbalancedTransactions,
							mismatchedAccountBalances,
							mismatchedEscrowBalances,
							globalBalanceSumMinor,
							totalDebitMinor,
							totalCreditMinor,
							balanced
					);
				})
				.single();
	}
}
