package com.ergo.connect.masterdata.access;

import static com.ergo.connect.masterdata.access.Accounts.sessionCookie;
import static com.ergo.connect.common.security.CompanyType.ERGO;
import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.time.Instant;
import java.util.HashMap;
import java.util.Map;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.security.oauth2.jose.jws.MacAlgorithm;
import org.springframework.security.oauth2.jwt.JwsHeader;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.jwt.JwtClaimsSet;
import org.springframework.security.oauth2.jwt.JwtDecoder;
import org.springframework.security.oauth2.jwt.JwtEncoderParameters;
import org.springframework.security.oauth2.jwt.NimbusJwtEncoder;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;

import com.ergo.connect.IntegrationTest;
import com.ergo.connect.common.security.Role;
import com.ergo.connect.common.security.SecurityProperties;
import com.nimbusds.jose.jwk.source.ImmutableSecret;

/**
 * Deep test plan T9: every token, code and session window ends at its second. A reset link, an OTP code and a session
 * work until their expiry and not a moment after; an access token is refused the moment it expires (no clock skew);
 * a session expired in the database ends the sign-in even if the access token's own date is still ahead.
 */
@IntegrationTest
class TokenWindowTests {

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
	PasswordResetTokenStore resetTokens;

	@Autowired
	JdbcTemplate jdbc;

	@Autowired
	JwtDecoder decoder;

	@Autowired
	SecurityProperties props;

	Accounts accounts;

	Company ergo;

	@BeforeEach
	void setUp() {
		accounts = new Accounts(companies, users, encoder, mvc, otpCodes);
		ergo = accounts.company(ERGO);
	}

	private static void pause(long millis) throws InterruptedException {
		Thread.sleep(millis);
	}

	@Test
	void aResetLinkAndAnOtpCodeWorkUntilTheirSecondAndNotAfter() throws Exception {
		User user = accounts.user(ergo, Role.ERGO_RFQ);
		String live = resetTokens.create(user.id, Instant.now().plusMillis(1500));
		String lapsing = resetTokens.create(user.id, Instant.now().plusMillis(1500));
		assertThat(resetTokens.consume(live)).as("link inside its window").contains(user.id);
		assertThat(resetTokens.consume(live)).as("a link works once").isEmpty();
		String code = otpCodes.create(user.id, Instant.now().plusMillis(1500));
		String wrong = "%06d".formatted((Integer.parseInt(code) + 1) % 1_000_000);
		assertThat(otpCodes.verify(user.id, wrong)).as("a wrong code").isFalse();
		String second = otpCodes.create(user.id, Instant.now().plusMillis(1500));

		pause(1700);

		assertThat(resetTokens.consume(lapsing)).as("link after its expiry").isEmpty();
		assertThat(otpCodes.verify(user.id, second)).as("code after its expiry").isFalse();
	}

	@Test
	void aSessionEndsAtItsExpirySecondForBothTheAccessTokenAndTheRefreshCookie() throws Exception {
		MvcResult ending = accounts.login(accounts.user(ergo, Role.ERGO_ADMIN));
		MvcResult gone = accounts.login(accounts.user(ergo, Role.ERGO_ADMIN));
		String bearer = Accounts.bearer(ending);
		jdbc.update("UPDATE user_sessions SET expires_at = now() + interval '2 seconds' WHERE session_id = ?", sessionOf(bearer));
		jdbc.update("UPDATE user_sessions SET expires_at = now() - interval '1 second' WHERE session_id = ?", sessionOf(Accounts.bearer(gone)));

		mvc.perform(get("/api/users").header(HttpHeaders.AUTHORIZATION, bearer)).andExpect(status().isOk());
		mvc.perform(post("/api/auth/refresh").cookie(sessionCookie(gone))).andExpect(status().isUnauthorized());
		mvc.perform(get("/api/users").header(HttpHeaders.AUTHORIZATION, Accounts.bearer(gone)))
			.andExpect(status().isUnauthorized());

		pause(2300);

		mvc.perform(get("/api/users").header(HttpHeaders.AUTHORIZATION, bearer)).andExpect(status().isUnauthorized());
		mvc.perform(post("/api/auth/refresh").cookie(sessionCookie(ending))).andExpect(status().isUnauthorized());
	}

	private long sessionOf(String bearer) {
		return decoder.decode(bearer.substring("Bearer ".length())).<Number>getClaim("sid").longValue();
	}

	/** Same claims, same key, a different expiry: what a token looks like some time after it was issued. */
	private String tokenExpiringAt(String bearer, Instant expires) {
		Jwt original = decoder.decode(bearer.substring("Bearer ".length()));
		Map<String, Object> claims = new HashMap<>(original.getClaims());
		claims.remove("exp");
		claims.remove("iat");
		JwtClaimsSet set = JwtClaimsSet.builder().claims(c -> c.putAll(claims)).issuedAt(expires.minusSeconds(900)).expiresAt(expires).build();
		return new NimbusJwtEncoder(new ImmutableSecret<>(props.jwtKey()))
			.encode(JwtEncoderParameters.from(JwsHeader.with(MacAlgorithm.HS256).build(), set))
			.getTokenValue();
	}

	@Test
	void anAccessTokenIsRefusedTheMomentItExpiresWithNoGracePeriod() throws Exception {
		String bearer = Accounts.bearer(accounts.login(accounts.user(ergo, Role.ERGO_ADMIN)));

		mvc.perform(get("/api/users").header(HttpHeaders.AUTHORIZATION, "Bearer " + tokenExpiringAt(bearer, Instant.now().plusSeconds(30))))
			.andExpect(status().isOk());
		mvc.perform(get("/api/users").header(HttpHeaders.AUTHORIZATION, "Bearer " + tokenExpiringAt(bearer, Instant.now().minusSeconds(5))))
			.andExpect(status().isUnauthorized());
		mvc.perform(get("/api/users").header(HttpHeaders.AUTHORIZATION, "Bearer " + tokenExpiringAt(bearer, Instant.now().minusSeconds(45))))
			.andExpect(status().isUnauthorized());

		String lapsing = tokenExpiringAt(bearer, Instant.now().plusSeconds(2));
		mvc.perform(get("/api/users").header(HttpHeaders.AUTHORIZATION, "Bearer " + lapsing)).andExpect(status().isOk());
		pause(2300);
		mvc.perform(get("/api/users").header(HttpHeaders.AUTHORIZATION, "Bearer " + lapsing))
			.andExpect(status().isUnauthorized());
	}

	/** Deep test plan DT-001: taking a role away ends the access token that was issued for it, not 15 minutes later. */
	@Test
	void aRoleTakenAwayEndsTheSessionThatWasSignedInWithIt() throws Exception {
		User user = accounts.user(ergo, Role.ERGO_ADMIN);
		String bearer = Accounts.bearer(accounts.login(user));
		mvc.perform(get("/api/users").header(HttpHeaders.AUTHORIZATION, bearer)).andExpect(status().isOk());

		jdbc.update("DELETE FROM user_role_mappings WHERE user_id = ? AND role_code = 'ERGO_ADMIN'", user.id);
		mvc.perform(get("/api/users").header(HttpHeaders.AUTHORIZATION, bearer)).andExpect(status().isUnauthorized());
	}

	/**
	 * Security review of DT-001: the check must follow the token's own role, not only the session's. A token kept from
	 * before a role switch still says Super Admin; once that role is taken away it must stop at once, and from the switch
	 * on it is no longer the session's token at all.
	 */
	@Test
	void aTokenKeptFromBeforeARoleSwitchEndsWithTheSwitch() throws Exception {
		User user = accounts.user(ergo, Role.ERGO_ADMIN, Role.ERGO_RFQ);
		String asAdmin = Accounts.bearer(accounts.login(user));
		String asRfq = Accounts.bearer(mvc.perform(post("/api/auth/switch-role").header(HttpHeaders.AUTHORIZATION, asAdmin)
			.contentType(MediaType.APPLICATION_JSON).content("{\"role\": \"ERGO_RFQ\"}")).andExpect(status().isOk()).andReturn());

		mvc.perform(get("/api/users").header(HttpHeaders.AUTHORIZATION, asAdmin)).andExpect(status().isUnauthorized());
		jdbc.update("DELETE FROM user_role_mappings WHERE user_id = ? AND role_code = 'ERGO_ADMIN'", user.id);
		mvc.perform(get("/api/users").header(HttpHeaders.AUTHORIZATION, asAdmin)).andExpect(status().isUnauthorized());
		mvc.perform(get("/api/rfqs").header(HttpHeaders.AUTHORIZATION, asRfq)).andExpect(status().isOk());
	}

	/** A "Login as" session ends when the person it shows loses the role it was opened in. */
	@Test
	void aLoginAsSessionEndsWhenThePersonViewedLosesTheRole() throws Exception {
		User admin = accounts.user(ergo, Role.ERGO_ADMIN);
		User viewed = accounts.user(ergo, Role.ERGO_RFQ);
		String shadow = Accounts.bearer(mvc.perform(post("/api/users/" + viewed.id + "/login-as")
			.header(HttpHeaders.AUTHORIZATION, Accounts.bearer(accounts.login(admin)))
			.contentType(MediaType.APPLICATION_JSON).content("{\"reason\": \"Token window test\"}"))
			.andExpect(status().isOk()).andReturn());
		mvc.perform(get("/api/rfqs").header(HttpHeaders.AUTHORIZATION, shadow)).andExpect(status().isOk());

		jdbc.update("DELETE FROM user_role_mappings WHERE user_id = ? AND role_code = 'ERGO_RFQ'", viewed.id);
		mvc.perform(get("/api/rfqs").header(HttpHeaders.AUTHORIZATION, shadow)).andExpect(status().isUnauthorized());
	}

}
