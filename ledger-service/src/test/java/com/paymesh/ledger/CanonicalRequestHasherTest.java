package com.paymesh.ledger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;

import com.paymesh.ledger.domain.IdempotencyOperation;
import com.paymesh.ledger.service.CanonicalRequestHasher;
import com.paymesh.ledger.web.ReservationController.CreateReservationRequest;
import com.paymesh.ledger.web.ReservationController.ResolveReservationRequest;
import com.paymesh.ledger.web.TransferController.TransferRequest;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;

class CanonicalRequestHasherTest {

	private final CanonicalRequestHasher hasher = new CanonicalRequestHasher();

	@Test
	void hashesIdenticallyRegardlessOfMapKeyOrderOrNormalizedInstant() {
		UUID src = UUID.randomUUID();
		UUID dst = UUID.randomUUID();

		Map<String, Object> firstOrder = new LinkedHashMap<>();
		firstOrder.put("sourceAccountId", src.toString());
		firstOrder.put("destinationAccountId", dst.toString());
		firstOrder.put("currency", "USD");
		firstOrder.put("amountMinor", 1500L);
		firstOrder.put("referenceId", "ref-1");
		firstOrder.put("description", null);

		Map<String, Object> reversedOrder = new LinkedHashMap<>();
		reversedOrder.put("description", null);
		reversedOrder.put("referenceId", "ref-1");
		reversedOrder.put("amountMinor", 1500L);
		reversedOrder.put("currency", "USD");
		reversedOrder.put("destinationAccountId", dst.toString());
		reversedOrder.put("sourceAccountId", src.toString());

		TransferRequest dto = new TransferRequest(src, dst, "USD", 1500L, "ref-1", null);

		String h1 = hasher.hash(IdempotencyOperation.TRANSFER, null, firstOrder);
		String h2 = hasher.hash(IdempotencyOperation.TRANSFER, "-", reversedOrder);
		String h3 = hasher.hash(IdempotencyOperation.TRANSFER, "", dto);

		assertEquals(64, h1.length());
		assertEquals(h1, h2);
		assertEquals(h1, h3);

		Instant t1 = Instant.parse("2026-11-29T10:00:00Z");
		Instant t2 = Instant.parse("2026-11-29T10:00:00.000Z");
		UUID esc = UUID.randomUUID();
		CreateReservationRequest r1 = new CreateReservationRequest("k1", "s1", src, esc, dst, "USD", 500L, t1);
		CreateReservationRequest r2 = new CreateReservationRequest("k1", "s1", src, esc, dst, "USD", 500L, t2);
		assertEquals(
				hasher.hash(IdempotencyOperation.CREATE_RESERVATION, null, r1),
				hasher.hash(IdempotencyOperation.CREATE_RESERVATION, null, r2)
		);

		assertEquals(
				hasher.hash(IdempotencyOperation.CAPTURE_RESERVATION, esc.toString(), new ResolveReservationRequest(null)),
				hasher.hash(IdempotencyOperation.CAPTURE_RESERVATION, esc.toString(), new ResolveReservationRequest(null))
		);
	}

	@Test
	void detectsChangesInPayloadOperationAndPathTarget() {
		UUID src = UUID.randomUUID();
		UUID dst = UUID.randomUUID();
		UUID otherDst = UUID.randomUUID();

		TransferRequest base = new TransferRequest(src, dst, "USD", 1500L, "ref-1", "pay");
		TransferRequest diffAmount = new TransferRequest(src, dst, "USD", 1501L, "ref-1", "pay");
		TransferRequest diffDest = new TransferRequest(src, otherDst, "USD", 1500L, "ref-1", "pay");
		TransferRequest diffCurrency = new TransferRequest(src, dst, "EUR", 1500L, "ref-1", "pay");

		String baseHash = hasher.hash(IdempotencyOperation.TRANSFER, "-", base);
		assertNotEquals(baseHash, hasher.hash(IdempotencyOperation.TRANSFER, "-", diffAmount));
		assertNotEquals(baseHash, hasher.hash(IdempotencyOperation.TRANSFER, "-", diffDest));
		assertNotEquals(baseHash, hasher.hash(IdempotencyOperation.TRANSFER, "-", diffCurrency));
		assertNotEquals(baseHash, hasher.hash(IdempotencyOperation.FUND_ACCOUNT, "-", base));
		assertNotEquals(baseHash, hasher.hash(IdempotencyOperation.TRANSFER, src.toString(), base));
	}
}
