package com.ergo.connect;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentSkipListMap;
import java.util.concurrent.atomic.LongAdder;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;

import org.springframework.context.ApplicationListener;
import org.springframework.context.event.ContextRefreshedEvent;
import org.springframework.web.method.HandlerMethod;
import org.springframework.web.servlet.HandlerInterceptor;
import org.springframework.web.servlet.HandlerMapping;
import org.springframework.web.servlet.config.annotation.InterceptorRegistry;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;
import org.springframework.web.servlet.mvc.method.annotation.RequestMappingHandlerMapping;

/**
 * Test-only (deep test plan T0): records which endpoint every test request reached and the status it got, and when the
 * test JVM exits writes {@code target/endpoint-coverage.csv} listing every endpoint of the app with its hits and the
 * statuses seen, so endpoints no test calls (or never calls with a refusal) stand out. Requests refused by the security
 * filter before reaching a controller (anonymous 401s) are not seen here: the T1 sweep covers those.
 */
public class EndpointCoverageRecorder
		implements WebMvcConfigurer, HandlerInterceptor, ApplicationListener<ContextRefreshedEvent> {

	/** "METHOD /path/{var}" to "Controller#method". */
	private static final Map<String, String> ENDPOINTS = new ConcurrentSkipListMap<>();

	private static final Map<String, LongAdder> HITS = new ConcurrentHashMap<>();

	private static final Map<String, Set<Integer>> STATUSES = new ConcurrentHashMap<>();

	static {
		Runtime.getRuntime().addShutdownHook(new Thread(EndpointCoverageRecorder::write));
	}

	@Override
	public void addInterceptors(InterceptorRegistry registry) {
		registry.addInterceptor(this);
	}

	@Override
	public void onApplicationEvent(ContextRefreshedEvent event) {
		event.getApplicationContext().getBeansOfType(RequestMappingHandlerMapping.class).values().forEach(mapping ->
				mapping.getHandlerMethods().forEach((info, method) -> {
					var methods = info.getMethodsCondition().getMethods();
					var verbs = methods.isEmpty() ? List.of("ANY") : methods.stream().map(Enum::name).toList();
					for (String verb : verbs) {
						for (String pattern : info.getPatternValues()) {
							ENDPOINTS.put(verb + " " + pattern,
									method.getBeanType().getName() + "#" + method.getMethod().getName());
						}
					}
				}));
	}

	@Override
	public void afterCompletion(HttpServletRequest request, HttpServletResponse response, Object handler,
			Exception ex) {
		if (!(handler instanceof HandlerMethod)
				|| !(request.getAttribute(HandlerMapping.BEST_MATCHING_PATTERN_ATTRIBUTE) instanceof String pattern)) {
			return;
		}
		String key = request.getMethod() + " " + pattern;
		HITS.computeIfAbsent(key, k -> new LongAdder()).increment();
		STATUSES.computeIfAbsent(key, k -> ConcurrentHashMap.newKeySet()).add(response.getStatus());
	}

	private static void write() {
		if (ENDPOINTS.isEmpty()) {
			return;
		}
		List<String> lines = new ArrayList<>();
		lines.add("method,path,module,handler,hits,statuses");
		ENDPOINTS.forEach((key, handler) -> {
			String verb = key.substring(0, key.indexOf(' '));
			String path = key.substring(key.indexOf(' ') + 1);
			String module = handler.replaceFirst("^com\\.ergo\\.connect\\.([^.]+)\\..*$", "$1");
			LongAdder hits = HITS.get(key);
			String statuses = String.join(" ",
					new TreeSet<>(STATUSES.getOrDefault(key, Set.of())).stream().map(String::valueOf).toList());
			lines.add(String.join(",", verb, path, module, handler.substring(handler.lastIndexOf('.') + 1),
					String.valueOf(hits == null ? 0 : hits.sum()), statuses));
		});
		try {
			Files.createDirectories(Path.of("target"));
			Files.write(Path.of("target", "endpoint-coverage.csv"), lines);
		}
		catch (IOException ex) {
			System.err.println("endpoint coverage not written: " + ex);
		}
	}

}
