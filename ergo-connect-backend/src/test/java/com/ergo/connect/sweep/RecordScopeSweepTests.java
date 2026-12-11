package com.ergo.connect.sweep;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;

import com.ergo.connect.TestUsers.Login;

/**
 * Deep test plan T3: record scope (SRS 8.2), the second layer of access control. One complete set of records of
 * customer A and supplier X (see {@link WorldSupport}) is opened through every id-based GET endpoint by people who have
 * no business with it: customer B and its teams, KAMs with no accounts for A, and suppliers that took no part.
 * <ul>
 * <li>control: ERGO Management must get the record, otherwise the url or the fixture is wrong and the test says so;</li>
 * <li>every outsider must be refused with 403 or 404, never 200 and never a 5xx;</li>
 * <li>and the answer for the real id must equal the answer for an id that does not exist, so a refusal cannot be used
 * to find out which ids are taken.</li>
 * </ul>
 */
class RecordScopeSweepTests extends WorldSupport {

	private Map<String, Login> outsiders() {
		Map<String, Login> who = new LinkedHashMap<>();
		who.put("customer B RFQ", buyerB);
		who.put("customer B NPD", npdB);
		who.put("customer B OFP", ofpB);
		who.put("customer B Quality", qualB);
		who.put("ERGO KAM of customer B only", kamB);
		who.put("ERGO KAM with no accounts", kamNone);
		who.put("supplier Y (took no part)", sellerY);
		who.put("supplier Z (took no part)", sellerZ);
		return who;
	}

	/** The same url pointing at an id nobody has: the record's own id is the first number of the path or the query. */
	private static String ghost(String url) {
		return url.contains("linkedRecordId=") ? url.replaceAll("linkedRecordId=\\d+", "linkedRecordId=999999999")
				: url.replaceFirst("/\\d+", "/999999999");
	}

	private List<String> problems(World w, Map<String, Login> who) {
		List<String> wrong = new ArrayList<>();
		int checks = 0;
		for (Map.Entry<String, String> url : recordUrls(w).entrySet()) {
			int control = send(get(url.getValue()), ergoMgmt, null);
			if (control / 100 != 2) {
				wrong.add("CONTROL: " + url.getKey() + " " + url.getValue() + " gave " + control
						+ " to ERGO Management (url or fixture is wrong)");
			}
			String ghost = ghost(url.getValue());
			for (Map.Entry<String, Login> person : who.entrySet()) {
				int real = send(get(url.getValue()), person.getValue(), null);
				int fake = send(get(ghost), person.getValue(), null);
				checks++;
				if (real != 403 && real != 404) {
					wrong.add("LEAK: " + person.getKey() + " got " + real + " on " + url.getKey() + " " + url.getValue());
				}
				else if (real != fake) {
					wrong.add("EXISTENCE: " + person.getKey() + " gets " + real + " for the real " + url.getKey() + " but "
							+ fake + " for an id that does not exist");
				}
			}
		}
		System.out.printf("T3: %d (record x person) checks%n", checks);
		return wrong;
	}

	@Test
	void nobodyOutsideTheRecordsCompaniesCanOpenOrDetectThem() throws Exception {
		assertThat(problems(world(), outsiders())).as("record scope problems").isEmpty();
	}

	/** Guards against a vacuous pass: with customer A own buyer among the people, the sweep must report leaks. */
	@Test
	void theSweepDoesReportALeakWhenAnInsiderIsTreatedAsAnOutsider() throws Exception {
		Map<String, Login> insider = new LinkedHashMap<>();
		insider.put("customer A RFQ (the owner)", buyer);
		assertThat(problems(world(), insider)).as("leaks reported for the owner").anyMatch(p -> p.startsWith("LEAK"));
	}

}
