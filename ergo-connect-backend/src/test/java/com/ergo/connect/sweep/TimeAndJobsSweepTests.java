package com.ergo.connect.sweep;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.time.LocalDate;
import java.time.ZoneId;
import java.util.List;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

import com.ergo.connect.communication.domain.OverdueReminders;
import com.ergo.connect.common.security.AccessPolicy;
import com.ergo.connect.quality.domain.DeviationService;

/**
 * Deep test plan T9 (time and scheduled jobs), the parts that need the whole scenario: the overdue reminder starts the
 * day AFTER the due date (a due date of today is not late), is sent once per person per day however often the job runs,
 * and keeps coming each following day; a deviation expires the day after its end date and a second run changes nothing;
 * the business day is the Indian day; an older permission snapshot never replaces a newer one. Module switches pausing
 * both jobs are covered by StrictSwitchSideChannelTests; the token and session windows by TokenWindowTests.
 */
class TimeAndJobsSweepTests extends WorldSupport {

	@Autowired
	OverdueReminders reminders;

	@Autowired
	DeviationService deviationService;

	@Autowired
	AccessPolicy policy;

	@AfterEach
	void restoreVersionAndSwitches() {
		jdbc.update("UPDATE access_config SET version = version + 1");
		policy.refresh();
	}

	private long reminderRows(String itemKey, LocalDate day) {
		return jdbc.queryForObject("SELECT count(*) FROM notifications WHERE dedupe_key LIKE ?", Long.class,
				"%" + itemKey + ":" + day);
	}

	@Test
	void aReminderStartsTheDayAfterTheDueDateIsSentOncePerDayAndKeepsComing() throws Exception {
		World w = world();
		String n = w.partNumber();
		LocalDate due = LocalDate.now();
		jdbc.update("UPDATE ncrs SET target_closure_date = ? WHERE ncr_id = ?", due, w.ncr());
		jdbc.update("UPDATE capa_actions SET target_date = ? WHERE capa_action_id = ?", due, w.capaAction());
		long rfq = reviewedRfq(buyer, "TJ-" + n);
		distribute(rfq, supplierX, parts(rfq));
		long invitation = quoteOf(sellerX, rfq, "TJ-" + n);
		jdbc.update("UPDATE rfq_supplier_assignments SET response_due_date = ? WHERE assignment_id = ?", due, invitation);
		List<String> keys = List.of("ncr:" + w.ncr(), "capa:" + w.capaAction(), "quote:" + invitation);

		reminders.scan(due); // due today: not late yet
		for (String key : keys) {
			assertThat(reminderRows(key, due)).as(key + " on its due date").isZero();
			assertThat(reminderRows(key, due.plusDays(1))).as(key + " before the day after").isZero();
		}

		reminders.scan(due.plusDays(1)); // the day after: late
		long[] first = new long[keys.size()];
		for (int i = 0; i < keys.size(); i++) {
			first[i] = reminderRows(keys.get(i), due.plusDays(1));
			assertThat(first[i]).as(keys.get(i) + " the day after its due date").isGreaterThan(0);
		}

		reminders.scan(due.plusDays(1)); // the job runs again the same day: nothing doubled
		reminders.scan(due.plusDays(1));
		for (int i = 0; i < keys.size(); i++) {
			assertThat(reminderRows(keys.get(i), due.plusDays(1))).as(keys.get(i) + " after the job ran three times")
				.isEqualTo(first[i]);
		}

		reminders.scan(due.plusDays(2)); // the next day it is still late: reminded again
		for (int i = 0; i < keys.size(); i++) {
			assertThat(reminderRows(keys.get(i), due.plusDays(2))).as(keys.get(i) + " the next day").isEqualTo(first[i]);
		}

		// a submitted quote is no longer late
		submitQuote(invitation, sellerX, "90");
		reminders.scan(due.plusDays(3));
		assertThat(reminderRows("quote:" + invitation, due.plusDays(3))).as("a submitted quote").isZero();
	}

	@Test
	void aDeviationExpiresTheDayAfterItsEndDateAndASecondRunChangesNothing() throws Exception {
		World w = world();
		long deviation = w.deviation();
		jdbc.update("UPDATE deviations SET current_status = 'APPROVED', validity_end_date = ? WHERE deviation_id = ?",
				LocalDate.now(), deviation);

		deviationService.expireOverdueDeviations();
		assertThat(deviationStatus(deviation)).as("end date today: still valid").isEqualTo("APPROVED");

		jdbc.update("UPDATE deviations SET validity_end_date = ? WHERE deviation_id = ?", LocalDate.now().minusDays(1),
				deviation);
		long audit = jdbc.queryForObject("SELECT coalesce(max(audit_log_id), 0) FROM audit_logs", Long.class);
		deviationService.expireOverdueDeviations();
		assertThat(deviationStatus(deviation)).as("end date yesterday").isEqualTo("EXPIRED");
		assertThat(jdbc.queryForObject("""
				SELECT count(*) FROM audit_logs WHERE audit_log_id > ? AND record_id = ? AND new_value = 'EXPIRED'""",
				Long.class, audit, deviation)).as("the expiry is in the audit trail, once").isEqualTo(1);

		long afterFirst = jdbc.queryForObject("SELECT coalesce(max(audit_log_id), 0) FROM audit_logs", Long.class);
		deviationService.expireOverdueDeviations();
		assertThat(jdbc.queryForObject("SELECT coalesce(max(audit_log_id), 0) FROM audit_logs", Long.class))
			.as("the job ran again: nothing written").isEqualTo(afterFirst);
		assertThat(deviationStatus(deviation)).isEqualTo("EXPIRED");
	}

	@Test
	void aDeviationWhoseValidityEndsTodayCanStillBeApprovedButNotOneThatEndedYesterday() throws Exception {
		World w = world();
		long deviation = w.deviation();
		call(post("/api/quality/deviations/{id}/start-review", deviation), ergoMgmt, null).andExpect(status().isOk());
		jdbc.update("UPDATE deviations SET validity_end_date = ? WHERE deviation_id = ?", LocalDate.now().minusDays(1),
				deviation);
		call(post("/api/quality/deviations/{id}/approve", deviation), ergoMgmt, "{}")
			.andExpect(status().isUnprocessableContent());
		assertThat(deviationStatus(deviation)).isNotEqualTo("APPROVED");

		jdbc.update("UPDATE deviations SET validity_end_date = ? WHERE deviation_id = ?", LocalDate.now(), deviation);
		call(post("/api/quality/deviations/{id}/approve", deviation), ergoMgmt, "{}").andExpect(status().isOk());
	}

	private String deviationStatus(long deviation) {
		return jdbc.queryForObject("SELECT current_status FROM deviations WHERE deviation_id = ?", String.class, deviation);
	}

	@Test
	void theBusinessDayIsTheIndianDayWhateverTheMachineSays() {
		assertThat(ZoneId.systemDefault()).isEqualTo(ZoneId.of("Asia/Kolkata"));
		assertThat(LocalDate.now()).isEqualTo(LocalDate.now(ZoneId.of("Asia/Kolkata")));
	}

	@Test
	void anOlderPermissionSnapshotNeverReplacesANewerOneButANewerOneAlwaysDoes() {
		long version = AccessPolicy.version();
		jdbc.update("UPDATE access_config SET version = ?", version - 1); // a slow refresh reading an older state
		policy.refresh();
		assertThat(AccessPolicy.version()).as("older snapshot ignored").isEqualTo(version);

		jdbc.update("UPDATE access_config SET version = ?", version + 1);
		policy.refresh();
		assertThat(AccessPolicy.version()).as("newer snapshot installed").isEqualTo(version + 1);
	}

}
