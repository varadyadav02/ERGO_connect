package com.ergo.connect.sweep;

import static org.assertj.core.api.Assertions.assertThat;

import java.net.URI;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.ApplicationContext;
import org.springframework.http.HttpHeaders;
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.method.HandlerMethod;
import org.springframework.web.servlet.mvc.method.annotation.RequestMappingHandlerMapping;

import com.ergo.connect.TestUsers.Login;
import com.jayway.jsonpath.JsonPath;

/**
 * Deep test plan T6, lists and parameters. Every GET endpoint with request parameters is called with hostile values for
 * each one (page -1 and 10000, size 0 and 2 billion, a word where a number belongs, an unknown enum, SQL wildcards,
 * quotes, backslashes, control characters, ten thousand characters), and every endpoint with an id in its path with ids
 * that are not ids. Nothing may answer 5xx; no list may return more than a page whatever size is asked; a search for
 * {@code %}, {@code _} or a backslash must find only text that really holds that character, never everything. Also a
 * {@code sort} parameter nobody defined is ignored or refused.
 */
class ListParamsSweepTests extends WorldSupport {

	@Autowired
	ApplicationContext context;

	private record Param(String name, Class<?> type) {
	}

	private record Endpoint(String pattern, List<Param> params, List<Param> pathVariables, String method) {
	}

	private List<Endpoint> endpoints() {
		List<Endpoint> out = new ArrayList<>();
		for (RequestMappingHandlerMapping mapping : context.getBeansOfType(RequestMappingHandlerMapping.class).values()) {
			mapping.getHandlerMethods().forEach((info, handler) -> {
				List<Param> params = new ArrayList<>();
				List<Param> path = new ArrayList<>();
				for (var p : handler.getMethod().getParameters()) {
					RequestParam rp = p.getAnnotation(RequestParam.class);
					if (rp != null && p.getType() != org.springframework.web.multipart.MultipartFile.class
							&& !java.util.List.class.isAssignableFrom(p.getType())) {
						String name = !rp.name().isEmpty() ? rp.name() : !rp.value().isEmpty() ? rp.value() : p.getName();
						params.add(new Param(name, p.getType()));
					}
					PathVariable pv = p.getAnnotation(PathVariable.class);
					if (pv != null) {
						String name = !pv.name().isEmpty() ? pv.name() : !pv.value().isEmpty() ? pv.value() : p.getName();
						path.add(new Param(name, p.getType()));
					}
				}
				for (String pattern : info.getPatternValues()) {
					if (pattern.startsWith("/api/") && !pattern.startsWith("/api/auth/")) {
						for (var m : info.getMethodsCondition().getMethods()) {
							out.add(new Endpoint(pattern, params, path, m.name()));
						}
					}
				}
			});
		}
		out.sort(Comparator.comparing(Endpoint::pattern).thenComparing(Endpoint::method));
		return out;
	}

	private static boolean numeric(Class<?> c) {
		return c == int.class || c == Integer.class || c == long.class || c == Long.class;
	}

	private String fill(Endpoint e, String idValue) {
		String url = e.pattern();
		for (Param p : e.pathVariables()) {
			url = url.replace("{" + p.name() + "}", numeric(p.type()) ? idValue : "materials");
		}
		return url;
	}

	private record Answer(int status, String body) {
	}

	private Answer get(String method, String url, Login who, Map<String, String> params) {
		try {
			var request = MockMvcRequestBuilders.request(org.springframework.http.HttpMethod.valueOf(method), URI.create(url))
				.header(HttpHeaders.AUTHORIZATION, who.bearer());
			params.forEach(request::param);
			if (!method.equals("GET")) {
				request.contentType("application/json").content("{}");
			}
			var response = mvc.perform(request).andReturn().getResponse();
			return new Answer(response.getStatus(), response.getContentAsString(java.nio.charset.StandardCharsets.UTF_8));
		}
		catch (Exception ex) {
			return new Answer(599, String.valueOf(ex));
		}
	}

	private static final List<String> NUMBERS = List.of("-1", "0", "10000", "2147483647", "-2147483648", "abc", "",
			"1.5", "99999999999999999999", "1e3", "\u0000");

	private static final List<String> TEXTS = List.of("%", "_", "\\", "'", "\"", "' OR 1=1 --", ";--", "\u0000", "%00",
			"😀😀", "‮ال", "​", " ", "x".repeat(10_000), "NOPE", "%25", "[a-z]+", ".*",
			"${jndi:ldap://x}");

	private static final List<String> IDS = List.of("abc", "-1", "0", "99999999999999999999", "9223372036854775808", "1.5",
			"%20", "null", "0x10", "1;DROP", "\u0000");

	private static long total(Answer a) {
		for (String path : new String[] { "$.total", "$.totalElements" }) {
			try {
				return JsonPath.<Number>read(a.body(), path).longValue();
			}
			catch (Exception ignored) {
				// try the next name
			}
		}
		return -1;
	}

	private static int items(Answer a) {
		try {
			return JsonPath.<List<?>>read(a.body(), "$.items").size();
		}
		catch (Exception ex) {
			return -1;
		}
	}

	@Test
	void hostileParametersAndIdsNeverCauseAServerError() throws Exception {
		Login who = ergoMgmt;
		world(); // some data in every list
		List<String> problems = new ArrayList<>();
		Map<Integer, Integer> statuses = new TreeMap<>();
		int requests = 0;
		int listsChecked = 0;
		int wildcardChecks = 0;
		for (Endpoint e : endpoints()) {
			String where = e.method() + " " + e.pattern();
			// 1. junk ids in the path
			if (!e.pathVariables().isEmpty() && e.pathVariables().stream().anyMatch(p -> numeric(p.type()))) {
				for (String id : IDS) {
					Answer a = get(e.method(), fill(e, java.net.URLEncoder.encode(id, java.nio.charset.StandardCharsets.UTF_8)), who, Map.of());
					requests++;
					statuses.merge(a.status(), 1, Integer::sum);
					if (a.status() >= 500) {
						problems.add(where + " with id '" + id.replace('\u0000', '?') + "' answered " + a.status());
					}
				}
			}
			// 2. hostile values for every request parameter (GET only: the others take a body)
			if (!e.method().equals("GET") || e.params().isEmpty()) {
				continue;
			}
			String base = fill(e, "999999999");
			boolean paged = e.params().stream().anyMatch(p -> p.name().equals("size"));
			Answer plain = get("GET", base, who, Map.of());
			requests++;
			for (Param p : e.params()) {
				List<String> values = numeric(p.type()) || p.type() == boolean.class || p.type() == Boolean.class ? NUMBERS : TEXTS;
				for (String value : values) {
					Answer a = get("GET", base, who, Map.of(p.name(), value));
					requests++;
					statuses.merge(a.status(), 1, Integer::sum);
					if (a.status() >= 500) {
						problems.add(where + " " + p.name() + "='" + value.substring(0, Math.min(20, value.length())).replace('\u0000', '?')
								+ "' answered " + a.status());
					}
					if (p.name().equals("size") && a.status() == 200 && items(a) > 100) {
						problems.add(where + " size=" + value + " returned " + items(a) + " items (more than a page of 100)");
					}
				}
			}
			Answer unknownSort = get("GET", base, who, Map.of("sort", "nothing,desc;DROP TABLE users"));
			requests++;
			if (unknownSort.status() >= 500) {
				problems.add(where + " sort=<unknown> answered " + unknownSort.status());
			}
			if (paged) {
				listsChecked++;
			}
			// 3. a search for a wildcard finds only text that holds it
			boolean searchable = e.params().stream().anyMatch(p -> p.name().equals("q"));
			if (searchable && plain.status() == 200 && total(plain) > 0) {
				for (String wildcard : List.of("%", "_", "\\")) {
					Answer a = get("GET", base, who, Map.of("q", wildcard));
					requests++;
					wildcardChecks++;
					if (a.status() == 200 && total(a) >= total(plain)) {
						problems.add(where + " q='" + wildcard + "' found " + total(a) + " of " + total(plain)
								+ " rows: the character acts as a wildcard");
					}
				}
			}
		}
		System.out.printf("T6 lists: %d requests, %d paged lists, %d wildcard checks, answers by status %s%n", requests,
				listsChecked, wildcardChecks, statuses);
		assertThat(listsChecked).as("paged lists found").isGreaterThan(8);
		assertThat(problems).as("hostile parameters that were not refused cleanly").isEmpty();
	}

}
