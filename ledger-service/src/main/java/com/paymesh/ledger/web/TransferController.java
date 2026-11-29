package com.paymesh.ledger.web;

import com.paymesh.contracts.common.IdempotencyHeaders;
import com.paymesh.ledger.domain.EntryDirection;
import com.paymesh.ledger.domain.IdempotencyOperation;
import com.paymesh.ledger.domain.JournalEntry;
import com.paymesh.ledger.domain.JournalTransaction;
import com.paymesh.ledger.domain.TransactionType;
import com.paymesh.ledger.service.IdempotencyService;
import com.paymesh.ledger.service.IdempotencyService.IdempotencyExecution;
import com.paymesh.ledger.service.TransferService;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Positive;
import jakarta.validation.constraints.Size;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/v1")
public class TransferController {

	private final TransferService transferService;
	private final IdempotencyService idempotencyService;

	public TransferController(TransferService transferService, IdempotencyService idempotencyService) {
		this.transferService = transferService;
		this.idempotencyService = idempotencyService;
	}

	@PostMapping("/funding")
	public ResponseEntity<String> fund(
			@RequestHeader(value = IdempotencyHeaders.HEADER_IDEMPOTENCY_KEY, required = false) String rawIdempotencyKey,
			@RequestHeader(value = IdempotencyHeaders.HEADER_CALLER_ID, required = false) String rawCallerId,
			@Valid @RequestBody FundingRequest request
	) {
		String idempotencyKey = IdempotencyHeaders.validateRequiredKey(rawIdempotencyKey);
		String callerId = IdempotencyHeaders.resolveCallerId(rawCallerId);
		return idempotencyService.execute(
				callerId,
				IdempotencyOperation.FUND_ACCOUNT,
				idempotencyKey,
				"-",
				request,
				() -> {
					JournalTransaction tx = transferService.fund(
							request.fundingAccountId(),
							request.destinationAccountId(),
							request.currency(),
							request.amountMinor(),
							request.referenceId(),
							request.description()
					);
					return new IdempotencyExecution<>(
							HttpStatus.CREATED.value(),
							"/api/v1/transactions/" + tx.id(),
							TransactionResponse.from(tx)
					);
				}
		);
	}

	@PostMapping("/transfers")
	public ResponseEntity<String> transfer(
			@RequestHeader(value = IdempotencyHeaders.HEADER_IDEMPOTENCY_KEY, required = false) String rawIdempotencyKey,
			@RequestHeader(value = IdempotencyHeaders.HEADER_CALLER_ID, required = false) String rawCallerId,
			@Valid @RequestBody TransferRequest request
	) {
		String idempotencyKey = IdempotencyHeaders.validateRequiredKey(rawIdempotencyKey);
		String callerId = IdempotencyHeaders.resolveCallerId(rawCallerId);
		return idempotencyService.execute(
				callerId,
				IdempotencyOperation.TRANSFER,
				idempotencyKey,
				"-",
				request,
				() -> {
					JournalTransaction tx = transferService.transfer(
							request.sourceAccountId(),
							request.destinationAccountId(),
							request.currency(),
							request.amountMinor(),
							request.referenceId(),
							request.description()
					);
					return new IdempotencyExecution<>(
							HttpStatus.CREATED.value(),
							"/api/v1/transactions/" + tx.id(),
							TransactionResponse.from(tx)
					);
				}
		);
	}

	@GetMapping("/transactions/{id}")
	public ResponseEntity<TransactionResponse> getTransaction(@PathVariable UUID id) {
		return ResponseEntity.ok(TransactionResponse.from(transferService.getTransaction(id)));
	}

	@PostMapping("/transactions/{id}/reversals")
	public ResponseEntity<String> reverse(
			@PathVariable UUID id,
			@RequestHeader(value = IdempotencyHeaders.HEADER_IDEMPOTENCY_KEY, required = false) String rawIdempotencyKey,
			@RequestHeader(value = IdempotencyHeaders.HEADER_CALLER_ID, required = false) String rawCallerId,
			@Valid @RequestBody ReversalRequest request
	) {
		String idempotencyKey = IdempotencyHeaders.validateRequiredKey(rawIdempotencyKey);
		String callerId = IdempotencyHeaders.resolveCallerId(rawCallerId);
		return idempotencyService.execute(
				callerId,
				IdempotencyOperation.REVERSE_TRANSACTION,
				idempotencyKey,
				id.toString(),
				request,
				() -> {
					JournalTransaction tx = transferService.reverse(id, request.referenceId(), request.description());
					return new IdempotencyExecution<>(
							HttpStatus.CREATED.value(),
							"/api/v1/transactions/" + tx.id(),
							TransactionResponse.from(tx)
					);
				}
		);
	}

	public record FundingRequest(
			@NotNull UUID fundingAccountId,
			@NotNull UUID destinationAccountId,
			@NotBlank @Pattern(regexp = "^[A-Z]{3}$", message = "currency must be 3 uppercase letters") String currency,
			@Positive(message = "amountMinor must be positive") long amountMinor,
			@NotBlank @Size(max = 128) String referenceId,
			@Size(max = 255) String description
	) {
	}

	public record TransferRequest(
			@NotNull UUID sourceAccountId,
			@NotNull UUID destinationAccountId,
			@NotBlank @Pattern(regexp = "^[A-Z]{3}$", message = "currency must be 3 uppercase letters") String currency,
			@Positive(message = "amountMinor must be positive") long amountMinor,
			@NotBlank @Size(max = 128) String referenceId,
			@Size(max = 255) String description
	) {
	}

	public record ReversalRequest(
			@NotBlank @Size(max = 128) String referenceId,
			@Size(max = 255) String description
	) {
	}

	public record EntryResponse(
			UUID entryId,
			UUID accountId,
			String currency,
			EntryDirection direction,
			long amountMinor
	) {
		static EntryResponse from(JournalEntry entry) {
			return new EntryResponse(
					entry.id(),
					entry.accountId(),
					entry.currency(),
					entry.direction(),
					entry.amountMinor()
			);
		}
	}

	public record TransactionResponse(
			UUID transactionId,
			String currency,
			TransactionType txType,
			String referenceId,
			String description,
			UUID reversalOfTransactionId,
			Instant createdAt,
			List<EntryResponse> entries
	) {
		static TransactionResponse from(JournalTransaction tx) {
			return new TransactionResponse(
					tx.id(),
					tx.currency(),
					tx.txType(),
					tx.referenceId(),
					tx.description(),
					tx.reversalOfTxId(),
					tx.createdAt(),
					tx.entries().stream().map(EntryResponse::from).toList()
			);
		}
	}
}
