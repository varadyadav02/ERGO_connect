package com.ergo.connect.sweep;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.Callable;

import org.junit.jupiter.api.Test;
import org.springframework.http.HttpHeaders;

import com.ergo.connect.TestRfq;
import com.ergo.connect.TestUsers.Login;
import com.jayway.jsonpath.JsonPath;

/**
 * Deep test plan T8 (concurrency, repeats and numbering), on top of the races the module suites already run (quotes,
 * RFQ submit/review/edit, sample and production POs, the OFP handover):
 * <ul>
 * <li>every action a record offers, on every record type, walked through its workflow by double clicks: exactly one of
 * the two identical requests wins, the other is refused cleanly (never a 5xx), the status change is recorded once and
 * nobody is notified twice;</li>
 * <li>numbers made in parallel are distinct and have no gaps, including the first RFQ of two new customers whose names
 * give the same prefix;</li>
 * <li>two people saving the same record at once: no 5xx, and the record ends as one of the two saves, never a mix.</li>
 * </ul>
 */
class ConcurrencySweepTests extends WorldSupport {

	private static final String CLICK = "{\"comment\": \"double click\", \"reason\": \"double click\", \"approved\": true}";

	private int races;

	/** Actions offered but refused for both clicks (a precondition the action list does not show, or the body). */
	private final Map<String, String> notRun = new TreeMap<>();

	private final Map<Integer, Integer> loserAnswers = new TreeMap<>();

	private long max(String table, String column) {
		return jdbc.queryForObject("SELECT coalesce(max(" + column + "), 0) FROM " + table, Long.class);
	}

	private Set<String> offered(String path, Login who) throws Exception {
		var response = mvc.perform(get(path).header(HttpHeaders.AUTHORIZATION, who.bearer())).andReturn().getResponse();
		if (response.getStatus() != 200) {
			return Set.of();
		}
		List<String> actions = JsonPath.read(response.getContentAsString(), "$.actions");
		return Set.copyOf(actions);
	}

	/**
	 * Walks the record: repeatedly takes the first verb (in the order given) that someone is offered, at most twice per
	 * verb, and double-clicks it.
	 */
	private void walk(String label, String path, Map<String, String> verbs, Map<String, String> bodies,
			Map<String, Login> people, List<String> problems) throws Exception {
		Map<String, Integer> tries = new HashMap<>();
		for (int step = 0; step < 30; step++) {
			String verb = null;
			String whoName = null;
			Login who = null;
			search: for (var v : verbs.entrySet()) {
				if (tries.getOrDefault(v.getKey(), 0) >= 2) {
					continue;
				}
				for (var p : people.entrySet()) {
					if (offered(path, p.getValue()).contains(v.getValue())) {
						verb = v.getKey();
						whoName = p.getKey();
						who = p.getValue();
						break search;
					}
				}
			}
			if (verb == null) {
				return;
			}
			tries.merge(verb, 1, Integer::sum);
			String url = path + "/" + verb;
			String body = bodies.getOrDefault(verb, CLICK);
			Login l = who;
			long audit = max("audit_logs", "audit_log_id");
			long note = max("notifications", "notification_id");
			Callable<Integer> click = () -> send(post(url), l, body);
			List<Integer> answers = race(click, click);
			String what = label + ": " + whoName + " double-clicking " + verb;
			long won = answers.stream().filter(s -> s / 100 == 2).count();
			if (answers.stream().anyMatch(s -> s >= 500)) {
				problems.add(what + " answered " + answers);
				continue;
			}
			if (won == 0) {
				notRun.put(what, answers.toString());
				tries.put(verb, 2);
				continue;
			}
			if (won == 2) {
				problems.add(what + " succeeded twice " + answers);
			}
			races++;
			answers.stream().filter(s -> s / 100 != 2).forEach(s -> loserAnswers.merge(s, 1, Integer::sum));
			jdbc.queryForList("""
					SELECT entity_name, record_id, field_name, old_value, new_value, count(*) AS n FROM audit_logs
					WHERE audit_log_id > ? AND field_name ILIKE '%status%'
					GROUP BY 1, 2, 3, 4, 5 HAVING count(*) > 1""", audit)
				.forEach(row -> problems.add(what + " recorded the same status change twice: " + row));
			jdbc.queryForList("""
					SELECT recipient_user_id, event_kind, linked_module, linked_record_id, count(*) AS n FROM notifications
					WHERE notification_id > ? GROUP BY 1, 2, 3, 4 HAVING count(*) > 1""", note)
				.forEach(row -> problems.add(what + " notified someone twice: " + row));
		}
		problems.add(label + ": the walk did not end within 30 steps");
	}

	private static Map<String, String> pairs(String... kv) {
		Map<String, String> m = new LinkedHashMap<>();
		for (int i = 0; i < kv.length; i += 2) {
			m.put(kv[i], kv[i + 1]);
		}
		return m;
	}

	private static Map<String, Login> people(Object... kv) {
		Map<String, Login> m = new LinkedHashMap<>();
		for (int i = 0; i < kv.length; i += 2) {
			m.put((String) kv[i], (Login) kv[i + 1]);
		}
		return m;
	}

	@Test
	void everyOfferedActionDoubleClickedWinsOnceAndIsRecordedOnce() throws Exception {
		World w = world();
		String n = w.partNumber();
		List<String> problems = new ArrayList<>();

		// RFQ: a new draft through clarification and back, then cancelled; another one closed once quotes are in
		Map<String, Login> rfqPeople = people("customer", buyer, "ERGO RFQ", ergoRfq);
		long draft = TestRfq.create(mvc, buyer, TestRfq.form(inr, "DC-" + n));
		walk("RFQ", "/api/rfqs/" + draft, pairs("submit", "SUBMIT", "start-review", "START_REVIEW", "request-clarification",
				"REQUEST_CLARIFICATION", "cancel", "CANCEL"), Map.of(), rfqPeople, problems);
		long quoted = reviewedRfq(buyer, "DC-Q-" + n);
		distribute(quoted, supplierX, parts(quoted));
		submitQuote(quoteOf(sellerX, quoted, "DC-Q-" + n), sellerX, "90");
		walk("RFQ with quotes", "/api/rfqs/" + quoted, pairs("close", "CLOSE"), Map.of(), rfqPeople, problems);

		// the document of the world's RFQ
		walk("document", "/api/documents/" + w.rfqDoc(), pairs("approve", "APPROVE", "lock", "LOCK", "unlock", "UNLOCK",
				"reject", "REJECT"), Map.of(), people("ERGO RFQ", ergoRfq, "Management", ergoMgmt), problems);

		// the NPD sample project
		walk("NPD project", "/api/npd/" + w.sampleProject(), pairs("plan/assign", "ASSIGN_PLAN", "plan/submit", "SUBMIT_PLAN",
				"plan/send-back", "SEND_BACK_PLAN", "plan/agree", "AGREE_PLAN", "validation/submit", "SUBMIT_VALIDATION",
				"validation/decide", "DECIDE_VALIDATION", "close-stage", "CLOSE_STAGE"), Map.of(),
				people("ERGO NPD", ergoNpd, "supplier NPD", npdSup, "customer NPD", npdA, "Management", ergoMgmt), problems);

		// the order, from dispatched to closed, with a hold on the way
		walk("order", "/api/ofp/orders/" + w.order(), pairs("hold", "HOLD", "release", "RELEASE", "advance", "ADVANCE",
				"dispatch-ready", "MARK_DISPATCH_READY", "dispatch", "DISPATCH", "in-transit", "MARK_IN_TRANSIT", "delivered",
				"MARK_DELIVERED", "close", "CLOSE_ORDER"), Map.of(),
				people("ERGO OFP", ergoOfp, "supplier OFP", ofpSup, "customer OFP", ofpA, "Management", ergoMgmt), problems);

		// an inspection, from open to closed, reopened and decided again
		Map<String, Login> quality = people("ERGO Quality", ergoQuality, "supplier Quality", qualSup, "customer Quality",
				qualA, "Management", ergoMgmt);
		long inspection = id("inspection", call(post("/api/quality/inspections"), ergoQuality, """
				{"linkedModule": "OFP", "linkedRecordId": %d, "partNumber": "%s-DC", "customerVisible": true}"""
			.formatted(w.order(), n)).andExpect(status().isCreated()).andReturn());
		walk("inspection", "/api/quality/inspections/" + inspection, pairs("submit", "SUBMIT", "pass", "PASS", "close",
				"CLOSE", "reopen", "REOPEN", "reject", "REJECT", "release-with-deviation", "RELEASE_WITH_DEVIATION"),
				Map.of("submit", """
						{"partNumber": "%s-DC", "quantityChecked": 10, "quantityRejected": 0, "inspectionDate": "%s",
						 "customerVisible": true}""".formatted(n, LocalDate.now())), quality, problems);

		// the NCR through its stages
		Map<String, Object> ncr = jdbc.queryForMap(
				"SELECT issue_category, issue_description, target_closure_date, customer_visible FROM ncrs WHERE ncr_id = ?",
				w.ncr());
		String ncrBody = """
				{"issueCategory": "%s", "issueDescription": "%s", "targetClosureDate": "%s", "containmentAction": "Quarantine",
				 "rootCause": "Worn tool", "correctiveAction": "New tool", "preventiveAction": "Tool life check",
				 "effectivenessStatus": "EFFECTIVE", "customerVisible": %s}""".formatted(ncr.get("issue_category"),
				ncr.get("issue_description"), ncr.get("target_closure_date"), ncr.get("customer_visible"));
		Map<String, String> ncrBodies = new HashMap<>();
		for (String move : List.of("move-to-containment", "move-to-root-cause", "move-to-capa", "submit-for-closure")) {
			ncrBodies.put(move, ncrBody);
		}
		walk("NCR", "/api/quality/ncrs/" + w.ncr(), pairs("move-to-containment", "MOVE_TO_CONTAINMENT", "move-to-root-cause",
				"MOVE_TO_ROOT_CAUSE", "move-to-capa", "MOVE_TO_CAPA", "submit-for-closure", "SUBMIT_FOR_CLOSURE", "send-back",
				"SEND_BACK", "close", "CLOSE", "reopen", "REOPEN"), ncrBodies, quality, problems);

		// the deviation
		walk("deviation", "/api/quality/deviations/" + w.deviation(), pairs("start-review", "START_REVIEW", "send-back",
				"SEND_BACK", "approve", "APPROVE", "reject", "REJECT", "close", "CLOSE"), Map.of(), quality, problems);

		// a customer company suspended and lifted, and a pending one decided (last: suspension ends the customer's work)
		long company = users.company("CUSTOMER");
		users.login(company, "CUSTOMER_RFQ");
		walk("company", "/api/companies/" + company, pairs("suspend", "SUSPEND", "lift-suspension", "LIFT_SUSPENSION"),
				Map.of(), people("Management", ergoMgmt), problems);
		long pending = users.company("SUPPLIER");
		jdbc.update("UPDATE companies SET status = 'PENDING_APPROVAL' WHERE company_id = ?", pending);
		walk("pending company", "/api/companies/" + pending, pairs("approve", "APPROVE", "reject", "REJECT"), Map.of(),
				people("Management", ergoMgmt), problems);

		System.out.printf("T8 double clicks: %d raced actions, losers answered %s; offered but refused both times: %s%n",
				races, loserAnswers, notRun);
		assertThat(races).as("the walk really raced actions").isGreaterThan(25);
		assertThat(problems).as("double clicks that did not end with exactly one clean win").isEmpty();
	}

	@Test
	void numbersMadeInParallelAreDistinctWithoutGapsEvenForTwoNewLookAlikeCustomers() throws Exception {
		// one customer, eight RFQs at once
		String tag = "PAR-" + System.nanoTime();
		List<Callable<Integer>> creates = new ArrayList<>();
		for (int i = 0; i < 8; i++) {
			String part = tag + "-" + i;
			creates.add(() -> send(post("/api/rfqs"), buyer, TestRfq.form(inr, part)));
		}
		@SuppressWarnings("unchecked")
		List<Integer> answers = race(creates.toArray(Callable[]::new));
		assertThat(answers).as("eight RFQs created at once").containsOnly(201);
		List<String> numbers = jdbc.queryForList("""
				SELECT r.rfq_number FROM rfqs r JOIN rfq_items i ON i.rfq_id = r.rfq_id
				WHERE i.part_number LIKE ? ORDER BY r.rfq_number""", String.class, tag + "%");
		assertThat(numbers).doesNotHaveDuplicates().hasSize(8);
		List<Integer> serials = numbers.stream().map(s -> Integer.parseInt(s.substring(s.lastIndexOf('-') + 1))).sorted().toList();
		assertThat(serials.get(7) - serials.get(0)).as("no gaps in " + numbers).isEqualTo(7);

		// two new customers whose names give the same initials, each creating its first RFQ at the same moment
		long a = users.company("CUSTOMER");
		long b = users.company("CUSTOMER");
		jdbc.update("UPDATE companies SET company_name = 'Quokka Umber Vale', rfq_prefix = NULL WHERE company_id IN (?, ?)", a, b);
		Login buyerA = users.login(a, "CUSTOMER_RFQ");
		Login buyerB2 = users.login(b, "CUSTOMER_RFQ");
		List<Integer> first = race(() -> send(post("/api/rfqs"), buyerA, TestRfq.form(inr, tag + "-QA")),
				() -> send(post("/api/rfqs"), buyerB2, TestRfq.form(inr, tag + "-QB")));
		assertThat(first).as("both first RFQs are created").containsOnly(201);
		List<String> prefixes = jdbc.queryForList("SELECT rfq_prefix FROM companies WHERE company_id IN (?, ?)", String.class, a, b);
		assertThat(prefixes).doesNotContainNull().doesNotHaveDuplicates();
	}

	@Test
	void twoPeopleSavingTheSameRecordAtOnceEndWithOneOfTheSavesNeverAMix() throws Exception {
		World w = world();
		List<Integer> notes = race(
				() -> send(put("/api/rfqs/{id}/internal-notes", w.rfq()), ergoRfq, "{\"internalNotes\": \"first desk\"}"),
				() -> send(put("/api/rfqs/{id}/internal-notes", w.rfq()), ergoMgmt, "{\"internalNotes\": \"second desk\"}"));
		assertThat(notes).as("notes saved at once").allMatch(s -> s == 200 || s == 409);
		assertThat(jdbc.queryForObject("SELECT internal_notes FROM rfqs WHERE rfq_id = ?", String.class, w.rfq()))
			.isIn("first desk", "second desk");

		Map<String, Object> ncr = jdbc.queryForMap(
				"SELECT issue_category, target_closure_date, customer_visible FROM ncrs WHERE ncr_id = ?", w.ncr());
		String edit = """
				{"issueCategory": "%s", "issueDescription": "%%s", "targetClosureDate": "%s", "containmentAction": "%%s",
				 "customerVisible": %s}""".formatted(ncr.get("issue_category"), ncr.get("target_closure_date"),
				ncr.get("customer_visible"));
		List<Integer> edits = race(
				() -> send(put("/api/quality/ncrs/{id}", w.ncr()), ergoQuality, edit.formatted("desk one", "contain one")),
				() -> send(put("/api/quality/ncrs/{id}", w.ncr()), ergoMgmt, edit.formatted("desk two", "contain two")));
		assertThat(edits).as("NCR saved at once").allMatch(s -> s == 200 || s == 409);
		Map<String, Object> after = jdbc.queryForMap(
				"SELECT issue_description, containment_action FROM ncrs WHERE ncr_id = ?", w.ncr());
		assertThat(List.of(after.get("issue_description"), after.get("containment_action")))
			.as("one save whole, not half of each")
			.isIn(List.of("desk one", "contain one"), List.of("desk two", "contain two"));
		System.out.printf("T8 racing saves: notes %s, NCR %s%n", notes, edits);
	}

}
