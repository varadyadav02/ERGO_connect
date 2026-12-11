package com.ergo.connect.sweep;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeSet;
import java.util.regex.Pattern;

import org.junit.jupiter.api.Test;
import org.springframework.http.HttpHeaders;
import org.springframework.web.servlet.mvc.method.annotation.RequestMappingHandlerMapping;

import com.ergo.connect.TestUsers.Login;

/**
 * Deep test plan T4: the hidden-data scanner. {@link WorldSupport#world()} plants values that can be told apart from any
 * other data (a customer target of 77.77, a supplier price of 91.37, ERGO's price of 123.41 and the margin that follows,
 * an internal note, comment and file name, each side's own comment) and the names, codes and e-mails of both companies.
 * Then every GET endpoint a person can reach is fetched as each customer-side, supplier-side and outside role, and the
 * whole of every answer, keys and values, is searched for what that audience must never see. Searching the values catches
 * a leak even under a renamed field, which a check of field names would miss.
 * <ul>
 * <li>customer side: the supplier's price, the margin, ERGO-only text, the supplier's own comment, the supplier's identity;</li>
 * <li>supplier side: the customer's target, ERGO's price, the margin, ERGO-only text, the customer's comment and identity;</li>
 * <li>an outsider (another customer or an uninvolved supplier): everything above and the part number.</li>
 * </ul>
 */
class LeakScannerTests extends WorldSupport {

	/** What one audience must not find in any answer: a label for the report, and how to recognise it. */
	private record Forbidden(String label, Pattern pattern) {
	}

	private static Forbidden text(String label, String value) {
		return new Forbidden(label, Pattern.compile(Pattern.quote(value)));
	}

	/** An exact decimal: not part of a longer number or a time (so 32.04 does not match 16:44:32.047Z), trailing zeros allowed. */
	private static Forbidden amount(String label, String value) {
		return new Forbidden(label, Pattern.compile("(?<![0-9.:])" + Pattern.quote(value) + "0*(?![0-9])"));
	}

	/** A truncated percentage such as 35.06 for 35.0662: the start of a number. */
	private static Forbidden percent(String label, String value) {
		return new Forbidden(label, Pattern.compile("(?<![0-9.:])" + Pattern.quote(value)));
	}

	private String nameOf(long company) {
		return jdbc.queryForObject("SELECT company_name FROM companies WHERE company_id = ?", String.class, company);
	}

	private String codeOf(long company) {
		return jdbc.queryForObject("SELECT company_code FROM companies WHERE company_id = ?", String.class, company);
	}

	private List<Forbidden> emailsOf(long company) {
		return jdbc.queryForList("SELECT email FROM users WHERE company_id = ?", String.class, company)
			.stream()
			.map(e -> text("e-mail " + e, e))
			.toList();
	}

	private List<Forbidden> internal(Tokens t) {
		return List.of(amount("the margin amount " + t.marginAmount(), t.marginAmount()),
				percent("the margin percentage " + t.marginPercent(), t.marginPercent()),
				text("ERGO's internal note", t.internalNote()), text("an ERGO internal comment", t.internalComment()),
				text("ERGO's internal file", t.internalFile()));
	}

	private List<Forbidden> forCustomerSide(World w) {
		List<Forbidden> f = new ArrayList<>(internal(w.tokens()));
		f.add(amount("the supplier's price", w.tokens().supplierPrice()));
		f.add(text("the supplier's own comment", w.tokens().supplierComment()));
		f.add(text("the supplier's name", nameOf(supplierX)));
		f.add(text("the supplier's code", codeOf(supplierX)));
		f.addAll(emailsOf(supplierX));
		return f;
	}

	private List<Forbidden> forSupplierSide(World w) {
		List<Forbidden> f = new ArrayList<>(internal(w.tokens()));
		f.add(amount("the customer's target price", w.tokens().target()));
		f.add(amount("ERGO's price to the customer", w.tokens().ergoPrice()));
		f.add(text("the customer's own comment", w.tokens().customerComment()));
		f.add(text("the customer's name", nameOf(customer)));
		f.add(text("the customer's code", codeOf(customer)));
		f.addAll(emailsOf(customer));
		return f;
	}

	private List<Forbidden> forOutsiders(World w) {
		List<Forbidden> f = new ArrayList<>(forCustomerSide(w));
		f.addAll(forSupplierSide(w));
		f.add(text("the part number", w.partNumber()));
		return f;
	}

	private static List<String> leaks(String who, Map<String, String> answers, List<Forbidden> forbidden) {
		List<String> found = new ArrayList<>();
		answers.forEach((url, body) -> {
			for (Forbidden f : forbidden) {
				var match = f.pattern().matcher(body);
				if (match.find()) {
					int from = Math.max(0, match.start() - 40);
					found.add(who + " can read " + f.label() + " at " + url + ": ..."
							+ body.substring(from, Math.min(body.length(), match.end() + 40)).replace('\n', ' ') + "...");
				}
			}
		});
		return found;
	}

	private static boolean anywhere(Map<String, String> answers, Forbidden f) {
		return answers.values().stream().anyMatch(b -> f.pattern().matcher(b).find());
	}

	@Test
	void everyAudienceSeesOnlyWhatItMay() throws Exception {
		World w = world();
		List<String> urls = allGetUrls(w);
		Tokens t = w.tokens();
		List<String> problems = new ArrayList<>();

		Map<String, Login> customerSide = new LinkedHashMap<>();
		customerSide.put("customer RFQ", buyer);
		customerSide.put("customer NPD", npdA);
		customerSide.put("customer OFP", ofpA);
		customerSide.put("customer Quality", qualA);
		customerSide.put("customer KAM", custKamA);
		Map<String, Login> supplierSide = new LinkedHashMap<>();
		supplierSide.put("supplier RFQ", sellerX);
		supplierSide.put("supplier NPD", npdSup);
		supplierSide.put("supplier Quality", qualSup);
		supplierSide.put("supplier OFP", ofpSup);
		Map<String, Login> outsiders = new LinkedHashMap<>();
		outsiders.put("customer B RFQ", buyerB);
		outsiders.put("customer B NPD", npdB);
		outsiders.put("customer B OFP", ofpB);
		outsiders.put("customer B Quality", qualB);
		outsiders.put("supplier Y", sellerY);
		outsiders.put("supplier Z", sellerZ);

		// controls: what the sweep looks for really is in the data, and the people who may see their own really do
		Map<String, String> ergo = fetch(ergoMgmt, urls);
		for (Forbidden planted : List.of(text("target price", t.target()), text("supplier price", t.supplierPrice()),
				text("ERGO price", t.ergoPrice()), text("internal note", t.internalNote()),
				text("internal comment", t.internalComment()), text("customer comment", t.customerComment()),
				text("supplier comment", t.supplierComment()), text("internal file", t.internalFile()))) {
			if (!anywhere(ergo, planted)) {
				problems.add("CONTROL: ERGO Management never gets the planted " + planted.label() + " from any url");
			}
		}
		Map<String, String> ownCustomer = fetch(buyer, urls);
		for (Forbidden own : List.of(text("own target price", t.target()), text("ERGO's price", t.ergoPrice()),
				text("own comment", t.customerComment()))) {
			if (!anywhere(ownCustomer, own)) {
				problems.add("CONTROL: the customer never gets its " + own.label());
			}
		}
		Map<String, String> ownSupplier = fetch(sellerX, urls);
		for (Forbidden own : List.of(text("own price", t.supplierPrice()), text("own comment", t.supplierComment()))) {
			if (!anywhere(ownSupplier, own)) {
				problems.add("CONTROL: the supplier never gets its " + own.label());
			}
		}

		int fetched = 0;
		for (var who : customerSide.entrySet()) {
			Map<String, String> answers = fetch(who.getValue(), urls);
			fetched += answers.size();
			problems.addAll(leaks(who.getKey(), answers, forCustomerSide(w)));
		}
		for (var who : supplierSide.entrySet()) {
			Map<String, String> answers = fetch(who.getValue(), urls);
			fetched += answers.size();
			problems.addAll(leaks(who.getKey(), answers, forSupplierSide(w)));
		}
		for (var who : outsiders.entrySet()) {
			Map<String, String> answers = fetch(who.getValue(), urls);
			fetched += answers.size();
			problems.addAll(leaks(who.getKey(), answers, forOutsiders(w)));
		}
		System.out.printf("T4: %d urls x %d people = %d answers searched; margin %s / %s%n", urls.size(),
				customerSide.size() + supplierSide.size() + outsiders.size(), fetched, t.marginAmount(),
				t.marginPercent());
		assertThat(problems).as("hidden data reaching the wrong audience").isEmpty();
	}

	/** Guards against a vacuous pass: ERGO Management, who sees everything, must trip the scanner for every audience. */
	@Test
	void theScannerDoesReportWhatERGOCanSeeAndNobodyElse() throws Exception {
		World w = world();
		Map<String, String> ergo = fetch(ergoMgmt, allGetUrls(w));
		assertThat(leaks("ERGO", ergo, forCustomerSide(w))).as("leaks found in ERGO's answers (customer list)").isNotEmpty();
		assertThat(leaks("ERGO", ergo, forSupplierSide(w))).as("leaks found in ERGO's answers (supplier list)").isNotEmpty();
	}

}
