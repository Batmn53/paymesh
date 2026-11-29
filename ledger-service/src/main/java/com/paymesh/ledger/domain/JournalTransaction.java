package com.paymesh.ledger.domain;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

public record JournalTransaction(
		UUID id,
		String currency,
		TransactionType txType,
		String referenceId,
		String description,
		UUID reversalOfTxId,
		Instant createdAt,
		List<JournalEntry> entries
) {
}
