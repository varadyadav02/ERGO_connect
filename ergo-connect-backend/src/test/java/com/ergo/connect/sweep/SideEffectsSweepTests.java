package com.ergo.connect.sweep;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.multipart;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpHeaders;
import org.springframework.mock.web.MockMultipartFile;

import com.ergo.connect.TestUsers.Login;
import com.ergo.connect.common.security.AccessPolicy;
import com.ergo.connect.common.security.DefaultAccessSheet;
import com.ergo.connect.common.security.ModuleAccess.Module;
import com.ergo.connect.common.security.Role;

/**
 * Deep test plan T7, side effects across modules (the scenario suites for suspension and for the module switches
 * already exist; this adds what they do not reach):
 * <ul>
 * <li>the audit log cannot be truncated either, and a suspended company gets no new accounts;</li>
 * <li>comments and files cannot be written onto a record the writer cannot see, from outside the company's records;</li>
 * <li>every notification the world produced went to an active user of a company that may sign in, whose role can view the
 * module, and (for the people the test knows) who can really open the record it points at;</li>
 * <li>with a module's switch at NV, no answer anywhere (every list, record, comment, document, notification, dashboard)
 * holds a number or price that belongs to that module's records.</li>
 * </ul>
 */
class SideEffectsSweepTests extends WorldSupport {

	@Autowired
	AccessPolicy policy;

	@AfterEach
	void restoreShippedSheet() {
		jdbc.update("UPDATE app_modules SET access_cap = 'O'");
		jdbc.update("UPDATE access_config SET version = version + 1");
		policy.refresh();
	}

	private long audits() {
		return jdbc.queryForObject("SELECT count(*) FROM audit_logs", Long.class);
	}

	private long count(String table) {
		return jdbc.queryForObject("SELECT count(*) FROM " + table, Long.class);
	}

	@Test
	void theAuditLogCannotBeTruncatedAndASuspendedCompanyGetsNoNewAccount() throws Exception {
		assertThatThrownBy(() -> jdbc.execute("TRUNCATE audit_logs")).hasMessageContaining("append-only");

		long supplier = users.company("SUPPLIER");
		Login admin = users.login(ergoCo, "ERGO_ADMIN");
		String body = """
				{"companyId": %d, "firstName": "New", "lastName": "Person", "email": "%s", "mobile": null,
				 "roles": ["SUPPLIER_RFQ"], "defaultRole": "SUPPLIER_RFQ"}""";
		call(post("/api/companies/{id}/suspend", supplier), ergoMgmt, "{\"reason\": \"audit in progress\"}").andExpect(status().isOk());
		long before = count("users");
		call(post("/api/users"), admin, body.formatted(supplier, "late1-" + System.nanoTime() + "@test.dev"))
			.andExpect(status().isUnprocessableContent());
		assertThat(count("users")).as("no account was created").isEqualTo(before);
		call(post("/api/companies/{id}/lift-suspension", supplier), ergoMgmt, "{\"reason\": \"cleared\"}").andExpect(status().isOk());
		call(post("/api/users"), admin, body.formatted(supplier, "late2-" + System.nanoTime() + "@test.dev"))
			.andExpect(status().isCreated());
	}

	@Test
	void aPersonWithTwoOfTheNotifiedRolesHearsASuspensionAndItsLiftingOnce() throws Exception {
		long customerCo = users.company("CUSTOMER");
		Login both = users.login(ergoCo, "ERGO_RFQ", "ERGO_QUALITY"); // told by the RFQ notice and by the Quality notice
		call(post("/api/companies/{id}/suspend", customerCo), ergoMgmt, "{\"reason\": \"audit in progress\"}").andExpect(status().isOk());
		call(post("/api/companies/{id}/lift-suspension", customerCo), ergoMgmt, "{\"reason\": \"cleared\"}").andExpect(status().isOk());
		for (String kind : List.of("COMPANY_SUSPENDED", "COMPANY_SUSPENSION_LIFTED")) {
			assertThat(jdbc.queryForObject("""
					SELECT count(*) FROM notifications WHERE recipient_user_id = ? AND event_kind = ? AND linked_record_id = ?""",
					Long.class, both.userId(), kind, customerCo)).as(kind + " for a person with two roles").isEqualTo(1);
		}
		// and the Quality-only person still hears it, so the second notice is not simply dropped
		Login quality = users.login(ergoCo, "ERGO_QUALITY");
		call(post("/api/companies/{id}/suspend", customerCo), ergoMgmt, "{\"reason\": \"second time\"}").andExpect(status().isOk());
		assertThat(jdbc.queryForObject("""
				SELECT count(*) FROM notifications WHERE recipient_user_id = ? AND event_kind = 'COMPANY_SUSPENDED' AND linked_record_id = ?""",
				Long.class, quality.userId(), customerCo)).isEqualTo(1);
	}

	@Test
	void commentsAndFilesCannotBeWrittenOntoARecordTheWriterCannotSee() throws Exception {
		World w = world();
		Map<String, Long> records = new LinkedHashMap<>();
		records.put("rfq", w.rfq());
		records.put("quotation", w.quote());
		records.put("npd", w.sampleProject());
		records.put("ofp", w.order());
		records.put("inspection", w.inspection());
		records.put("ncr", w.ncr());
		records.put("deviation", w.deviation());
		Map<String, Login> outsiders = new LinkedHashMap<>();
		outsiders.put("customer B", buyerB);
		outsiders.put("customer B NPD", npdB);
		outsiders.put("customer B OFP", ofpB);
		outsiders.put("customer B Quality", qualB);
		outsiders.put("KAM of customer B", kamB);
		outsiders.put("KAM with no account", kamNone);
		outsiders.put("supplier Y", sellerY);
		outsiders.put("supplier Z", sellerZ);
		List<String> problems = new ArrayList<>();
		long comments = count("comments");
		long documents = count("documents");
		long audit = audits();
		int attempts = 0;

		for (var person : outsiders.entrySet()) {
			for (var record : records.entrySet()) {
				for (String type : new String[] { "null", "\"INTERNAL\"", "\"EXTERNAL_CUSTOMER\"", "\"EXTERNAL_SUPPLIER\"" }) {
					int status = send(post("/api/comments"), person.getValue(), """
							{"linkedModule": "%s", "linkedRecordId": %d, "commentType": %s, "text": "planted by outsider",
							 "parentCommentId": null, "query": false, "mentionedUserIds": []}"""
						.formatted(record.getKey(), record.getValue(), type));
					attempts++;
					if (status != 403 && status != 404 && status != 422) {
						problems.add(person.getKey() + " commenting on " + record.getKey() + " (" + type + ") answered " + status);
					}
				}
			}
			Map<String, String> uploads = new LinkedHashMap<>();
			uploads.put("/api/rfqs/" + w.rfq() + "/documents", "file");
			uploads.put("/api/quotes/" + w.quote() + "/documents", "file");
			uploads.put("/api/ofp/shipments/" + w.shipment() + "/pod", "file");
			uploads.put("/api/quality/ncrs/" + w.ncr() + "/capa-actions/" + w.capaAction() + "/evidence", "file");
			uploads.put("/api/comments/" + w.comment() + "/attachments", "file");
			uploads.put("/api/documents/" + w.rfqDoc() + "/replace", "file");
			for (var upload : uploads.entrySet()) {
				int status = mvc.perform(multipart(upload.getKey())
					.file(new MockMultipartFile(upload.getValue(), "planted.pdf", "application/octet-stream",
							"%PDF-1.4 planted".getBytes(StandardCharsets.UTF_8)))
					.header(HttpHeaders.AUTHORIZATION, person.getValue().bearer())).andReturn().getResponse().getStatus();
				attempts++;
				if (status != 403 && status != 404 && status != 422 && status != 409) {
					problems.add(person.getKey() + " uploading to " + upload.getKey() + " answered " + status);
				}
			}
		}
		assertThat(count("comments")).as("comments written by outsiders").isEqualTo(comments);
		assertThat(count("documents")).as("documents written by outsiders").isEqualTo(documents);
		assertThat(audits()).as("audit rows written by refused outsiders").isEqualTo(audit);
		System.out.printf("T7 foreign writes: %d attempts, all refused%n", attempts);
		assertThat(problems).as("writes onto records the writer cannot see").isEmpty();
	}

	private static final Map<String, String> MODULE_OF = Map.of("rfq", "RFQ", "quotation", "QUOTATION", "npd", "NPD", "ofp",
			"OFP", "inspection", "QUALITY", "ncr", "QUALITY", "deviation", "QUALITY");

	private static final Map<String, String> API_OF = Map.of("rfq", "/api/rfqs/", "npd", "/api/npd/", "ofp", "/api/ofp/orders/",
			"inspection", "/api/quality/inspections/", "ncr", "/api/quality/ncrs/", "deviation", "/api/quality/deviations/",
			"document", "/api/documents/");

	@Test
	void everyNotificationWentToSomeoneWhoMayHaveIt() throws Exception {
		long baseline = jdbc.queryForObject("SELECT coalesce(max(notification_id), 0) FROM notifications", Long.class);
		World w = world();
		// more traffic: the state-changing steps the other sweeps take
		call(post("/api/ofp/orders/{id}/hold", w.order()), ergoOfp, "{\"comment\": \"customer asked\"}").andExpect(status().isOk());
		call(post("/api/quality/deviations/{id}/start-review", w.deviation()), ergoMgmt, null).andExpect(status().isOk());

		Map<Long, Login> known = new LinkedHashMap<>();
		for (Login l : List.of(ergoRfq, ergoMgmt, ergoNpd, ergoOfp, ergoQuality, kamA, kamB, kamNone, buyer, buyerB, sellerX,
				sellerY, sellerZ, npdA, ofpA, qualA, custKamA, npdB, ofpB, qualB, npdSup, qualSup, ofpSup)) {
			known.put(l.userId(), l);
		}
		List<String> problems = new ArrayList<>();
		var rows = jdbc.queryForList("""
				SELECT n.notification_id, n.linked_module, n.linked_record_id, n.recipient_user_id, n.event_kind,
				       u.active, u.deleted_at IS NOT NULL AS deleted, c.status AS company_status
				FROM notifications n JOIN users u ON u.user_id = n.recipient_user_id
				JOIN companies c ON c.company_id = u.company_id
				WHERE n.notification_id > ? ORDER BY n.notification_id""", baseline);
		int opened = 0;
		for (var row : rows) {
			long recipient = ((Number) row.get("recipient_user_id")).longValue();
			String module = (String) row.get("linked_module");
			String what = "notification " + row.get("notification_id") + " (" + row.get("event_kind") + " on " + module + " "
					+ row.get("linked_record_id") + ") to user " + recipient;
			if (!(Boolean) row.get("active") || (Boolean) row.get("deleted")) {
				problems.add(what + ": the recipient is inactive or deleted");
			}
			String company = (String) row.get("company_status");
			if (!company.equals("ACTIVE") && !company.equals("SUSPENDED")) {
				problems.add(what + ": the recipient's company is " + company);
			}
			String accessModule = MODULE_OF.get(module);
			if (accessModule != null) {
				boolean canView = jdbc.queryForList("SELECT role_code FROM user_role_mappings WHERE user_id = ?", String.class, recipient)
					.stream()
					.anyMatch(r -> !"NV".equals(DefaultAccessSheet.code(Role.valueOf(r), accessModule)));
				if (!canView) {
					problems.add(what + ": none of the recipient's roles can view " + accessModule);
				}
			}
			Login login = known.get(recipient);
			String api = API_OF.get(module);
			if (login != null && api != null) {
				opened++;
				int status = mvc.perform(get(api + row.get("linked_record_id")).header(HttpHeaders.AUTHORIZATION, login.bearer()))
					.andReturn().getResponse().getStatus();
				if (status != 200) {
					problems.add(what + ": the record answers " + status + " when they open it");
				}
			}
		}
		System.out.printf("T7 notifications: %d new, %d opened as their recipient%n", rows.size(), opened);
		assertThat(rows).as("notifications the scenario produced").hasSizeGreaterThan(10);
		assertThat(problems).as("notifications that should not have been sent").isEmpty();
	}

	@Test
	void aModuleSwitchedToNoViewShowsNothingOfItsRecordsAnywhere() throws Exception {
		World w = world();
		Map<String, List<String>> numbers = new LinkedHashMap<>();
		numbers.put("RFQ", List.of(jdbc.queryForObject("SELECT rfq_number FROM rfqs WHERE rfq_id = ?", String.class, w.rfq())));
		numbers.put("NPD", List.of(jdbc.queryForObject("SELECT npd_number FROM npd_projects WHERE npd_project_id = ?", String.class,
				w.sampleProject())));
		numbers.put("OFP", List.of(jdbc.queryForObject("SELECT order_number FROM orders WHERE order_id = ?", String.class, w.order())));
		numbers.put("QUALITY", List.of(jdbc.queryForObject("SELECT ncr_number FROM ncrs WHERE ncr_id = ?", String.class, w.ncr()),
				jdbc.queryForObject("SELECT deviation_number FROM deviations WHERE deviation_id = ?", String.class, w.deviation())));
		numbers.put("QUOTATION", List.of(w.tokens().supplierPrice(), w.tokens().ergoPrice()));
		List<String> urls = allGetUrls(w);
		Map<String, Login> people = new LinkedHashMap<>();
		people.put("Management", ergoMgmt);
		people.put("ERGO RFQ", ergoRfq);
		people.put("ERGO NPD", ergoNpd);
		people.put("ERGO OFP", ergoOfp);
		people.put("ERGO Quality", ergoQuality);
		people.put("customer", buyer);
		people.put("customer OFP", ofpA);
		people.put("supplier", sellerX);
		people.put("supplier OFP", ofpSup);

		List<String> problems = new ArrayList<>();
		// control: with every module on, the numbers are readable (or the check proves nothing)
		Map<String, String> normal = fetch(ergoMgmt, urls);
		for (var module : numbers.entrySet()) {
			for (String token : module.getValue()) {
				assertThat(normal.values().stream().anyMatch(b -> b.contains(token)))
					.as("control: " + token + " is visible to Management while " + module.getKey() + " is on")
					.isTrue();
			}
		}
		for (var module : numbers.entrySet()) {
			jdbc.update("UPDATE app_modules SET access_cap = 'NV' WHERE module_code = ?", module.getKey());
			jdbc.update("UPDATE access_config SET version = version + 1");
			policy.refresh();
			for (var person : people.entrySet()) {
				Map<String, String> answers = fetch(person.getValue(), urls);
				for (String token : module.getValue()) {
					answers.forEach((url, body) -> {
						if (body.contains(token)) {
							problems.add(module.getKey() + " is hidden but " + person.getKey() + " reads '" + token + "' at " + url);
						}
					});
				}
			}
			jdbc.update("UPDATE app_modules SET access_cap = 'O' WHERE module_code = ?", module.getKey());
			jdbc.update("UPDATE access_config SET version = version + 1");
			policy.refresh();
		}
		assertThat(problems).as("a hidden module still showing its own records").isEmpty();
	}

}
