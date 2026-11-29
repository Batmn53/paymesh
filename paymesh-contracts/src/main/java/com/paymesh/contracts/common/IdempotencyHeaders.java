package com.paymesh.contracts.common;

import java.util.regex.Pattern;

/**
 * Shared HTTP header names and token validation helpers for idempotency scoping.
 */
public final class IdempotencyHeaders {

	public static final String HEADER_IDEMPOTENCY_KEY = "Idempotency-Key";
	public static final String HEADER_CALLER_ID = "X-Caller-Id";
	public static final String HEADER_IDEMPOTENCY_REPLAYED = "Idempotency-Replayed";
	public static final String DEFAULT_CALLER_ID = "anonymous";

	private static final int MAX_LENGTH = 128;
	private static final Pattern SAFE_TOKEN_PATTERN = Pattern.compile("^[A-Za-z0-9._:-]+$");

	private IdempotencyHeaders() {
	}

	/**
	 * Validates a required Idempotency-Key header value and returns its trimmed form.
	 */
	public static String validateRequiredKey(String raw) {
		if (raw == null || raw.isBlank()) {
			throw new InvalidHeaderException("MISSING_IDEMPOTENCY_KEY", "Idempotency-Key header is required");
		}
		String trimmed = raw.trim();
		if (trimmed.length() > MAX_LENGTH || !SAFE_TOKEN_PATTERN.matcher(trimmed).matches()) {
			throw new InvalidHeaderException(
					"INVALID_IDEMPOTENCY_KEY",
					"Idempotency-Key must be 1..128 characters matching [A-Za-z0-9._:-]"
			);
		}
		return trimmed;
	}

	/**
	 * Validates an optional Idempotency-Key header value, returning null when absent or blank.
	 */
	public static String validateOptionalKey(String raw) {
		if (raw == null || raw.isBlank()) {
			return null;
		}
		String trimmed = raw.trim();
		if (trimmed.length() > MAX_LENGTH || !SAFE_TOKEN_PATTERN.matcher(trimmed).matches()) {
			throw new InvalidHeaderException(
					"INVALID_IDEMPOTENCY_KEY",
					"Idempotency-Key must be 1..128 characters matching [A-Za-z0-9._:-]"
			);
		}
		return trimmed;
	}

	/**
	 * Resolves and validates X-Caller-Id, falling back to DEFAULT_CALLER_ID when absent or blank.
	 * Note: X-Caller-Id is cooperative client-supplied scoping only, not authentication.
	 */
	public static String resolveCallerId(String raw) {
		if (raw == null || raw.isBlank()) {
			return DEFAULT_CALLER_ID;
		}
		String trimmed = raw.trim();
		if (trimmed.length() > MAX_LENGTH || !SAFE_TOKEN_PATTERN.matcher(trimmed).matches()) {
			throw new InvalidHeaderException(
					"INVALID_CALLER_ID",
					"X-Caller-Id must be 1..128 characters matching [A-Za-z0-9._:-]"
			);
		}
		return trimmed;
	}

	/**
	 * Runtime exception carrying a stable error code when an idempotency header is missing or malformed.
	 */
	public static final class InvalidHeaderException extends RuntimeException {
		private final String errorCode;

		public InvalidHeaderException(String errorCode, String message) {
			super(message);
			this.errorCode = errorCode;
		}

		public String errorCode() {
			return errorCode;
		}
	}
}
