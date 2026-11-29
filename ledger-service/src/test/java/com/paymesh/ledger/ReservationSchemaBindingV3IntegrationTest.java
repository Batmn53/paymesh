package com.paymesh.ledger;

import static com.paymesh.ledger.LedgerSchemaInvariantsIntegrationTest.adjustBalance;
import static com.paymesh.ledger.LedgerSchemaInvariantsIntegrationTest.insertEntry;
import static com.paymesh.ledger.LedgerSchemaInvariantsIntegrationTest.insertTx;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.paymesh.ledger.domain.Account;
import com.paymesh.ledger.domain.AccountStatus;
import com.paymesh.ledger.domain.AccountType;
import com.paymesh.ledger.repository.LedgerInvariantRepository;
import com.paymesh.ledger.service.AccountService;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

class ReservationSchemaBindingV3IntegrationTest extends AbstractLedgerIntegrationTest {

	@Autowired
	private AccountService accountService;

	@Autowired
	private LedgerInvariantRepository invariantRepository;

	@Test
	void enforcesExactReservationToJournalBindingAndBlocksOrphansAndReuseAsLedgerApp() throws SQLException {
		Account funding = accountService.createAccount("v3-fund-" + UUID.randomUUID(), "USD", AccountType.SYSTEM_FUNDING, true);
		Account source = accountService.createAccount("v3-src-" + UUID.randomUUID(), "USD", AccountType.WALLET, false);
		Account escrow = accountService.createAccount("v3-esc-" + UUID.randomUUID(), "USD", AccountType.ESCROW, false);
		Account dest = accountService.createAccount("v3-dst-" + UUID.randomUUID(), "USD", AccountType.MERCHANT, false);
		Account otherDest = accountService.createAccount("v3-other-" + UUID.randomUUID(), "USD", AccountType.MERCHANT, false);

		try (Connection conn = openAppConnection()) {
			conn.setAutoCommit(false);
			UUID fundTx = UUID.randomUUID();
			insertTx(conn, fundTx, "USD", "FUNDING", "v3-fund", null);
			insertEntry(conn, fundTx, funding.id(), "USD", "DEBIT", 10_000L);
			insertEntry(conn, fundTx, source.id(), "USD", "CREDIT", 10_000L);
			adjustBalance(conn, funding.id(), -10_000L);
			adjustBalance(conn, source.id(), 10_000L);
			conn.commit();
		}

		// 1. Orphan RESERVE transaction without ledger_reservations row fails at COMMIT
		try (Connection conn = openAppConnection()) {
			conn.setAutoCommit(false);
			UUID orphanResTx = UUID.randomUUID();
			insertTx(conn, orphanResTx, "USD", "RESERVE", "orphan-res", null);
			insertEntry(conn, orphanResTx, source.id(), "USD", "DEBIT", 1_000L);
			insertEntry(conn, orphanResTx, escrow.id(), "USD", "CREDIT", 1_000L);
			SQLException ex = assertThrows(SQLException.class, conn::commit);
			assertEquals("23514", ex.getSQLState());
			conn.rollback();
		}

		// 2. Reservation pointing to non-ESCROW holding account fails BEFORE INSERT
		try (Connection conn = openAppConnection()) {
			conn.setAutoCommit(false);
			UUID reserveTx = UUID.randomUUID();
			insertTx(conn, reserveTx, "USD", "RESERVE", "bad-escrow", null);
			insertEntry(conn, reserveTx, source.id(), "USD", "DEBIT", 1_000L);
			insertEntry(conn, reserveTx, otherDest.id(), "USD", "CREDIT", 1_000L);
			SQLException ex = assertThrows(SQLException.class, () -> insertReservationRow(
					conn, UUID.randomUUID(), source.id(), otherDest.id(), dest.id(), 1_000L, reserveTx,
					Instant.now().plusSeconds(300)));
			assertEquals("23514", ex.getSQLState());
			conn.rollback();
		}

		// 3. Valid reservation R1 (2_000) and R2 (1_000)
		UUID r1Id = UUID.randomUUID();
		UUID r1ReserveTx = UUID.randomUUID();
		UUID r2Id = UUID.randomUUID();
		UUID r2ReserveTx = UUID.randomUUID();
		try (Connection conn = openAppConnection()) {
			conn.setAutoCommit(false);
			insertTx(conn, r1ReserveTx, "USD", "RESERVE", "saga-r1", null);
			insertEntry(conn, r1ReserveTx, source.id(), "USD", "DEBIT", 2_000L);
			insertEntry(conn, r1ReserveTx, escrow.id(), "USD", "CREDIT", 2_000L);
			adjustBalance(conn, source.id(), -2_000L);
			adjustBalance(conn, escrow.id(), 2_000L);
			insertReservationRow(conn, r1Id, source.id(), escrow.id(), dest.id(), 2_000L, r1ReserveTx,
					Instant.now().plusSeconds(300));

			insertTx(conn, r2ReserveTx, "USD", "RESERVE", "saga-r2", null);
			insertEntry(conn, r2ReserveTx, source.id(), "USD", "DEBIT", 1_000L);
			insertEntry(conn, r2ReserveTx, escrow.id(), "USD", "CREDIT", 1_000L);
			adjustBalance(conn, source.id(), -1_000L);
			adjustBalance(conn, escrow.id(), 1_000L);
			insertReservationRow(conn, r2Id, source.id(), escrow.id(), dest.id(), 1_000L, r2ReserveTx,
					Instant.now().plusSeconds(300));
			conn.commit();
		}

		// 4. CAPTURE moving wrong amount (1_500 instead of 2_000) fails at COMMIT
		try (Connection conn = openAppConnection()) {
			conn.setAutoCommit(false);
			UUID badCapTx = UUID.randomUUID();
			insertTx(conn, badCapTx, "USD", "CAPTURE", "bad-amt", null);
			insertEntry(conn, badCapTx, escrow.id(), "USD", "DEBIT", 1_500L);
			insertEntry(conn, badCapTx, dest.id(), "USD", "CREDIT", 1_500L);
			markReservation(conn, r1Id, "CAPTURED", badCapTx);
			SQLException ex = assertThrows(SQLException.class, conn::commit);
			assertEquals("23514", ex.getSQLState());
			conn.rollback();
		}

		// 5. CAPTURE moving to wrong destination (otherDest instead of dest) fails at COMMIT
		try (Connection conn = openAppConnection()) {
			conn.setAutoCommit(false);
			UUID badDestCapTx = UUID.randomUUID();
			insertTx(conn, badDestCapTx, "USD", "CAPTURE", "bad-dst", null);
			insertEntry(conn, badDestCapTx, escrow.id(), "USD", "DEBIT", 2_000L);
			insertEntry(conn, badDestCapTx, otherDest.id(), "USD", "CREDIT", 2_000L);
			markReservation(conn, r1Id, "CAPTURED", badDestCapTx);
			SQLException ex = assertThrows(SQLException.class, conn::commit);
			assertEquals("23514", ex.getSQLState());
			conn.rollback();
		}

		// 6. Valid CAPTURE on R1 commits cleanly
		UUID r1CaptureTx = UUID.randomUUID();
		try (Connection conn = openAppConnection()) {
			conn.setAutoCommit(false);
			insertTx(conn, r1CaptureTx, "USD", "CAPTURE", "good-cap", null);
			insertEntry(conn, r1CaptureTx, escrow.id(), "USD", "DEBIT", 2_000L);
			insertEntry(conn, r1CaptureTx, dest.id(), "USD", "CREDIT", 2_000L);
			adjustBalance(conn, escrow.id(), -2_000L);
			adjustBalance(conn, dest.id(), 2_000L);
			markReservation(conn, r1Id, "CAPTURED", r1CaptureTx);
			conn.commit();
		}

		// 7. Reusing already-committed r1CaptureTx on R2 fails BEFORE UPDATE (both UNIQUE and created_xid check)
		try (Connection conn = openAppConnection()) {
			conn.setAutoCommit(false);
			SQLException ex = assertThrows(SQLException.class, () -> markReservation(conn, r2Id, "CAPTURED", r1CaptureTx));
			assertEquals("23514", ex.getSQLState());
			conn.rollback();
		}

		// 8. Expired reservation: CAPTURE rejected by DB time, RELEASE allowed
		UUID expiredResId = UUID.randomUUID();
		UUID expiredResTx = UUID.randomUUID();
		try (Connection conn = openAppConnection()) {
			conn.setAutoCommit(false);
			insertTx(conn, expiredResTx, "USD", "RESERVE", "exp-res", null);
			insertEntry(conn, expiredResTx, source.id(), "USD", "DEBIT", 500L);
			insertEntry(conn, expiredResTx, escrow.id(), "USD", "CREDIT", 500L);
			adjustBalance(conn, source.id(), -500L);
			adjustBalance(conn, escrow.id(), 500L);
			insertReservationRow(conn, expiredResId, source.id(), escrow.id(), dest.id(), 500L, expiredResTx,
					Instant.now().minusSeconds(5));
			conn.commit();
		}

		try (Connection conn = openAppConnection()) {
			conn.setAutoCommit(false);
			UUID expCapTx = UUID.randomUUID();
			insertTx(conn, expCapTx, "USD", "CAPTURE", "exp-cap", null);
			insertEntry(conn, expCapTx, escrow.id(), "USD", "DEBIT", 500L);
			insertEntry(conn, expCapTx, dest.id(), "USD", "CREDIT", 500L);
			SQLException ex = assertThrows(SQLException.class, () -> markReservation(conn, expiredResId, "CAPTURED", expCapTx));
			assertEquals("23514", ex.getSQLState());
			conn.rollback();
		}

		// Freeze source account, then RELEASE expired reservation -> allowed to CREDIT FROZEN account!
		accountService.updateStatus(source.id(), AccountStatus.FROZEN, 0L);

		try (Connection conn = openAppConnection()) {
			conn.setAutoCommit(false);
			UUID expRelTx = UUID.randomUUID();
			insertTx(conn, expRelTx, "USD", "RELEASE", "exp-rel", expiredResTx);
			insertEntry(conn, expRelTx, escrow.id(), "USD", "DEBIT", 500L);
			insertEntry(conn, expRelTx, source.id(), "USD", "CREDIT", 500L);
			adjustBalance(conn, escrow.id(), -500L);
			adjustBalance(conn, source.id(), 500L);
			markReservation(conn, expiredResId, "RELEASED", expRelTx);
			conn.commit();
		}

		assertTrue(invariantRepository.verifyInvariants().balanced());
	}

	@Test
	void blocksOrphanCaptureAndOrphanReleaseAndWrongReserveLegs() throws SQLException {
		Account funding = accountService.createAccount("or-fund-" + UUID.randomUUID(), "USD", AccountType.SYSTEM_FUNDING, true);
		Account source = accountService.createAccount("or-src-" + UUID.randomUUID(), "USD", AccountType.WALLET, false);
		Account escrow = accountService.createAccount("or-esc-" + UUID.randomUUID(), "USD", AccountType.ESCROW, false);
		Account dest = accountService.createAccount("or-dst-" + UUID.randomUUID(), "USD", AccountType.MERCHANT, false);

		try (Connection conn = openAppConnection()) {
			conn.setAutoCommit(false);
			UUID fundTx = UUID.randomUUID();
			insertTx(conn, fundTx, "USD", "FUNDING", "or-fund", null);
			insertEntry(conn, fundTx, funding.id(), "USD", "DEBIT", 5_000L);
			insertEntry(conn, fundTx, source.id(), "USD", "CREDIT", 5_000L);
			adjustBalance(conn, funding.id(), -5_000L);
			adjustBalance(conn, source.id(), 5_000L);
			conn.commit();
		}

		// 1. Orphan CAPTURE tx without updating any reservation -> fails at COMMIT
		try (Connection conn = openAppConnection()) {
			conn.setAutoCommit(false);
			UUID orphanCapTx = UUID.randomUUID();
			insertTx(conn, orphanCapTx, "USD", "CAPTURE", "orphan-cap", null);
			insertEntry(conn, orphanCapTx, escrow.id(), "USD", "DEBIT", 100L);
			insertEntry(conn, orphanCapTx, dest.id(), "USD", "CREDIT", 100L);
			SQLException ex = assertThrows(SQLException.class, conn::commit);
			assertEquals("23514", ex.getSQLState());
			conn.rollback();
		}

		// 2. Orphan RELEASE tx without updating any reservation -> fails at COMMIT
		UUID validResId = UUID.randomUUID();
		UUID validReserveTx = UUID.randomUUID();
		try (Connection conn = openAppConnection()) {
			conn.setAutoCommit(false);
			insertTx(conn, validReserveTx, "USD", "RESERVE", "valid-res", null);
			insertEntry(conn, validReserveTx, source.id(), "USD", "DEBIT", 1_000L);
			insertEntry(conn, validReserveTx, escrow.id(), "USD", "CREDIT", 1_000L);
			adjustBalance(conn, source.id(), -1_000L);
			adjustBalance(conn, escrow.id(), 1_000L);
			insertReservationRow(conn, validResId, source.id(), escrow.id(), dest.id(), 1_000L, validReserveTx,
					Instant.now().plusSeconds(300));
			conn.commit();
		}

		try (Connection conn = openAppConnection()) {
			conn.setAutoCommit(false);
			UUID orphanRelTx = UUID.randomUUID();
			insertTx(conn, orphanRelTx, "USD", "RELEASE", "orphan-rel", validReserveTx);
			insertEntry(conn, orphanRelTx, escrow.id(), "USD", "DEBIT", 1_000L);
			insertEntry(conn, orphanRelTx, source.id(), "USD", "CREDIT", 1_000L);
			SQLException ex = assertThrows(SQLException.class, conn::commit);
			assertEquals("23514", ex.getSQLState());
			conn.rollback();
		}

		// 3. RESERVE tx moving wrong amount (900 vs reservation amount 1_000) -> fails at COMMIT
		try (Connection conn = openAppConnection()) {
			conn.setAutoCommit(false);
			UUID wrongResTx = UUID.randomUUID();
			insertTx(conn, wrongResTx, "USD", "RESERVE", "wrong-res-amt", null);
			insertEntry(conn, wrongResTx, source.id(), "USD", "DEBIT", 900L);
			insertEntry(conn, wrongResTx, escrow.id(), "USD", "CREDIT", 900L);
			adjustBalance(conn, source.id(), -900L);
			adjustBalance(conn, escrow.id(), 900L);
			insertReservationRow(conn, UUID.randomUUID(), source.id(), escrow.id(), dest.id(), 1_000L, wrongResTx,
					Instant.now().plusSeconds(300));
			SQLException ex = assertThrows(SQLException.class, conn::commit);
			assertEquals("23514", ex.getSQLState());
			conn.rollback();
		}

		var report = invariantRepository.verifyInvariants();
		assertEquals(0L, report.mismatchedEscrowBalances());
		assertTrue(report.balanced());
	}

	@Test
	void blocksCaptureReversalAndEscrowMisuseAndFrozenClosedViolationsInDb() throws SQLException {
		Account funding = accountService.createAccount("v4-fund-" + UUID.randomUUID(), "USD", AccountType.SYSTEM_FUNDING, true);
		Account source = accountService.createAccount("v4-src-" + UUID.randomUUID(), "USD", AccountType.WALLET, false);
		Account escrow = accountService.createAccount("v4-esc-" + UUID.randomUUID(), "USD", AccountType.ESCROW, false);
		Account dest = accountService.createAccount("v4-dst-" + UUID.randomUUID(), "USD", AccountType.MERCHANT, false);
		Account closedAcc = accountService.createAccount("v4-cls-" + UUID.randomUUID(), "USD", AccountType.WALLET, false);
		accountService.updateStatus(closedAcc.id(), AccountStatus.CLOSED, 0L);

		UUID fundTx = UUID.randomUUID();
		UUID resId = UUID.randomUUID();
		UUID resTx = UUID.randomUUID();
		UUID capTx = UUID.randomUUID();
		try (Connection conn = openAppConnection()) {
			conn.setAutoCommit(false);
			insertTx(conn, fundTx, "USD", "FUNDING", "v4-fund", null);
			insertEntry(conn, fundTx, funding.id(), "USD", "DEBIT", 5_000L);
			insertEntry(conn, fundTx, source.id(), "USD", "CREDIT", 5_000L);
			adjustBalance(conn, funding.id(), -5_000L);
			adjustBalance(conn, source.id(), 5_000L);
			conn.commit();

			conn.setAutoCommit(false);
			insertTx(conn, resTx, "USD", "RESERVE", "v4-res", null);
			insertEntry(conn, resTx, source.id(), "USD", "DEBIT", 2_000L);
			insertEntry(conn, resTx, escrow.id(), "USD", "CREDIT", 2_000L);
			adjustBalance(conn, source.id(), -2_000L);
			adjustBalance(conn, escrow.id(), 2_000L);
			insertReservationRow(conn, resId, source.id(), escrow.id(), dest.id(), 2_000L, resTx,
					Instant.now().plusSeconds(300));
			conn.commit();

			conn.setAutoCommit(false);
			insertTx(conn, capTx, "USD", "CAPTURE", "v4-cap", null);
			insertEntry(conn, capTx, escrow.id(), "USD", "DEBIT", 2_000L);
			insertEntry(conn, capTx, dest.id(), "USD", "CREDIT", 2_000L);
			adjustBalance(conn, escrow.id(), -2_000L);
			adjustBalance(conn, dest.id(), 2_000L);
			markReservation(conn, resId, "CAPTURED", capTx);
			conn.commit();
		}

		// 1. Direct SQL REVERSAL of CAPTURE fails BEFORE INSERT (23514)
		try (Connection conn = openAppConnection()) {
			conn.setAutoCommit(false);
			SQLException ex = assertThrows(SQLException.class, () ->
					insertTx(conn, UUID.randomUUID(), "USD", "REVERSAL", "v4-rev-cap", capTx));
			assertEquals("23514", ex.getSQLState());
			conn.rollback();
		}

		// 2. Direct SQL TRANSFER touching ESCROW fails BEFORE INSERT (23514)
		try (Connection conn = openAppConnection()) {
			conn.setAutoCommit(false);
			UUID badXfer = UUID.randomUUID();
			insertTx(conn, badXfer, "USD", "TRANSFER", "v4-esc-xfer", null);
			SQLException ex = assertThrows(SQLException.class, () ->
					insertEntry(conn, badXfer, escrow.id(), "USD", "CREDIT", 100L));
			assertEquals("23514", ex.getSQLState());
			conn.rollback();
		}

		// 3. Freeze source -> REVERSAL debiting FROZEN source fails, TRANSFER crediting FROZEN source fails
		accountService.updateStatus(source.id(), AccountStatus.FROZEN, 0L);

		try (Connection conn = openAppConnection()) {
			conn.setAutoCommit(false);
			UUID revFund = UUID.randomUUID();
			insertTx(conn, revFund, "USD", "REVERSAL", "v4-rev-frz-debit", fundTx);
			SQLException ex = assertThrows(SQLException.class, () ->
					insertEntry(conn, revFund, source.id(), "USD", "DEBIT", 5_000L));
			assertEquals("23514", ex.getSQLState());
			conn.rollback();
		}

		try (Connection conn = openAppConnection()) {
			conn.setAutoCommit(false);
			UUID xferFrz = UUID.randomUUID();
			insertTx(conn, xferFrz, "USD", "TRANSFER", "v4-xfer-frz-credit", null);
			SQLException ex = assertThrows(SQLException.class, () ->
					insertEntry(conn, xferFrz, source.id(), "USD", "CREDIT", 100L));
			assertEquals("23514", ex.getSQLState());
			conn.rollback();
		}

		// 4. CLOSED account rejected even for REVERSAL credit
		try (Connection conn = openAppConnection()) {
			conn.setAutoCommit(false);
			UUID xferCls = UUID.randomUUID();
			insertTx(conn, xferCls, "USD", "REVERSAL", "v4-cls-credit", fundTx);
			SQLException ex = assertThrows(SQLException.class, () ->
					insertEntry(conn, xferCls, closedAcc.id(), "USD", "CREDIT", 100L));
			assertEquals("23514", ex.getSQLState());
			conn.rollback();
		}

		var report = invariantRepository.verifyInvariants();
		assertEquals(0L, report.mismatchedEscrowBalances());
		assertTrue(report.balanced());
	}

	private static void insertReservationRow(
			Connection conn,
			UUID reservationId,
			UUID sourceId,
			UUID escrowId,
			UUID destId,
			long amountMinor,
			UUID reserveTxId,
			Instant expiresAt
	) throws SQLException {
		try (PreparedStatement ps = conn.prepareStatement("""
				INSERT INTO ledger_reservations (
				    id, reservation_key, saga_id, source_account_id, escrow_account_id,
				    destination_account_id, currency, amount_minor, status, reserve_tx_id, expires_at
				) VALUES (?, ?, ?, ?, ?, ?, 'USD', ?, 'RESERVED', ?, ?)
				""")) {
			ps.setObject(1, reservationId);
			ps.setString(2, "res-key-" + reservationId);
			ps.setString(3, "saga-" + reservationId);
			ps.setObject(4, sourceId);
			ps.setObject(5, escrowId);
			ps.setObject(6, destId);
			ps.setLong(7, amountMinor);
			ps.setObject(8, reserveTxId);
			ps.setObject(9, Timestamp.from(expiresAt));
			ps.executeUpdate();
		}
	}

	private static void markReservation(Connection conn, UUID reservationId, String status, UUID resolutionTxId)
			throws SQLException {
		try (PreparedStatement ps = conn.prepareStatement("""
				UPDATE ledger_reservations
				SET status = ?, resolution_tx_id = ?, version = version + 1, updated_at = now()
				WHERE id = ?
				""")) {
			ps.setString(1, status);
			ps.setObject(2, resolutionTxId);
			ps.setObject(3, reservationId);
			ps.executeUpdate();
		}
	}
}
