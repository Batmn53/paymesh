package com.paymesh.ledger.domain;

public record LedgerIntegrityReport(
		long unbalancedTransactions,
		long mismatchedAccountBalances,
		long globalBalanceSumMinor,
		long totalDebitMinor,
		long totalCreditMinor,
		boolean balanced
) {
}

