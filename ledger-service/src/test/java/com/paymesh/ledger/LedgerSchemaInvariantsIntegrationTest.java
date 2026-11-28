package com.paymesh.ledger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.paymesh.ledger.domain.Account;
import com.paymesh.ledger.domain.AccountType;
import com.paymesh.ledger.domain.LedgerIntegrityReport;
import com.paymesh.ledger.repository.LedgerInvariantRepository;
import com.paymesh.ledger.service.AccountService;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

class LedgerSchemaInvariantsIntegrationTest extends AbstractLedgerIntegrationTest {

	@Autowired
	private AccountService accountService;

	@Autowired
	private LedgerInvariantRepository invariantRepository;

	@Test
	void enforcesMigratorOwnershipAndLeastPrivilegeAppRole() throws SQLException {
		try (Connection appConn = openAppConnection();
				Statement stmt = appConn.createStatement()) {
			try (ResultSet rs = stmt.executeQuery("SELECT current_user")) {
				assertTrue(rs.next());
				assertEquals(APP_USER, rs.getString(1));
			}

			try (ResultSet rs = stmt.executeQuery("""
					SELECT DISTINCT tableowner
					FROM pg_tables
					WHERE schemaname = 'public'
					  AND tablename IN ('accounts', 'journal_transactions', 'journal_entries', 'ledger_reservations')
					""")) {
				int count = 0;
				while (rs.next()) {
					assertEquals(MIGRATOR_USER, rs.getString(1));
					count++;
				}
				assertEquals(1, count);
			}

			// Non-owner runtime role cannot disable triggers or alter/drop tables.
			assertThrows(SQLException.class, () ->
					stmt.execute("ALTER TABLE journal_entries DISABLE TRIGGER ALL"));
			assertThrows(SQLException.class, () ->
					stmt.execute("DROP TRIGGER trg_journal_entries_immutable ON journal_entries"));
			assertThrows(SQLException.class, () ->
					stmt.execute("TRUNCATE TABLE journal_entries"));
		}
	}

	@Test
	void blocksTruncateEvenForTableOwnerMigrator() throws SQLException {
		try (Connection migratorConn = openMigratorConnection();
				Statement stmt = migratorConn.createStatement()) {
			SQLException directEntryTruncate = assertThrows(SQLException.class,
					() -> stmt.execute("TRUNCATE TABLE journal_entries"));
			assertEquals("23514", directEntryTruncate.getSQLState());

			for (String table : List.of("journal_entries", "journal_transactions", "accounts", "ledger_reservations")) {
				SQLException ex = assertThrows(SQLException.class,
						() -> stmt.execute("TRUNCATE TABLE " + table + " CASCADE"),
						"Expected TRUNCATE CASCADE to be blocked on " + table);
				assertEquals("23514", ex.getSQLState());
			}
		}
	}

	@Test
	void commitsBalancedTwoLegAndThreeLegTransactionsAndRejectsZeroSingleUnbalancedOrCrossCurrency() throws SQLException {
		Account funding = accountService.createAccount("sys-fund-" + UUID.randomUUID(), "USD", AccountType.SYSTEM_FUNDING, true);
		Account alice = accountService.createAccount("alice-" + UUID.randomUUID(), "USD", AccountType.WALLET, false);
		Account merchant = accountService.createAccount("merchant-" + UUID.randomUUID(), "USD", AccountType.MERCHANT, false);
		Account fee = accountService.createAccount("fee-" + UUID.randomUUID(), "USD", AccountType.WALLET, false);
		Account eurWallet = accountService.createAccount("eur-" + UUID.randomUUID(), "EUR", AccountType.WALLET, false);

		// 1. Balanced 2-leg FUNDING (10_000 minor units)
		UUID fundTxId = UUID.randomUUID();
		try (Connection conn = openAppConnection()) {
			conn.setAutoCommit(false);
			insertTx(conn, fundTxId, "USD", "FUNDING", "ref-fund-1", null);
			insertEntry(conn, fundTxId, funding.id(), "USD", "DEBIT", 10_000L);
			insertEntry(conn, fundTxId, alice.id(), "USD", "CREDIT", 10_000L);
			adjustBalance(conn, funding.id(), -10_000L);
			adjustBalance(conn, alice.id(), 10_000L);
			conn.commit();
		}

		// 2. Balanced 3-leg TRANSFER (alice -> merchant 3_750 + fee 250 = 4_000)
		UUID transferTxId = UUID.randomUUID();
		try (Connection conn = openAppConnection()) {
			conn.setAutoCommit(false);
			insertTx(conn, transferTxId, "USD", "TRANSFER", "ref-xfer-1", null);
			insertEntry(conn, transferTxId, alice.id(), "USD", "DEBIT", 4_000L);
			insertEntry(conn, transferTxId, merchant.id(), "USD", "CREDIT", 3_750L);
			insertEntry(conn, transferTxId, fee.id(), "USD", "CREDIT", 250L);
			adjustBalance(conn, alice.id(), -4_000L);
			adjustBalance(conn, merchant.id(), 3_750L);
			adjustBalance(conn, fee.id(), 250L);
			conn.commit();
		}

		assertEquals(6_000L, accountService.getAccount(alice.id()).balanceMinor());
		assertEquals(3_750L, accountService.getAccount(merchant.id()).balanceMinor());
		assertEquals(250L, accountService.getAccount(fee.id()).balanceMinor());
		assertEquals(-10_000L, accountService.getAccount(funding.id()).balanceMinor());

		// 3. Zero-entry journal_transaction MUST fail at COMMIT via deferred trigger on journal_transactions
		try (Connection conn = openAppConnection()) {
			conn.setAutoCommit(false);
			insertTx(conn, UUID.randomUUID(), "USD", "TRANSFER", "ref-zero-entry", null);
			SQLException ex = assertThrows(SQLException.class, conn::commit);
			assertEquals("23514", ex.getSQLState());
			conn.rollback();
		}

		// 4. Single-entry journal_transaction MUST fail at COMMIT
		try (Connection conn = openAppConnection()) {
			conn.setAutoCommit(false);
			UUID singleTxId = UUID.randomUUID();
			insertTx(conn, singleTxId, "USD", "TRANSFER", "ref-single-entry", null);
			insertEntry(conn, singleTxId, alice.id(), "USD", "CREDIT", 100L);
			SQLException ex = assertThrows(SQLException.class, conn::commit);
			assertEquals("23514", ex.getSQLState());
			conn.rollback();
		}

		// 5. Unbalanced 2-leg transaction MUST fail at COMMIT
		try (Connection conn = openAppConnection()) {
			conn.setAutoCommit(false);
			UUID unbalancedTxId = UUID.randomUUID();
			insertTx(conn, unbalancedTxId, "USD", "TRANSFER", "ref-unbalanced", null);
			insertEntry(conn, unbalancedTxId, alice.id(), "USD", "DEBIT", 1_000L);
			insertEntry(conn, unbalancedTxId, merchant.id(), "USD", "CREDIT", 999L);
			SQLException ex = assertThrows(SQLException.class, conn::commit);
			assertEquals("23514", ex.getSQLState());
			conn.rollback();
		}

		// 6. Non-positive amount_minor MUST fail immediately
		try (Connection conn = openAppConnection()) {
			conn.setAutoCommit(false);
			UUID badAmtTxId = UUID.randomUUID();
			insertTx(conn, badAmtTxId, "USD", "TRANSFER", "ref-bad-amt", null);
			SQLException ex = assertThrows(SQLException.class, () ->
					insertEntry(conn, badAmtTxId, alice.id(), "USD", "DEBIT", 0L));
			assertEquals("23514", ex.getSQLState());
			conn.rollback();
		}

		// 7. Cross-currency entry MUST fail via composite FK (account_id, currency)
		try (Connection conn = openAppConnection()) {
			conn.setAutoCommit(false);
			UUID fxTxId = UUID.randomUUID();
			insertTx(conn, fxTxId, "USD", "TRANSFER", "ref-fx-mismatch", null);
			insertEntry(conn, fxTxId, alice.id(), "USD", "DEBIT", 500L);
			SQLException ex = assertThrows(SQLException.class, () ->
					insertEntry(conn, fxTxId, eurWallet.id(), "USD", "CREDIT", 500L));
			assertEquals("23503", ex.getSQLState());
			conn.rollback();
		}

		LedgerIntegrityReport report = invariantRepository.verifyInvariants();
		assertTrue(report.balanced());
		assertEquals(0L, report.unbalancedTransactions());
		assertEquals(0L, report.mismatchedAccountBalances());
		assertEquals(0L, report.globalBalanceSumMinor());
	}

	@Test
	void blocksUpdateDeleteOnJournalAndPreventsDoubleReversalOrOverdraftOrMisusingSystemFunding() throws SQLException {
		Account funding = accountService.createAccount("sys-fund-" + UUID.randomUUID(), "USD", AccountType.SYSTEM_FUNDING, true);
		Account bob = accountService.createAccount("bob-" + UUID.randomUUID(), "USD", AccountType.WALLET, false);
		Account carol = accountService.createAccount("carol-" + UUID.randomUUID(), "USD", AccountType.WALLET, false);

		UUID txId = UUID.randomUUID();
		try (Connection conn = openAppConnection()) {
			conn.setAutoCommit(false);
			insertTx(conn, txId, "USD", "FUNDING", "ref-fund-bob", null);
			insertEntry(conn, txId, funding.id(), "USD", "DEBIT", 2_000L);
			insertEntry(conn, txId, bob.id(), "USD", "CREDIT", 2_000L);
			adjustBalance(conn, funding.id(), -2_000L);
			adjustBalance(conn, bob.id(), 2_000L);
			conn.commit();
		}

		// Immutability triggers block UPDATE and DELETE on journal_transactions and journal_entries even as migrator
		try (Connection migratorConn = openMigratorConnection();
				Statement stmt = migratorConn.createStatement()) {
			SQLException updEntry = assertThrows(SQLException.class, () ->
					stmt.executeUpdate("UPDATE journal_entries SET amount_minor = 1 WHERE transaction_id = '" + txId + "'"));
			assertEquals("23514", updEntry.getSQLState());

			SQLException delEntry = assertThrows(SQLException.class, () ->
					stmt.executeUpdate("DELETE FROM journal_entries WHERE transaction_id = '" + txId + "'"));
			assertEquals("23514", delEntry.getSQLState());

			SQLException updTx = assertThrows(SQLException.class, () ->
					stmt.executeUpdate("UPDATE journal_transactions SET description = 'tampered' WHERE id = '" + txId + "'"));
			assertEquals("23514", updTx.getSQLState());

			SQLException delTx = assertThrows(SQLException.class, () ->
					stmt.executeUpdate("DELETE FROM journal_transactions WHERE id = '" + txId + "'"));
			assertEquals("23514", delTx.getSQLState());
		}

		// Overdraft on standard WALLET fails CHECK constraint
		try (Connection conn = openAppConnection()) {
			conn.setAutoCommit(false);
			SQLException ex = assertThrows(SQLException.class, () -> adjustBalance(conn, bob.id(), -2_001L));
			assertEquals("23514", ex.getSQLState());
			conn.rollback();
		}

		// SYSTEM_FUNDING cannot participate in TRANSFER (prevents hot-lock misuse)
		try (Connection conn = openAppConnection()) {
			conn.setAutoCommit(false);
			UUID badXferId = UUID.randomUUID();
			insertTx(conn, badXferId, "USD", "TRANSFER", "ref-hotlock-misuse", null);
			SQLException ex = assertThrows(SQLException.class, () ->
					insertEntry(conn, badXferId, funding.id(), "USD", "DEBIT", 100L));
			assertEquals("23514", ex.getSQLState());
			conn.rollback();
		}

		// Reversal succeeds once, then fails on duplicate reversal_of_tx_id
		UUID reversalTxId = UUID.randomUUID();
		try (Connection conn = openAppConnection()) {
			conn.setAutoCommit(false);
			insertTx(conn, reversalTxId, "USD", "REVERSAL", "ref-rev-1", txId);
			insertEntry(conn, reversalTxId, bob.id(), "USD", "DEBIT", 2_000L);
			insertEntry(conn, reversalTxId, funding.id(), "USD", "CREDIT", 2_000L);
			adjustBalance(conn, bob.id(), -2_000L);
			adjustBalance(conn, funding.id(), 2_000L);
			conn.commit();
		}

		try (Connection conn = openAppConnection()) {
			conn.setAutoCommit(false);
			SQLException dupRev = assertThrows(SQLException.class, () ->
					insertTx(conn, UUID.randomUUID(), "USD", "REVERSAL", "ref-rev-dup", txId));
			assertEquals("23505", dupRev.getSQLState());
			conn.rollback();
		}

		// Self-reversal blocked
		try (Connection conn = openAppConnection()) {
			conn.setAutoCommit(false);
			UUID selfId = UUID.randomUUID();
			SQLException selfRev = assertThrows(SQLException.class, () ->
					insertTx(conn, selfId, "USD", "REVERSAL", "ref-rev-self", selfId));
			assertEquals("23514", selfRev.getSQLState());
			conn.rollback();
		}

		assertEquals(0L, accountService.getAccount(carol.id()).balanceMinor());
		assertTrue(invariantRepository.verifyInvariants().balanced());
	}

	@Test
	void enforcesReservationModelSchemaConstraints() throws SQLException {
		Account funding = accountService.createAccount("sys-fund-" + UUID.randomUUID(), "USD", AccountType.SYSTEM_FUNDING, true);
		Account source = accountService.createAccount("src-" + UUID.randomUUID(), "USD", AccountType.WALLET, false);
		Account escrow = accountService.createAccount("escrow-" + UUID.randomUUID(), "USD", AccountType.ESCROW, false);
		Account dest = accountService.createAccount("dst-" + UUID.randomUUID(), "USD", AccountType.MERCHANT, false);

		// Fund source
		UUID fundTxId = UUID.randomUUID();
		try (Connection conn = openAppConnection()) {
			conn.setAutoCommit(false);
			insertTx(conn, fundTxId, "USD", "FUNDING", "ref-fund-res", null);
			insertEntry(conn, fundTxId, funding.id(), "USD", "DEBIT", 5_000L);
			insertEntry(conn, fundTxId, source.id(), "USD", "CREDIT", 5_000L);
			adjustBalance(conn, funding.id(), -5_000L);
			adjustBalance(conn, source.id(), 5_000L);
			conn.commit();
		}

		// Reserve into ESCROW
		UUID reserveTxId = UUID.randomUUID();
		UUID reservationId = UUID.randomUUID();
		try (Connection conn = openAppConnection()) {
			conn.setAutoCommit(false);
			insertTx(conn, reserveTxId, "USD", "RESERVE", "saga-1", null);
			insertEntry(conn, reserveTxId, source.id(), "USD", "DEBIT", 3_000L);
			insertEntry(conn, reserveTxId, escrow.id(), "USD", "CREDIT", 3_000L);
			adjustBalance(conn, source.id(), -3_000L);
			adjustBalance(conn, escrow.id(), 3_000L);
			try (PreparedStatement ps = conn.prepareStatement("""
					INSERT INTO ledger_reservations (
					    id, reservation_key, saga_id, source_account_id, escrow_account_id,
					    destination_account_id, currency, amount_minor, status, reserve_tx_id, expires_at
					) VALUES (?, ?, ?, ?, ?, ?, 'USD', ?, 'RESERVED', ?, ?)
					""")) {
				ps.setObject(1, reservationId);
				ps.setString(2, "res-key-" + reservationId);
				ps.setString(3, "saga-1");
				ps.setObject(4, source.id());
				ps.setObject(5, escrow.id());
				ps.setObject(6, dest.id());
				ps.setLong(7, 3_000L);
				ps.setObject(8, reserveTxId);
				ps.setObject(9, java.sql.Timestamp.from(Instant.now().plusSeconds(300)));
				ps.executeUpdate();
			}
			conn.commit();
		}

		// Cannot mark CAPTURED without resolution_tx_id
		try (Connection conn = openAppConnection()) {
			conn.setAutoCommit(false);
			try (PreparedStatement ps = conn.prepareStatement(
					"UPDATE ledger_reservations SET status = 'CAPTURED' WHERE id = ?")) {
				ps.setObject(1, reservationId);
				SQLException ex = assertThrows(SQLException.class, ps::executeUpdate);
				assertEquals("23514", ex.getSQLState());
			}
			conn.rollback();
		}

		// Capture from ESCROW to dest
		UUID captureTxId = UUID.randomUUID();
		try (Connection conn = openAppConnection()) {
			conn.setAutoCommit(false);
			insertTx(conn, captureTxId, "USD", "CAPTURE", "saga-1", null);
			insertEntry(conn, captureTxId, escrow.id(), "USD", "DEBIT", 3_000L);
			insertEntry(conn, captureTxId, dest.id(), "USD", "CREDIT", 3_000L);
			adjustBalance(conn, escrow.id(), -3_000L);
			adjustBalance(conn, dest.id(), 3_000L);
			try (PreparedStatement ps = conn.prepareStatement("""
					UPDATE ledger_reservations
					SET status = 'CAPTURED', resolution_tx_id = ?, version = version + 1, updated_at = now()
					WHERE id = ? AND status = 'RESERVED'
					""")) {
				ps.setObject(1, captureTxId);
				ps.setObject(2, reservationId);
				assertEquals(1, ps.executeUpdate());
			}
			conn.commit();
		}

		assertEquals(2_000L, accountService.getAccount(source.id()).balanceMinor());
		assertEquals(0L, accountService.getAccount(escrow.id()).balanceMinor());
		assertEquals(3_000L, accountService.getAccount(dest.id()).balanceMinor());
		assertTrue(invariantRepository.verifyInvariants().balanced());
	}

	static void insertTx(Connection conn, UUID id, String currency, String txType, String referenceId, UUID reversalOf)
			throws SQLException {
		try (PreparedStatement ps = conn.prepareStatement("""
				INSERT INTO journal_transactions (id, currency, tx_type, reference_id, reversal_of_tx_id)
				VALUES (?, ?, ?, ?, ?)
				""")) {
			ps.setObject(1, id);
			ps.setString(2, currency);
			ps.setString(3, txType);
			ps.setString(4, referenceId);
			ps.setObject(5, reversalOf);
			ps.executeUpdate();
		}
	}

	static void insertEntry(
			Connection conn,
			UUID txId,
			UUID accountId,
			String currency,
			String direction,
			long amountMinor
	) throws SQLException {
		try (PreparedStatement ps = conn.prepareStatement("""
				INSERT INTO journal_entries (id, transaction_id, account_id, currency, direction, amount_minor)
				VALUES (?, ?, ?, ?, ?, ?)
				""")) {
			ps.setObject(1, UUID.randomUUID());
			ps.setObject(2, txId);
			ps.setObject(3, accountId);
			ps.setString(4, currency);
			ps.setString(5, direction);
			ps.setLong(6, amountMinor);
			ps.executeUpdate();
		}
	}

	static void adjustBalance(Connection conn, UUID accountId, long deltaMinor) throws SQLException {
		try (PreparedStatement ps = conn.prepareStatement("""
				UPDATE accounts
				SET balance_minor = balance_minor + ?, version = version + 1, updated_at = now()
				WHERE id = ?
				""")) {
			ps.setLong(1, deltaMinor);
			ps.setObject(2, accountId);
			ps.executeUpdate();
		}
	}
}
