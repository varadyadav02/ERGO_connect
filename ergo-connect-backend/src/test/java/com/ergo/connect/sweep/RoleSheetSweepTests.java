package com.ergo.connect.sweep;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.request;

import java.util.ArrayList;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import org.aopalliance.intercept.MethodInvocation;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.aop.support.AopUtils;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.ApplicationContext;
import org.springframework.core.annotation.AnnotatedElementUtils;
import org.springframework.expression.spel.standard.SpelExpressionParser;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.access.expression.method.DefaultMethodSecurityExpressionHandler;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.authentication.TestingAuthenticationToken;
import org.springframework.security.authorization.method.PreAuthorizeAuthorizationManager;
import org.springframework.security.util.SimpleMethodInvocation;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.method.HandlerMethod;
import org.springframework.web.servlet.mvc.method.annotation.RequestMappingHandlerMapping;

import com.ergo.connect.IntegrationTest;
import com.ergo.connect.TestUsers;
import com.ergo.connect.TestUsers.Login;
import com.ergo.connect.common.security.CompanyType;
import com.ergo.connect.common.security.CurrentUser;
import com.ergo.connect.common.security.DefaultAccessSheet;
import com.ergo.connect.common.security.Role;

/**
 * Deep test plan T2: every endpoint x every active role against the signed-off default role sheet (SRS section 10).
 * <p>
 * The expected answer comes from the endpoint's own {@code @PreAuthorize} rule (read by reflection from Spring's
 * handler mappings, so new endpoints are swept at once) evaluated against {@link DefaultAccessSheet}, which is not what
 * the app enforces at run time (that is the database sheet), so a drift between the two shows up as a mismatch.
 * <ul>
 * <li>A role the sheet refuses must be answered 403 by every endpoint. Spring reads and validates a body or a required
 * parameter before the role check runs, so a missing one answers 400 or 415 first; that is accepted (the controller
 * did not run) and counted as inconclusive. Anything else, such as 404 or 2xx, means the check did not stop the call.</li>
 * <li>A role the sheet allows must not get 403 on a GET. Writes are never called as an allowed role: with no real
 * record they prove little, and they could change shared test data.</li>
 * </ul>
 * An endpoint with no rule at all must be on the reviewed list below: decide who may call it, then add it.
 */
@IntegrationTest
class RoleSheetSweepTests {

	/** Endpoints with no @PreAuthorize that are neither public nor open to any signed-in user by design. */
	private static final Set<String> REVIEWED_WITHOUT_RULE = Set.of(
			// any signed-in user, by design
			"GET /api/theme", "GET /api/auth/access", "POST /api/auth/switch-role", "POST /api/auth/2fa",
			"POST /api/auth/impersonation/end", "POST /api/auth/change-password",
			// scoped inside the service by company type and record scope; see DT-002 and the T3 sweep
			"GET /api/companies", "GET /api/companies/{id}", "GET /api/companies/{id}/contacts",
			"GET /api/master-data/{list}/options", "GET /api/users", "GET /api/users/{id}", "GET /api/roles");

	/**
	 * The controller rule lets every ERGO actor in, but the service then allows only the KAM and Management (and says
	 * so with a clear 403). Safe, just inconsistent: DT-003 in docs/DEEP_TEST_FINDINGS.md. Remove when the rule is aligned.
	 */
	private static final Set<String> SERVICE_STRICTER_THAN_RULE = Set.of("GET /api/npd/sample-pos/assignees",
			"GET /api/ofp/production-pos/assignees");

	private static final Set<String> PUBLIC_POSTS =Set.of("/api/auth/login", "/api/auth/verify-otp",
			"/api/auth/refresh", "/api/auth/logout", "/api/auth/forgot-password", "/api/auth/reset-password");

	private static final Pattern HAS_ANY_ROLE = Pattern.compile("hasAnyRole\\(([^)]*)\\)");

	private static final Pattern HAS_ROLE = Pattern.compile("hasRole\\('([A-Z_]+)'\\)");

	private static final Pattern ACCESS = Pattern
		.compile("@access\\.(view|act|approve)\\('([A-Z_]+)'(?:\\s*,\\s*'([A-Z_]+)')?\\)");

	private static final Pattern QUOTED = Pattern.compile("'([A-Z_]+)'");

	private static final SpelExpressionParser SPEL = new SpelExpressionParser();

	private record Rule(String verb, String pattern, String expression) {

		String key() {
			return verb + " " + pattern;
		}

		String url() {
			return pattern.replaceAll("\\{[^}]+}", "999999999");
		}

	}

	@Autowired
	MockMvc mvc;

	@Autowired
	JdbcTemplate jdbc;

	@Autowired
	ApplicationContext context;

	Map<Role, Login> logins = new EnumMap<>(Role.class);

	@BeforeEach
	void setUp() throws Exception {
		TestUsers users = new TestUsers(jdbc, mvc);
		Map<CompanyType, Long> companies = new EnumMap<>(CompanyType.class);
		for (CompanyType type : CompanyType.values()) {
			companies.put(type, users.company(type.name()));
		}
		for (Role role : Role.values()) {
			if (role != Role.CUSTOMER_MANAGEMENT) { // inactive for the MVP, SRS section 9.2: it cannot sign in
				logins.put(role, users.login(companies.get(role.companyType()), role.name()));
			}
		}
	}

	// ---- reading the rules

	private final List<String> noRule = new ArrayList<>();

	private List<Rule> rules() {
		Map<String, Rule> found = new TreeMap<>();
		noRule.clear();
		context.getBeansOfType(RequestMappingHandlerMapping.class).values().forEach(mapping ->
				mapping.getHandlerMethods().forEach((info, method) -> {
					for (var verb : info.getMethodsCondition().getMethods()) {
						for (String pattern : info.getPatternValues()) {
							if (!pattern.startsWith("/api/")
									|| (verb.name().equals("POST") && PUBLIC_POSTS.contains(pattern))) {
								continue;
							}
							String expression = expressionOf(method);
							if (expression == null) {
								noRule.add(verb.name() + " " + pattern);
							}
							else {
								Rule rule = new Rule(verb.name(), pattern, expression);
								found.put(rule.key(), rule);
							}
						}
					}
				}));
		return new ArrayList<>(found.values());
	}

	private static String expressionOf(HandlerMethod method) {
		PreAuthorize rule = AnnotatedElementUtils.findMergedAnnotation(method.getMethod(), PreAuthorize.class);
		if (rule == null) {
			rule = AnnotatedElementUtils.findMergedAnnotation(method.getBeanType(), PreAuthorize.class);
		}
		return rule == null ? null : rule.value();
	}

	/** Does the default sheet let this role through the rule? Fails loudly on a rule shape it does not understand. */
	static boolean allows(String expression, Role role) {
		String bool = HAS_ANY_ROLE.matcher(expression).replaceAll(m -> {
			Matcher names = QUOTED.matcher(m.group(1));
			boolean hit = false;
			while (names.find()) {
				hit |= names.group(1).equals(role.name());
			}
			return String.valueOf(hit);
		});
		bool = HAS_ROLE.matcher(bool).replaceAll(m -> String.valueOf(m.group(1).equals(role.name())));
		bool = ACCESS.matcher(bool).replaceAll(m -> String.valueOf(sheetAllows(m.group(1), m.group(2), m.group(3), role)));
		String leftover = bool.replaceAll("true|false|\\bor\\b|\\band\\b|\\|\\||&&|[()!\\s]", "");
		if (!leftover.isEmpty()) {
			throw new IllegalStateException("T2 sweep cannot read this rule, teach it: " + expression);
		}
		return Boolean.TRUE.equals(SPEL.parseExpression(bool).getValue(Boolean.class));
	}

	private static boolean sheetAllows(String kind, String module, String side, Role role) {
		if (side != null && !role.companyType().name().equals(side)) {
			return false;
		}
		String code = DefaultAccessSheet.code(role, module);
		if (code == null) {
			throw new IllegalStateException("no default sheet column for module " + module);
		}
		return switch (kind) {
			case "view" -> !code.equals("NV");
			case "act" -> Set.of("A", "O", "CO").contains(code);
			case "approve" -> Set.of("O", "CO").contains(code);
			default -> throw new IllegalStateException(kind);
		};
	}

	// ---- the sweep

	@Test
	void everyEndpointHasARuleOrIsOnTheReviewedList() {
		List<Rule> rules = rules();
		assertThat(rules).as("endpoints with a rule").hasSizeGreaterThan(180);
		assertThat(new TreeSet<>(noRule)).as("endpoints without a @PreAuthorize that nobody has reviewed")
			.isSubsetOf(REVIEWED_WITHOUT_RULE);
	}

	@Test
	void everyRoleIsRefusedWhereTheSheetRefusesItAndLetInOnReadsWhereItAllows() throws Exception {
		List<String> wrong = new ArrayList<>();
		int refusedProven = 0;
		int refusedInconclusive = 0;
		int allowedReads = 0;
		for (Rule rule : rules()) {
			boolean read = rule.verb().equals("GET");
			for (Map.Entry<Role, Login> entry : logins.entrySet()) {
				boolean allowed = allows(rule.expression(), entry.getKey());
				if (allowed && !read) {
					continue;
				}
				int status = mvc.perform(request(HttpMethod.valueOf(rule.verb()), rule.url())
					.header(HttpHeaders.AUTHORIZATION, entry.getValue().bearer())).andReturn().getResponse().getStatus();
				if (allowed) {
					allowedReads++;
					if ((status == 403 && !SERVICE_STRICTER_THAN_RULE.contains(rule.key())) || status == 401) {
						wrong.add(entry.getKey() + " is allowed on " + rule.key() + " but got " + status);
					}
				}
				else if (status == 403) {
					refusedProven++;
				}
				else if (status == 400 || status == 415) {
					refusedInconclusive++;
				}
				else {
					wrong.add(entry.getKey() + " is refused on " + rule.key() + " [" + rule.expression() + "] but got "
							+ status);
				}
			}
		}
		System.out.printf("T2 sweep: %d refused pairs proven 403, %d inconclusive (400/415 before the role check), "
				+ "%d allowed reads checked%n", refusedProven, refusedInconclusive, allowedReads);
		assertThat(wrong).as("role sheet mismatches").isEmpty();
	}

	/**
	 * The HTTP sweep cannot prove a refusal where Spring answers 400 or 415 before the role check (a missing body or
	 * parameter, which is most write endpoints). So the real rule of every endpoint is also evaluated here, for every
	 * role, through Spring Security's own method authorization manager and the live access policy, without running any
	 * controller code (nothing can change). Its answer must equal the default sheet's.
	 */
	@Test
	void theRealRuleOfEveryEndpointAgreesWithTheDefaultSheetForEveryRole() {
		var handler = new DefaultMethodSecurityExpressionHandler();
		handler.setApplicationContext(context);
		var manager = new PreAuthorizeAuthorizationManager();
		manager.setExpressionHandler(handler);
		List<String> wrong = new ArrayList<>();
		int pairs = 0;
		for (Rule rule : rules()) {
			HandlerMethod method = handlerOf(rule);
			Object bean = context.getBean(method.getBeanType());
			MethodInvocation call = new SimpleMethodInvocation(bean, method.getMethod(),
					new Object[method.getMethod().getParameterCount()]);
			for (Role role : logins.keySet()) {
				var authentication = new TestingAuthenticationToken(role.name(), "n/a", "ROLE_" + role.name());
				CurrentUser caller = new CurrentUser(1, 1, role.companyType(), role, 1);
				boolean granted = CurrentUser.runAs(caller,
						() -> manager.authorize(() -> authentication, call).isGranted());
				pairs++;
				if (granted != allows(rule.expression(), role)) {
					wrong.add(role + " on " + rule.key() + ": the app " + (granted ? "allows" : "refuses")
							+ " but the default sheet says the opposite [" + rule.expression() + "]");
				}
			}
		}
		System.out.printf("T2 rule check: %d endpoint x role pairs evaluated%n", pairs);
		assertThat(pairs).isGreaterThan(3000);
		assertThat(wrong).as("rule and default sheet disagree").isEmpty();
	}

	/** If a controller were not wrapped by method security, its @PreAuthorize would be silently ignored. */
	@Test
	void everyControllerWithRulesIsWrappedByMethodSecurity() {
		List<String> unwrapped = new ArrayList<>();
		context.getBeansWithAnnotation(RestController.class).forEach((name, bean) -> {
			Class<?> target = AopUtils.getTargetClass(bean);
			boolean ruled = AnnotatedElementUtils.hasAnnotation(target, PreAuthorize.class)
					|| java.util.Arrays.stream(target.getDeclaredMethods())
						.anyMatch(m -> AnnotatedElementUtils.hasAnnotation(m, PreAuthorize.class));
			if (ruled && !AopUtils.isAopProxy(bean)) {
				unwrapped.add(target.getSimpleName());
			}
		});
		assertThat(unwrapped).as("controllers with @PreAuthorize that are not proxied").isEmpty();
	}

	private HandlerMethod handlerOf(Rule rule) {
		for (RequestMappingHandlerMapping mapping : context.getBeansOfType(RequestMappingHandlerMapping.class)
			.values()) {
			for (var entry : mapping.getHandlerMethods().entrySet()) {
				if (entry.getKey().getPatternValues().contains(rule.pattern()) && entry.getKey()
					.getMethodsCondition()
					.getMethods()
					.stream()
					.anyMatch(v -> v.name().equals(rule.verb()))) {
					return entry.getValue();
				}
			}
		}
		throw new IllegalStateException("no handler for " + rule.key());
	}

}
