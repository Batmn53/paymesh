package com.paymesh.ledger.web;

import com.paymesh.ledger.domain.Reservation;
import com.paymesh.ledger.domain.ReservationStatus;
import com.paymesh.ledger.service.ReservationService;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Positive;
import jakarta.validation.constraints.Size;
import java.net.URI;
import java.time.Instant;
import java.util.UUID;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/v1/reservations")
public class ReservationController {

	private final ReservationService reservationService;

	public ReservationController(ReservationService reservationService) {
		this.reservationService = reservationService;
	}

	@PostMapping
	public ResponseEntity<ReservationResponse> reserve(@Valid @RequestBody CreateReservationRequest request) {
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
		return ResponseEntity
				.created(URI.create("/api/v1/reservations/" + created.id()))
				.body(ReservationResponse.from(created));
	}

	@GetMapping("/{id}")
	public ResponseEntity<ReservationResponse> getReservation(@PathVariable UUID id) {
		return ResponseEntity.ok(ReservationResponse.from(reservationService.getReservation(id)));
	}

	@PostMapping("/{id}/capture")
	public ResponseEntity<ReservationResponse> capture(
			@PathVariable UUID id,
			@RequestBody(required = false) @Valid ResolveReservationRequest request
	) {
		String ref = request == null ? null : request.referenceId();
		return ResponseEntity.ok(ReservationResponse.from(reservationService.capture(id, ref)));
	}

	@PostMapping("/{id}/release")
	public ResponseEntity<ReservationResponse> release(
			@PathVariable UUID id,
			@RequestBody(required = false) @Valid ResolveReservationRequest request
	) {
		String ref = request == null ? null : request.referenceId();
		return ResponseEntity.ok(ReservationResponse.from(reservationService.release(id, ref)));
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
