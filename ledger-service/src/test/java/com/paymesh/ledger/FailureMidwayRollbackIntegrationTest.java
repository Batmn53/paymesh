package com.paymesh.ledger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.Mockito.doThrow;

import com.paymesh.ledger.domain.Account;
import com.paymesh.ledger.domain.AccountType;
import com.paymesh.ledger.repository.JournalRepository;
import com.paymesh.ledger.repository.LedgerInvariantRepository;
import com.paymesh.ledger.service.AccountService;
import com.paymesh.ledger.service.TransferService;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;

class FailureMidwayRollbackIntegrationTest extends AbstractLedgerIntegrationTest {

	@Autowired
	private AccountService accountService;

	@Autowired
	private TransferService transferService;

	@Autowired
	private LedgerInvariantRepository invariantRepository;

	@MockitoSpyBean
	private JournalRepository journalRepository;

	@Test
	void rollsBackAccountBalancesVersionsAndJournalHeaderWhenFailureOccursMidway() throws Exception {
		Account funding = accountService.createAccount("rb-fund-" + UUID.randomUUID(), "USD", AccountType.SYSTEM_FUNDING, true);
		Account alice = accountService.createAccount("rb-alice-" + UUID.randomUUID(), "USD", AccountType.WALLET, false);
		Account bob = accountService.createAccount("rb-bob-" + UUID.randomUUID(), "USD", AccountType.MERCHANT, false);

		transferService.fund(funding.id(), alice.id(), "USD", 5_000L, "init-rb", null);
		Account aliceBefore = accountService.getAccount(alice.id());
		Account bobBefore = accountService.getAccount(bob.id());

		// Simulate mid-transaction crash AFTER balance updates and journal_transactions insert,
		// inside insertEntries(), using test-only MockitoSpyBean (zero production fault-injection hooks).
		doThrow(new IllegalStateException("simulated mid-tx failure"))
				.when(journalRepository)
				.insertEntries(anyList());

		assertThrows(IllegalStateException.class, () ->
				transferService.transfer(alice.id(), bob.id(), "USD", 1_500L, "midway-fail-ref", null));

		Account aliceAfter = accountService.getAccount(alice.id());
		Account bobAfter = accountService.getAccount(bob.id());
		assertEquals(aliceBefore.balanceMinor(), aliceAfter.balanceMinor());
		assertEquals(aliceBefore.version(), aliceAfter.version());
		assertEquals(bobBefore.balanceMinor(), bobAfter.balanceMinor());
		assertEquals(bobBefore.version(), bobAfter.version());

		try (Connection conn = openAppConnection();
				PreparedStatement ps = conn.prepareStatement(
						"SELECT COUNT(*) FROM journal_transactions WHERE reference_id = 'midway-fail-ref'")) {
			try (ResultSet rs = ps.executeQuery()) {
				rs.next();
				assertEquals(0, rs.getInt(1));
			}
		}

		assertTrue(invariantRepository.verifyInvariants().balanced());
	}
}
