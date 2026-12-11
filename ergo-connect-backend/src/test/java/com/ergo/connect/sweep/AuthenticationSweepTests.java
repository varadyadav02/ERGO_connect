package com.ergo.connect.sweep;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.request;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;

import javax.crypto.SecretKey;
import javax.crypto.spec.SecretKeySpec;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.ApplicationContext;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.oauth2.jose.jws.MacAlgorithm;
import org.springframework.security.oauth2.jwt.JwsHeader;
import org.springframework.security.oauth2.jwt.JwtClaimsSet;
import org.springframework.security.oauth2.jwt.JwtEncoderParameters;
import org.springframework.security.oauth2.jwt.NimbusJwtEncoder;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.web.servlet.mvc.method.annotation.RequestMappingHandlerMapping;

import com.ergo.connect.IntegrationTest;
import com.ergo.connect.TestUsers;
import com.ergo.connect.TestUsers.Login;
import com.ergo.connect.common.security.SecurityProperties;
import com.jayway.jsonpath.JsonPath;
import com.nimbusds.jose.jwk.source.ImmutableSecret;

/**
 * Deep test plan T1: every protected endpoint of the app (read from Spring's handler mappings at run time, so a new
 * endpoint is swept automatically) is called with every kind of bad or dead credential and must answer 401, never run
 * the controller. A session that must still change its password must get 403 everywhere except change-password.
 * Each scenario first proves the same kind of user works while healthy, so a pass cannot be a vacuous one.
 */
@IntegrationTest
class AuthenticationSweepTests {

	private static final String PASSWORD = "Test-password-9";

	/** Open on purpose (SecurityConfig): the sign-in family. Everything else under /api needs a live session. */
	private static final Set<String> PUBLIC_POSTS = Set.of("/api/auth/login", "/api/auth/verify-otp",
			"/api/auth/refresh", "/api/auth/logout", "/api/auth/forgot-password", "/api/auth/reset-password");

	private static final String CHANGE_PASSWORD = "/api/auth/change-password";

	private record Endpoint(String verb, String path) implements Comparable<Endpoint> {

		@Override
		public int compareTo(Endpoint other) {
			return (path + " " + verb).compareTo(other.path + " " + other.verb);
		}

		@Override
		public String toString() {
			return verb + " " + path;
		}

	}

	@Autowired
	MockMvc mvc;

	@Autowired
	JdbcTemplate jdbc;

	@Autowired
	SecurityProperties props;

	@Autowired
	ApplicationContext context;

	TestUsers users;

	@BeforeEach
	void setUp() {
		users = new TestUsers(jdbc, mvc);
	}

	// ---- the endpoint list

	private List<Endpoint> protectedEndpoints() {
		Set<Endpoint> found = new TreeSet<>();
		context.getBeansOfType(RequestMappingHandlerMapping.class).values().forEach(mapping ->
				mapping.getHandlerMethods().forEach((info, method) -> {
					for (var verb : info.getMethodsCondition().getMethods()) {
						for (String pattern : info.getPatternValues()) {
							if (pattern.startsWith("/api/")
									&& !(verb.name().equals("POST") && PUBLIC_POSTS.contains(pattern))) {
								found.add(new Endpoint(verb.name(), pattern.replaceAll("\\{[^}]+}", "1")));
							}
						}
					}
				}));
		assertThat(found).as("endpoints found by the sweep").hasSizeGreaterThan(200);
		return new ArrayList<>(found);
	}

	/** Calls every protected endpoint with this Authorization header and lists the ones not answering {@code expected}. */
	private List<String> sweep(String authorization, int expected, boolean skipChangePassword) {
		List<String> wrong = new ArrayList<>();
		for (Endpoint endpoint : protectedEndpoints()) {
			if (skipChangePassword && endpoint.path().equals(CHANGE_PASSWORD)) {
				continue;
			}
			var builder = request(HttpMethod.valueOf(endpoint.verb()), endpoint.path());
			if (authorization != null) {
				builder.header(HttpHeaders.AUTHORIZATION, authorization);
			}
			try {
				int status = mvc.perform(builder).andReturn().getResponse().getStatus();
				if (status != expected) {
					wrong.add(endpoint + " answered " + status);
				}
			}
			catch (Exception ex) {
				wrong.add(endpoint + " threw " + ex);
			}
		}
		return wrong;
	}

	private void expectEverywhere(String scenario, String authorization, int expected) {
		assertThat(sweep(authorization, expected, false)).as(scenario + ": endpoints not answering " + expected)
			.isEmpty();
	}

	// ---- tokens

	private long sessionOf(Login login) {
		return jdbc.queryForObject("SELECT max(session_id) FROM user_sessions WHERE user_id = ?", Long.class,
				login.userId());
	}

	private JwtClaimsSet.Builder claims(Login login) {
		Instant now = Instant.now();
		return JwtClaimsSet.builder()
			.issuer("ergo-connect")
			.subject(String.valueOf(login.userId()))
			.issuedAt(now)
			.expiresAt(now.plusSeconds(900))
			.claim("cid", login.companyId())
			.claim("ctype", "CUSTOMER")
			.claim("role", "CUSTOMER_RFQ")
			.claim("sid", sessionOf(login))
			.claim("pwc", false);
	}

	private static String sign(SecretKey key, JwtClaimsSet claims) {
		return "Bearer " + new NimbusJwtEncoder(new ImmutableSecret<>(key))
			.encode(JwtEncoderParameters.from(JwsHeader.with(MacAlgorithm.HS256).build(), claims))
			.getTokenValue();
	}

	private static String b64(String text) {
		return Base64.getUrlEncoder().withoutPadding().encodeToString(text.getBytes(StandardCharsets.UTF_8));
	}

	private Login customer() throws Exception {
		return users.login(users.company("CUSTOMER"), "CUSTOMER_RFQ");
	}

	/** The healthy token of that user must be accepted (anything but 401), otherwise the scenario proves nothing. */
	private void assertAccepted(String bearer) throws Exception {
		int status = mvc.perform(get("/api/dashboard").header(HttpHeaders.AUTHORIZATION, bearer))
			.andReturn()
			.getResponse()
			.getStatus();
		assertThat(status).as("control: a healthy session is accepted").isNotEqualTo(401);
	}

	// ---- scenarios

	@Test
	void everyProtectedEndpointRefusesAnonymousCallers() {
		expectEverywhere("no Authorization header", null, 401);
		expectEverywhere("Basic credentials", "Basic dXNlcjpwYXNz", 401);
		expectEverywhere("not a token", "Bearer not-a-jwt", 401);
		expectEverywhere("empty bearer", "Bearer ", 401);
		expectEverywhere("three random segments", "Bearer " + b64("{\"alg\":\"HS256\"}") + "." + b64("{}") + "." + b64("x"),
				401);
	}

	@Test
	void everyProtectedEndpointRefusesForgedAndBrokenTokens() throws Exception {
		Login login = customer();
		assertAccepted(login.bearer());
		SecretKey wrongKey = new SecretKeySpec("a-completely-different-32-byte-key!!".getBytes(StandardCharsets.UTF_8),
				"HmacSHA256");
		Instant now = Instant.now();

		expectEverywhere("expired token",
				sign(props.jwtKey(), claims(login).issuedAt(now.minusSeconds(7200)).expiresAt(now.minusSeconds(3600)).build()),
				401);
		expectEverywhere("signed with another key", sign(wrongKey, claims(login).build()), 401);
		expectEverywhere("another issuer", sign(props.jwtKey(), claims(login).issuer("evil").build()), 401);
		expectEverywhere("no session claim", sign(props.jwtKey(), noSession(login)), 401);
		expectEverywhere("session of another user",
				sign(props.jwtKey(), claims(login).subject(String.valueOf(customer().userId())).build()), 401);
		expectEverywhere("shadow claim on a normal session", sign(props.jwtKey(), claims(login).claim("imp", 1).build()),
				401);

		String[] parts = login.bearer().substring("Bearer ".length()).split("\\.");
		String payload = new String(Base64.getUrlDecoder().decode(parts[1]), StandardCharsets.UTF_8);
		String promoted = payload.replaceAll("\"role\"\\s*:\\s*\"CUSTOMER_RFQ\"", "\"role\":\"ERGO_ADMIN\"");
		assertThat(promoted).as("the role claim was found and changed").isNotEqualTo(payload);
		expectEverywhere("role claim edited, old signature", "Bearer " + parts[0] + "." + b64(promoted) + "." + parts[2],
				401);
		expectEverywhere("unsigned (alg none)", "Bearer " + b64("{\"alg\":\"none\"}") + "." + parts[1] + ".", 401);
		expectEverywhere("signature removed", "Bearer " + parts[0] + "." + parts[1] + ".", 401);
	}

	private JwtClaimsSet noSession(Login login) {
		Instant now = Instant.now();
		return JwtClaimsSet.builder()
			.issuer("ergo-connect")
			.subject(String.valueOf(login.userId()))
			.issuedAt(now)
			.expiresAt(now.plusSeconds(900))
			.claim("cid", login.companyId())
			.claim("ctype", "CUSTOMER")
			.claim("role", "CUSTOMER_RFQ")
			.claim("pwc", false)
			.build();
	}

	@Test
	void everyProtectedEndpointRefusesADeadSession() throws Exception {
		Login revoked = customer();
		assertAccepted(revoked.bearer());
		jdbc.update("UPDATE user_sessions SET revoked_at = now() WHERE user_id = ?", revoked.userId());
		expectEverywhere("signed-out session", revoked.bearer(), 401);

		Login lapsed = customer();
		assertAccepted(lapsed.bearer());
		jdbc.update("UPDATE user_sessions SET expires_at = now() - interval '1 minute' WHERE user_id = ?",
				lapsed.userId());
		expectEverywhere("session past its end", lapsed.bearer(), 401);
	}

	@Test
	void everyProtectedEndpointRefusesADeactivatedOrDeletedUser() throws Exception {
		Login off = customer();
		assertAccepted(off.bearer());
		jdbc.update("UPDATE users SET active = false WHERE user_id = ?", off.userId());
		expectEverywhere("deactivated user", off.bearer(), 401);

		Login gone = customer();
		assertAccepted(gone.bearer());
		jdbc.update("UPDATE users SET active = false, deleted_at = now(), deleted_by_user_id = ? WHERE user_id = ?",
				off.userId(), gone.userId());
		expectEverywhere("deleted user", gone.bearer(), 401);
	}

	@Test
	void everyProtectedEndpointRefusesACompanyThatMaySignInNoMore() throws Exception {
		for (String status : List.of("INACTIVE", "PENDING_APPROVAL", "INFO_REQUESTED", "REJECTED", "DRAFT")) {
			Login login = customer();
			assertAccepted(login.bearer());
			jdbc.update("UPDATE companies SET status = ? WHERE company_id = ?", status, login.companyId());
			expectEverywhere("company " + status, login.bearer(), 401);
		}
		// a suspended company keeps working (plan D7/D8): its session is still accepted
		Login suspended = customer();
		jdbc.update("UPDATE companies SET status = 'SUSPENDED', suspension_reason = 'test' WHERE company_id = ?",
				suspended.companyId());
		assertAccepted(suspended.bearer());
	}

	@Test
	void aSessionThatMustChangeItsPasswordMayDoNothingElse() throws Exception {
		Login login = customer();
		jdbc.update("UPDATE users SET must_change_password = true WHERE user_id = ?", login.userId());
		String email = jdbc.queryForObject("SELECT email FROM users WHERE user_id = ?", String.class, login.userId());
		String session = mvc.perform(post("/api/auth/login").contentType(MediaType.APPLICATION_JSON)
			.content("{\"email\": \"%s\", \"password\": \"%s\"}".formatted(email, PASSWORD)))
			.andReturn()
			.getResponse()
			.getContentAsString();
		String bearer = "Bearer " + JsonPath.read(session, "$.accessToken");

		assertThat(sweep(bearer, 403, true)).as("endpoints open to a must-change-password session").isEmpty();
		int status = mvc.perform(post(CHANGE_PASSWORD).header(HttpHeaders.AUTHORIZATION, bearer)
			.contentType(MediaType.APPLICATION_JSON)
			.content("{}")).andReturn().getResponse().getStatus();
		assertThat(status).as("change-password stays reachable (refuses the empty body, not the session)")
			.isNotIn(401, 403);
	}

}
