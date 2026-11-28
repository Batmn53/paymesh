package com.paymesh.ledger.web;

import com.paymesh.ledger.domain.LedgerIntegrityReport;
import com.paymesh.ledger.repository.LedgerInvariantRepository;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/v1/ledger")
public class LedgerInvariantController {

	private final LedgerInvariantRepository ledgerInvariantRepository;

	public LedgerInvariantController(LedgerInvariantRepository ledgerInvariantRepository) {
		this.ledgerInvariantRepository = ledgerInvariantRepository;
	}

	@GetMapping("/invariants")
	public LedgerIntegrityReport verifyInvariants() {
		return ledgerInvariantRepository.verifyInvariants();
	}
}

