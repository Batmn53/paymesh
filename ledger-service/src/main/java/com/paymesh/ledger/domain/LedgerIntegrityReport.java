package com.paymesh.ledger.domain;

import java.math.BigInteger;

public record LedgerIntegrityReport(
		long unbalancedTransactions,
		long mismatchedAccountBalances,
		long mismatchedEscrowBalances,
		BigInteger globalBalanceSumMinor,
		BigInteger totalDebitMinor,
		BigInteger totalCreditMinor,
		boolean balanced
) {
}
