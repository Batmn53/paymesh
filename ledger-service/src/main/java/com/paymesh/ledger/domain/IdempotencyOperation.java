package com.paymesh.ledger.domain;

/**
 * Operations that participate in authoritative HTTP idempotency tracking.
 */
public enum IdempotencyOperation {
	FUND_ACCOUNT,
	TRANSFER,
	REVERSE_TRANSACTION,
	CREATE_RESERVATION,
	CAPTURE_RESERVATION,
	RELEASE_RESERVATION,
	CREATE_ACCOUNT,
	UPDATE_ACCOUNT_STATUS
}
