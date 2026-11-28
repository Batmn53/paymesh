package com.paymesh.contracts.common;

import java.util.UUID;
import java.util.regex.Pattern;

/**
 * Shared HTTP header, SLF4J MDC key, and sanitization helpers for request correlation IDs.
 */
public final class CorrelationIds {

	public static final String HEADER_CORRELATION_ID = "X-Correlation-Id";
	public static final String MDC_CORRELATION_ID = "correlationId";

	private static final int MAX_LENGTH = 128;
	private static final Pattern SAFE_PATTERN = Pattern.compile("^[A-Za-z0-9._:-]+$");

	private CorrelationIds() {
	}

	/**
	 * Returns a trimmed correlation ID when present and safe for logs/headers,
	 * otherwise generates a fresh UUID string.
	 */
	public static String normalizeOrGenerate(String raw) {
		if (raw == null) {
			return UUID.randomUUID().toString();
		}
		String trimmed = raw.trim();
		if (trimmed.isEmpty() || trimmed.length() > MAX_LENGTH || !SAFE_PATTERN.matcher(trimmed).matches()) {
			return UUID.randomUUID().toString();
		}
		return trimmed;
	}
}

