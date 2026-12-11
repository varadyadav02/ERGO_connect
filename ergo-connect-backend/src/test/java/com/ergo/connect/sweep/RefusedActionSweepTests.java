package com.ergo.connect.sweep;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;

import org.junit.jupiter.api.Test;
import org.springframework.http.HttpHeaders;

import com.ergo.connect.TestRfq;
import com.ergo.connect.TestUsers.Login;
import com.jayway.jsonpath.JsonPath;

/**
 * Deep test plan T5, state x action: a record's own answer lists the actions the caller may use now (the buttons). Every
 * other transition endpoint of that module is then called on the same record, as the same person, and must be refused
 * (never 2xx) without a single audit row written. Records are taken to each state through the real endpoints, so a
 * button the screen hides is proven to be refused by the server for RFQs, orders, inspections, NCRs and deviations.
 */
class RefusedActionSweepTests extends WorldSupport {

	/** counts how the refusals were reached: 403/409 got to the rule, 400/422 were stopped by the body first. */
	private final Map<Integer, Integer> answers = new TreeMap<>();

	private int checks;

	private long audits() {
		return jdbc.queryForObject("SELECT count(*) FROM audit_logs", Long.class);
	}

	/** Offered actions for this person on this record, or null if they cannot see it. */
	private Set<String> offered(String path, Login who) throws Exception {
		var response = mvc.perform(get(path).header(HttpHeaders.AUTHORIZATION, who.bearer())).andReturn().getResponse();
		if (response.getStatus() != 200) {
			return null;
		}
		List<String> actions = JsonPath.read(response.getContentAsString(), "$.actions");
		return Set.copyOf(actions);
	}

	/** Every verb not offered must be refused with no audit row. */
	private void sweep(String label, String base, long id, Map<String, String> verbs, Map<String, Login> people,
			List<String> problems) throws Exception {
		String path = base + "/" + id;
		for (var person : people.entrySet()) {
			Set<String> offered = offered(path, person.getValue());
			if (offered == null) {
				continue;
			}
			for (var verb : verbs.entrySet()) {
				if (offered.contains(verb.getValue())) {
					continue;
				}
				long before = audits();
				int status = send(post(path + "/" + verb.getKey()), person.getValue(), "{}");
				checks++;
				answers.merge(status, 1, Integer::sum);
				String what = label + " as " + person.getKey() + ", " + verb.getKey() + " (not offered)";
				if (status / 100 == 2) {
					problems.add(what + " answered " + status);
				}
				else if (status >= 500) {
					problems.add(what + " answered " + status + " (a server error, not a refusal)");
				}
				if (audits() != before) {
					problems.add(what + " wrote an audit row");
				}
			}
		}
	}

	private static Map<String, String> verbs(String... pairs) {
		Map<String, String> m = new LinkedHashMap<>();
		for (int i = 0; i < pairs.length; i += 2) {
			m.put(pairs[i], pairs[i + 1]);
		}
		return m;
	}

	@Test
	void everyActionTheScreenHidesIsRefusedByTheServer() throws Exception {
		World w = world();
		List<String> problems = new ArrayList<>();
		Map<String, Login> rfqPeople = new LinkedHashMap<>();
		rfqPeople.put("Management", ergoMgmt);
		rfqPeople.put("ERGO RFQ", ergoRfq);
		rfqPeople.put("customer", buyer);

		// ---- RFQ in every state it can reach
		Map<String, String> rfqVerbs = verbs("submit", "SUBMIT", "start-review", "START_REVIEW", "request-clarification",
				"REQUEST_CLARIFICATION", "close", "CLOSE", "cancel", "CANCEL");
		String n = w.partNumber();
		String form = TestRfq.form(inr, "ST-DRAFT-" + n);
		long draft = TestRfq.create(mvc, buyer, form);
		sweep("RFQ draft", "/api/rfqs", draft, rfqVerbs, rfqPeople, problems);
		long submitted = TestRfq.create(mvc, buyer, TestRfq.form(inr, "ST-SUB-" + n));
		call(post("/api/rfqs/{id}/submit", submitted), buyer, "{}").andExpect(status().isOk());
		sweep("RFQ submitted", "/api/rfqs", submitted, rfqVerbs, rfqPeople, problems);
		long review = reviewedRfq(buyer, "ST-REV-" + n);
		sweep("RFQ under review", "/api/rfqs", review, rfqVerbs, rfqPeople, problems);
		long sent = reviewedRfq(buyer, "ST-SENT-" + n);
		distribute(sent, supplierX, parts(sent));
		sweep("RFQ sent to suppliers", "/api/rfqs", sent, rfqVerbs, rfqPeople, problems);
		long closed = reviewedRfq(buyer, "ST-CLOSED-" + n);
		distribute(closed, supplierX, parts(closed));
		submitQuote(quoteOf(sellerX, closed, "ST-CLOSED-" + n), sellerX, "90");
		sweep("RFQ with quotes", "/api/rfqs", closed, rfqVerbs, rfqPeople, problems);
		call(post("/api/rfqs/{id}/close", closed), ergoRfq, "{\"comment\": \"done\"}").andExpect(status().isOk());
		sweep("RFQ closed", "/api/rfqs", closed, rfqVerbs, rfqPeople, problems);
		long cancelled = reviewedRfq(buyer, "ST-CANC-" + n);
		call(post("/api/rfqs/{id}/cancel", cancelled), ergoRfq, "{\"comment\": \"no longer needed\"}")
			.andExpect(status().isOk());
		sweep("RFQ cancelled", "/api/rfqs", cancelled, rfqVerbs, rfqPeople, problems);
		sweep("RFQ approved (world)", "/api/rfqs", w.rfq(), rfqVerbs, rfqPeople, problems);

		// ---- the order, walked from dispatched to closed
		Map<String, Login> orderPeople = new LinkedHashMap<>();
		orderPeople.put("Management", ergoMgmt);
		orderPeople.put("ERGO OFP", ergoOfp);
		orderPeople.put("supplier OFP", ofpSup);
		orderPeople.put("customer OFP", ofpA);
		Map<String, String> orderVerbs = verbs("advance", "ADVANCE", "hold", "HOLD", "release", "RELEASE",
				"dispatch-ready", "MARK_DISPATCH_READY", "dispatch", "DISPATCH", "in-transit", "MARK_IN_TRANSIT",
				"delivered", "MARK_DELIVERED", "close", "CLOSE_ORDER");
		sweep("order dispatched", "/api/ofp/orders", w.order(), orderVerbs, orderPeople, problems);
		call(post("/api/ofp/orders/{id}/hold", w.order()), ergoOfp, "{\"comment\": \"customer asked\"}").andExpect(status().isOk());
		sweep("order on hold", "/api/ofp/orders", w.order(), orderVerbs, orderPeople, problems);
		call(post("/api/ofp/orders/{id}/release", w.order()), ergoOfp, "{}").andExpect(status().isOk());
		for (String step : new String[] { "in-transit", "delivered", "close" }) {
			call(post("/api/ofp/orders/{id}/" + step, w.order()), ergoOfp, "{}").andExpect(status().isOk());
			sweep("order after " + step, "/api/ofp/orders", w.order(), orderVerbs, orderPeople, problems);
		}

		// ---- inspections: open, in inspection, passed, closed, reopened, rejected
		Map<String, Login> qualityPeople = new LinkedHashMap<>();
		qualityPeople.put("Management", ergoMgmt);
		qualityPeople.put("ERGO Quality", ergoQuality);
		qualityPeople.put("supplier Quality", qualSup);
		qualityPeople.put("customer Quality", qualA);
		Map<String, String> inspectionVerbs = verbs("submit", "SUBMIT", "pass", "PASS", "reject", "REJECT",
				"release-with-deviation", "RELEASE_WITH_DEVIATION", "close", "CLOSE", "reopen", "REOPEN");
		String submitBody = """
				{"partNumber": "%s", "quantityChecked": 10, "quantityRejected": 0, "inspectionDate": "%s",
				 "customerVisible": true}""".formatted(n, LocalDate.now());
		long open = id("inspection", call(post("/api/quality/inspections"), ergoQuality, """
				{"linkedModule": "OFP", "linkedRecordId": %d, "partNumber": "%s", "customerVisible": true}"""
			.formatted(w.order(), n)).andExpect(status().isCreated()).andReturn());
		sweep("inspection open", "/api/quality/inspections", open, inspectionVerbs, qualityPeople, problems);
		call(post("/api/quality/inspections/{id}/submit", open), ergoQuality, submitBody).andExpect(status().isOk());
		sweep("inspection in inspection", "/api/quality/inspections", open, inspectionVerbs, qualityPeople, problems);
		call(post("/api/quality/inspections/{id}/pass", open), ergoMgmt, "{}").andExpect(status().isOk());
		sweep("inspection passed", "/api/quality/inspections", open, inspectionVerbs, qualityPeople, problems);
		call(post("/api/quality/inspections/{id}/close", open), ergoMgmt, "{}").andExpect(status().isOk());
		sweep("inspection closed", "/api/quality/inspections", open, inspectionVerbs, qualityPeople, problems);
		call(post("/api/quality/inspections/{id}/reopen", open), ergoMgmt, "{\"reason\": \"recheck\"}").andExpect(status().isOk());
		sweep("inspection reopened", "/api/quality/inspections", open, inspectionVerbs, qualityPeople, problems);
		long rejected = id("inspection", call(post("/api/quality/inspections"), ergoQuality, """
				{"linkedModule": "OFP", "linkedRecordId": %d, "partNumber": "%s", "customerVisible": true}"""
			.formatted(w.order(), n + "-R")).andExpect(status().isCreated()).andReturn());
		call(post("/api/quality/inspections/{id}/submit", rejected), ergoQuality, submitBody.replace(n, n + "-R"))
			.andExpect(status().isOk());
		call(post("/api/quality/inspections/{id}/reject", rejected), ergoMgmt, "{\"reason\": \"bad batch\"}")
			.andExpect(status().isOk());
		sweep("inspection rejected", "/api/quality/inspections", rejected, inspectionVerbs, qualityPeople, problems);

		// ---- NCR (as the world made it) and deviations (requested, under review, rejected)
		Map<String, String> ncrVerbs = verbs("move-to-containment", "MOVE_TO_CONTAINMENT", "move-to-root-cause",
				"MOVE_TO_ROOT_CAUSE", "move-to-capa", "MOVE_TO_CAPA", "submit-for-closure", "SUBMIT_FOR_CLOSURE", "close",
				"CLOSE", "send-back", "SEND_BACK", "reopen", "REOPEN");
		sweep("NCR open", "/api/quality/ncrs", w.ncr(), ncrVerbs, qualityPeople, problems);

		Map<String, String> deviationVerbs = verbs("start-review", "START_REVIEW", "approve", "APPROVE", "reject",
				"REJECT", "send-back", "SEND_BACK", "close", "CLOSE");
		sweep("deviation requested", "/api/quality/deviations", w.deviation(), deviationVerbs, qualityPeople, problems);
		call(post("/api/quality/deviations/{id}/start-review", w.deviation()), ergoMgmt, null).andExpect(status().isOk());
		sweep("deviation under review", "/api/quality/deviations", w.deviation(), deviationVerbs, qualityPeople, problems);
		call(post("/api/quality/deviations/{id}/reject", w.deviation()), ergoMgmt, "{\"reason\": \"no\"}").andExpect(status().isOk());
		sweep("deviation rejected", "/api/quality/deviations", w.deviation(), deviationVerbs, qualityPeople, problems);

		System.out.printf("T5 state x action: %d refusals checked, answers by status %s%n", checks, answers);
		assertThat(checks).as("the sweep really ran").isGreaterThan(300);
		assertThat(problems).as("actions the screen hides but the server allowed").isEmpty();
	}

}
