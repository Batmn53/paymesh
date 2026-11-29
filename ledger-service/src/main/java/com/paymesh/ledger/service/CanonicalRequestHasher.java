package com.paymesh.ledger.service;

import com.paymesh.ledger.domain.IdempotencyOperation;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.Map;
import org.springframework.stereotype.Component;
import tools.jackson.databind.MapperFeature;
import tools.jackson.databind.SerializationFeature;
import tools.jackson.databind.json.JsonMapper;

/**
 * Produces deterministic SHA-256 request hashes invariant to JSON key order and whitespace.
 */
@Component
public class CanonicalRequestHasher {

	private static final HexFormat HEX = HexFormat.of();

	private final JsonMapper canonicalMapper;

	public CanonicalRequestHasher() {
		this.canonicalMapper = JsonMapper.builder()
				.enable(MapperFeature.SORT_PROPERTIES_ALPHABETICALLY)
				.enable(SerializationFeature.ORDER_MAP_ENTRIES_BY_KEYS)
				.build();
	}

	public String hash(IdempotencyOperation operation, String pathTarget, Object normalizedPayload) {
		String target = (pathTarget == null || pathTarget.isBlank()) ? "-" : pathTarget.trim();
		String bodyJson;
		if (normalizedPayload == null) {
			bodyJson = "{}";
		} else {
			// Round-trip through Map + ORDER_MAP_ENTRIES_BY_KEYS so Java records and Maps yield identical key order
			String initialJson = canonicalMapper.writeValueAsString(normalizedPayload);
			Map<?, ?> asMap = canonicalMapper.readValue(initialJson, Map.class);
			bodyJson = canonicalMapper.writeValueAsString(asMap);
		}
		String canonicalInput = operation.name() + "\n" + target + "\n" + bodyJson;

		try {
			MessageDigest digest = MessageDigest.getInstance("SHA-256");
			return HEX.formatHex(digest.digest(canonicalInput.getBytes(StandardCharsets.UTF_8)));
		} catch (NoSuchAlgorithmException ex) {
			throw new IllegalStateException("SHA-256 algorithm unavailable", ex);
		}
	}
}
