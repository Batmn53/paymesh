package com.paymesh.ledger.domain;

import java.time.Instant;
import java.util.UUID;

public record JournalEntry(
		UUID id,
		UUID transactionId,
		UUID accountId,
		String currency,
		EntryDirection direction,
		long amountMinor,
		Instant createdAt
) {
}
