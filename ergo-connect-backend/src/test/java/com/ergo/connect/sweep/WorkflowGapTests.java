package com.ergo.connect.sweep;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.time.LocalDate;
import java.util.List;

import org.junit.jupiter.api.Test;

import com.ergo.connect.TestUsers.Login;
import com.jayway.jsonpath.JsonPath;

/**
 * Deep test plan T5, the rules the T0 coverage report showed no test had reached, and the manual RFQ to NPD rule.
 */
class WorkflowGapTests extends WorldSupport {

	private long audits() {
		return jdbc.queryForObject("SELECT count(*) FROM audit_logs", Long.class);
	}

	@Test
	void anApprovedQuotationDoesNotCreateAnNpdProjectByItself() throws Exception {
		World w = world();
		assertThat(jdbc.queryForObject("SELECT status FROM rfqs WHERE rfq_id = ?", String.class, w.rfq()))
			.as("the world's RFQ went all the way to customer approval")
			.isEqualTo("CUSTOMER_APPROVED");
		assertThat(jdbc.queryForObject("SELECT count(*) FROM npd_projects WHERE source_rfq_item_id = ?", Long.class,
				w.rfqItem())).as("NPD projects made from an approved RFQ without anyone converting it").isZero();
	}

	@Test
	void theRoleListHoldsTheActiveRolesOnly() throws Exception {
		for (Login who : List.of(buyer, sellerX, ergoRfq)) {
			String body = mvc.perform(get("/api/roles").header("Authorization", who.bearer()))
				.andExpect(status().isOk())
				.andReturn()
				.getResponse()
				.getContentAsString();
			List<String> codes = JsonPath.read(body, "$[*].code");
			assertThat(codes).hasSize(17).doesNotContain("CUSTOMER_MANAGEMENT").contains("ERGO_ADMIN", "CUSTOMER_RFQ");
		}
		mvc.perform(get("/api/roles")).andExpect(status().isUnauthorized());
	}

	@Test
	void aCapaActionCanBeEditedByItsQualityTeamAndByNobodyOutside() throws Exception {
		World w = world();
		String url = "/api/quality/ncrs/{id}/capa-actions/{capaId}";
		String form = """
				{"actionType": "CORRECTIVE", "actionDescription": "%s", "targetDate": "%s", "ownerUserId": null}""";
		for (Login outsider : List.of(qualB, buyerB, sellerY, kamNone)) {
			long before = audits();
			int status = send(put(url, w.ncr(), w.capaAction()), outsider,
					form.formatted("hijacked", LocalDate.now().plusDays(5)));
			assertThat(status).as("an outsider editing a CAPA action").isIn(403, 404);
			assertThat(audits()).as("and nothing written").isEqualTo(before);
		}
		long before = audits();
		call(put(url, w.ncr(), w.capaAction()), ergoQuality, form.formatted("tighter fix", LocalDate.now().plusDays(5)))
			.andExpect(status().isOk());
		assertThat(audits()).as("the edit is audited").isGreaterThan(before);
		assertThat(jdbc.queryForObject("SELECT action_description FROM capa_actions WHERE capa_action_id = ?",
				String.class, w.capaAction())).isEqualTo("tighter fix");
		call(put(url, w.ncr(), w.capaAction()), ergoQuality, form.formatted("   ", LocalDate.now().plusDays(5)))
			.andExpect(status().isBadRequest());
		call(put(url, w.ncr(), 999999999L), ergoQuality, form.formatted("x", LocalDate.now().plusDays(5)))
			.andExpect(status().isNotFound());
	}

	@Test
	void aPromptChecklistQuestionIsEditedByTheNpdDeskOnlyAndTheEditIsAudited() throws Exception {
		World w = world();
		String project = mvc.perform(get("/api/npd/{id}", w.sampleProject()).header("Authorization", ergoNpd.bearer()))
			.andExpect(status().isOk())
			.andReturn()
			.getResponse()
			.getContentAsString();
		List<Number> activities = JsonPath.read(project, "$.activities[*].id");
		assertThat(activities).as("the project has activities").isNotEmpty();
		long activity = activities.getFirst().longValue();
		String made = text(post("/api/npd/{id}/prompt-checklists", w.sampleProject()), ergoNpd, """
				{"activityId": %d, "questionText": "Is the tool steel confirmed?", "responseType": "YES_NO",
				 "mandatory": true, "sequenceNo": 1}""".formatted(activity));
		long checklist = JsonPath.<List<Number>>read(made, "$.activities[?(@.id == " + activity + ")].promptChecklists[*].id")
			.getFirst()
			.longValue();
		String edit = """
				{"activityId": null, "questionText": "%s", "responseType": "YES_NO", "mandatory": false, "sequenceNo": 2}""";

		for (Login not : List.of(npdA, npdSup, buyer, custKamA, npdB)) {
			long before = audits();
			assertThat(send(put("/api/npd/prompt-checklists/{id}", checklist), not, edit.formatted("changed by outsider")))
				.as("someone outside the NPD desk")
				.isIn(403, 404);
			assertThat(audits()).isEqualTo(before);
		}
		long before = audits();
		call(put("/api/npd/prompt-checklists/{id}", checklist), ergoNpd, edit.formatted("Is the steel grade confirmed?"))
			.andExpect(status().isOk());
		assertThat(audits()).as("edit audited").isGreaterThan(before);
		assertThat(jdbc.queryForObject("SELECT question_text FROM npd_prompt_checklists WHERE npd_prompt_checklist_id = ?",
				String.class, checklist)).isEqualTo("Is the steel grade confirmed?");
		call(put("/api/npd/prompt-checklists/{id}", checklist), ergoNpd, edit.formatted("​  "))
			.andExpect(status().isBadRequest());
		call(put("/api/npd/prompt-checklists/{id}", 999999999L), ergoNpd, edit.formatted("x")).andExpect(status().isNotFound());
	}

}
