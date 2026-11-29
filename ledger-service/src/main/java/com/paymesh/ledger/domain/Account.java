package com.paymesh.ledger.domain;

import java.time.Instant;
import java.util.UUID;

public record Account(
		UUID id,
		String externalId,
		String currency,
		AccountType accountType,
		AccountStatus status,
		boolean allowOverdraft,
		long balanceMinor,
		long version,
		long statusVersion,
		Instant createdAt,
		Instant updatedAt
) {
}
