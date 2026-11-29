package com.paymesh.ledger.domain;

import java.time.Instant;

/**
 * Authoritative PostgreSQL idempotency record committed alongside the ledger mutation or deterministic rejection.
 */
public record IdempotencyRecord(
		String callerId,
		IdempotencyOperation operation,
		String idempotencyKey,
		String requestHash,
		int responseStatus,
		String locationHeader,
		String responseBody,
		Instant createdAt,
		Instant expiresAt
) {
}
