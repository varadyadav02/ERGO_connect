package com.ergo.connect;

import java.io.IOException;
import java.util.Set;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.web.filter.OncePerRequestFilter;
import org.springframework.web.servlet.HandlerMapping;

/**
 * Test-only (deep test plan T7): "every write is audited" (CLAUDE.md, SRS §15) checked on every write any test makes.
 * After each write that answered 2xx the audit log must hold at least one new row; if it does not, the request fails
 * with an error naming the endpoint, so the test that made it fails. A new endpoint that forgets its audit row is caught
 * by whichever test first calls it.
 * <p>
 * The exceptions are few and each has a reason: sessions and read markers are not business records; a draft supplier
 * quote is private and every submission is kept whole as an immutable version; and the "save" endpoints record only a
 * real change, so saving the same values again correctly leaves nothing behind.
 */
class UnauditedWriteGuard extends OncePerRequestFilter {

	private static final Set<String> NOT_BUSINESS_RECORDS = Set.of("/api/auth/", "/api/notifications");

	/** METHOD + pattern of saves that record only a change (or a private draft); see the class comment. */
	private static final Set<String> RECORD_ONLY_A_CHANGE = Set.of("PUT /api/quotes/{id}",
			"PUT /api/companies/{companyId}/registration", "PUT /api/companies/{companyId}/financial",
			"PUT /api/companies/{id}/contacts", "PATCH /api/documents/{id}", "PUT /api/quality/ncrs/{id}",
			"PUT /api/quality/deviations/{id}", "PUT /api/rfqs/{id}/internal-notes", "PUT /api/users/{id}/active",
			// found by the T11 demo seed re-saving unchanged records: a changed field is audited one row per field
			// (company profile, shipment), a KAM's changed account list as ACCOUNT_ASSIGNED/REMOVED
			"PUT /api/companies/{id}", "PUT /api/users/{id}/accounts", "PUT /api/ofp/shipments/{shipmentId}",
			// found by the T12 pilot walk: submitting from the RFQ form first re-saves the draft, unchanged when the
			// customer only reopened it (a changed field is audited one row per field)
			"PUT /api/rfqs/{id}");

	private final JdbcTemplate jdbc;

	UnauditedWriteGuard(JdbcTemplate jdbc) {
		this.jdbc = jdbc;
	}

	@Override
	protected boolean shouldNotFilter(HttpServletRequest request) {
		String method = request.getMethod();
		return !request.getRequestURI().startsWith("/api/") || method.equals("GET") || method.equals("HEAD")
				|| method.equals("OPTIONS");
	}

	private long auditRows() {
		Long n = jdbc.queryForObject("SELECT count(*) FROM audit_logs", Long.class);
		return n == null ? -1 : n;
	}

	@Override
	protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
			throws ServletException, IOException {
		long before = auditRows();
		chain.doFilter(request, response);
		if (response.getStatus() / 100 != 2 || !(request.getAttribute(HandlerMapping.BEST_MATCHING_PATTERN_ATTRIBUTE) instanceof String pattern)) {
			return;
		}
		String key = request.getMethod() + " " + pattern;
		if (NOT_BUSINESS_RECORDS.stream().anyMatch(pattern::startsWith) || RECORD_ONLY_A_CHANGE.contains(key)) {
			return;
		}
		if (auditRows() == before) {
			throw new AssertionError("UNAUDITED WRITE: " + key + " answered " + response.getStatus()
					+ " but wrote no audit_logs row. Audit it, or add it to UnauditedWriteGuard with the reason.");
		}
	}

}
