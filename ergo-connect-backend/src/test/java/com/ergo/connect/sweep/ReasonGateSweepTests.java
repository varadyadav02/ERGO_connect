package com.ergo.connect.sweep;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;

import com.ergo.connect.TestUsers.Login;

/**
 * Deep test plan T5, reasons: every action that needs a reason is tried with no reason, an empty one, spaces, an
 * invisible-only one (no-break space, zero-width space, tab and line breaks) and one character over the limit. Each
 * must be refused with 4xx and leave nothing behind: not one audit row, and the record's own status unchanged. A real
 * reason then works, so the action was reachable and the refusals were about the reason.
 */
class ReasonGateSweepTests extends WorldSupport {

	private static final Map<String, String> BAD_REASONS = new LinkedHashMap<>();

	static {
		BAD_REASONS.put("missing", "{}");
		BAD_REASONS.put("null", "{\"comment\": null}");
		BAD_REASONS.put("empty", "{\"comment\": \"\"}");
		BAD_REASONS.put("spaces", "{\"comment\": \"     \"}");
		BAD_REASONS.put("no-break space", "{\"comment\": \"\\u00a0\\u00a0\"}");
		BAD_REASONS.put("zero-width", "{\"comment\": \"\\u200b\\u200b\\u2060\"}");
		BAD_REASONS.put("tabs and breaks", "{\"comment\": \"\\t\\n\\r \\t\"}");
		BAD_REASONS.put("one over the limit", "{\"comment\": \"" + "x".repeat(2001) + "\"}");
	}

	private long audits() {
		return jdbc.queryForObject("SELECT count(*) FROM audit_logs", Long.class);
	}

	/** Tries every bad reason against one action; returns the problems found, then proves a real reason works. */
	private List<String> gate(String name, String url, long record, Login who, String statusSql, String goodBody)
			throws Exception {
		List<String> problems = new ArrayList<>();
		String before = jdbc.queryForObject(statusSql, String.class, record);
		for (var bad : BAD_REASONS.entrySet()) {
			long auditsBefore = audits();
			int status = send(post(url, record), who, bad.getValue());
			if (status < 400 || status >= 500) {
				problems.add(name + " with a " + bad.getKey() + " reason answered " + status + " instead of 4xx");
			}
			if (audits() != auditsBefore) {
				problems.add(name + " with a " + bad.getKey() + " reason wrote an audit row");
			}
			String after = jdbc.queryForObject(statusSql, String.class, record);
			if (!before.equals(after)) {
				problems.add(name + " with a " + bad.getKey() + " reason changed the status " + before + " -> " + after);
			}
		}
		int good = send(post(url, record), who, goodBody);
		if (good != 200) {
			problems.add(name + " with a real reason answered " + good + " (the refusals above prove nothing)");
		}
		else if (before.equals(jdbc.queryForObject(statusSql, String.class, record))) {
			problems.add(name + " with a real reason succeeded but changed no status");
		}
		return problems;
	}

	@Test
	void everyActionThatNeedsAReasonRefusesAnEmptyOne() throws Exception {
		World w = world();
		List<String> problems = new ArrayList<>();
		String good = "{\"comment\": \"A proper reason\"}";

		// ERGO cancels an RFQ that no supplier has answered (a customer may only cancel before review)
		long cancelling = reviewedRfq(buyer, "CANCEL-" + w.partNumber());
		problems.addAll(gate("RFQ cancel", "/api/rfqs/{id}/cancel", cancelling, ergoRfq,
				"SELECT status FROM rfqs WHERE rfq_id = ?", good));

		// ERGO closes an RFQ that went to suppliers
		long closing = reviewedRfq(buyer, "CLOSE-" + w.partNumber());
		distribute(closing, supplierX, parts(closing));
		submitQuote(quoteOf(sellerX, closing, "CLOSE-" + w.partNumber()), sellerX, "90");
		problems.addAll(gate("RFQ close", "/api/rfqs/{id}/close", closing, ergoRfq,
				"SELECT status FROM rfqs WHERE rfq_id = ?", good));

		// ERGO puts a running order on hold
		problems.addAll(gate("Order hold", "/api/ofp/orders/{id}/hold", w.order(), ergoOfp,
				"SELECT current_status FROM orders WHERE order_id = ?", good));

		assertThat(problems).as("reason gates that let something through").isEmpty();
	}

	@Test
	void companyRejectAndRequestInfoRefuseAnInvisibleComment() throws Exception {
		List<String> problems = new ArrayList<>();
		String good = "{\"comment\": \"A proper reason\"}";
		for (String action : new String[] { "reject", "request-info" }) {
			long pending = users.company("CUSTOMER");
			jdbc.update("UPDATE companies SET status = 'PENDING_APPROVAL' WHERE company_id = ?", pending);
			problems.addAll(gate("Company " + action, "/api/companies/{id}/" + action, pending, ergoMgmt,
					"SELECT status FROM companies WHERE company_id = ?", good));
		}
		assertThat(problems).as("company reason gates that let something through").isEmpty();
	}

}
