package com.ergo.connect.sweep;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

import jakarta.servlet.http.Cookie;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.test.web.servlet.MockMvc;

import com.ergo.connect.IntegrationTest;
import com.ergo.connect.TestUsers;
import com.ergo.connect.TestUsers.Login;
import com.jayway.jsonpath.JsonPath;

/**
 * Deep test plan T1, hand-written part: the sign-in rules that the T0 coverage report showed nothing had ever run.
 * Refreshing a session whose user, company or role has changed, the 2FA switch-off lockout, the password and role
 * rules of the self-service endpoints.
 */
@IntegrationTest
class AuthEdgeTests {

	private static final String PASSWORD = "Test-password-9";

	@Autowired
	MockMvc mvc;

	@Autowired
	JdbcTemplate jdbc;

	TestUsers users;

	@BeforeEach
	void setUp() {
		users = new TestUsers(jdbc, mvc);
	}

	private String emailOf(Login login) {
		return jdbc.queryForObject("SELECT email FROM users WHERE user_id = ?", String.class, login.userId());
	}

	/** A real sign-in, so the answer carries the refresh cookie as well as the access token. */
	private MockHttpServletResponse signIn(Login login) throws Exception {
		return mvc.perform(post("/api/auth/login").contentType(MediaType.APPLICATION_JSON)
			.content("{\"email\": \"%s\", \"password\": \"%s\"}".formatted(emailOf(login), PASSWORD)))
			.andReturn()
			.getResponse();
	}

	private int refresh(Cookie session) throws Exception {
		return mvc.perform(post("/api/auth/refresh").cookie(session)).andReturn().getResponse().getStatus();
	}

	private String bearerOf(MockHttpServletResponse signedIn) throws Exception {
		return "Bearer " + JsonPath.read(signedIn.getContentAsString(), "$.accessToken");
	}

	private int status(String url, String bearer, String body) throws Exception {
		return mvc.perform(post(url).header(HttpHeaders.AUTHORIZATION, bearer)
			.contentType(MediaType.APPLICATION_JSON)
			.content(body)).andReturn().getResponse().getStatus();
	}

	// ---- refreshing a session that is no longer valid

	@Test
	void refreshEndsTheSessionOfAUserWhoWasDeactivated() throws Exception {
		Login login = users.login(users.company("CUSTOMER"), "CUSTOMER_RFQ");
		Cookie session = signIn(login).getCookie("ergo_session");
		assertThat(session).isNotNull();
		assertThat(refresh(session)).as("healthy session").isEqualTo(200);
		jdbc.update("UPDATE users SET active = false WHERE user_id = ?", login.userId());
		assertThat(refresh(session)).as("after the user was deactivated").isEqualTo(401);
		assertThat(refresh(session)).as("and it stays dead").isEqualTo(401);
	}

	@Test
	void refreshEndsTheSessionOfACompanyThatMayNotSignInAnyMore() throws Exception {
		Login login = users.login(users.company("SUPPLIER"), "SUPPLIER_RFQ");
		Cookie session = signIn(login).getCookie("ergo_session");
		assertThat(refresh(session)).as("healthy session").isEqualTo(200);
		jdbc.update("UPDATE companies SET status = 'INACTIVE' WHERE company_id = ?", login.companyId());
		assertThat(refresh(session)).as("after the company was made inactive").isEqualTo(401);
	}

	@Test
	void refreshFallsBackToAnotherRoleWhenTheActiveRoleWasTakenAway() throws Exception {
		Login login = users.login(users.company("CUSTOMER"), "CUSTOMER_RFQ", "CUSTOMER_NPD");
		MockHttpServletResponse signedIn = signIn(login);
		Cookie session = signedIn.getCookie("ergo_session");
		assertThat(status("/api/auth/switch-role", bearerOf(signedIn), "{\"role\": \"CUSTOMER_NPD\"}")).isEqualTo(200);

		jdbc.update("DELETE FROM user_role_mappings WHERE user_id = ? AND role_code = 'CUSTOMER_NPD'", login.userId());
		MockHttpServletResponse after = mvc.perform(post("/api/auth/refresh").cookie(session)).andReturn().getResponse();
		assertThat(after.getStatus()).isEqualTo(200);
		assertThat(JsonPath.<String>read(after.getContentAsString(), "$.activeRole")).as("falls back to the role left")
			.isEqualTo("CUSTOMER_RFQ");
	}

	// ---- self-service endpoints

	@Test
	void aRoleTheUserDoesNotHoldCannotBeSwitchedTo() throws Exception {
		Login login = users.login(users.company("CUSTOMER"), "CUSTOMER_RFQ");
		String bearer = bearerOf(signIn(login));
		for (String role : new String[] { "CUSTOMER_NPD", "ERGO_ADMIN", "SUPPLIER_RFQ" }) {
			assertThat(status("/api/auth/switch-role", bearer, "{\"role\": \"%s\"}".formatted(role)))
				.as("switching to " + role)
				.isIn(403, 422);
		}
		assertThat(status("/api/auth/switch-role", bearer, "{\"role\": \"NOT_A_ROLE\"}")).as("an unknown role").isEqualTo(400);
	}

	@Test
	void thePasswordMayNotBeChangedToItselfOrToSomethingBcryptWouldCut() throws Exception {
		Login login = users.login(users.company("CUSTOMER"), "CUSTOMER_RFQ");
		String bearer = bearerOf(signIn(login));
		assertThat(status("/api/auth/change-password", bearer,
				"{\"currentPassword\": \"%s\", \"newPassword\": \"%s\"}".formatted(PASSWORD, PASSWORD)))
			.as("new password equal to the current one")
			.isEqualTo(422);
		String tooManyBytes = "é".repeat(40); // 40 characters (inside the 64 limit) but 80 bytes, over bcrypt's 72
		assertThat(status("/api/auth/change-password", bearer,
				"{\"currentPassword\": \"%s\", \"newPassword\": \"%s\"}".formatted(PASSWORD, tooManyBytes)))
			.as("a password longer than 72 bytes")
			.isEqualTo(422);
		assertThat(status("/api/auth/change-password", bearer,
				"{\"currentPassword\": \"%s\", \"newPassword\": \"short\"}".formatted(PASSWORD)))
			.as("a password under 10 characters")
			.isEqualTo(400);
		assertThat(status("/api/auth/change-password", bearer,
				"{\"currentPassword\": \"wrong-password-1\", \"newPassword\": \"A-brand-new-pass-1\"}"))
			.as("a wrong current password")
			.isIn(401, 422);
	}

	@Test
	void switchingTwoFactorOffLocksTheAccountAfterFiveWrongPasswords() throws Exception {
		Login login = users.login(users.company("CUSTOMER"), "CUSTOMER_RFQ");
		jdbc.update("UPDATE users SET two_factor_enabled = true WHERE user_id = ?", login.userId());
		String bearer = login.bearer();
		for (int attempt = 1; attempt <= 5; attempt++) {
			assertThat(status("/api/auth/2fa", bearer, "{\"enabled\": false, \"currentPassword\": \"wrong-password-1\"}"))
				.as("wrong password, attempt " + attempt)
				.isEqualTo(422);
		}
		assertThat(jdbc.queryForObject("SELECT locked_until IS NOT NULL FROM users WHERE user_id = ?", Boolean.class,
				login.userId())).as("the account is locked after the fifth").isTrue();
		assertThat(status("/api/auth/2fa", bearer, "{\"enabled\": false, \"currentPassword\": \"%s\"}".formatted(PASSWORD)))
			.as("even the right password is refused while locked")
			.isEqualTo(429);
		assertThat(jdbc.queryForObject("SELECT two_factor_enabled FROM users WHERE user_id = ?", Boolean.class,
				login.userId())).as("2FA is still on").isTrue();
	}

}
