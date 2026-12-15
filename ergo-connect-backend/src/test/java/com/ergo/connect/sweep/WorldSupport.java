package com.ergo.connect.sweep;


import com.ergo.connect.TestFiles;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.multipart;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import org.springframework.http.HttpHeaders;
import org.springframework.mock.web.MockMultipartFile;

import com.ergo.connect.TestNpd;
import com.ergo.connect.TestRfq;
import com.ergo.connect.npd.ProductionPoSupport;
import com.jayway.jsonpath.JsonPath;

/**
 * Deep test plan T3/T4: one complete set of records of customer A and supplier X, built through the real endpoints
 * (never SQL, so the records look exactly like production ones), for the sweeps that try to reach or read them as
 * somebody else. The people are those of {@link ProductionPoSupport}: customers A and B with their own teams and KAMs,
 * supplier X with its teams, a KAM with no accounts, an uninvolved supplier Y and Z, and the ERGO desks.
 */
abstract class WorldSupport extends ProductionPoSupport {

	private static final AtomicInteger SEQ = new AtomicInteger();

	/** Ids of customer A's records; each is the id the matching endpoint takes. */
	record World(String partNumber, long rfq, long rfqItem, long rfqDoc, long quote, long quoteDoc, long quotation,
			long sampleProject, long samplePo, long productionPo, long ofpProject, long order, long shipment,
			long inspection, long ncr, long capaAction, long deviation, long comment, Tokens tokens) {
	}

	/**
	 * Values planted where only one audience may ever see them (T4). The customer's target and ERGO's price are for
	 * the customer's side, the supplier's price for the supplier's; the margin, internal note, internal comment and
	 * internal file are for ERGO alone; each side's own comment is for that side and ERGO.
	 */
	record Tokens(String target, String supplierPrice, String ergoPrice, String marginAmount, String marginPercent,
			String internalNote, String internalComment, String customerComment, String supplierComment,
			String internalFile) {
	}

	/** Builds the world: RFQ to approved quotation, sample project, production PO and OFP project, a dispatched order. */
	protected World world() throws Exception {
		String part = "PN-WORLD-" + SEQ.incrementAndGet();

		// RFQ -> quote (with a document) -> accepted -> quotation -> approved by customer A
		int n = SEQ.get();
		Tokens planted = new Tokens("77.77", "91.37", "123.41", null, null, "INTSENT-" + n + "-NOTE",
				"INTSENT-" + n + "-COMMENT", "CUSTSENT-" + n + "-COMMENT", "SUPSENT-" + n + "-COMMENT",
				"INTSENT-" + n + "-costing.xlsx");
		long rfq = TestRfq.create(mvc, buyer, TestRfq.form(inr, part).replace("99.5", planted.target()));
		call(post("/api/rfqs/{id}/submit", rfq), buyer, "{}").andExpect(status().isOk());
		call(post("/api/rfqs/{id}/start-review", rfq), ergoRfq, null).andExpect(status().isOk());
		call(put("/api/rfqs/{id}/internal-notes", rfq), ergoRfq,
				"{\"internalNotes\": \"" + planted.internalNote() + "\"}").andExpect(status().isOk());
		long item = parts(rfq).getFirst();
		long rfqDoc = id("rfqDoc", upload("/api/rfqs/{id}/documents", rfq, ergoRfq, planted.internalFile()).andReturn());
		distribute(rfq, supplierX, parts(rfq));
		long quote = quoteOf(sellerX, rfq, part);
		long quoteDoc = id("quoteDoc", upload("/api/quotes/{id}/documents", quote, sellerX, "process-sheet.pdf")
			.andExpect(status().isCreated())
			.andReturn());
		submitQuote(quote, sellerX, planted.supplierPrice());
		accept(quote);
		call(post("/api/rfqs/{id}/customer-quotes", rfq), ergoRfq, generateBody(line(quote, planted.ergoPrice())))
			.andExpect(status().isOk());
		long quotation = latestQuotation(rfq);
		respond(quotation, "APPROVED");
		var margin = jdbc.queryForMap(
				"SELECT margin_amount_hidden AS amount, margin_percentage_hidden AS percent FROM customer_quote_lines WHERE assignment_id = ?",
				quote);
		planted = new Tokens(planted.target(), planted.supplierPrice(), planted.ergoPrice(),
				((java.math.BigDecimal) margin.get("amount")).stripTrailingZeros().toPlainString(),
				((java.math.BigDecimal) margin.get("percent")).setScale(2, java.math.RoundingMode.DOWN).toPlainString(),
				planted.internalNote(), planted.internalComment(), planted.customerComment(), planted.supplierComment(),
				planted.internalFile());
		long comment = say("rfq", rfq, buyer, null, planted.customerComment());
		say("rfq", rfq, ergoRfq, "INTERNAL", planted.internalComment());
		say("quotation", quote, sellerX, null, planted.supplierComment());
		say("quotation", quote, ergoRfq, "INTERNAL", planted.internalComment() + "-Q");

		// sample project -> production PO -> OFP project (these use a part of their own)
		long sample = sampleA();
		long samplePo = jdbc.queryForObject("SELECT sample_po_id FROM npd_projects WHERE npd_project_id = ?", Long.class,
				sample);
		long po = raise(ofpA, sample);
		long ofpProject = TestNpd.createOfpProject(mvc, kamA, po, ergoOfp, ergoQuality);

		// an order taken to DISPATCHED with an inspection, a shipment and its POD
		long order = id("order", call(post("/api/ofp/orders"), ergoOfp, """
				{"customerCompanyId": %d, "supplierCompanyId": %d, "partNumber": "%s", "revision": "A",
				 "orderedQuantity": 1000, "dueDate": "%s"}""".formatted(customer, supplierX, part,
				LocalDate.now().plusDays(30))).andExpect(status().isCreated()).andReturn());
		step(order, "advance");
		step(order, "advance");
		call(post("/api/ofp/orders/{id}/material-status", order), ergoOfp,
				"{\"materialStatus\": \"ORDERED\", \"inspectionStatus\": \"PENDING\"}").andExpect(status().isCreated());
		call(post("/api/ofp/orders/{id}/production-progress", order), ergoOfp,
				"{\"processStepName\": \"Casting\", \"status\": \"IN_PROGRESS\"}").andExpect(status().isCreated());
		call(post("/api/ofp/orders/{id}/packaging-dispatch", order), ergoOfp,
				"{\"packagingStatus\": \"PACKED\", \"dispatchReadyFlag\": false}").andExpect(status().isCreated());
		for (int i = 0; i < 3; i++) {
			step(order, "advance");
		}
		long inspection = id("inspection", call(post("/api/quality/inspections"), ergoQuality, """
				{"linkedModule": "OFP", "linkedRecordId": %d, "partNumber": "%s", "customerVisible": true}"""
			.formatted(order, part)).andExpect(status().isCreated()).andReturn());
		call(post("/api/quality/inspections/{id}/submit", inspection), ergoQuality, """
				{"partNumber": "%s", "quantityChecked": 10, "quantityRejected": 0, "inspectionDate": "%s",
				 "customerVisible": true}""".formatted(part, LocalDate.now())).andExpect(status().isOk());
		call(post("/api/quality/inspections/{id}/pass", inspection), ergoMgmt, "{}").andExpect(status().isOk());
		step(order, "dispatch-ready");
		step(order, "dispatch");
		call(post("/api/ofp/orders/{id}/shipments", order), ergoOfp, """
				{"transporterName": "Acme Logistics", "trackingNumber": "TRACK-W", "status": "DISPATCHED",
				 "receiptConfirmedByCustomerFlag": false}""").andExpect(status().isCreated());
		long shipment = jdbc.queryForObject("SELECT max(shipment_id) FROM shipments WHERE order_id = ?", Long.class,
				order);
		upload("/api/ofp/shipments/{id}/pod", shipment, ergoOfp, "pod.pdf").andExpect(status().isOk());

		// a free-standing NCR with a CAPA action and its evidence, and a deviation on the order
		String ncrJson = text(post("/api/quality/ncrs"), ergoQuality, """
				{"linkedModule": "INCOMING", "linkedRecordId": 1, "issueCategory": "Dimensional",
				 "issueDescription": "part out of tolerance", "targetClosureDate": "%s",
				 "customerCompanyId": %d, "supplierCompanyId": %d, "ownerUserId": null}"""
			.formatted(LocalDate.now().plusDays(30), customer, supplierX));
		long ncr = JsonPath.<Number>read(ncrJson, "$.id").longValue();
		String withCapa = text(post("/api/quality/ncrs/{id}/capa-actions", ncr), ergoQuality, """
				{"actionType": "CORRECTIVE", "actionDescription": "fix it", "targetDate": "%s"}"""
			.formatted(LocalDate.now().plusDays(10)));
		long capa = JsonPath.<Number>read(withCapa, "$.capaActions[0].id").longValue();
		mvc.perform(multipart("/api/quality/ncrs/{id}/capa-actions/{capaActionId}/evidence", ncr, capa)
			.file(new MockMultipartFile("file", "evidence.pdf", "application/octet-stream",
					TestFiles.content("evidence.pdf", "evidence.pdf")))
			.header(HttpHeaders.AUTHORIZATION, ergoQuality.bearer())).andExpect(status().isOk());
		long deviation = id("deviation", call(post("/api/quality/deviations"), ergoQuality, """
				{"linkedModule": "OFP", "linkedRecordId": %d, "partNumber": "%s", "deviationDescription": "desc",
				 "customerApprovalRequiredFlag": false, "validityQuantity": 100, "validityEndDate": "%s"}"""
			.formatted(order, part, LocalDate.now().plusDays(30))).andExpect(status().isCreated()).andReturn());

		return new World(part, rfq, item, rfqDoc, quote, quoteDoc, quotation, sample, samplePo, po, ofpProject, order,
				shipment, inspection, ncr, capa, deviation, comment, planted);
	}

	/** The id of a created record, or a message that names the call that did not answer with one. */
	protected static long id(String what, org.springframework.test.web.servlet.MvcResult result) throws Exception {
		String body = result.getResponse().getContentAsString();
		try {
			return JsonPath.<Number>read(body, "$.id").longValue();
		}
		catch (RuntimeException ex) {
			throw new IllegalStateException(what + " answered " + result.getResponse().getStatus() + " with no id: " + body, ex);
		}
	}

	private long say(String module, long record, com.ergo.connect.TestUsers.Login who, String type, String text)
			throws Exception {
		return id("comment " + text, call(post("/api/comments"), who, """
				{"linkedModule": "%s", "linkedRecordId": %d, "commentType": %s, "text": "%s", "parentCommentId": null,
				 "query": false, "mentionedUserIds": []}""".formatted(module, record, type == null ? "null" : "\"" + type + "\"",
				text)).andExpect(status().isCreated()).andReturn());
	}

	/** Every GET url worth fetching: the id-based ones with the world's ids, and every list that takes no id. */
	protected List<String> allGetUrls(World w) {
		java.util.Set<String> urls = new java.util.TreeSet<>(recordUrls(w).values());
		urls.add("/api/comments?linkedModule=quotation&linkedRecordId=" + w.quote());
		context.getBeansOfType(org.springframework.web.servlet.mvc.method.annotation.RequestMappingHandlerMapping.class).values().forEach(mapping ->
				mapping.getHandlerMethods().forEach((info, method) -> {
					if (info.getMethodsCondition().getMethods().stream().anyMatch(v -> v.name().equals("GET"))) {
						info.getPatternValues().stream().filter(p -> p.startsWith("/api/") && !p.contains("{")).forEach(urls::add);
					}
				}));
		return new ArrayList<>(urls);
	}

	@org.springframework.beans.factory.annotation.Autowired
	protected org.springframework.context.ApplicationContext context;

	/** url to the whole answer, as this person gets it. */
	protected Map<String, String> fetch(com.ergo.connect.TestUsers.Login who, List<String> urls) throws Exception {
		Map<String, String> answers = new LinkedHashMap<>();
		for (String url : urls) {
			try {
				answers.put(url, mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get(url).header(HttpHeaders.AUTHORIZATION, who.bearer()))
					.andReturn()
					.getResponse()
					.getContentAsString(java.nio.charset.StandardCharsets.UTF_8));
			}
			catch (Exception ex) {
				answers.put(url, "");
			}
		}
		return answers;
	}

	/** Every id-based GET endpoint, filled with the world's ids (the T3 and T4 sweeps read all of them). */
	protected Map<String, String> recordUrls(World w) {
		Map<String, String> u = new LinkedHashMap<>();
		u.put("RFQ", "/api/rfqs/" + w.rfq());
		u.put("RFQ history", "/api/rfqs/" + w.rfq() + "/history");
		u.put("RFQ documents", "/api/rfqs/" + w.rfq() + "/documents");
		u.put("RFQ parts", "/api/rfqs/" + w.rfq() + "/parts");
		u.put("RFQ quotes", "/api/rfqs/" + w.rfq() + "/quotes");
		u.put("RFQ customer quotations", "/api/rfqs/" + w.rfq() + "/customer-quotes");
		u.put("RFQ document content", "/api/rfqs/" + w.rfq() + "/documents/" + w.rfqDoc() + "/content");
		u.put("quote", "/api/quotes/" + w.quote());
		u.put("quote documents", "/api/quotes/" + w.quote() + "/documents");
		u.put("quote versions", "/api/quotes/" + w.quote() + "/versions");
		u.put("quote document content", "/api/quotes/" + w.quote() + "/documents/" + w.quoteDoc() + "/content");
		u.put("sample project", "/api/npd/" + w.sampleProject());
		u.put("sample project history", "/api/npd/" + w.sampleProject() + "/history");
		u.put("OFP project", "/api/npd/" + w.ofpProject());
		u.put("OFP project history", "/api/npd/" + w.ofpProject() + "/history");
		u.put("Sample PO", "/api/npd/sample-pos/" + w.samplePo());
		u.put("Sample PO history", "/api/npd/sample-pos/" + w.samplePo() + "/history");
		u.put("production PO", "/api/ofp/production-pos/" + w.productionPo());
		u.put("production PO history", "/api/ofp/production-pos/" + w.productionPo() + "/history");
		u.put("order", "/api/ofp/orders/" + w.order());
		u.put("order history", "/api/ofp/orders/" + w.order() + "/history");
		u.put("shipment POD", "/api/ofp/shipments/" + w.shipment() + "/pod");
		u.put("inspection", "/api/quality/inspections/" + w.inspection());
		u.put("NCR", "/api/quality/ncrs/" + w.ncr());
		u.put("NCR history", "/api/quality/ncrs/" + w.ncr() + "/history");
		u.put("CAPA evidence", "/api/quality/ncrs/" + w.ncr() + "/capa-actions/" + w.capaAction() + "/evidence");
		u.put("deviation", "/api/quality/deviations/" + w.deviation());
		u.put("document (RFQ drawing)", "/api/documents/" + w.rfqDoc());
		u.put("document content", "/api/documents/" + w.rfqDoc() + "/content");
		u.put("document (quote sheet)", "/api/documents/" + w.quoteDoc());
		u.put("comments of the RFQ", "/api/comments?linkedModule=rfq&linkedRecordId=" + w.rfq());
		u.put("company", "/api/companies/" + customer);
		u.put("company contacts", "/api/companies/" + customer + "/contacts");
		u.put("company registration", "/api/companies/" + customer + "/registration");
		u.put("company financial", "/api/companies/" + customer + "/financial");
		u.put("company assessments", "/api/companies/" + customer + "/assessments");
		return u;
	}

	private void step(long order, String action) throws Exception {
		call(post("/api/ofp/orders/{id}/" + action, order), ergoOfp, "{}").andExpect(status().isOk());
	}

}
