package com.paymesh.ledger.web;

import com.paymesh.contracts.common.IdempotencyHeaders;
import com.paymesh.ledger.domain.Account;
import com.paymesh.ledger.domain.AccountStatus;
import com.paymesh.ledger.domain.AccountType;
import com.paymesh.ledger.domain.IdempotencyOperation;
import com.paymesh.ledger.service.AccountService;
import com.paymesh.ledger.service.IdempotencyService;
import com.paymesh.ledger.service.IdempotencyService.IdempotencyExecution;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;
import java.net.URI;
import java.time.Instant;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/v1/accounts")
public class AccountController {

	private final AccountService accountService;
	private final IdempotencyService idempotencyService;

	public AccountController(AccountService accountService, IdempotencyService idempotencyService) {
		this.accountService = accountService;
		this.idempotencyService = idempotencyService;
	}

	@PostMapping
	public ResponseEntity<?> createAccount(
			@RequestHeader(value = IdempotencyHeaders.HEADER_IDEMPOTENCY_KEY, required = false) String rawIdempotencyKey,
			@RequestHeader(value = IdempotencyHeaders.HEADER_CALLER_ID, required = false) String rawCallerId,
			@Valid @RequestBody CreateAccountRequest request
	) {
		String idempotencyKey = IdempotencyHeaders.validateOptionalKey(rawIdempotencyKey);
		if (idempotencyKey == null) {
			Account created = accountService.createAccount(
					request.externalId(),
					request.currency(),
					request.accountType(),
					request.allowOverdraft()
			);
			return ResponseEntity
					.created(URI.create("/api/v1/accounts/" + created.id()))
					.body(AccountResponse.from(created));
		}
		String callerId = IdempotencyHeaders.resolveCallerId(rawCallerId);
		return idempotencyService.execute(
				callerId,
				IdempotencyOperation.CREATE_ACCOUNT,
				idempotencyKey,
				"-",
				request,
				() -> {
					Account created = accountService.createAccount(
							request.externalId(),
							request.currency(),
							request.accountType(),
							request.allowOverdraft()
					);
					return new IdempotencyExecution<>(
							HttpStatus.CREATED.value(),
							"/api/v1/accounts/" + created.id(),
							AccountResponse.from(created)
					);
				}
		);
	}

	@GetMapping("/{id}")
	public ResponseEntity<AccountResponse> getAccount(@PathVariable UUID id) {
		return ResponseEntity.ok(AccountResponse.from(accountService.getAccount(id)));
	}

	@PatchMapping("/{id}/status")
	public ResponseEntity<?> updateStatus(
			@PathVariable UUID id,
			@RequestHeader(value = IdempotencyHeaders.HEADER_IDEMPOTENCY_KEY, required = false) String rawIdempotencyKey,
			@RequestHeader(value = IdempotencyHeaders.HEADER_CALLER_ID, required = false) String rawCallerId,
			@Valid @RequestBody UpdateAccountStatusRequest request
	) {
		String idempotencyKey = IdempotencyHeaders.validateOptionalKey(rawIdempotencyKey);
		if (idempotencyKey == null) {
			Account updated = accountService.updateStatus(id, request.status(), request.expectedStatusVersion());
			return ResponseEntity.ok(AccountResponse.from(updated));
		}
		String callerId = IdempotencyHeaders.resolveCallerId(rawCallerId);
		return idempotencyService.execute(
				callerId,
				IdempotencyOperation.UPDATE_ACCOUNT_STATUS,
				idempotencyKey,
				id.toString(),
				request,
				() -> {
					Account updated = accountService.updateStatus(id, request.status(), request.expectedStatusVersion());
					return new IdempotencyExecution<>(
							HttpStatus.OK.value(),
							null,
							AccountResponse.from(updated)
					);
				}
		);
	}

	public record CreateAccountRequest(
			@NotBlank @Size(max = 128) String externalId,
			@NotBlank @Pattern(regexp = "^[A-Z]{3}$", message = "currency must be 3 uppercase letters") String currency,
			@NotNull AccountType accountType,
			Boolean allowOverdraft
	) {
	}

	public record UpdateAccountStatusRequest(
			@NotNull AccountStatus status,
			Long expectedStatusVersion
	) {
	}

	public record AccountResponse(
			UUID id,
			String externalId,
			String currency,
			AccountType accountType,
			AccountStatus status,
			boolean allowOverdraft,
			long balanceMinor,
			long version,
			long statusVersion,
			Instant createdAt,
			Instant updatedAt
	) {
		static AccountResponse from(Account account) {
			return new AccountResponse(
					account.id(),
					account.externalId(),
					account.currency(),
					account.accountType(),
					account.status(),
					account.allowOverdraft(),
					account.balanceMinor(),
					account.version(),
					account.statusVersion(),
					account.createdAt(),
					account.updatedAt()
			);
		}
	}
}
