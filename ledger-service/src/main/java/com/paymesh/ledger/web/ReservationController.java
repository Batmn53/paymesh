package com.paymesh.ledger.web;

import com.paymesh.contracts.common.IdempotencyHeaders;
import com.paymesh.ledger.domain.IdempotencyOperation;
import com.paymesh.ledger.domain.Reservation;
import com.paymesh.ledger.domain.ReservationStatus;
import com.paymesh.ledger.service.IdempotencyService;
import com.paymesh.ledger.service.IdempotencyService.IdempotencyExecution;
import com.paymesh.ledger.service.ReservationService;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Positive;
import jakarta.validation.constraints.Size;
import java.time.Instant;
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
@RequestMapping("/api/v1/reservations")
public class ReservationController {

	private final ReservationService reservationService;
	private final IdempotencyService idempotencyService;

	public ReservationController(ReservationService reservationService, IdempotencyService idempotencyService) {
		this.reservationService = reservationService;
		this.idempotencyService = idempotencyService;
	}

	@PostMapping
	public ResponseEntity<String> reserve(
			@RequestHeader(value = IdempotencyHeaders.HEADER_IDEMPOTENCY_KEY, required = false) String rawIdempotencyKey,
			@RequestHeader(value = IdempotencyHeaders.HEADER_CALLER_ID, required = false) String rawCallerId,
			@Valid @RequestBody CreateReservationRequest request
	) {
		String idempotencyKey = IdempotencyHeaders.validateRequiredKey(rawIdempotencyKey);
		String callerId = IdempotencyHeaders.resolveCallerId(rawCallerId);
		return idempotencyService.execute(
				callerId,
				IdempotencyOperation.CREATE_RESERVATION,
				idempotencyKey,
				"-",
				request,
				() -> {
					Reservation created = reservationService.reserve(
							request.reservationKey(),
							request.sagaId(),
							request.sourceAccountId(),
							request.escrowAccountId(),
							request.destinationAccountId(),
							request.currency(),
							request.amountMinor(),
							request.expiresAt()
					);
					return new IdempotencyExecution<>(
							HttpStatus.CREATED.value(),
							"/api/v1/reservations/" + created.id(),
							ReservationResponse.from(created)
					);
				}
		);
	}

	@GetMapping("/{id}")
	public ResponseEntity<ReservationResponse> getReservation(@PathVariable UUID id) {
		return ResponseEntity.ok(ReservationResponse.from(reservationService.getReservation(id)));
	}

	@PostMapping("/{id}/capture")
	public ResponseEntity<String> capture(
			@PathVariable UUID id,
			@RequestHeader(value = IdempotencyHeaders.HEADER_IDEMPOTENCY_KEY, required = false) String rawIdempotencyKey,
			@RequestHeader(value = IdempotencyHeaders.HEADER_CALLER_ID, required = false) String rawCallerId,
			@RequestBody(required = false) @Valid ResolveReservationRequest request
	) {
		String idempotencyKey = IdempotencyHeaders.validateRequiredKey(rawIdempotencyKey);
		String callerId = IdempotencyHeaders.resolveCallerId(rawCallerId);
		ResolveReservationRequest normalized = request == null ? new ResolveReservationRequest(null) : request;
		return idempotencyService.execute(
				callerId,
				IdempotencyOperation.CAPTURE_RESERVATION,
				idempotencyKey,
				id.toString(),
				normalized,
				() -> new IdempotencyExecution<>(
						HttpStatus.OK.value(),
						null,
						ReservationResponse.from(reservationService.capture(id, normalized.referenceId()))
				)
		);
	}

	@PostMapping("/{id}/release")
	public ResponseEntity<String> release(
			@PathVariable UUID id,
			@RequestHeader(value = IdempotencyHeaders.HEADER_IDEMPOTENCY_KEY, required = false) String rawIdempotencyKey,
			@RequestHeader(value = IdempotencyHeaders.HEADER_CALLER_ID, required = false) String rawCallerId,
			@RequestBody(required = false) @Valid ResolveReservationRequest request
	) {
		String idempotencyKey = IdempotencyHeaders.validateRequiredKey(rawIdempotencyKey);
		String callerId = IdempotencyHeaders.resolveCallerId(rawCallerId);
		ResolveReservationRequest normalized = request == null ? new ResolveReservationRequest(null) : request;
		return idempotencyService.execute(
				callerId,
				IdempotencyOperation.RELEASE_RESERVATION,
				idempotencyKey,
				id.toString(),
				normalized,
				() -> new IdempotencyExecution<>(
						HttpStatus.OK.value(),
						null,
						ReservationResponse.from(reservationService.release(id, normalized.referenceId()))
				)
		);
	}

	public record CreateReservationRequest(
			@NotBlank @Size(max = 128) String reservationKey,
			@NotBlank @Size(max = 128) String sagaId,
			@NotNull UUID sourceAccountId,
			@NotNull UUID escrowAccountId,
			@NotNull UUID destinationAccountId,
			@NotBlank @Pattern(regexp = "^[A-Z]{3}$", message = "currency must be 3 uppercase letters") String currency,
			@Positive(message = "amountMinor must be positive") long amountMinor,
			@NotNull Instant expiresAt
	) {
	}

	public record ResolveReservationRequest(
			@Size(max = 128) String referenceId
	) {
	}

	public record ReservationResponse(
			UUID id,
			String reservationKey,
			String sagaId,
			UUID sourceAccountId,
			UUID escrowAccountId,
			UUID destinationAccountId,
			String currency,
			long amountMinor,
			ReservationStatus status,
			UUID reserveTxId,
			UUID resolutionTxId,
			Instant expiresAt,
			long version,
			Instant createdAt,
			Instant updatedAt
	) {
		static ReservationResponse from(Reservation r) {
			return new ReservationResponse(
					r.id(),
					r.reservationKey(),
					r.sagaId(),
					r.sourceAccountId(),
					r.escrowAccountId(),
					r.destinationAccountId(),
					r.currency(),
					r.amountMinor(),
					r.status(),
					r.reserveTxId(),
					r.resolutionTxId(),
					r.expiresAt(),
					r.version(),
					r.createdAt(),
					r.updatedAt()
			);
		}
	}
}
