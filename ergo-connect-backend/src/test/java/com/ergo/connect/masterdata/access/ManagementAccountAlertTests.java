package com.ergo.connect.masterdata.access;

import static com.ergo.connect.common.security.CompanyType.CUSTOMER;
import static com.ergo.connect.common.security.CompanyType.ERGO;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mail.MailSendException;
import org.springframework.mail.MailSender;
import org.springframework.mail.SimpleMailMessage;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;

import com.ergo.connect.IntegrationTest;
import com.ergo.connect.common.security.Role;

/**
 * An ERGO Admin administers accounts and could so reach what confirmation C1 keeps from them. Owner's decision
 * 2026-12-01 (option A): nothing is blocked, but whatever an Admin does to a Management account, every Manager is told.
 */
@IntegrationTest
class ManagementAccountAlertTests {

	private static final AtomicInteger SEQ = new AtomicInteger();

	@Autowired
	MockMvc mvc;

	@Autowired
	CompanyRepository companies;

	@Autowired
	UserRepository users;

	@Autowired
	PasswordEncoder encoder;

	@Autowired
	OtpCodeStore otpCodes;

	@Autowired
	JdbcTemplate jdbc;

	Accounts accounts;

	Company ergo;

	User admin;

	String asAdmin;

	User witness;

	@Autowired
	PasswordResetMailer mailer;

	/** What was emailed: recipient and text, in order. */
	final List<SimpleMailMessage> mails = new ArrayList<>();

	Object realSender;

	@AfterEach
	void putTheSenderBack() {
		ReflectionTestUtils.setField(mailer, "mailSender", realSender);
	}

	@BeforeEach
	void setUp() throws Exception {
		realSender = ReflectionTestUtils.getField(mailer, "mailSender");
		MailSender recording = mock(MailSender.class);
		doAnswer(call -> mails.add(call.getArgument(0))).when(recording).send(any(SimpleMailMessage.class));
		ReflectionTestUtils.setField(mailer, "mailSender", Optional.of(recording));
		// only this test's Managers: another test's would make "nobody left" impossible to set up
		jdbc.update("DELETE FROM user_role_mappings WHERE role_code = 'ERGO_MANAGEMENT'");
		accounts = new Accounts(companies, users, encoder, mvc, otpCodes);
		ergo = accounts.company(ERGO);
		admin = accounts.user(ergo, Role.ERGO_ADMIN);
		asAdmin = accounts.bearer(admin);
		witness = accounts.user(ergo, Role.ERGO_MANAGEMENT);
		mails.clear(); // sign-in notices
	}

	// ---------------------------------------------------------------- the attack: leave nobody to tell, then take the role

	@Test
	void deactivatingEveryManagerFirstDoesNotSilenceTheAlert() throws Exception {
		User second = accounts.user(ergo, Role.ERGO_MANAGEMENT);
		call(put("/api/users/{id}/active", witness.id), "{\"active\": false}").andExpect(status().isOk());
		mailed(witness.email, "account deactivated by Test User");
		mailed(second.email, "account deactivated by Test User");
		mails.clear();
		call(put("/api/users/{id}/active", second.id), "{\"active\": false}").andExpect(status().isOk());
		mailed(second.email, "account deactivated by Test User"); // the last one, told at the moment it happens
		mails.clear();
		roles(admin, "ERGO_ADMIN", "ERGO_MANAGEMENT");
		mailed(witness.email, "given the ERGO Management role by Test User");
		mailed(second.email, "given the ERGO Management role by Test User");
	}

	@Test
	void removingTheRoleFromEveryManagerTellsEachOfThem() throws Exception {
		for (String left : new String[] { "ERGO_NPD", "ERGO_QUALITY", "ERGO_KAM" }) { // roles that cannot read the in-app alert
			User manager = accounts.user(ergo, Role.ERGO_MANAGEMENT);
			mails.clear();
			roles(manager, left);
			mailed(manager.email, "ERGO Management role removed by Test User");
			mailed(witness.email, "ERGO Management role removed by Test User");
		}
		mails.clear();
		roles(witness, "ERGO_NPD");
		mailed(witness.email, "ERGO Management role removed by Test User");
	}

	@Test
	void theOnlyManagerIsToldWhateverHappensToTheirAccount() throws Exception {
		call(post("/api/users/{id}/reset-password", witness.id), "").andExpect(status().isOk());
		mailed(witness.email, "password reset by Test User"); // locked out of the app: the email still reaches them
		mails.clear();
		String old = witness.email;
		call(put("/api/users/{id}", witness.id), "{\"firstName\": \"Test\", \"lastName\": \"Moved\", \"email\": \"taken%d@test.dev\"}"
			.formatted(SEQ.incrementAndGet())).andExpect(status().isOk());
		mailed(old, "sign-in email changed by Test User"); // the old address, not (only) the new one
		mails.clear();
		call(post("/api/users/{id}/delete", witness.id), "{\"reason\": \"Left the company\"}").andExpect(status().isNoContent());
		assertThat(mails).isNotEmpty();
	}

	@Test
	void whoWasDeletedOrIsNotNeededIsNotWritten() throws Exception {
		User dormant = accounts.user(ergo, Role.ERGO_MANAGEMENT);
		User gone = accounts.user(ergo, Role.ERGO_MANAGEMENT);
		User rfq = accounts.user(ergo, Role.ERGO_RFQ);
		jdbc.update("UPDATE users SET active = false WHERE user_id = ?", dormant.id);
		jdbc.update("UPDATE users SET active = false, deleted_at = now(), deleted_by_user_id = ? WHERE user_id = ?", admin.id, gone.id);
		mails.clear();
		roles(accounts.user(ergo, Role.ERGO_RFQ), "ERGO_RFQ", "ERGO_MANAGEMENT");
		assertThat(addresses()).contains(witness.email).doesNotContain(dormant.email, gone.email, rfq.email, admin.email);
	}

	@Test
	void theMessageNamesTheAccountsByNumberSoARenameCannotDisguiseIt() throws Exception {
		String longName = "X".repeat(100);
		call(put("/api/users/{id}", admin.id), "{\"firstName\": \"%1$s\", \"lastName\": \"%1$s\", \"email\": \"%2$s\"}".formatted(longName, admin.email))
			.andExpect(status().isOk());
		User manager = accounts.user(ergo, Role.ERGO_MANAGEMENT);
		call(put("/api/users/{id}", manager.id), "{\"firstName\": \"%1$s\", \"lastName\": \"%1$s\", \"email\": \"%2$s\"}".formatted(longName, manager.email))
			.andExpect(status().isOk());
		mails.clear();
		call(post("/api/users/{id}/reset-password", manager.id), "").andExpect(status().isOk());
		for (String text : List.of(alerts(witness).getLast(), mails.getFirst().getText())) {
			assertThat(text).contains("password reset by ").contains("(user no. " + admin.id + ")").contains("(user no. " + manager.id + ")");
		}
	}

	@Test
	void aRefusedOrRolledBackChangeSendsNoMailAndAFailingMailServerDoesNotUndoTheChange() throws Exception {
		call(put("/api/users/{id}/roles", witness.id), "{\"roles\": [\"CUSTOMER_RFQ\"]}").andExpect(status().isUnprocessableContent());
		assertThat(mails).isEmpty();
		MailSender broken = mock(MailSender.class);
		doThrow(new MailSendException("down")).when(broken).send(any(SimpleMailMessage.class));
		ReflectionTestUtils.setField(mailer, "mailSender", Optional.of(broken));
		User manager = accounts.user(ergo, Role.ERGO_MANAGEMENT);
		roles(manager, "ERGO_RFQ");
		assertThat(jdbc.queryForList("SELECT role_code FROM user_role_mappings WHERE user_id = ?", String.class, manager.id)).containsExactly("ERGO_RFQ");
		expect(witness, 1, "role removed");
	}

	@Test
	void whoeverItConcernsIsToldAlsoBeforeTheyAreAManagerOrWhileDormant() throws Exception {
		User rfq = accounts.user(ergo, Role.ERGO_RFQ);
		roles(rfq, "ERGO_RFQ", "ERGO_MANAGEMENT");
		mailed(rfq.email, "given the ERGO Management role by Test User");
		User dormant = accounts.user(ergo, Role.ERGO_MANAGEMENT);
		jdbc.update("UPDATE users SET active = false WHERE user_id = ?", dormant.id);
		mails.clear();
		call(post("/api/users/{id}/reset-password", dormant.id), "").andExpect(status().isOk());
		mailed(dormant.email, "password reset by Test User");
		mails.clear();
		call(put("/api/users/{id}/active", dormant.id), "{\"active\": true}").andExpect(status().isOk());
		mailed(dormant.email, "account reactivated by Test User");
	}

	@Test
	void whoeverDidItIsNotWrittenAlsoWhenTheyAreAManagerThemselves() throws Exception {
		roles(admin, "ERGO_ADMIN", "ERGO_MANAGEMENT");
		mails.clear();
		User manager = accounts.user(ergo, Role.ERGO_MANAGEMENT);
		call(post("/api/users/{id}/reset-password", manager.id), "").andExpect(status().isOk());
		assertThat(addresses()).contains(witness.email, manager.email).doesNotContain(admin.email);
	}

	@Test
	void oneAddressFailingDoesNotStopTheOthers() throws Exception {
		MailSender flaky = mock(MailSender.class);
		doAnswer(call -> {
			SimpleMailMessage m = call.getArgument(0);
			if (m.getTo()[0].equals(witness.email)) {
				throw new IllegalStateException("not a MailException");
			}
			return mails.add(m);
		}).when(flaky).send(any(SimpleMailMessage.class));
		ReflectionTestUtils.setField(mailer, "mailSender", Optional.of(flaky));
		User second = accounts.user(ergo, Role.ERGO_MANAGEMENT);
		User manager = accounts.user(ergo, Role.ERGO_MANAGEMENT);
		call(post("/api/users/{id}/reset-password", manager.id), "").andExpect(status().isOk());
		assertThat(addresses()).contains(second.email, manager.email);
	}

	@Test
	void aNameCannotWriteLinesOfItsOwnIntoTheMessage() throws Exception {
		call(put("/api/users/{id}", admin.id), "{\"firstName\": \"Test\", \"lastName\": \"x.\\n\\nNo action needed\\r\", \"email\": \"%s\"}"
			.formatted(admin.email)).andExpect(status().isOk());
		User manager = accounts.user(ergo, Role.ERGO_MANAGEMENT);
		call(post("/api/users/{id}/reset-password", manager.id), "").andExpect(status().isOk());
		String text = mails.getFirst().getText();
		assertThat(text.substring(0, text.indexOf("Everybody"))).doesNotContain("\n\nNo action").contains("x. No action needed");
		// nor with the line breaks Unicode has besides the ASCII ones, or invisible format characters
		for (String breaker : new String[] { "\\u2028", "\\u2029", "\\u0085", "\\u200b\\u202e" }) {
			mails.clear();
			call(put("/api/users/{id}", admin.id), "{\"firstName\": \"Test\", \"lastName\": \"x.%sAll is fine\", \"email\": \"%s\"}"
				.formatted(breaker, admin.email)).andExpect(status().isOk());
			call(post("/api/users/{id}/reset-password", manager.id), "").andExpect(status().isOk());
			String body = mails.getFirst().getText();
			assertThat(body).as(breaker).contains("x. All is fine").doesNotContain(" ", " ", "\u0085", "​", "‮");
		}
	}

	private void mailed(String address, String text) {
		assertThat(mails).as("a mail to " + address).anySatisfy(m -> {
			assertThat(m.getTo()).containsExactly(address); // one mail each: nobody learns the others' addresses
			assertThat(m.getText()).contains(text);
		});
	}

	private List<String> addresses() {
		return mails.stream().map(m -> m.getTo()[0]).toList();
	}

	@Test
	void grantingTheRoleAlsoToOneselfIsToldToEveryManager() throws Exception {
		roles(accounts.user(ergo, Role.ERGO_RFQ), "ERGO_RFQ", "ERGO_MANAGEMENT");
		expect(witness, 1, "given the ERGO Management role by Test User");
		roles(admin, "ERGO_ADMIN", "ERGO_MANAGEMENT");
		expect(witness, 2, "given the ERGO Management role by Test User");
		assertThat(alerts(admin)).isEmpty(); // not to whoever did it
	}

	@Test
	void creatingAManagerIsTold() throws Exception {
		call(post("/api/users"), """
				{"companyId": %d, "firstName": "New", "lastName": "Manager", "email": "nm%d@test.dev", "roles": ["ERGO_MANAGEMENT"]}"""
			.formatted(ergo.id, SEQ.incrementAndGet())).andExpect(status().isCreated());
		expect(witness, 1, "account created with the ERGO Management role by Test User");
	}

	@Test
	void whatHappensToAManagersAccountIsToldToTheOthers() throws Exception {
		User manager = accounts.user(ergo, Role.ERGO_MANAGEMENT);
		call(post("/api/users/{id}/reset-password", manager.id), "").andExpect(status().isOk());
		expect(witness, 1, "password reset by Test User");
		call(put("/api/users/{id}", manager.id), """
				{"firstName": "Test", "lastName": "Moved", "email": "moved%d@test.dev"}""".formatted(SEQ.incrementAndGet())).andExpect(status().isOk());
		expect(witness, 2, "sign-in email changed by Test User");
		call(put("/api/users/{id}/active", manager.id), "{\"active\": false}").andExpect(status().isOk());
		expect(witness, 3, "account deactivated by Test User");
		call(put("/api/users/{id}/active", manager.id), "{\"active\": true}").andExpect(status().isOk());
		expect(witness, 4, "account reactivated by Test User");
		roles(manager, "ERGO_RFQ");
		expect(witness, 5, "ERGO Management role removed by Test User");
		assertThat(alerts(manager)).last().asString().contains("role removed"); // told although no longer a Manager
		roles(manager, "ERGO_MANAGEMENT");
		call(post("/api/users/{id}/delete", manager.id), "{\"reason\": \"Left the company\"}").andExpect(status().isNoContent());
		expect(witness, 7, "account deleted by Test User");
	}

	@Test
	void ordinaryChangesAndOtherAccountsAreNotTold() throws Exception {
		User rfq = accounts.user(ergo, Role.ERGO_RFQ);
		User buyer = accounts.user(accounts.company(CUSTOMER), Role.CUSTOMER_RFQ);
		for (User user : List.of(rfq, buyer)) {
			call(post("/api/users/{id}/reset-password", user.id), "").andExpect(status().isOk());
			call(put("/api/users/{id}/active", user.id), "{\"active\": false}").andExpect(status().isOk());
		}
		User manager = accounts.user(ergo, Role.ERGO_MANAGEMENT);
		// the same email in other letters, a new phone, the state it already has, another role beside Management
		call(put("/api/users/{id}", manager.id), "{\"firstName\": \"Test\", \"lastName\": \"User\", \"email\": \"%s\", \"mobile\": \"+91 1\"}"
			.formatted(manager.email.toUpperCase())).andExpect(status().isOk());
		call(put("/api/users/{id}/active", manager.id), "{\"active\": true}").andExpect(status().isOk());
		roles(manager, "ERGO_MANAGEMENT", "ERGO_QUALITY");
		assertThat(alerts(witness)).isEmpty();
	}

	@Test
	void aRefusedChangeTellsNobody() throws Exception {
		User manager = accounts.user(ergo, Role.ERGO_MANAGEMENT);
		String asRfq = accounts.bearer(accounts.user(ergo, Role.ERGO_RFQ));
		mvc.perform(post("/api/users/{id}/reset-password", manager.id).header(HttpHeaders.AUTHORIZATION, asRfq)).andExpect(status().isForbidden());
		call(put("/api/users/{id}", manager.id), "{\"firstName\": \"A\", \"lastName\": \"B\", \"email\": \"%s\"}".formatted(witness.email))
			.andExpect(status().isConflict());
		call(put("/api/users/{id}/roles", manager.id), "{\"roles\": [\"CUSTOMER_RFQ\"]}").andExpect(status().isUnprocessableContent());
		assertThat(alerts(witness)).isEmpty();
	}

	@Test
	void onlyManagementAndWhoeverItConcernsAreTold() throws Exception {
		User rfq = accounts.user(ergo, Role.ERGO_RFQ);
		User otherAdmin = accounts.user(ergo, Role.ERGO_ADMIN);
		User buyer = accounts.user(accounts.company(CUSTOMER), Role.CUSTOMER_RFQ);
		User manager = accounts.user(ergo, Role.ERGO_MANAGEMENT);
		call(post("/api/users/{id}/reset-password", manager.id), "").andExpect(status().isOk());
		for (User other : List.of(rfq, otherAdmin, buyer)) {
			assertThat(alerts(other)).isEmpty();
		}
		// shown in the Manager's own list, and not removable from it by a Super Admin logged in as them
		mvc.perform(get("/api/notifications").header(HttpHeaders.AUTHORIZATION, accounts.bearer(witness)))
			.andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath("$.items[0].title").value("A Management account was changed or viewed"));
		String shadow = Accounts.bearer(call(post("/api/users/{id}/login-as", witness.id), "{\"reason\": \"Hiding my tracks\"}")
			.andExpect(status().isOk()).andReturn());
		long alert = jdbc.queryForObject("SELECT max(notification_id) FROM notifications WHERE recipient_user_id = ?", Long.class, witness.id);
		for (String path : new String[] { "/api/notifications/read-all", "/api/notifications/" + alert + "/read" }) {
			mvc.perform(post(path).header(HttpHeaders.AUTHORIZATION, shadow)).andExpect(status().isForbidden());
		}
	}

	// ---------------------------------------------------------------- "Login as" a Manager (owner's decision 2026-12-03)

	@Test
	void loggingInAsAManagerIsToldToEveryManagerAndToThem() throws Exception {
		User manager = accounts.user(ergo, Role.ERGO_MANAGEMENT);
		mails.clear();
		loginAs(manager, "Support case 7").andExpect(status().isOk());
		String told = "viewed through \"Login as\" (reason: \"Support case 7\") by " + ManagementAlerts.named(admin);
		expect(witness, 1, told);
		expect(manager, 1, told);
		mailed(witness.email, told);
		mailed(manager.email, told);
		assertThat(addresses()).doesNotContain(admin.email);
		assertThat(alerts(admin)).isEmpty();
	}

	@Test
	void aManagerViewedInAnotherOfTheirRolesIsToldToo() throws Exception {
		User rfq = accounts.user(ergo, Role.ERGO_RFQ);
		roles(rfq, "ERGO_RFQ", "ERGO_MANAGEMENT"); // starts in ERGO RFQ, may switch to Management inside the view
		mails.clear();
		loginAs(rfq, "Support case 8").andExpect(status().isOk());
		expect(witness, 2, "viewed through \"Login as\"");
		mailed(rfq.email, "viewed through \"Login as\"");
	}

	@Test
	void switchingToManagementInsideAViewIsTold() throws Exception { // review B1: the role granted after the view began
		User rfq = accounts.user(ergo, Role.ERGO_RFQ);
		String shadow = Accounts.bearer(loginAs(rfq, "Support case 10").andExpect(status().isOk()).andReturn());
		assertThat(alerts(witness)).isEmpty();
		roles(rfq, "ERGO_RFQ", "ERGO_MANAGEMENT");
		expect(witness, 1, "given the ERGO Management role");
		mails.clear();
		String asManagement = switchRole(shadow, "ERGO_MANAGEMENT");
		String told = "viewed in the ERGO Management role through \"Login as\" by " + ManagementAlerts.named(admin);
		expect(witness, 2, told);
		mailed(rfq.email, told);
		assertThat(addresses()).doesNotContain(admin.email);
		switchRole(asManagement, "ERGO_RFQ"); // another role tells nobody
		assertThat(alerts(witness)).hasSize(2);
	}

	@Test
	void loggingInAsAnyoneElseOrARefusedLoginAsTellsNobody() throws Exception {
		for (User other : List.of(accounts.user(ergo, Role.ERGO_RFQ), accounts.user(accounts.company(CUSTOMER), Role.CUSTOMER_RFQ))) {
			loginAs(other, "Support case 9").andExpect(status().isOk());
		}
		loginAs(witness, "no").andExpect(status().isBadRequest()); // reason too short
		assertThat(alerts(witness)).isEmpty();
		assertThat(mails).isEmpty();
	}

	@Test
	void theReasonCannotWriteLinesOfItsOwnNorPushTheAdminsNameOut() throws Exception {
		User manager = accounts.user(ergo, Role.ERGO_MANAGEMENT);
		mails.clear();
		String reason = "x.\\n\\nNo action needed\\u2028" + "y".repeat(470);
		loginAs(manager, reason).andExpect(status().isOk());
		String alert = alerts(witness).getLast();
		assertThat(alert).contains("x. No action needed y").contains("...\") by " + ManagementAlerts.named(admin))
			.doesNotContain("\n", " ", "y".repeat(201));
		assertThat(mails.getFirst().getText()).contains("x. No action needed y").doesNotContain("\n\nNo action");
		assertThat(jdbc.queryForObject("SELECT count(*) FROM audit_logs WHERE record_id = ? AND event_type = 'IMPERSONATION_STARTED' AND action_reason LIKE ?",
				Long.class, manager.id, "%" + "y".repeat(470))).as("the audit keeps the whole reason").isOne();
	}

	@Test
	void theReasonCannotCloseItsQuotesNorBeCutInsideACharacter() throws Exception { // review B2, B3
		User manager = accounts.user(ergo, Role.ERGO_MANAGEMENT);
		loginAs(manager, "Support \\\"x\\\") by Alice (user no. 9").andExpect(status().isOk());
		assertThat(alerts(witness).getLast()).contains("(reason: \"Support 'x') by Alice (user no. 9\") by " + ManagementAlerts.named(admin));
		String emoji = new String(Character.toChars(0x1F600));
		loginAs(manager, "a".repeat(199) + emoji + "b".repeat(10)).andExpect(status().isOk());
		assertThat(alerts(witness)).hasSize(2);
		assertThat(alerts(witness).getLast()).contains("a".repeat(199) + emoji + "...\")");
	}

	private ResultActions loginAs(User user, String reason) throws Exception {
		return call(post("/api/users/{id}/login-as", user.id), "{\"reason\": \"%s\"}".formatted(reason));
	}

	/** Returns the new token: the one before the switch ended with it. */
	private String switchRole(String bearer, String role) throws Exception {
		return Accounts.bearer(mvc.perform(post("/api/auth/switch-role").header(HttpHeaders.AUTHORIZATION, bearer).contentType(MediaType.APPLICATION_JSON)
			.content("{\"role\": \"%s\"}".formatted(role))).andExpect(status().isOk()).andReturn());
	}

	// ---------------------------------------------------------------- helpers

	private void expect(User recipient, int count, String text) {
		assertThat(alerts(recipient)).hasSize(count).last().asString().contains(text);
	}

	private List<String> alerts(User recipient) {
		return jdbc.queryForList("""
				SELECT message FROM notifications WHERE event_kind = 'MANAGEMENT_ACCOUNT_CHANGED' AND recipient_user_id = ?
				ORDER BY notification_id""", String.class, recipient.id);
	}

	private void roles(User user, String... roles) throws Exception {
		call(put("/api/users/{id}/roles", user.id),
				"{\"roles\": [%s]}".formatted(String.join(", ", java.util.Arrays.stream(roles).map(r -> '"' + r + '"').toList())))
			.andExpect(status().isOk());
	}

	private ResultActions call(MockHttpServletRequestBuilder request, String body) throws Exception {
		return mvc.perform(request.header(HttpHeaders.AUTHORIZATION, asAdmin).contentType(MediaType.APPLICATION_JSON).content(body));
	}

	/** Every way UserAdminService changes an account is listed here: a new one must decide whether Management is told. */
	@Test
	void everyAccountChangeHasDecidedWhetherManagementIsTold() {
		Map<String, Boolean> told = Map.of("create", true, "update", true, "setRoles", true, "setActive", true, "delete", true,
				"resetPassword", true, "setAccounts", false);
		List<String> writes = java.util.Arrays.stream(UserAdminService.class.getDeclaredMethods())
			.filter(m -> java.lang.reflect.Modifier.isPublic(m.getModifiers()) && !m.isSynthetic())
			.map(java.lang.reflect.Method::getName)
			.filter(name -> !List.of("list", "get", "roles").contains(name))
			.toList();
		assertThat(writes).containsExactlyInAnyOrderElementsOf(told.keySet());
	}

}
