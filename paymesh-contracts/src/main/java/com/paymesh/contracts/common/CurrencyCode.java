package com.paymesh.contracts.common;

import java.util.regex.Pattern;

/**
 * Validator for ISO-4217 3-letter uppercase currency codes.
 */
public final class CurrencyCode {

	private static final Pattern ISO_CURRENCY_PATTERN = Pattern.compile("^[A-Z]{3}$");

	private CurrencyCode() {
	}

	public static String validate(String raw) {
		if (raw == null) {
			throw new IllegalArgumentException("Currency must not be null");
		}
		String trimmed = raw.trim();
		if (!ISO_CURRENCY_PATTERN.matcher(trimmed).matches()) {
			throw new IllegalArgumentException("Currency must be a 3-letter uppercase ISO code, got: " + raw);
		}
		return trimmed;
	}
}

