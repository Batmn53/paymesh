package com.paymesh.ledger;

import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.matchesPattern;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.paymesh.contracts.common.CorrelationIds;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;

@AutoConfigureMockMvc
@ExtendWith(OutputCaptureExtension.class)
class AccountApiAndCorrelationIntegrationTest extends AbstractLedgerIntegrationTest {

	@Autowired
	private MockMvc mockMvc;

	@Test
	void createsReadsRejectsConflictsAndPropagatesCorrelationId(CapturedOutput output) throws Exception {
		String externalId = "wallet-" + UUID.randomUUID();
		String correlationId = "corr-phase1-" + UUID.randomUUID();

		String createResponse = mockMvc.perform(post("/api/v1/accounts")
						.header(CorrelationIds.HEADER_CORRELATION_ID, correlationId)
						.contentType(MediaType.APPLICATION_JSON)
						.content("""
								{
								  "externalId": "%s",
								  "currency": "USD",
								  "accountType": "WALLET"
								}
								""".formatted(externalId)))
				.andExpect(status().isCreated())
				.andExpect(header().string(CorrelationIds.HEADER_CORRELATION_ID, correlationId))
				.andExpect(jsonPath("$.externalId").value(externalId))
				.andExpect(jsonPath("$.currency").value("USD"))
				.andExpect(jsonPath("$.accountType").value("WALLET"))
				.andExpect(jsonPath("$.status").value("ACTIVE"))
				.andExpect(jsonPath("$.allowOverdraft").value(false))
				.andExpect(jsonPath("$.balanceMinor").value(0))
				.andReturn()
				.getResponse()
				.getContentAsString();

		String accountId = createResponse.replaceAll(".*\"id\":\"([^\"]+)\".*", "$1");

		assertTrue(output.getOut().contains("\"correlationId\":\"" + correlationId + "\""),
				"Expected structured console logs to include correlationId " + correlationId);
		assertTrue(output.getOut().contains("\"ecs\":{\"version\""),
				"Expected structured console logs to use ECS JSON format");

		mockMvc.perform(get("/api/v1/accounts/{id}", accountId))
				.andExpect(status().isOk())
				.andExpect(header().string(CorrelationIds.HEADER_CORRELATION_ID,
						matchesPattern("^[0-9a-fA-F-]{36}$")))
				.andExpect(jsonPath("$.id").value(accountId));

		// Duplicate externalId returns 409 Conflict with correlationId in ProblemDetail
		mockMvc.perform(post("/api/v1/accounts")
						.header(CorrelationIds.HEADER_CORRELATION_ID, correlationId)
						.contentType(MediaType.APPLICATION_JSON)
						.content("""
								{
								  "externalId": "%s",
								  "currency": "USD",
								  "accountType": "WALLET"
								}
								""".formatted(externalId)))
				.andExpect(status().isConflict())
				.andExpect(jsonPath("$.correlationId").value(correlationId));

		// ESCROW cannot allow overdraft
		mockMvc.perform(post("/api/v1/accounts")
						.contentType(MediaType.APPLICATION_JSON)
						.content("""
								{
								  "externalId": "escrow-bad-%s",
								  "currency": "USD",
								  "accountType": "ESCROW",
								  "allowOverdraft": true
								}
								""".formatted(UUID.randomUUID())))
				.andExpect(status().isBadRequest())
				.andExpect(jsonPath("$.detail", containsString("ESCROW")));

		// Actuator readiness & invariants endpoint
		mockMvc.perform(get("/actuator/health/readiness"))
				.andExpect(status().isOk())
				.andExpect(jsonPath("$.status").value("UP"));

		mockMvc.perform(get("/api/v1/ledger/invariants"))
				.andExpect(status().isOk())
				.andExpect(jsonPath("$.balanced").value(true));
	}
}
