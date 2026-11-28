package com.paymesh.contracts.common;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;

import java.util.UUID;
import org.junit.jupiter.api.Test;

class CorrelationIdsTest {

	@Test
	void keepsValidTrimmedCorrelationId() {
		assertEquals("req-123_abc:xyz.1", CorrelationIds.normalizeOrGenerate("  req-123_abc:xyz.1  "));
	}

	@Test
	void generatesUuidWhenNullBlankTooLongOrUnsafe() {
		assertDoesNotThrow(() -> UUID.fromString(CorrelationIds.normalizeOrGenerate(null)));
		assertDoesNotThrow(() -> UUID.fromString(CorrelationIds.normalizeOrGenerate("   ")));
		assertDoesNotThrow(() -> UUID.fromString(CorrelationIds.normalizeOrGenerate("bad\nlog-injection")));
		assertDoesNotThrow(() -> UUID.fromString(CorrelationIds.normalizeOrGenerate("bad space")));
		assertDoesNotThrow(() -> UUID.fromString(CorrelationIds.normalizeOrGenerate("a".repeat(129))));
		assertNotEquals("bad\nlog-injection", CorrelationIds.normalizeOrGenerate("bad\nlog-injection"));
	}
}

