package com.paymesh.ledger.web;

import com.paymesh.contracts.common.CorrelationIds;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import org.slf4j.MDC;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

/**
 * Ensures every HTTP request has a validated correlation ID in both SLF4J MDC and response headers.
 */
@Component
@Order(Ordered.HIGHEST_PRECEDENCE)
public class CorrelationIdFilter extends OncePerRequestFilter {

	@Override
	protected void doFilterInternal(
			HttpServletRequest request,
			HttpServletResponse response,
			FilterChain filterChain
	) throws ServletException, IOException {
		String correlationId = CorrelationIds.normalizeOrGenerate(
				request.getHeader(CorrelationIds.HEADER_CORRELATION_ID)
		);
		MDC.put(CorrelationIds.MDC_CORRELATION_ID, correlationId);
		response.setHeader(CorrelationIds.HEADER_CORRELATION_ID, correlationId);
		try {
			filterChain.doFilter(request, response);
		} finally {
			MDC.remove(CorrelationIds.MDC_CORRELATION_ID);
		}
	}
}

