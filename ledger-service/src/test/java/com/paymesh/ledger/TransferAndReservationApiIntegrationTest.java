package com.paymesh.ledger;

import static org.hamcrest.Matchers.hasSize;
import static org.hamcrest.Matchers.is;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.paymesh.contracts.common.IdempotencyHeaders;
import com.paymesh.ledger.domain.Account;
import com.paymesh.ledger.domain.AccountStatus;
import com.paymesh.ledger.domain.AccountType;
import com.paymesh.ledger.domain.JournalTransaction;
import com.paymesh.ledger.domain.Reservation;
import com.paymesh.ledger.domain.ReservationStatus;
import com.paymesh.ledger.repository.LedgerInvariantRepository;
import com.paymesh.ledger.service.AccountService;
import com.paymesh.ledger.service.ReservationService;
import com.paymesh.ledger.service.TransferService;
import java.time.Instant;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;

@AutoConfigureMockMvc
class TransferAndReservationApiIntegrationTest extends AbstractLedgerIntegrationTest {

	@Autowired
	private MockMvc mockMvc;

	@Autowired
	private AccountService accountService;

	@Autowired
	private TransferService transferService;

	@Autowired
	private ReservationService reservationService;

	@Autowired
	private LedgerInvariantRepository invariantRepository;

	@Test
	void executesFundingTransferReversalAndValidatesEdgeCasesOverHttp() throws Exception {
		Account funding = accountService.createAccount("api-fund-" + UUID.randomUUID(), "USD", AccountType.SYSTEM_FUNDING, true);
		Account alice = accountService.createAccount("api-alice-" + UUID.randomUUID(), "USD", AccountType.WALLET, false);
		Account bob = accountService.createAccount("api-bob-" + UUID.randomUUID(), "USD", AccountType.MERCHANT, false);
		Account carol = accountService.createAccount("api-carol-" + UUID.randomUUID(), "USD", AccountType.WALLET, false);
		Account eurWallet = accountService.createAccount("api-eur-" + UUID.randomUUID(), "EUR", AccountType.WALLET, false);
		Account closedWallet = accountService.createAccount("api-closed-" + UUID.randomUUID(), "USD", AccountType.WALLET, false);
		accountService.updateStatus(closedWallet.id(), AccountStatus.CLOSED, 0L);

		// 1. Fund alice 10_000
		mockMvc.perform(post("/api/v1/funding")
						.header(IdempotencyHeaders.HEADER_IDEMPOTENCY_KEY, "api-fund-1-" + UUID.randomUUID())
						.contentType(MediaType.APPLICATION_JSON)
						.content("""
								{
								  "fundingAccountId": "%s",
								  "destinationAccountId": "%s",
								  "currency": "USD",
								  "amountMinor": 10000,
								  "referenceId": "fund-1"
								}
								""".formatted(funding.id(), alice.id())))
				.andExpect(status().isCreated())
				.andExpect(jsonPath("$.txType", is("FUNDING")))
				.andExpect(jsonPath("$.entries", hasSize(2)));

		// 2. Transfer alice -> bob 4_000
		String xferBody = mockMvc.perform(post("/api/v1/transfers")
						.header(IdempotencyHeaders.HEADER_IDEMPOTENCY_KEY, "api-xfer-1-" + UUID.randomUUID())
						.contentType(MediaType.APPLICATION_JSON)
						.content("""
								{
								  "sourceAccountId": "%s",
								  "destinationAccountId": "%s",
								  "currency": "USD",
								  "amountMinor": 4000,
								  "referenceId": "xfer-1"
								}
								""".formatted(alice.id(), bob.id())))
				.andExpect(status().isCreated())
				.andExpect(jsonPath("$.txType", is("TRANSFER")))
				.andReturn()
				.getResponse()
				.getContentAsString();

		UUID xferId = UUID.fromString(xferBody.replaceAll(".*\"transactionId\":\"([^\"]+)\".*", "$1"));

		mockMvc.perform(get("/api/v1/transactions/{id}", xferId))
				.andExpect(status().isOk())
				.andExpect(jsonPath("$.transactionId", is(xferId.toString())))
				.andExpect(jsonPath("$.entries", hasSize(2)));

		// 3. Same source/dest (400), non-positive amount (400), currency mismatch (422), insufficient funds (422)
		mockMvc.perform(post("/api/v1/transfers")
						.header(IdempotencyHeaders.HEADER_IDEMPOTENCY_KEY, "api-bad-same-" + UUID.randomUUID())
						.contentType(MediaType.APPLICATION_JSON)
						.content("""
								{"sourceAccountId":"%s","destinationAccountId":"%s","currency":"USD","amountMinor":100,"referenceId":"bad-same"}
								""".formatted(alice.id(), alice.id())))
				.andExpect(status().isBadRequest())
				.andExpect(jsonPath("$.errorCode", is("SAME_ACCOUNT_TRANSFER")));

		mockMvc.perform(post("/api/v1/transfers")
						.header(IdempotencyHeaders.HEADER_IDEMPOTENCY_KEY, "api-bad-zero-" + UUID.randomUUID())
						.contentType(MediaType.APPLICATION_JSON)
						.content("""
								{"sourceAccountId":"%s","destinationAccountId":"%s","currency":"USD","amountMinor":0,"referenceId":"bad-zero"}
								""".formatted(alice.id(), bob.id())))
				.andExpect(status().isBadRequest());

		mockMvc.perform(post("/api/v1/transfers")
						.header(IdempotencyHeaders.HEADER_IDEMPOTENCY_KEY, "api-bad-ccy-" + UUID.randomUUID())
						.contentType(MediaType.APPLICATION_JSON)
						.content("""
								{"sourceAccountId":"%s","destinationAccountId":"%s","currency":"USD","amountMinor":100,"referenceId":"bad-ccy"}
								""".formatted(alice.id(), eurWallet.id())))
				.andExpect(status().isUnprocessableEntity())
				.andExpect(jsonPath("$.errorCode", is("CURRENCY_MISMATCH")));

		mockMvc.perform(post("/api/v1/transfers")
						.header(IdempotencyHeaders.HEADER_IDEMPOTENCY_KEY, "api-bad-nsf-" + UUID.randomUUID())
						.contentType(MediaType.APPLICATION_JSON)
						.content("""
								{"sourceAccountId":"%s","destinationAccountId":"%s","currency":"USD","amountMinor":6001,"referenceId":"bad-nsf"}
								""".formatted(alice.id(), bob.id())))
				.andExpect(status().isUnprocessableEntity())
				.andExpect(jsonPath("$.errorCode", is("INSUFFICIENT_FUNDS")));

		// 4. SYSTEM_FUNDING rejected on /transfers, CLOSED rejected on /transfers
		mockMvc.perform(post("/api/v1/transfers")
						.header(IdempotencyHeaders.HEADER_IDEMPOTENCY_KEY, "api-bad-sys-" + UUID.randomUUID())
						.contentType(MediaType.APPLICATION_JSON)
						.content("""
								{"sourceAccountId":"%s","destinationAccountId":"%s","currency":"USD","amountMinor":100,"referenceId":"bad-sys"}
								""".formatted(funding.id(), bob.id())))
				.andExpect(status().isUnprocessableEntity())
				.andExpect(jsonPath("$.errorCode", is("INVALID_ACCOUNT_TYPE")));

		mockMvc.perform(post("/api/v1/transfers")
						.header(IdempotencyHeaders.HEADER_IDEMPOTENCY_KEY, "api-bad-closed-" + UUID.randomUUID())
						.contentType(MediaType.APPLICATION_JSON)
						.content("""
								{"sourceAccountId":"%s","destinationAccountId":"%s","currency":"USD","amountMinor":100,"referenceId":"bad-closed"}
								""".formatted(alice.id(), closedWallet.id())))
				.andExpect(status().isUnprocessableEntity())
				.andExpect(jsonPath("$.errorCode", is("ACCOUNT_INACTIVE")));

		// 5. Bob spends 3_500 to Carol -> reversing xferId fails with INSUFFICIENT_FUNDS (Change c)
		transferService.transfer(bob.id(), carol.id(), "USD", 3_500L, "bob-spends", null);

		mockMvc.perform(post("/api/v1/transactions/{id}/reversals", xferId)
						.header(IdempotencyHeaders.HEADER_IDEMPOTENCY_KEY, "api-rev-fail-" + UUID.randomUUID())
						.contentType(MediaType.APPLICATION_JSON)
						.content("""
								{"referenceId":"rev-fail-spent"}
								"""))
				.andExpect(status().isUnprocessableEntity())
				.andExpect(jsonPath("$.errorCode", is("INSUFFICIENT_FUNDS")));

		// Carol returns 3_500 to Bob; freeze Alice and reverse xferId -> succeeds (REVERSAL credits FROZEN account)!
		transferService.transfer(carol.id(), bob.id(), "USD", 3_500L, "carol-returns", null);
		mockMvc.perform(patch("/api/v1/accounts/{id}/status", alice.id())
						.contentType(MediaType.APPLICATION_JSON)
						.content("""
								{"status":"FROZEN","expectedStatusVersion":0}
								"""))
				.andExpect(status().isOk())
				.andExpect(jsonPath("$.status", is("FROZEN")))
				.andExpect(jsonPath("$.statusVersion", is(1)));

		// Stale expectedStatusVersion returns 409 Conflict
		mockMvc.perform(patch("/api/v1/accounts/{id}/status", alice.id())
						.contentType(MediaType.APPLICATION_JSON)
						.content("""
								{"status":"ACTIVE","expectedStatusVersion":0}
								"""))
				.andExpect(status().isConflict())
				.andExpect(jsonPath("$.errorCode", is("STATUS_VERSION_CONFLICT")));

		// Reversal crediting FROZEN alice succeeds; second reversal fails 409 ALREADY_REVERSED
		String revBody = mockMvc.perform(post("/api/v1/transactions/{id}/reversals", xferId)
						.header(IdempotencyHeaders.HEADER_IDEMPOTENCY_KEY, "api-rev-ok-" + UUID.randomUUID())
						.contentType(MediaType.APPLICATION_JSON)
						.content("""
								{"referenceId":"rev-ok-frozen-credit"}
								"""))
				.andExpect(status().isCreated())
				.andExpect(jsonPath("$.reversalOfTransactionId", is(xferId.toString())))
				.andReturn()
				.getResponse()
				.getContentAsString();

		UUID revTxId = UUID.fromString(revBody.replaceAll(".*\"transactionId\":\"([^\"]+)\".*", "$1"));

		mockMvc.perform(post("/api/v1/transactions/{id}/reversals", xferId)
						.header(IdempotencyHeaders.HEADER_IDEMPOTENCY_KEY, "api-rev-dup-" + UUID.randomUUID())
						.contentType(MediaType.APPLICATION_JSON)
						.content("""
								{"referenceId":"rev-dup"}
								"""))
				.andExpect(status().isConflict())
				.andExpect(jsonPath("$.errorCode", is("ALREADY_REVERSED")));

		// Reversing a transaction that would DEBIT FROZEN alice fails 422 ACCOUNT_INACTIVE
		JournalTransaction fundTx = transferService.fund(funding.id(), bob.id(), "USD", 500L, "fund-bob", null);
		assertEquals(500L, fundTx.entries().get(0).amountMinor());
		accountService.updateStatus(bob.id(), AccountStatus.FROZEN, 0L);

		mockMvc.perform(post("/api/v1/transactions/{id}/reversals", fundTx.id())
						.header(IdempotencyHeaders.HEADER_IDEMPOTENCY_KEY, "api-rev-frz-" + UUID.randomUUID())
						.contentType(MediaType.APPLICATION_JSON)
						.content("""
								{"referenceId":"rev-debit-frozen"}
								"""))
				.andExpect(status().isUnprocessableEntity())
				.andExpect(jsonPath("$.errorCode", is("ACCOUNT_INACTIVE")));

		assertEquals(10_000L, accountService.getAccount(alice.id()).balanceMinor());
		assertEquals(revTxId, transferService.getTransaction(revTxId).id());
		assertTrue(invariantRepository.verifyInvariants().balanced());
	}

	@Test
	void enforcesReservationExpiryCaptureReversalAndBalanceOverflowOverHttp() throws Exception {
		Account funding = accountService.createAccount("res-fund-" + UUID.randomUUID(), "USD", AccountType.SYSTEM_FUNDING, true);
		Account source = accountService.createAccount("res-src-" + UUID.randomUUID(), "USD", AccountType.WALLET, false);
		Account escrow = accountService.createAccount("res-esc-" + UUID.randomUUID(), "USD", AccountType.ESCROW, false);
		Account merchant = accountService.createAccount("res-dst-" + UUID.randomUUID(), "USD", AccountType.MERCHANT, false);

		transferService.fund(funding.id(), source.id(), "USD", 5_000L, "fund-res", null);

		// 1. Reserve 1_500 with 200ms TTL, wait until expired in DB time -> CAPTURE fails 422, RELEASE succeeds 200
		Reservation shortLived = reservationService.reserve(
				"short-res-" + UUID.randomUUID(),
				"saga-exp",
				source.id(),
				escrow.id(),
				merchant.id(),
				"USD",
				1_500L,
				Instant.now().plusMillis(200)
		);
		Thread.sleep(350);

		mockMvc.perform(post("/api/v1/reservations/{id}/capture", shortLived.id())
						.header(IdempotencyHeaders.HEADER_IDEMPOTENCY_KEY, "api-cap-exp-" + UUID.randomUUID())
						.contentType(MediaType.APPLICATION_JSON)
						.content("{\"referenceId\":\"cap-after-exp\"}"))
				.andExpect(status().isUnprocessableEntity())
				.andExpect(jsonPath("$.errorCode", is("RESERVATION_EXPIRED")));

		mockMvc.perform(post("/api/v1/reservations/{id}/release", shortLived.id())
						.header(IdempotencyHeaders.HEADER_IDEMPOTENCY_KEY, "api-rel-exp-" + UUID.randomUUID())
						.contentType(MediaType.APPLICATION_JSON)
						.content("{\"referenceId\":\"rel-after-exp\"}"))
				.andExpect(status().isOk())
				.andExpect(jsonPath("$.status", is("RELEASED")));

		// 2. Reserve 2_000 and CAPTURE via HTTP -> reversing CAPTURE is rejected (422), refund is a new TRANSFER
		String resBody = mockMvc.perform(post("/api/v1/reservations")
						.header(IdempotencyHeaders.HEADER_IDEMPOTENCY_KEY, "api-res-cap-" + UUID.randomUUID())
						.contentType(MediaType.APPLICATION_JSON)
						.content("""
								{
								  "reservationKey": "cap-rev-%s",
								  "sagaId": "saga-cap-rev",
								  "sourceAccountId": "%s",
								  "escrowAccountId": "%s",
								  "destinationAccountId": "%s",
								  "currency": "USD",
								  "amountMinor": 2000,
								  "expiresAt": "%s"
								}
								""".formatted(UUID.randomUUID(), source.id(), escrow.id(), merchant.id(),
								Instant.now().plusSeconds(300).toString())))
				.andExpect(status().isCreated())
				.andExpect(jsonPath("$.status", is("RESERVED")))
				.andReturn()
				.getResponse()
				.getContentAsString();

		UUID capResId = UUID.fromString(resBody.replaceAll(".*\"id\":\"([^\"]+)\".*", "$1"));

		String capBody = mockMvc.perform(post("/api/v1/reservations/{id}/capture", capResId)
						.header(IdempotencyHeaders.HEADER_IDEMPOTENCY_KEY, "api-cap-ok-" + UUID.randomUUID()))
				.andExpect(status().isOk())
				.andExpect(jsonPath("$.status", is("CAPTURED")))
				.andReturn()
				.getResponse()
				.getContentAsString();

		UUID captureTxId = UUID.fromString(capBody.replaceAll(".*\"resolutionTxId\":\"([^\"]+)\".*", "$1"));

		mockMvc.perform(post("/api/v1/transactions/{id}/reversals", captureTxId)
						.header(IdempotencyHeaders.HEADER_IDEMPOTENCY_KEY, "api-rev-cap-" + UUID.randomUUID())
						.contentType(MediaType.APPLICATION_JSON)
						.content("{\"referenceId\":\"rev-capture\"}"))
				.andExpect(status().isUnprocessableEntity())
				.andExpect(jsonPath("$.errorCode", is("REVERSAL_NOT_ALLOWED")));

		// Refund a captured payment via a new merchant -> customer TRANSFER
		mockMvc.perform(post("/api/v1/transfers")
						.header(IdempotencyHeaders.HEADER_IDEMPOTENCY_KEY, "api-refund-" + UUID.randomUUID())
						.contentType(MediaType.APPLICATION_JSON)
						.content("""
								{
								  "sourceAccountId": "%s",
								  "destinationAccountId": "%s",
								  "currency": "USD",
								  "amountMinor": 2000,
								  "referenceId": "refund-after-capture"
								}
								""".formatted(merchant.id(), source.id())))
				.andExpect(status().isCreated())
				.andExpect(jsonPath("$.txType", is("TRANSFER")));

		assertEquals(ReservationStatus.CAPTURED, reservationService.getReservation(capResId).status());
		assertEquals(5_000L, accountService.getAccount(source.id()).balanceMinor());
		assertEquals(0L, accountService.getAccount(escrow.id()).balanceMinor());
		assertEquals(0L, accountService.getAccount(merchant.id()).balanceMinor());

		// 3. BIGINT overflow protection
		Account maxFunding = accountService.createAccount("max-fund-" + UUID.randomUUID(), "USD", AccountType.SYSTEM_FUNDING, true);
		Account maxWallet = accountService.createAccount("max-w-" + UUID.randomUUID(), "USD", AccountType.WALLET, false);
		transferService.fund(maxFunding.id(), maxWallet.id(), "USD", Long.MAX_VALUE - 10L, "near-max", null);

		mockMvc.perform(post("/api/v1/funding")
						.header(IdempotencyHeaders.HEADER_IDEMPOTENCY_KEY, "api-overflow-" + UUID.randomUUID())
						.contentType(MediaType.APPLICATION_JSON)
						.content("""
								{
								  "fundingAccountId": "%s",
								  "destinationAccountId": "%s",
								  "currency": "USD",
								  "amountMinor": 100,
								  "referenceId": "overflow-test"
								}
								""".formatted(maxFunding.id(), maxWallet.id())))
				.andExpect(status().isUnprocessableEntity())
				.andExpect(jsonPath("$.errorCode", is("BALANCE_OVERFLOW")));

		var report = invariantRepository.verifyInvariants();
		assertEquals(0L, report.mismatchedEscrowBalances());
		assertTrue(report.balanced());
	}

	@Test
	void enforcesFrozenAndClosedAccountRulesAcrossTransferReserveCaptureAndReleaseEndpoints() throws Exception {
		Account funding = accountService.createAccount("frz-api-fund-" + UUID.randomUUID(), "USD", AccountType.SYSTEM_FUNDING, true);
		Account source = accountService.createAccount("frz-api-src-" + UUID.randomUUID(), "USD", AccountType.WALLET, false);
		Account escrow = accountService.createAccount("frz-api-esc-" + UUID.randomUUID(), "USD", AccountType.ESCROW, false);
		Account merchant = accountService.createAccount("frz-api-dst-" + UUID.randomUUID(), "USD", AccountType.MERCHANT, false);

		transferService.fund(funding.id(), source.id(), "USD", 10_000L, "init-frz-api", null);

		// Create reservation R1 (source -> merchant), then freeze merchant -> CAPTURE fails 422 ACCOUNT_INACTIVE
		String resKey = "frz-key-" + UUID.randomUUID();
		Reservation r1 = reservationService.reserve(
				resKey, "saga-frz", source.id(), escrow.id(), merchant.id(), "USD", 2_000L, Instant.now().plusSeconds(300)
		);

		// Duplicate reservationKey -> 409 RESERVATION_KEY_CONFLICT
		mockMvc.perform(post("/api/v1/reservations")
						.header(IdempotencyHeaders.HEADER_IDEMPOTENCY_KEY, "api-res-dupkey-" + UUID.randomUUID())
						.contentType(MediaType.APPLICATION_JSON)
						.content("""
								{
								  "reservationKey": "%s",
								  "sagaId": "saga-dup",
								  "sourceAccountId": "%s",
								  "escrowAccountId": "%s",
								  "destinationAccountId": "%s",
								  "currency": "USD",
								  "amountMinor": 1000,
								  "expiresAt": "%s"
								}
								""".formatted(resKey, source.id(), escrow.id(), merchant.id(),
								Instant.now().plusSeconds(300).toString())))
				.andExpect(status().isConflict())
				.andExpect(jsonPath("$.errorCode", is("RESERVATION_KEY_CONFLICT")));

		accountService.updateStatus(merchant.id(), AccountStatus.FROZEN, 0L);

		mockMvc.perform(post("/api/v1/reservations/{id}/capture", r1.id())
						.header(IdempotencyHeaders.HEADER_IDEMPOTENCY_KEY, "api-cap-frz-" + UUID.randomUUID()))
				.andExpect(status().isUnprocessableEntity())
				.andExpect(jsonPath("$.errorCode", is("ACCOUNT_INACTIVE")));

		// Transfer & Reserve into FROZEN destination fail 422 ACCOUNT_INACTIVE
		mockMvc.perform(post("/api/v1/transfers")
						.header(IdempotencyHeaders.HEADER_IDEMPOTENCY_KEY, "api-xfer-frz-dst-" + UUID.randomUUID())
						.contentType(MediaType.APPLICATION_JSON)
						.content("""
								{"sourceAccountId":"%s","destinationAccountId":"%s","currency":"USD","amountMinor":100,"referenceId":"t-frz-dst"}
								""".formatted(source.id(), merchant.id())))
				.andExpect(status().isUnprocessableEntity())
				.andExpect(jsonPath("$.errorCode", is("ACCOUNT_INACTIVE")));

		mockMvc.perform(post("/api/v1/reservations")
						.header(IdempotencyHeaders.HEADER_IDEMPOTENCY_KEY, "api-res-frz-dst-" + UUID.randomUUID())
						.contentType(MediaType.APPLICATION_JSON)
						.content("""
								{
								  "reservationKey": "res-frz-dst-%s",
								  "sagaId": "saga-frz-dst",
								  "sourceAccountId": "%s",
								  "escrowAccountId": "%s",
								  "destinationAccountId": "%s",
								  "currency": "USD",
								  "amountMinor": 500,
								  "expiresAt": "%s"
								}
								""".formatted(UUID.randomUUID(), source.id(), escrow.id(), merchant.id(),
								Instant.now().plusSeconds(300).toString())))
				.andExpect(status().isUnprocessableEntity())
				.andExpect(jsonPath("$.errorCode", is("ACCOUNT_INACTIVE")));

		// Freeze source -> Transfer & Reserve from FROZEN source fail 422, but RELEASE of R1 succeeds!
		accountService.updateStatus(source.id(), AccountStatus.FROZEN, 0L);

		mockMvc.perform(post("/api/v1/transfers")
						.header(IdempotencyHeaders.HEADER_IDEMPOTENCY_KEY, "api-xfer-frz-src-" + UUID.randomUUID())
						.contentType(MediaType.APPLICATION_JSON)
						.content("""
								{"sourceAccountId":"%s","destinationAccountId":"%s","currency":"USD","amountMinor":100,"referenceId":"t-frz-src"}
								""".formatted(source.id(), merchant.id())))
				.andExpect(status().isUnprocessableEntity())
				.andExpect(jsonPath("$.errorCode", is("ACCOUNT_INACTIVE")));

		mockMvc.perform(post("/api/v1/reservations/{id}/release", r1.id())
						.header(IdempotencyHeaders.HEADER_IDEMPOTENCY_KEY, "api-rel-frz-src-" + UUID.randomUUID()))
				.andExpect(status().isOk())
				.andExpect(jsonPath("$.status", is("RELEASED")));

		assertEquals(10_000L, accountService.getAccount(source.id()).balanceMinor());
		assertEquals(0L, accountService.getAccount(escrow.id()).balanceMinor());
		var report = invariantRepository.verifyInvariants();
		assertEquals(0L, report.mismatchedEscrowBalances());
		assertTrue(report.balanced());
	}
}
