package com.paymesh.contracts.common;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.paymesh.contracts.common.IdempotencyHeaders.InvalidHeaderException;
import org.junit.jupiter.api.Test;

class IdempotencyHeadersTest {

	@Test
	void validatesRequiredKeyAndTrimsWhitespace() {
		assertEquals("req-123:abc_45.6", IdempotencyHeaders.validateRequiredKey("  req-123:abc_45.6  "));
		assertEquals("a".repeat(128), IdempotencyHeaders.validateRequiredKey("a".repeat(128)));
	}

	@Test
	void rejectsMissingOrMalformedRequiredKeys() {
		InvalidHeaderException nullEx = assertThrows(InvalidHeaderException.class,
				() -> IdempotencyHeaders.validateRequiredKey(null));
		assertEquals("MISSING_IDEMPOTENCY_KEY", nullEx.errorCode());

		InvalidHeaderException blankEx = assertThrows(InvalidHeaderException.class,
				() -> IdempotencyHeaders.validateRequiredKey("   "));
		assertEquals("MISSING_IDEMPOTENCY_KEY", blankEx.errorCode());

		InvalidHeaderException tooLongEx = assertThrows(InvalidHeaderException.class,
				() -> IdempotencyHeaders.validateRequiredKey("k".repeat(129)));
		assertEquals("INVALID_IDEMPOTENCY_KEY", tooLongEx.errorCode());

		InvalidHeaderException illegalCharEx = assertThrows(InvalidHeaderException.class,
				() -> IdempotencyHeaders.validateRequiredKey("bad key with spaces"));
		assertEquals("INVALID_IDEMPOTENCY_KEY", illegalCharEx.errorCode());
	}

	@Test
	void validatesOptionalKeyAndRejectsMalformedOptionalKey() {
		assertNull(IdempotencyHeaders.validateOptionalKey(null));
		assertNull(IdempotencyHeaders.validateOptionalKey("   "));
		assertEquals("opt-key-1", IdempotencyHeaders.validateOptionalKey(" opt-key-1 "));

		InvalidHeaderException bad = assertThrows(InvalidHeaderException.class,
				() -> IdempotencyHeaders.validateOptionalKey("bad/slash"));
		assertEquals("INVALID_IDEMPOTENCY_KEY", bad.errorCode());
	}

	@Test
	void resolvesCallerIdOrFallsBackToAnonymous() {
		assertEquals(IdempotencyHeaders.DEFAULT_CALLER_ID, IdempotencyHeaders.resolveCallerId(null));
		assertEquals(IdempotencyHeaders.DEFAULT_CALLER_ID, IdempotencyHeaders.resolveCallerId("   "));
		assertEquals("orchestrator-service", IdempotencyHeaders.resolveCallerId(" orchestrator-service "));

		InvalidHeaderException tooLong = assertThrows(InvalidHeaderException.class,
				() -> IdempotencyHeaders.resolveCallerId("c".repeat(129)));
		assertEquals("INVALID_CALLER_ID", tooLong.errorCode());

		InvalidHeaderException badChar = assertThrows(InvalidHeaderException.class,
				() -> IdempotencyHeaders.resolveCallerId("caller$1"));
		assertEquals("INVALID_CALLER_ID", badChar.errorCode());
	}
}
