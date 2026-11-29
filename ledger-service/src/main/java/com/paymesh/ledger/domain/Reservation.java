package com.paymesh.ledger.domain;

import java.time.Instant;
import java.util.UUID;

public record Reservation(
		UUID id,
		String reservationKey,
		String sagaId,
		UUID sourceAccountId,
		UUID escrowAccountId,
		UUID destinationAccountId,
		String currency,
		long amountMinor,
		ReservationStatus status,
		UUID reserveTxId,
		UUID resolutionTxId,
		Instant expiresAt,
		long version,
		Instant createdAt,
		Instant updatedAt
) {
}
