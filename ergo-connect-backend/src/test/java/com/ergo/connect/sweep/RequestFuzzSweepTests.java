package com.ergo.connect.sweep;

import static org.assertj.core.api.Assertions.assertThat;

import java.lang.reflect.AnnotatedElement;
import java.lang.reflect.AnnotatedParameterizedType;
import java.lang.reflect.AnnotatedType;
import java.lang.reflect.Field;
import java.lang.reflect.Modifier;
import java.lang.reflect.RecordComponent;
import java.math.BigDecimal;
import java.math.BigInteger;
import java.net.URI;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.OffsetDateTime;
import java.time.YearMonth;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.ApplicationContext;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.method.HandlerMethod;
import org.springframework.web.servlet.mvc.method.RequestMappingInfo;
import org.springframework.web.servlet.mvc.method.annotation.RequestMappingHandlerMapping;

import com.ergo.connect.AdversarialSupport;
import com.ergo.connect.TestUsers.Login;

import jakarta.validation.constraints.NotEmpty;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;

/**
 * Deep test plan T6, hostile input. For every write endpoint that takes a JSON body, a valid-looking body is built from
 * the request class itself, then one field at a time is replaced by a hostile value: no value, an empty or invisible
 * text, a text one over its limit, a hundred thousand characters, emoji, right-to-left and control characters, SQL and
 * HTML, a number with an absurd exponent, a date at the edge of the calendar, an enum nobody defined, a value of the
 * wrong JSON type. The body as a whole is also replaced by malformed and oversized shapes. The rule is the same for all:
 * the server answers with a refusal it chose (4xx), never with a failure it did not (5xx), and a text one over its
 * {@code @Size} limit is refused with 400.
 */
class RequestFuzzSweepTests extends AdversarialSupport {

	/** A JSON number or value written as is. */
	private record Raw(String json) {
	}

	private enum Kind {
		STRING, NUMBER, BOOLEAN, DATE, ENUM, LIST, OBJECT
	}

	private record Leaf(List<Object> path, Kind kind, Integer max, Object sample, List<String> enumNames) {
	}

	@Autowired
	ApplicationContext context;

	// ---- building the base body from the class

	private static final String[] CANDIDATES = { "abc", "123456", "#112233", "A1", "a@b.co", "2030-01-01" };

	private final List<Leaf> leaves = new ArrayList<>();

	private Object gen(AnnotatedType type, AnnotatedElement holder, List<Object> path, int depth) {
		if (depth > 6) {
			return null;
		}
		Integer max = null;
		int min = 0;
		boolean notEmpty = false;
		String regex = null;
		for (AnnotatedElement e : new AnnotatedElement[] { holder, type }) {
			if (e == null) {
				continue;
			}
			Size size = e.getAnnotation(Size.class);
			if (size != null) {
				if (size.max() < Integer.MAX_VALUE) {
					max = size.max();
				}
				min = Math.max(min, size.min());
			}
			notEmpty |= e.isAnnotationPresent(NotEmpty.class);
			Pattern pattern = e.getAnnotation(Pattern.class);
			if (pattern != null) {
				regex = pattern.regexp();
			}
		}
		if (type instanceof AnnotatedParameterizedType generic) {
			Class<?> raw = (Class<?>) ((java.lang.reflect.ParameterizedType) generic.getType()).getRawType();
			AnnotatedType[] args = generic.getAnnotatedActualTypeArguments();
			if (Collection.class.isAssignableFrom(raw)) {
				leaves.add(new Leaf(path, Kind.LIST, max, null, null));
				List<Object> list = new ArrayList<>();
				List<Object> elementPath = new ArrayList<>(path);
				elementPath.add(0);
				Object element = gen(args[0], args[0], elementPath, depth + 1);
				if (element != null) {
					list.add(element);
				}
				return list;
			}
			if (Map.class.isAssignableFrom(raw)) {
				leaves.add(new Leaf(path, Kind.OBJECT, max, null, null));
				return new LinkedHashMap<String, Object>();
			}
			return null;
		}
		if (!(type.getType() instanceof Class<?> c)) {
			return null;
		}
		if (c == String.class) {
			String value = "abc";
			if (regex != null) {
				for (String candidate : CANDIDATES) {
					if (candidate.matches(regex)) {
						value = candidate;
						break;
					}
				}
			}
			else if (holder != null && holder.isAnnotationPresent(jakarta.validation.constraints.Email.class)) {
				value = "a@b.co";
			}
			if (value.length() < min) {
				value = value + "x".repeat(min - value.length());
			}
			leaves.add(new Leaf(path, Kind.STRING, max, value, null));
			return value;
		}
		if (c == boolean.class || c == Boolean.class) {
			leaves.add(new Leaf(path, Kind.BOOLEAN, null, false, null));
			return false;
		}
		if (Number.class.isAssignableFrom(c) || c.isPrimitive() && c != char.class || c == BigDecimal.class
				|| c == BigInteger.class) {
			leaves.add(new Leaf(path, Kind.NUMBER, null, 1, null));
			return 1;
		}
		if (c == LocalDate.class) {
			leaves.add(new Leaf(path, Kind.DATE, null, "2030-01-01", null));
			return "2030-01-01";
		}
		if (c == Instant.class || c == OffsetDateTime.class) {
			leaves.add(new Leaf(path, Kind.DATE, null, "2030-01-01T00:00:00Z", null));
			return "2030-01-01T00:00:00Z";
		}
		if (c == LocalDateTime.class) {
			leaves.add(new Leaf(path, Kind.DATE, null, "2030-01-01T00:00:00", null));
			return "2030-01-01T00:00:00";
		}
		if (c == LocalTime.class) {
			leaves.add(new Leaf(path, Kind.DATE, null, "10:00:00", null));
			return "10:00:00";
		}
		if (c == YearMonth.class) {
			leaves.add(new Leaf(path, Kind.DATE, null, "2030-01", null));
			return "2030-01";
		}
		if (c == URI.class) {
			leaves.add(new Leaf(path, Kind.STRING, max, "https://example.com", null));
			return "https://example.com";
		}
		if (c.isEnum()) {
			List<String> names = new ArrayList<>();
			for (Object o : c.getEnumConstants()) {
				names.add(((Enum<?>) o).name());
			}
			leaves.add(new Leaf(path, Kind.ENUM, null, names.getFirst(), names));
			return names.getFirst();
		}
		if (c.isArray()) {
			leaves.add(new Leaf(path, Kind.LIST, max, null, null));
			return new ArrayList<>();
		}
		if (!c.getName().startsWith("com.ergo.connect.")) {
			return null; // multipart, bytes, framework types: not JSON fields
		}
		leaves.add(new Leaf(path, Kind.OBJECT, null, null, null));
		Map<String, Object> object = new LinkedHashMap<>();
		if (c.isRecord()) {
			for (RecordComponent component : c.getRecordComponents()) {
				List<Object> child = new ArrayList<>(path);
				child.add(component.getName());
				object.put(component.getName(), gen(component.getAnnotatedType(), component.getAccessor(), child, depth + 1));
			}
		}
		else {
			for (Field field : c.getDeclaredFields()) {
				if (!Modifier.isStatic(field.getModifiers())) {
					List<Object> child = new ArrayList<>(path);
					child.add(field.getName());
					object.put(field.getName(), gen(field.getAnnotatedType(), field, child, depth + 1));
				}
			}
		}
		return object;
	}

	// ---- the tree as JSON text

	private static void json(Object v, StringBuilder out) {
		if (v == null) {
			out.append("null");
		}
		else if (v instanceof Raw r) {
			out.append(r.json());
		}
		else if (v instanceof String s) {
			out.append('"');
			for (int i = 0; i < s.length(); i++) {
				char ch = s.charAt(i);
				switch (ch) {
					case '"' -> out.append("\\\"");
					case '\\' -> out.append("\\\\");
					case '\n' -> out.append("\\n");
					case '\r' -> out.append("\\r");
					case '\t' -> out.append("\\t");
					default -> {
						if (ch < 0x20) {
							out.append(String.format("\\u%04x", (int) ch));
						}
						else {
							out.append(ch);
						}
					}
				}
			}
			out.append('"');
		}
		else if (v instanceof Map<?, ?> m) {
			out.append('{');
			boolean first = true;
			for (var e : m.entrySet()) {
				if (!first) {
					out.append(',');
				}
				first = false;
				json(String.valueOf(e.getKey()), out);
				out.append(':');
				json(e.getValue(), out);
			}
			out.append('}');
		}
		else if (v instanceof List<?> l) {
			out.append('[');
			for (int i = 0; i < l.size(); i++) {
				if (i > 0) {
					out.append(',');
				}
				json(l.get(i), out);
			}
			out.append(']');
		}
		else {
			out.append(v);
		}
	}

	private static String toJson(Object tree) {
		StringBuilder out = new StringBuilder();
		json(tree, out);
		return out.toString();
	}

	@SuppressWarnings("unchecked")
	private static Object copyWith(Object tree, List<Object> path, int at, Object replacement) {
		if (at == path.size()) {
			return replacement;
		}
		Object key = path.get(at);
		if (tree instanceof Map<?, ?> m) {
			Map<String, Object> copy = new LinkedHashMap<>((Map<String, Object>) m);
			copy.put((String) key, copyWith(copy.get(key), path, at + 1, replacement));
			return copy;
		}
		if (tree instanceof List<?> l && !l.isEmpty()) {
			List<Object> copy = new ArrayList<>((List<Object>) l);
			copy.set((Integer) key, copyWith(copy.get((Integer) key), path, at + 1, replacement));
			return copy;
		}
		return tree;
	}

	// ---- the hostile values

	private static final String LONG = "x".repeat(100_000);

	private static List<Object> hostile(Leaf leaf) {
		List<Object> values = new ArrayList<>();
		values.add(null);
		switch (leaf.kind()) {
			case STRING -> {
				values.addAll(List.of("", " ", "\u00a0\u200b\u2060", "\t\n\r", "\u202e\u0627\u0644\u0639\u0631\u0628\u064a\u0629",
						"\u0000", "' OR '1'='1' --", "<script>alert(1)</script>", "\\", "%", "_", "\ud83d\ude00".repeat(50),
						"../../etc/passwd", "${jndi:ldap://x}", LONG, new Raw("12345"), new Raw("true"), new Raw("[]"),
						new Raw("{}")));
				if (leaf.max() != null) {
					values.add("x".repeat(leaf.max() + 1));
					values.add("x".repeat(leaf.max()));
					values.add("\ud83d\ude00".repeat(leaf.max()));
				}
			}
			case NUMBER -> values.addAll(List.of(new Raw("-1"), new Raw("0"), new Raw("1E+2147483647"), new Raw("-1E+2147483647"),
					new Raw("1E-2147483648"), new Raw("99999999999999999999999"), new Raw("3.14159265358979"),
					new Raw("1e309"), "abc", "", new Raw("true"), new Raw("[]"), new Raw("{}"), "1E+2147483647"));
			case BOOLEAN -> values.addAll(List.of("true", "yes", new Raw("1"), new Raw("[]"), new Raw("{}")));
			case DATE -> values.addAll(List.of("", "0000-01-01", "-999999999-01-01", "9999-12-31", "+999999999-12-31",
					"2024-02-30", "garbage", new Raw("0"), new Raw("1e20"), new Raw("[]"), new Raw("{}"),
					"2030-01-01T00:00:00Z", "1900-01-01"));
			case ENUM -> {
				values.addAll(List.of("NOPE", "", new Raw("0"), new Raw("999999"), new Raw("[]"), new Raw("{}")));
				if (leaf.sample() instanceof String s) {
					values.add(s.toLowerCase());
				}
			}
			case LIST -> {
				values.addAll(List.of("x", new Raw("{}"), new Raw("[null]"), new Raw("[[]]"), new Raw("[{}]"), new Raw("[1,2,3]")));
				if (leaf.max() != null) {
					values.add(new Raw("[" + "1,".repeat(leaf.max()) + "1]"));
				}
				else {
					values.add(new Raw("[" + "1,".repeat(10_000) + "1]"));
				}
			}
			case OBJECT -> values.addAll(List.of(new Raw("[]"), "x", new Raw("1"), new Raw("{\"unknownField\": 1}")));
		}
		return values;
	}

	private static final List<String> WHOLE_BODIES = List.of("", "null", "[]", "\"x\"", "123", "true", "{", "{\"a\":",
			"{\"a\": 1, }", "\u0000", "{\"" + "k".repeat(70_000) + "\": 1}", "[".repeat(2000) + "]".repeat(2000),
			"{\"unknownField\": {\"deep\": [1, 2, 3]}}", "x".repeat(2_000_000));

	// ---- the sweep

	private record Target(RequestMappingInfo info, HandlerMethod method, String pattern, String httpMethod,
			java.lang.reflect.Parameter body) {
	}

	private List<Target> targets() {
		List<Target> out = new ArrayList<>();
		for (RequestMappingHandlerMapping mapping : context.getBeansOfType(RequestMappingHandlerMapping.class).values()) {
			mapping.getHandlerMethods().forEach((info, method) -> {
				var parameters = method.getMethod().getParameters();
				java.lang.reflect.Parameter body = null;
				for (var p : parameters) {
					if (p.isAnnotationPresent(RequestBody.class)) {
						body = p;
					}
				}
				if (body == null) {
					return;
				}
				for (String pattern : info.getPatternValues()) {
					if (pattern.startsWith("/api/")) {
						for (var m : info.getMethodsCondition().getMethods()) {
							out.add(new Target(info, method, pattern, m.name(), body));
						}
					}
				}
			});
		}
		out.sort(java.util.Comparator.comparing((Target t) -> t.pattern() + " " + t.httpMethod()));
		return out;
	}

	private String url(Target t) {
		String url = t.pattern();
		for (var p : t.method().getMethod().getParameters()) {
			PathVariable pv = p.getAnnotation(PathVariable.class);
			if (pv != null) {
				String name = pv.name().isEmpty() ? pv.value().isEmpty() ? p.getName() : pv.value() : pv.name();
				boolean numeric = p.getType() == long.class || p.getType() == Long.class || p.getType() == int.class
						|| p.getType() == Integer.class;
				url = url.replace("{" + name + "}", numeric ? "999999999" : "materials");
			}
		}
		return url.replaceAll("\\{[^}/]+\\}", "999999999");
	}

	private MockHttpServletRequestBuilder request(Target t) {
		return MockMvcRequestBuilders.request(org.springframework.http.HttpMethod.valueOf(t.httpMethod()), URI.create(url(t)));
	}

	private int status(Target t, Login who, String body) {
		try {
			var request = request(t).contentType(MediaType.APPLICATION_JSON).content(body.getBytes(java.nio.charset.StandardCharsets.UTF_8));
			if (who != null) {
				request.header(HttpHeaders.AUTHORIZATION, who.bearer());
			}
			return mvc.perform(request).andReturn().getResponse().getStatus();
		}
		catch (Exception ex) {
			return 599; // an exception that escaped the whole request
		}
	}

	@Test
	void noHostileValueInAnyRequestFieldCausesAServerError() throws Exception {
		List<Target> targets = targets();
		List<String> problems = new ArrayList<>();
		Map<Integer, Integer> statuses = new TreeMap<>();
		int requests = 0;
		int overLimitChecked = 0;
		for (Target t : targets) {
			boolean publicEndpoint = t.pattern().startsWith("/api/auth/") && !t.pattern().contains("change-password")
					&& !t.pattern().contains("2fa") && !t.pattern().contains("switch-role")
					&& !t.pattern().contains("logout");
			Login who = publicEndpoint ? null : users.login(users.company("ERGO"), "ERGO_MANAGEMENT");
			leaves.clear();
			Object base = gen(t.body().getAnnotatedType(), t.body(), new ArrayList<>(), 0);
			List<Leaf> mine = new ArrayList<>(leaves);
			String where = t.httpMethod() + " " + t.pattern();
			int baseStatus = status(t, who, toJson(base));
			requests++;
			statuses.merge(baseStatus, 1, Integer::sum);
			if (baseStatus >= 500) {
				problems.add(where + ": the plain body answered " + baseStatus);
			}
			boolean baseReachesRules = baseStatus != 400 && baseStatus != 415;
			for (Leaf leaf : mine) {
				if (leaf.path().isEmpty()) {
					continue; // the whole body is replaced below
				}
				for (Object value : hostile(leaf)) {
					int status = status(t, who, toJson(copyWith(base, leaf.path(), 0, value)));
					requests++;
					statuses.merge(status, 1, Integer::sum);
					String what = where + " field " + leaf.path() + " = " + describe(value);
					if (status >= 500) {
						problems.add(what + " answered " + status);
					}
					if (leaf.kind() == Kind.STRING && leaf.max() != null && value instanceof String s
							&& s.length() == leaf.max() + 1 && s.chars().allMatch(ch -> ch == 'x') && baseReachesRules) {
						overLimitChecked++;
						if (status != 400) {
							problems.add(what + " answered " + status + " instead of 400");
						}
					}
				}
			}
			for (String whole : WHOLE_BODIES) {
				int status = status(t, who, whole);
				requests++;
				statuses.merge(status, 1, Integer::sum);
				if (status >= 500) {
					problems.add(where + " whole body " + describe(whole) + " answered " + status);
				}
			}
		}
		System.out.printf("T6 fuzz: %d endpoints, %d requests, %d over-limit texts checked, answers by status %s%n",
				targets.size(), requests, overLimitChecked, statuses);
		assertThat(targets).as("endpoints with a JSON body").hasSizeGreaterThan(100);
		assertThat(problems).as("hostile input that was not refused cleanly").isEmpty();
	}

	private static String describe(Object value) {
		String s = value instanceof Raw r ? r.json() : String.valueOf(value);
		return s.length() > 40 ? s.substring(0, 40).replace('\u0000', '?') + "...(" + s.length() + " chars)" : s.replace('\u0000', '?');
	}

}
