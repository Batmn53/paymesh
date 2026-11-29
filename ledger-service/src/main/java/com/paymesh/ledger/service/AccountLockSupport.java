package com.paymesh.ledger.service;

import com.paymesh.ledger.domain.Account;
import com.paymesh.ledger.domain.AccountStatus;
import com.paymesh.ledger.domain.LedgerExceptions.LedgerBusinessRuleException;
import com.paymesh.ledger.domain.LedgerExceptions.LedgerNotFoundException;
import com.paymesh.ledger.repository.AccountRepository;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import org.springframework.stereotype.Component;

@Component
final class AccountLockSupport {

	private final AccountRepository accountRepository;

	AccountLockSupport(AccountRepository accountRepository) {
		this.accountRepository = accountRepository;
	}

	Map<UUID, Account> lockAll(Collection<UUID> accountIds) {
		Set<UUID> distinct = new LinkedHashSet<>(accountIds);
		List<Account> locked = accountRepository.lockByIdsOrdered(distinct);
		Map<UUID, Account> byId = new LinkedHashMap<>(locked.size());
		for (Account account : locked) {
			byId.put(account.id(), account);
		}
		for (UUID expectedId : distinct) {
			if (!byId.containsKey(expectedId)) {
				throw new LedgerNotFoundException("ACCOUNT_NOT_FOUND", "Account not found: " + expectedId);
			}
		}
		return byId;
	}

	static void requireActive(Account account) {
		if (account.status() != AccountStatus.ACTIVE) {
			throw new LedgerBusinessRuleException(
					"ACCOUNT_INACTIVE",
					"Account " + account.id() + " is " + account.status() + " and cannot participate in this operation"
			);
		}
	}

	static void requireNotClosed(Account account) {
		if (account.status() == AccountStatus.CLOSED) {
			throw new LedgerBusinessRuleException(
					"ACCOUNT_INACTIVE",
					"Account " + account.id() + " is CLOSED and cannot participate in any ledger entry"
			);
		}
	}

	static void requireCurrency(Account account, String expectedCurrency) {
		if (!account.currency().equals(expectedCurrency)) {
			throw new LedgerBusinessRuleException(
					"CURRENCY_MISMATCH",
					"Account " + account.id() + " has currency " + account.currency() + ", expected " + expectedCurrency
			);
		}
	}

	static void requireSufficientFunds(Account account, long debitMinor) {
		if (!account.allowOverdraft() && account.balanceMinor() < debitMinor) {
			throw new LedgerBusinessRuleException(
					"INSUFFICIENT_FUNDS",
					"Insufficient funds in account " + account.id() + ": balance=" + account.balanceMinor()
							+ ", required=" + debitMinor
			);
		}
	}

	static long safeAdd(long balanceMinor, long deltaMinor, UUID accountId) {
		try {
			return Math.addExact(balanceMinor, deltaMinor);
		} catch (ArithmeticException ex) {
			throw new LedgerBusinessRuleException(
					"BALANCE_OVERFLOW",
					"Monetary balance overflow for account " + accountId,
					ex
			);
		}
	}

	static long safeSubtract(long balanceMinor, long amountMinor, UUID accountId) {
		try {
			return Math.subtractExact(balanceMinor, amountMinor);
		} catch (ArithmeticException ex) {
			throw new LedgerBusinessRuleException(
					"BALANCE_OVERFLOW",
					"Monetary balance underflow/overflow for account " + accountId,
					ex
			);
		}
	}
}
