package com.paymesh.ledger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.paymesh.ledger.domain.Account;
import com.paymesh.ledger.domain.AccountStatus;
import com.paymesh.ledger.domain.AccountType;
import com.paymesh.ledger.domain.LedgerExceptions.LedgerBusinessRuleException;
import com.paymesh.ledger.domain.LedgerExceptions.LedgerConflictException;
import com.paymesh.ledger.domain.LedgerExceptions.LedgerTransientException;
import com.paymesh.ledger.domain.Reservation;
import com.paymesh.ledger.domain.ReservationStatus;
import com.paymesh.ledger.repository.LedgerInvariantRepository;
import com.paymesh.ledger.repository.ReservationRepository;
import com.paymesh.ledger.service.AccountService;
import com.paymesh.ledger.service.ReservationService;
import com.paymesh.ledger.service.TransferService;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.time.Instant;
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
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.RepeatedTest;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

class TransferAndReservationConcurrencyIntegrationTest extends AbstractLedgerIntegrationTest {

	@Autowired
	private AccountService accountService;

	@Autowired
	private TransferService transferService;

	@Autowired
	private ReservationService reservationService;

	@Autowired
	private LedgerInvariantRepository invariantRepository;

	@Autowired
	private ReservationRepository reservationRepository;

	@RepeatedTest(5)
	void handlesOppositeDirectionConcurrentTransfersWithoutDeadlockOrDrift() throws Exception {
		Account funding = accountService.createAccount("opp-fund-" + UUID.randomUUID(), "USD", AccountType.SYSTEM_FUNDING, true);
		Account a = accountService.createAccount("opp-a-" + UUID.randomUUID(), "USD", AccountType.WALLET, false);
		Account b = accountService.createAccount("opp-b-" + UUID.randomUUID(), "USD", AccountType.WALLET, false);

		transferService.fund(funding.id(), a.id(), "USD", 100_000L, "init-a", null);
		transferService.fund(funding.id(), b.id(), "USD", 100_000L, "init-b", null);

		int threadsPerDirection = 8;
		int opsPerThread = 10;
		CyclicBarrier barrier = new CyclicBarrier(threadsPerDirection * 2);
		List<Callable<Integer>> tasks = new ArrayList<>();

		for (int i = 0; i < threadsPerDirection; i++) {
			final int worker = i;
			tasks.add(() -> {
				barrier.await(15, TimeUnit.SECONDS);
				for (int j = 0; j < opsPerThread; j++) {
					transferService.transfer(a.id(), b.id(), "USD", 50L, "a-to-b-" + worker + "-" + j, null);
				}
				return opsPerThread;
			});
			tasks.add(() -> {
				barrier.await(15, TimeUnit.SECONDS);
				for (int j = 0; j < opsPerThread; j++) {
					transferService.transfer(b.id(), a.id(), "USD", 30L, "b-to-a-" + worker + "-" + j, null);
				}
				return opsPerThread;
			});
		}

		try (ExecutorService pool = Executors.newFixedThreadPool(threadsPerDirection * 2)) {
			List<Future<Integer>> futures = pool.invokeAll(tasks, 45, TimeUnit.SECONDS);
			int total = 0;
			for (Future<Integer> f : futures) {
				total += f.get();
			}
			assertEquals(threadsPerDirection * 2 * opsPerThread, total);
		}

		long expectedDelta = (long) threadsPerDirection * opsPerThread * (50L - 30L);
		Account finalA = accountService.getAccount(a.id());
		Account finalB = accountService.getAccount(b.id());
		assertEquals(100_000L - expectedDelta, finalA.balanceMinor());
		assertEquals(100_000L + expectedDelta, finalB.balanceMinor());
		assertEquals(200_000L, finalA.balanceMinor() + finalB.balanceMinor());
		assertTrue(invariantRepository.verifyInvariants().balanced());
	}

	@RepeatedTest(5)
	void preventsOverdraftAcrossManyConcurrentTransfersFromOneAccount() throws Exception {
		Account funding = accountService.createAccount("nsf-fund-" + UUID.randomUUID(), "USD", AccountType.SYSTEM_FUNDING, true);
		Account source = accountService.createAccount("nsf-src-" + UUID.randomUUID(), "USD", AccountType.WALLET, false);
		transferService.fund(funding.id(), source.id(), "USD", 10_000L, "init-src", null);

		int contenders = 30;
		List<Account> recipients = new ArrayList<>(contenders);
		for (int i = 0; i < contenders; i++) {
			recipients.add(accountService.createAccount("nsf-dst-" + i + "-" + UUID.randomUUID(), "USD", AccountType.MERCHANT, false));
		}

		CyclicBarrier barrier = new CyclicBarrier(contenders);
		AtomicInteger succeeded = new AtomicInteger();
		AtomicInteger insufficient = new AtomicInteger();

		List<Callable<Void>> tasks = new ArrayList<>(contenders);
		for (int i = 0; i < contenders; i++) {
			final int idx = i;
			tasks.add(() -> {
				barrier.await(15, TimeUnit.SECONDS);
				try {
					transferService.transfer(source.id(), recipients.get(idx).id(), "USD", 1_000L, "race-" + idx, null);
					succeeded.incrementAndGet();
				} catch (LedgerBusinessRuleException ex) {
					assertEquals("INSUFFICIENT_FUNDS", ex.errorCode());
					insufficient.incrementAndGet();
				}
				return null;
			});
		}

		try (ExecutorService pool = Executors.newFixedThreadPool(contenders)) {
			List<Future<Void>> futures = pool.invokeAll(tasks, 45, TimeUnit.SECONDS);
			for (Future<Void> f : futures) {
				f.get();
			}
		}

		assertEquals(10, succeeded.get());
		assertEquals(20, insufficient.get());
		assertEquals(0L, accountService.getAccount(source.id()).balanceMinor());

		long recipientSum = 0L;
		for (Account recipient : recipients) {
			recipientSum += accountService.getAccount(recipient.id()).balanceMinor();
		}
		assertEquals(10_000L, recipientSum);
		assertTrue(invariantRepository.verifyInvariants().balanced());
	}

	@RepeatedTest(3)
	void freezesBusyAccountDuringContinuousTransfersWithoutVersionStarvation() throws Exception {
		Account funding = accountService.createAccount("frz-fund-" + UUID.randomUUID(), "USD", AccountType.SYSTEM_FUNDING, true);
		Account hotSource = accountService.createAccount("frz-hot-" + UUID.randomUUID(), "USD", AccountType.WALLET, false);
		Account dest = accountService.createAccount("frz-dst-" + UUID.randomUUID(), "USD", AccountType.MERCHANT, false);

		transferService.fund(funding.id(), hotSource.id(), "USD", 500_000L, "init-hot", null);

		AtomicBoolean stop = new AtomicBoolean(false);
		AtomicInteger completedBeforeFreeze = new AtomicInteger();
		AtomicInteger rejectedAfterFreeze = new AtomicInteger();
		CountDownLatch warmupDone = new CountDownLatch(1);

		int workers = 4;
		List<Callable<Void>> tasks = new ArrayList<>(workers);
		for (int w = 0; w < workers; w++) {
			final int worker = w;
			tasks.add(() -> {
				int i = 0;
				while (!stop.get() && i < 200) {
					try {
						transferService.transfer(hotSource.id(), dest.id(), "USD", 10L, "hot-" + worker + "-" + i, null);
						if (completedBeforeFreeze.incrementAndGet() >= 12) {
							warmupDone.countDown();
						}
					} catch (LedgerBusinessRuleException ex) {
						assertEquals("ACCOUNT_INACTIVE", ex.errorCode());
						rejectedAfterFreeze.incrementAndGet();
					}
					i++;
				}
				return null;
			});
		}

		try (ExecutorService pool = Executors.newFixedThreadPool(workers)) {
			List<Future<Void>> futures = new ArrayList<>();
			for (Callable<Void> task : tasks) {
				futures.add(pool.submit(task));
			}

			assertTrue(warmupDone.await(15, TimeUnit.SECONDS));

			// Even though version has incremented >= 13 times, statusVersion is still 0 -> freeze succeeds cleanly!
			Account frozen = accountService.updateStatus(hotSource.id(), AccountStatus.FROZEN, 0L);
			assertEquals(AccountStatus.FROZEN, frozen.status());
			assertEquals(1L, frozen.statusVersion());

			// Transfers initiated after freeze MUST be rejected as ACCOUNT_INACTIVE
			LedgerBusinessRuleException postFreezeEx = assertThrows(LedgerBusinessRuleException.class, () ->
					transferService.transfer(hotSource.id(), dest.id(), "USD", 10L, "post-freeze", null));
			assertEquals("ACCOUNT_INACTIVE", postFreezeEx.errorCode());

			stop.set(true);
			for (Future<Void> f : futures) {
				f.get(20, TimeUnit.SECONDS);
			}
		}

		assertTrue(completedBeforeFreeze.get() >= 12);
		assertEquals(500_000L, accountService.getAccount(hotSource.id()).balanceMinor()
				+ accountService.getAccount(dest.id()).balanceMinor());
		assertTrue(invariantRepository.verifyInvariants().balanced());
	}

	@RepeatedTest(10)
	void captureRacingReleaseAllowsExactlyOneWinner() throws Exception {
		Account funding = accountService.createAccount("cr-fund-" + UUID.randomUUID(), "USD", AccountType.SYSTEM_FUNDING, true);
		Account source = accountService.createAccount("cr-src-" + UUID.randomUUID(), "USD", AccountType.WALLET, false);
		Account escrow = accountService.createAccount("cr-esc-" + UUID.randomUUID(), "USD", AccountType.ESCROW, false);
		Account dest = accountService.createAccount("cr-dst-" + UUID.randomUUID(), "USD", AccountType.MERCHANT, false);

		transferService.fund(funding.id(), source.id(), "USD", 5_000L, "init-cr", null);
		Reservation res = reservationService.reserve(
				"cr-key-" + UUID.randomUUID(),
				"saga-cr",
				source.id(),
				escrow.id(),
				dest.id(),
				"USD",
				3_000L,
				Instant.now().plusSeconds(300)
		);

		int captureThreads = 3;
		int releaseThreads = 3;
		CyclicBarrier barrier = new CyclicBarrier(captureThreads + releaseThreads);
		AtomicInteger wins = new AtomicInteger();
		AtomicInteger conflicts = new AtomicInteger();

		List<Callable<Void>> tasks = new ArrayList<>();
		for (int i = 0; i < captureThreads; i++) {
			final int idx = i;
			tasks.add(() -> {
				barrier.await(15, TimeUnit.SECONDS);
				try {
					reservationService.capture(res.id(), "cap-" + idx);
					wins.incrementAndGet();
				} catch (LedgerConflictException ex) {
					assertEquals("RESERVATION_STATE_CONFLICT", ex.errorCode());
					conflicts.incrementAndGet();
				}
				return null;
			});
		}
		for (int i = 0; i < releaseThreads; i++) {
			final int idx = i;
			tasks.add(() -> {
				barrier.await(15, TimeUnit.SECONDS);
				try {
					reservationService.release(res.id(), "rel-" + idx);
					wins.incrementAndGet();
				} catch (LedgerConflictException ex) {
					assertEquals("RESERVATION_STATE_CONFLICT", ex.errorCode());
					conflicts.incrementAndGet();
				}
				return null;
			});
		}

		try (ExecutorService pool = Executors.newFixedThreadPool(captureThreads + releaseThreads)) {
			List<Future<Void>> futures = pool.invokeAll(tasks, 30, TimeUnit.SECONDS);
			for (Future<Void> f : futures) {
				f.get();
			}
		}

		assertEquals(1, wins.get());
		assertEquals(captureThreads + releaseThreads - 1, conflicts.get());
		assertEquals(0L, accountService.getAccount(escrow.id()).balanceMinor());

		Reservation finalRes = reservationService.getReservation(res.id());
		if (finalRes.status() == ReservationStatus.CAPTURED) {
			assertEquals(2_000L, accountService.getAccount(source.id()).balanceMinor());
			assertEquals(3_000L, accountService.getAccount(dest.id()).balanceMinor());
		} else {
			assertEquals(ReservationStatus.RELEASED, finalRes.status());
			assertEquals(5_000L, accountService.getAccount(source.id()).balanceMinor());
			assertEquals(0L, accountService.getAccount(dest.id()).balanceMinor());
		}
		assertTrue(invariantRepository.verifyInvariants().balanced());
	}

	@Test
	void failsFastWith503LockTimeoutWhenRowLockIsHeldTooLong() throws Exception {
		Account funding = accountService.createAccount("lt-fund-" + UUID.randomUUID(), "USD", AccountType.SYSTEM_FUNDING, true);
		Account source = accountService.createAccount("lt-src-" + UUID.randomUUID(), "USD", AccountType.WALLET, false);
		Account dest = accountService.createAccount("lt-dst-" + UUID.randomUUID(), "USD", AccountType.MERCHANT, false);

		transferService.fund(funding.id(), source.id(), "USD", 2_000L, "init-lt", null);

		CountDownLatch lockAcquired = new CountDownLatch(1);
		CountDownLatch releaseLock = new CountDownLatch(1);

		try (ExecutorService pool = Executors.newSingleThreadExecutor()) {
			Future<Void> holder = pool.submit(() -> {
				try (Connection conn = openAppConnection()) {
					conn.setAutoCommit(false);
					try (PreparedStatement ps = conn.prepareStatement("SELECT id FROM accounts WHERE id = ? FOR UPDATE")) {
						ps.setObject(1, source.id());
						try (ResultSet rs = ps.executeQuery()) {
							assertTrue(rs.next());
						}
					}
					lockAcquired.countDown();
					assertTrue(releaseLock.await(15, TimeUnit.SECONDS));
					conn.rollback();
				}
				return null;
			});

			assertTrue(lockAcquired.await(10, TimeUnit.SECONDS));
			try {
				LedgerTransientException ex = assertThrows(LedgerTransientException.class, () ->
						transferService.transfer(source.id(), dest.id(), "USD", 500L, "blocked-lt", null));
				assertEquals("LOCK_TIMEOUT", ex.errorCode());
			} finally {
				releaseLock.countDown();
			}
			holder.get(15, TimeUnit.SECONDS);
		}

		assertEquals(2_000L, accountService.getAccount(source.id()).balanceMinor());
		assertEquals(0L, accountService.getAccount(dest.id()).balanceMinor());
		var report = invariantRepository.verifyInvariants();
		assertEquals(0L, report.mismatchedEscrowBalances());
		assertTrue(report.balanced());
	}

	@Test
	void captureWaitingOnAccountLockPastExpiryIsRejectedUsingClockTimestamp() throws Exception {
		Account funding = accountService.createAccount("clk-fund-" + UUID.randomUUID(), "USD", AccountType.SYSTEM_FUNDING, true);
		Account source = accountService.createAccount("clk-src-" + UUID.randomUUID(), "USD", AccountType.WALLET, false);
		Account escrow = accountService.createAccount("clk-esc-" + UUID.randomUUID(), "USD", AccountType.ESCROW, false);
		Account dest = accountService.createAccount("clk-dst-" + UUID.randomUUID(), "USD", AccountType.MERCHANT, false);

		transferService.fund(funding.id(), source.id(), "USD", 5_000L, "init-clk", null);
		Instant expiresAt = reservationRepository.currentDbTime().plusMillis(350);
		Reservation res = reservationService.reserve(
				"clk-key-" + UUID.randomUUID(),
				"saga-clk",
				source.id(),
				escrow.id(),
				dest.id(),
				"USD",
				1_000L,
				expiresAt
		);

		CountDownLatch destLocked = new CountDownLatch(1);
		CountDownLatch releaseDestLock = new CountDownLatch(1);

		try (ExecutorService pool = Executors.newFixedThreadPool(2)) {
			Future<Void> lockHolder = pool.submit(() -> {
				try (Connection conn = openAppConnection()) {
					conn.setAutoCommit(false);
					try (PreparedStatement ps = conn.prepareStatement("SELECT id FROM accounts WHERE id = ? FOR UPDATE")) {
						ps.setObject(1, dest.id());
						try (ResultSet rs = ps.executeQuery()) {
							assertTrue(rs.next());
						}
					}
					destLocked.countDown();
					assertTrue(releaseDestLock.await(10, TimeUnit.SECONDS));
					conn.rollback();
				}
				return null;
			});

			assertTrue(destLocked.await(10, TimeUnit.SECONDS));

			// Capture transaction begins BEFORE expiresAt and blocks on dest's row lock until after expiresAt.
			Future<LedgerBusinessRuleException> captureFuture = pool.submit(() ->
					assertThrows(LedgerBusinessRuleException.class, () ->
							reservationService.capture(res.id(), "cap-wait-past-expiry")));

			Thread.sleep(550);
			releaseDestLock.countDown();

			LedgerBusinessRuleException ex = captureFuture.get(15, TimeUnit.SECONDS);
			lockHolder.get(15, TimeUnit.SECONDS);
			assertEquals("RESERVATION_EXPIRED", ex.errorCode());
		}

		assertEquals(ReservationStatus.RESERVED, reservationService.getReservation(res.id()).status());
		assertEquals(1_000L, accountService.getAccount(escrow.id()).balanceMinor());
		assertEquals(0L, accountService.getAccount(dest.id()).balanceMinor());

		// After expired capture fails, RELEASE is still allowed
		Reservation released = reservationService.release(res.id(), "rel-after-wait-expiry");
		assertEquals(ReservationStatus.RELEASED, released.status());
		assertEquals(5_000L, accountService.getAccount(source.id()).balanceMinor());
		assertEquals(0L, accountService.getAccount(escrow.id()).balanceMinor());

		var report = invariantRepository.verifyInvariants();
		assertEquals(0L, report.mismatchedEscrowBalances());
		assertTrue(report.balanced());
	}
}
