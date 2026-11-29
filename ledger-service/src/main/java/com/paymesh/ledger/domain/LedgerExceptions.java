package com.paymesh.ledger.domain;

public final class LedgerExceptions {

	private LedgerExceptions() {
	}

	public abstract static class CodedLedgerException extends RuntimeException {
		private final String errorCode;

		protected CodedLedgerException(String errorCode, String message) {
			super(message);
			this.errorCode = errorCode;
		}

		protected CodedLedgerException(String errorCode, String message, Throwable cause) {
			super(message, cause);
			this.errorCode = errorCode;
		}

		public String errorCode() {
			return errorCode;
		}
	}

	public static final class LedgerValidationException extends CodedLedgerException {
		public LedgerValidationException(String errorCode, String message) {
			super(errorCode, message);
		}
	}

	public static final class LedgerNotFoundException extends CodedLedgerException {
		public LedgerNotFoundException(String errorCode, String message) {
			super(errorCode, message);
		}
	}

	public static final class LedgerConflictException extends CodedLedgerException {
		public LedgerConflictException(String errorCode, String message) {
			super(errorCode, message);
		}

		public LedgerConflictException(String errorCode, String message, Throwable cause) {
			super(errorCode, message, cause);
		}
	}

	public static final class LedgerBusinessRuleException extends CodedLedgerException {
		public LedgerBusinessRuleException(String errorCode, String message) {
			super(errorCode, message);
		}

		public LedgerBusinessRuleException(String errorCode, String message, Throwable cause) {
			super(errorCode, message, cause);
		}
	}

	public static final class LedgerTransientException extends CodedLedgerException {
		public LedgerTransientException(String errorCode, String message, Throwable cause) {
			super(errorCode, message, cause);
		}
	}

	public static final class IdempotencyPayloadMismatchException extends CodedLedgerException {
		public IdempotencyPayloadMismatchException(String message) {
			super("IDEMPOTENCY_PAYLOAD_MISMATCH", message);
		}
	}
}
