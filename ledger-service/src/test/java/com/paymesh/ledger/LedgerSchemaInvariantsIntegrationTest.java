package com.paymesh.ledger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.paymesh.ledger.domain.Account;
import com.paymesh.ledger.domain.AccountType;
import com.paymesh.ledger.domain.LedgerIntegrityReport;
import com.paymesh.ledger.repository.LedgerInvariantRepository;
import com.paymesh.ledger.service.AccountService;
import java.math.BigInteger;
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
		assertEquals(BigInteger.ZERO, report.globalBalanceSumMinor());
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

	@Test
	void rejectsFakeReversalsMissingOriginalOrNotMirroringEntries() throws SQLException {
		Account funding = accountService.createAccount("sys-fund-" + UUID.randomUUID(), "USD", AccountType.SYSTEM_FUNDING, true);
		Account alice = accountService.createAccount("alice-" + UUID.randomUUID(), "USD", AccountType.WALLET, false);
		Account merchant = accountService.createAccount("merchant-" + UUID.randomUUID(), "USD", AccountType.MERCHANT, false);
		Account fee = accountService.createAccount("fee-" + UUID.randomUUID(), "USD", AccountType.WALLET, false);

		// Fund alice (2_000) and transfer (alice -> merchant 1_500 + fee 200)
		UUID fundTxId = UUID.randomUUID();
		UUID transferTxId = UUID.randomUUID();
		try (Connection conn = openAppConnection()) {
			conn.setAutoCommit(false);
			insertTx(conn, fundTxId, "USD", "FUNDING", "ref-fund-rev", null);
			insertEntry(conn, fundTxId, funding.id(), "USD", "DEBIT", 2_000L);
			insertEntry(conn, fundTxId, alice.id(), "USD", "CREDIT", 2_000L);
			adjustBalance(conn, funding.id(), -2_000L);
			adjustBalance(conn, alice.id(), 2_000L);
			conn.commit();

			conn.setAutoCommit(false);
			insertTx(conn, transferTxId, "USD", "TRANSFER", "ref-xfer-rev", null);
			insertEntry(conn, transferTxId, alice.id(), "USD", "DEBIT", 1_700L);
			insertEntry(conn, transferTxId, merchant.id(), "USD", "CREDIT", 1_500L);
			insertEntry(conn, transferTxId, fee.id(), "USD", "CREDIT", 200L);
			adjustBalance(conn, alice.id(), -1_700L);
			adjustBalance(conn, merchant.id(), 1_500L);
			adjustBalance(conn, fee.id(), 200L);
			conn.commit();
		}

		// 1. REVERSAL without reversal_of_tx_id fails CHECK constraint
		try (Connection conn = openAppConnection()) {
			conn.setAutoCommit(false);
			SQLException ex = assertThrows(SQLException.class, () ->
					insertTx(conn, UUID.randomUUID(), "USD", "REVERSAL", "ref-no-orig", null));
			assertEquals("23514", ex.getSQLState());
			conn.rollback();
		}

		// 2. TRANSFER with non-null reversal_of_tx_id fails CHECK constraint
		try (Connection conn = openAppConnection()) {
			conn.setAutoCommit(false);
			SQLException ex = assertThrows(SQLException.class, () ->
					insertTx(conn, UUID.randomUUID(), "USD", "TRANSFER", "ref-bad-link", transferTxId));
			assertEquals("23514", ex.getSQLState());
			conn.rollback();
		}

		// 3. Fake REVERSAL referencing a TRANSFER tries to debit SYSTEM_FUNDING -> blocked on BEFORE INSERT
		try (Connection conn = openAppConnection()) {
			conn.setAutoCommit(false);
			UUID fakeSysRevId = UUID.randomUUID();
			insertTx(conn, fakeSysRevId, "USD", "REVERSAL", "ref-fake-sys", transferTxId);
			SQLException ex = assertThrows(SQLException.class, () ->
					insertEntry(conn, fakeSysRevId, funding.id(), "USD", "DEBIT", 1_700L));
			assertEquals("23514", ex.getSQLState());
			conn.rollback();
		}

		// 4. Fake REVERSAL referencing FUNDING with wrong amount (5_000 instead of 2_000) -> blocked on BEFORE INSERT / COMMIT
		try (Connection conn = openAppConnection()) {
			conn.setAutoCommit(false);
			UUID wrongAmtRevId = UUID.randomUUID();
			insertTx(conn, wrongAmtRevId, "USD", "REVERSAL", "ref-wrong-amt", fundTxId);
			SQLException ex = assertThrows(SQLException.class, () ->
					insertEntry(conn, wrongAmtRevId, funding.id(), "USD", "CREDIT", 5_000L));
			assertEquals("23514", ex.getSQLState());
			conn.rollback();
		}

		// 5. Fake REVERSAL referencing FUNDING with same directions instead of flipped -> blocked
		try (Connection conn = openAppConnection()) {
			conn.setAutoCommit(false);
			UUID sameDirRevId = UUID.randomUUID();
			insertTx(conn, sameDirRevId, "USD", "REVERSAL", "ref-same-dir", fundTxId);
			SQLException ex = assertThrows(SQLException.class, () ->
					insertEntry(conn, sameDirRevId, funding.id(), "USD", "DEBIT", 2_000L));
			assertEquals("23514", ex.getSQLState());
			conn.rollback();
		}

		// 6. Fake REVERSAL mirroring FUNDING legs PLUS extra balanced transfer legs -> rejected at COMMIT
		try (Connection conn = openAppConnection()) {
			conn.setAutoCommit(false);
			UUID paddedRevId = UUID.randomUUID();
			insertTx(conn, paddedRevId, "USD", "REVERSAL", "ref-padded-rev", fundTxId);
			insertEntry(conn, paddedRevId, funding.id(), "USD", "CREDIT", 2_000L);
			insertEntry(conn, paddedRevId, alice.id(), "USD", "DEBIT", 2_000L);
			insertEntry(conn, paddedRevId, alice.id(), "USD", "DEBIT", 100L);
			insertEntry(conn, paddedRevId, merchant.id(), "USD", "CREDIT", 100L);
			SQLException ex = assertThrows(SQLException.class, conn::commit);
			assertEquals("23514", ex.getSQLState());
			conn.rollback();
		}

		// 7. Valid exact-mirror 3-leg REVERSAL of transferTxId succeeds
		UUID validRevId = UUID.randomUUID();
		try (Connection conn = openAppConnection()) {
			conn.setAutoCommit(false);
			insertTx(conn, validRevId, "USD", "REVERSAL", "ref-valid-3leg-rev", transferTxId);
			insertEntry(conn, validRevId, alice.id(), "USD", "CREDIT", 1_700L);
			insertEntry(conn, validRevId, merchant.id(), "USD", "DEBIT", 1_500L);
			insertEntry(conn, validRevId, fee.id(), "USD", "DEBIT", 200L);
			adjustBalance(conn, alice.id(), 1_700L);
			adjustBalance(conn, merchant.id(), -1_500L);
			adjustBalance(conn, fee.id(), -200L);
			conn.commit();
		}

		assertEquals(2_000L, accountService.getAccount(alice.id()).balanceMinor());
		assertEquals(0L, accountService.getAccount(merchant.id()).balanceMinor());
		assertEquals(0L, accountService.getAccount(fee.id()).balanceMinor());
		assertTrue(invariantRepository.verifyInvariants().balanced());
	}

	@Test
	void restrictsAppRoleColumnUpdatesAndEnforcesAccountAndReservationStateTransitions() throws SQLException {
		Account funding = accountService.createAccount("sys-fund-" + UUID.randomUUID(), "USD", AccountType.SYSTEM_FUNDING, true);
		Account source = accountService.createAccount("src-" + UUID.randomUUID(), "USD", AccountType.WALLET, false);
		Account escrow = accountService.createAccount("escrow-" + UUID.randomUUID(), "USD", AccountType.ESCROW, false);
		Account dest = accountService.createAccount("dst-" + UUID.randomUUID(), "USD", AccountType.MERCHANT, false);
		Account zeroWallet = accountService.createAccount("zero-" + UUID.randomUUID(), "USD", AccountType.WALLET, false);

		// Fund source with 5_000
		UUID fundTxId = UUID.randomUUID();
		try (Connection conn = openAppConnection()) {
			conn.setAutoCommit(false);
			insertTx(conn, fundTxId, "USD", "FUNDING", "ref-fund-state", null);
			insertEntry(conn, fundTxId, funding.id(), "USD", "DEBIT", 5_000L);
			insertEntry(conn, fundTxId, source.id(), "USD", "CREDIT", 5_000L);
			adjustBalance(conn, funding.id(), -5_000L);
			adjustBalance(conn, source.id(), 5_000L);
			conn.commit();
		}

		try (Connection appConn = openAppConnection()) {
			// Forbidden column updates on accounts are denied by column-level GRANTs (42501)
			assertSqlState(appConn, "42501", "UPDATE accounts SET allow_overdraft = TRUE, version = version + 1 WHERE id = ?", source.id());
			assertSqlState(appConn, "42501", "UPDATE accounts SET account_type = 'SYSTEM_FUNDING', version = version + 1 WHERE id = ?", source.id());
			assertSqlState(appConn, "42501", "UPDATE accounts SET currency = 'EUR', version = version + 1 WHERE id = ?", source.id());
			assertSqlState(appConn, "42501", "UPDATE accounts SET external_id = 'tampered-" + UUID.randomUUID() + "', version = version + 1 WHERE id = ?", source.id());

			// Version must strictly increase
			assertSqlState(appConn, "23514", "UPDATE accounts SET status = 'FROZEN' WHERE id = ?", source.id());

			// Cannot close account with non-zero balance
			assertSqlState(appConn, "23514", "UPDATE accounts SET status = 'CLOSED', version = version + 1 WHERE id = ?", source.id());

			// Can close zero-balance account, after which CLOSED is terminal
			try (PreparedStatement ps = appConn.prepareStatement(
					"UPDATE accounts SET status = 'CLOSED', version = version + 1, updated_at = now() WHERE id = ?")) {
				ps.setObject(1, zeroWallet.id());
				assertEquals(1, ps.executeUpdate());
			}
			assertSqlState(appConn, "23514", "UPDATE accounts SET status = 'ACTIVE', version = version + 1 WHERE id = ?", zeroWallet.id());
		}

		// Create two reservations: one will be CAPTURED, one will be RELEASED
		UUID res1Id = UUID.randomUUID();
		UUID res1ReserveTx = UUID.randomUUID();
		UUID res2Id = UUID.randomUUID();
		UUID res2ReserveTx = UUID.randomUUID();
		try (Connection conn = openAppConnection()) {
			conn.setAutoCommit(false);
			insertTx(conn, res1ReserveTx, "USD", "RESERVE", "saga-cap", null);
			insertEntry(conn, res1ReserveTx, source.id(), "USD", "DEBIT", 2_000L);
			insertEntry(conn, res1ReserveTx, escrow.id(), "USD", "CREDIT", 2_000L);
			adjustBalance(conn, source.id(), -2_000L);
			adjustBalance(conn, escrow.id(), 2_000L);
			insertReservation(conn, res1Id, "saga-cap", source.id(), escrow.id(), dest.id(), 2_000L, res1ReserveTx);

			insertTx(conn, res2ReserveTx, "USD", "RESERVE", "saga-rel", null);
			insertEntry(conn, res2ReserveTx, source.id(), "USD", "DEBIT", 1_000L);
			insertEntry(conn, res2ReserveTx, escrow.id(), "USD", "CREDIT", 1_000L);
			adjustBalance(conn, source.id(), -1_000L);
			adjustBalance(conn, escrow.id(), 1_000L);
			insertReservation(conn, res2Id, "saga-rel", source.id(), escrow.id(), dest.id(), 1_000L, res2ReserveTx);
			conn.commit();
		}

		try (Connection appConn = openAppConnection()) {
			// Forbidden column updates on ledger_reservations are denied by column-level GRANTs (42501)
			assertSqlState(appConn, "42501", "UPDATE ledger_reservations SET amount_minor = 1, version = version + 1 WHERE id = ?", res1Id);
			assertSqlState(appConn, "42501", "UPDATE ledger_reservations SET source_account_id = ? WHERE id = ?", dest.id(), res1Id);
			assertSqlState(appConn, "42501", "UPDATE ledger_reservations SET reserve_tx_id = ? WHERE id = ?", res2ReserveTx, res1Id);
		}

		// Transition res1 -> CAPTURED and res2 -> RELEASED
		UUID captureTxId = UUID.randomUUID();
		UUID releaseTxId = UUID.randomUUID();
		try (Connection conn = openAppConnection()) {
			conn.setAutoCommit(false);
			insertTx(conn, captureTxId, "USD", "CAPTURE", "saga-cap", null);
			insertEntry(conn, captureTxId, escrow.id(), "USD", "DEBIT", 2_000L);
			insertEntry(conn, captureTxId, dest.id(), "USD", "CREDIT", 2_000L);
			adjustBalance(conn, escrow.id(), -2_000L);
			adjustBalance(conn, dest.id(), 2_000L);
			try (PreparedStatement ps = conn.prepareStatement("""
					UPDATE ledger_reservations
					SET status = 'CAPTURED', resolution_tx_id = ?, version = version + 1, updated_at = now()
					WHERE id = ? AND status = 'RESERVED'
					""")) {
				ps.setObject(1, captureTxId);
				ps.setObject(2, res1Id);
				assertEquals(1, ps.executeUpdate());
			}
			conn.commit();

			conn.setAutoCommit(false);
			insertTx(conn, releaseTxId, "USD", "RELEASE", "saga-rel", res2ReserveTx);
			insertEntry(conn, releaseTxId, escrow.id(), "USD", "DEBIT", 1_000L);
			insertEntry(conn, releaseTxId, source.id(), "USD", "CREDIT", 1_000L);
			adjustBalance(conn, escrow.id(), -1_000L);
			adjustBalance(conn, source.id(), 1_000L);
			try (PreparedStatement ps = conn.prepareStatement("""
					UPDATE ledger_reservations
					SET status = 'RELEASED', resolution_tx_id = ?, version = version + 1, updated_at = now()
					WHERE id = ? AND status = 'RESERVED'
					""")) {
				ps.setObject(1, releaseTxId);
				ps.setObject(2, res2Id);
				assertEquals(1, ps.executeUpdate());
			}
			conn.commit();
		}

		// Terminal reservation transitions are rejected as ledger_app
		try (Connection appConn = openAppConnection()) {
			assertSqlState(appConn, "23514",
					"UPDATE ledger_reservations SET status = 'RESERVED', resolution_tx_id = NULL, version = version + 1 WHERE id = ?",
					res1Id);
			assertSqlState(appConn, "23514",
					"UPDATE ledger_reservations SET status = 'RELEASED', version = version + 1 WHERE id = ?",
					res1Id);
			assertSqlState(appConn, "23514",
					"UPDATE ledger_reservations SET status = 'RESERVED', resolution_tx_id = NULL, version = version + 1 WHERE id = ?",
					res2Id);
		}

		assertEquals(3_000L, accountService.getAccount(source.id()).balanceMinor());
		assertEquals(0L, accountService.getAccount(escrow.id()).balanceMinor());
		assertEquals(2_000L, accountService.getAccount(dest.id()).balanceMinor());
		assertTrue(invariantRepository.verifyInvariants().balanced());
	}

	@Test
	void provesUpdateDeleteAndTruncateBlockedForBothAppAndMigratorRolesAndRemainingEdgeCases() throws SQLException {
		Account funding = accountService.createAccount("sys-fund-" + UUID.randomUUID(), "USD", AccountType.SYSTEM_FUNDING, true);
		Account alice = accountService.createAccount("alice-" + UUID.randomUUID(), "USD", AccountType.WALLET, false);
		Account escrow = accountService.createAccount("escrow-" + UUID.randomUUID(), "USD", AccountType.ESCROW, false);
		Account eurWallet = accountService.createAccount("eur-" + UUID.randomUUID(), "EUR", AccountType.WALLET, false);

		UUID txId = UUID.randomUUID();
		try (Connection conn = openAppConnection()) {
			conn.setAutoCommit(false);
			insertTx(conn, txId, "USD", "FUNDING", "ref-priv-test", null);
			insertEntry(conn, txId, funding.id(), "USD", "DEBIT", 1_000L);
			insertEntry(conn, txId, alice.id(), "USD", "CREDIT", 1_000L);
			adjustBalance(conn, funding.id(), -1_000L);
			adjustBalance(conn, alice.id(), 1_000L);
			conn.commit();
		}

		// 1. As ledger_app: UPDATE on journal tables and DELETE/TRUNCATE on all ledger tables fail with 42501
		try (Connection appConn = openAppConnection();
				Statement stmt = appConn.createStatement()) {
			assertEquals("42501", assertThrows(SQLException.class,
					() -> stmt.executeUpdate("UPDATE journal_entries SET amount_minor = 1 WHERE transaction_id = '" + txId + "'")).getSQLState());
			assertEquals("42501", assertThrows(SQLException.class,
					() -> stmt.executeUpdate("UPDATE journal_transactions SET description = 'x' WHERE id = '" + txId + "'")).getSQLState());

			for (String table : List.of("journal_entries", "journal_transactions", "accounts", "ledger_reservations")) {
				assertEquals("42501", assertThrows(SQLException.class,
						() -> stmt.executeUpdate("DELETE FROM " + table)).getSQLState());
				assertEquals("42501", assertThrows(SQLException.class,
						() -> stmt.execute("TRUNCATE TABLE " + table)).getSQLState());
			}
		}

		// 2. As ledger_migrator: triggers also block DELETE on accounts/reservations and immutable column updates
		try (Connection migratorConn = openMigratorConnection();
				Statement stmt = migratorConn.createStatement()) {
			assertEquals("23514", assertThrows(SQLException.class,
					() -> stmt.executeUpdate("DELETE FROM accounts WHERE id = '" + alice.id() + "'")).getSQLState());
			assertEquals("23514", assertThrows(SQLException.class,
					() -> stmt.executeUpdate("DELETE FROM ledger_reservations")).getSQLState());
			assertEquals("23514", assertThrows(SQLException.class,
					() -> stmt.executeUpdate("UPDATE accounts SET allow_overdraft = TRUE, version = version + 1 WHERE id = '" + alice.id() + "'")).getSQLState());
		}

		// 3. Entry currency vs transaction currency mismatch blocked by composite FK fk_journal_entries_tx_currency
		try (Connection conn = openAppConnection()) {
			conn.setAutoCommit(false);
			UUID usdTxId = UUID.randomUUID();
			insertTx(conn, usdTxId, "USD", "TRANSFER", "ref-tx-ccy-mismatch", null);
			SQLException ex = assertThrows(SQLException.class, () ->
					insertEntry(conn, usdTxId, eurWallet.id(), "EUR", "CREDIT", 500L));
			assertEquals("23503", ex.getSQLState());
			conn.rollback();
		}

		// 4. ESCROW overdraft blocked
		try (Connection conn = openAppConnection()) {
			conn.setAutoCommit(false);
			SQLException ex = assertThrows(SQLException.class, () -> adjustBalance(conn, escrow.id(), -1L));
			assertEquals("23514", ex.getSQLState());
			conn.rollback();
		}

		assertTrue(invariantRepository.verifyInvariants().balanced());
	}

	private static void assertSqlState(Connection conn, String expectedSqlState, String sql, Object... params)
			throws SQLException {
		try (PreparedStatement ps = conn.prepareStatement(sql)) {
			for (int i = 0; i < params.length; i++) {
				ps.setObject(i + 1, params[i]);
			}
			SQLException ex = assertThrows(SQLException.class, ps::executeUpdate);
			assertEquals(expectedSqlState, ex.getSQLState());
		}
	}

	private static void insertReservation(
			Connection conn,
			UUID reservationId,
			String sagaId,
			UUID sourceId,
			UUID escrowId,
			UUID destId,
			long amountMinor,
			UUID reserveTxId
	) throws SQLException {
		try (PreparedStatement ps = conn.prepareStatement("""
				INSERT INTO ledger_reservations (
				    id, reservation_key, saga_id, source_account_id, escrow_account_id,
				    destination_account_id, currency, amount_minor, status, reserve_tx_id, expires_at
				) VALUES (?, ?, ?, ?, ?, ?, 'USD', ?, 'RESERVED', ?, ?)
				""")) {
			ps.setObject(1, reservationId);
			ps.setString(2, "res-key-" + reservationId);
			ps.setString(3, sagaId);
			ps.setObject(4, sourceId);
			ps.setObject(5, escrowId);
			ps.setObject(6, destId);
			ps.setLong(7, amountMinor);
			ps.setObject(8, reserveTxId);
			ps.setObject(9, java.sql.Timestamp.from(Instant.now().plusSeconds(300)));
			ps.executeUpdate();
		}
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
