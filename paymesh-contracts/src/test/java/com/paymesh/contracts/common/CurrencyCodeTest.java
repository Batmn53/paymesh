package com.paymesh.contracts.common;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import org.junit.jupiter.api.Test;

class CurrencyCodeTest {

	@Test
	void acceptsUppercaseThreeLetterCode() {
		assertEquals("USD", CurrencyCode.validate(" USD "));
		assertEquals("EUR", CurrencyCode.validate("EUR"));
	}

	@Test
	void rejectsInvalidCodes() {
		assertThrows(IllegalArgumentException.class, () -> CurrencyCode.validate(null));
		assertThrows(IllegalArgumentException.class, () -> CurrencyCode.validate("usd"));
		assertThrows(IllegalArgumentException.class, () -> CurrencyCode.validate("US"));
		assertThrows(IllegalArgumentException.class, () -> CurrencyCode.validate("USDD"));
		assertThrows(IllegalArgumentException.class, () -> CurrencyCode.validate("US1"));
	}
}
