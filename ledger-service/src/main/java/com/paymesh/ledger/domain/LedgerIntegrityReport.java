package com.paymesh.ledger.domain;

import java.math.BigInteger;

public record LedgerIntegrityReport(
		long unbalancedTransactions,
		long mismatchedAccountBalances,
		BigInteger globalBalanceSumMinor,
		BigInteger totalDebitMinor,
		BigInteger totalCreditMinor,
		boolean balanced
) {
}
