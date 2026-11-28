package com.paymesh.ledger;

import static com.paymesh.ledger.LedgerSchemaInvariantsIntegrationTest.adjustBalance;
import static com.paymesh.ledger.LedgerSchemaInvariantsIntegrationTest.insertEntry;
import static com.paymesh.ledger.LedgerSchemaInvariantsIntegrationTest.insertTx;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.paymesh.ledger.domain.Account;
import com.paymesh.ledger.domain.AccountType;
import com.paymesh.ledger.repository.LedgerInvariantRepository;
import com.paymesh.ledger.service.AccountService;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

class ConcurrentAppendProtectionIntegrationTest extends AbstractLedgerIntegrationTest {

	@Autowired
	private AccountService accountService;

	@Autowired
	private LedgerInvariantRepository invariantRepository;

	@Test
	void blocksPostCommitAppendEvenForBalancedPairAndRejectsSpoofedCreatedXid() throws SQLException {
		Account funding = accountService.createAccount("sys-fund-" + UUID.randomUUID(), "USD", AccountType.SYSTEM_FUNDING, true);
		Account wallet = accountService.createAccount("wallet-" + UUID.randomUUID(), "USD", AccountType.WALLET, false);
		Account merchant = accountService.createAccount("merchant-" + UUID.randomUUID(), "USD", AccountType.MERCHANT, false);

		// Commit initial transaction T1 (even attempting to spoof created_xid on insert)
		UUID txId = UUID.randomUUID();
		try (Connection conn = openAppConnection()) {
			conn.setAutoCommit(false);
			try (PreparedStatement ps = conn.prepareStatement("""
					INSERT INTO journal_transactions (id, currency, tx_type, reference_id, created_xid)
					VALUES (?, 'USD', 'FUNDING', 'ref-spoof-test', '1'::xid8)
					""")) {
				ps.setObject(1, txId);
				ps.executeUpdate();
			}
			insertEntry(conn, txId, funding.id(), "USD", "DEBIT", 5_000L);
			insertEntry(conn, txId, wallet.id(), "USD", "CREDIT", 5_000L);
			adjustBalance(conn, funding.id(), -5_000L);
			adjustBalance(conn, wallet.id(), 5_000L);
			conn.commit();
		}

		// Attempting to append either a single entry or a balanced multi-row pair in a new transaction MUST fail on BEFORE INSERT
		try (Connection conn = openAppConnection()) {
			conn.setAutoCommit(false);
			SQLException ex = assertThrows(SQLException.class, () ->
					insertEntry(conn, txId, wallet.id(), "USD", "DEBIT", 500L));
			assertEquals("23514", ex.getSQLState());
			conn.rollback();
		}

		try (Connection conn = openAppConnection();
				PreparedStatement ps = conn.prepareStatement("""
						INSERT INTO journal_entries (id, transaction_id, account_id, currency, direction, amount_minor)
						VALUES (?, ?, ?, 'USD', 'DEBIT', 500),
						       (?, ?, ?, 'USD', 'CREDIT', 500)
						""")) {
			conn.setAutoCommit(false);
			ps.setObject(1, UUID.randomUUID());
			ps.setObject(2, txId);
			ps.setObject(3, wallet.id());
			ps.setObject(4, UUID.randomUUID());
			ps.setObject(5, txId);
			ps.setObject(6, merchant.id());
			SQLException ex = assertThrows(SQLException.class, ps::executeUpdate);
			assertEquals("23514", ex.getSQLState());
			conn.rollback();
		}

		assertEquals(2, countEntries(txId));
		assertEquals(5_000L, accountService.getAccount(wallet.id()).balanceMinor());
		assertEquals(0L, accountService.getAccount(merchant.id()).balanceMinor());
		assertTrue(invariantRepository.verifyInvariants().balanced());
	}

	@Test
	void blocksConcurrentConnectionFromAppendingToInFlightTransaction() throws Exception {
		Account funding = accountService.createAccount("sys-fund-" + UUID.randomUUID(), "USD", AccountType.SYSTEM_FUNDING, true);
		Account wallet = accountService.createAccount("wallet-" + UUID.randomUUID(), "USD", AccountType.WALLET, false);

		UUID txId = UUID.randomUUID();
		CountDownLatch txInserted = new CountDownLatch(1);
		CountDownLatch attackerFinished = new CountDownLatch(1);

		try (ExecutorService pool = Executors.newFixedThreadPool(2)) {
			Future<Void> ownerFuture = pool.submit(() -> {
				try (Connection ownerConn = openAppConnection()) {
					ownerConn.setAutoCommit(false);
					insertTx(ownerConn, txId, "USD", "FUNDING", "ref-inflight", null);
					insertEntry(ownerConn, txId, funding.id(), "USD", "DEBIT", 1_000L);
					insertEntry(ownerConn, txId, wallet.id(), "USD", "CREDIT", 1_000L);
					adjustBalance(ownerConn, funding.id(), -1_000L);
					adjustBalance(ownerConn, wallet.id(), 1_000L);
					txInserted.countDown();

					assertTrue(attackerFinished.await(10, TimeUnit.SECONDS));
					ownerConn.commit();
				}
				return null;
			});

			Future<SQLException> attackerFuture = pool.submit(() -> {
				assertTrue(txInserted.await(10, TimeUnit.SECONDS));
				try (Connection attackerConn = openAppConnection()) {
					attackerConn.setAutoCommit(false);
					SQLException ex = assertThrows(SQLException.class, () ->
							insertEntry(attackerConn, txId, wallet.id(), "USD", "CREDIT", 500L));
					attackerConn.rollback();
					return ex;
				} finally {
					attackerFinished.countDown();
				}
			});

			SQLException attackerException = attackerFuture.get(15, TimeUnit.SECONDS);
			ownerFuture.get(15, TimeUnit.SECONDS);

			assertEquals("23503", attackerException.getSQLState());
		}

		assertEquals(2, countEntries(txId));
		assertEquals(1_000L, accountService.getAccount(wallet.id()).balanceMinor());
		assertTrue(invariantRepository.verifyInvariants().balanced());
	}

	@Test
	void blocksConcurrentPostCommitAppendRaceAcrossSixConnections() throws Exception {
		Account funding = accountService.createAccount("sys-fund-" + UUID.randomUUID(), "USD", AccountType.SYSTEM_FUNDING, true);
		Account alice = accountService.createAccount("alice-" + UUID.randomUUID(), "USD", AccountType.WALLET, false);
		Account bob = accountService.createAccount("bob-" + UUID.randomUUID(), "USD", AccountType.WALLET, false);

		UUID txId = UUID.randomUUID();
		try (Connection conn = openAppConnection()) {
			conn.setAutoCommit(false);
			insertTx(conn, txId, "USD", "FUNDING", "ref-race-base", null);
			insertEntry(conn, txId, funding.id(), "USD", "DEBIT", 3_000L);
			insertEntry(conn, txId, alice.id(), "USD", "CREDIT", 3_000L);
			adjustBalance(conn, funding.id(), -3_000L);
			adjustBalance(conn, alice.id(), 3_000L);
			conn.commit();
		}

		int threads = 6;
		CyclicBarrier barrier = new CyclicBarrier(threads);
		List<Callable<String>> tasks = new ArrayList<>();
		for (int i = 0; i < threads; i++) {
			final boolean balancedAttempt = (i % 2 == 0);
			tasks.add(() -> {
				barrier.await(10, TimeUnit.SECONDS);
				try (Connection conn = openAppConnection()) {
					conn.setAutoCommit(false);
					SQLException ex = assertThrows(SQLException.class, () -> {
						insertEntry(conn, txId, alice.id(), "USD", "DEBIT", 100L);
						if (balancedAttempt) {
							insertEntry(conn, txId, bob.id(), "USD", "CREDIT", 100L);
						}
					});
					conn.rollback();
					return ex.getSQLState();
				}
			});
		}

		try (ExecutorService pool = Executors.newFixedThreadPool(threads)) {
			List<Future<String>> results = pool.invokeAll(tasks, 20, TimeUnit.SECONDS);
			for (Future<String> result : results) {
				assertEquals("23514", result.get());
			}
		}

		assertEquals(2, countEntries(txId));
		assertEquals(3_000L, accountService.getAccount(alice.id()).balanceMinor());
		assertEquals(0L, accountService.getAccount(bob.id()).balanceMinor());
		assertTrue(invariantRepository.verifyInvariants().balanced());
	}

	private static int countEntries(UUID txId) throws SQLException {
		try (Connection conn = openAppConnection();
				PreparedStatement ps = conn.prepareStatement(
						"SELECT COUNT(*) FROM journal_entries WHERE transaction_id = ?")) {
			ps.setObject(1, txId);
			try (ResultSet rs = ps.executeQuery()) {
				rs.next();
				return rs.getInt(1);
			}
		}
	}
}
