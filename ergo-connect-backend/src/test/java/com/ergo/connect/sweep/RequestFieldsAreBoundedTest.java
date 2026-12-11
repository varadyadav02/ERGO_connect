package com.ergo.connect.sweep;

import static org.assertj.core.api.Assertions.assertThat;

import java.lang.reflect.AnnotatedArrayType;
import java.lang.reflect.AnnotatedElement;
import java.lang.reflect.AnnotatedParameterizedType;
import java.lang.reflect.AnnotatedType;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.lang.reflect.Parameter;
import java.lang.reflect.RecordComponent;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.config.BeanDefinition;
import org.springframework.context.annotation.ClassPathScanningCandidateComponentProvider;
import org.springframework.core.type.filter.AnnotationTypeFilter;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestPart;
import org.springframework.web.bind.annotation.RestController;

import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;

/**
 * Deep test plan T6, the static half: every text and every list a client can send has an upper limit, so an oversized
 * value is refused with 400 by validation instead of reaching a database column (500) or filling memory. Like
 * {@link com.ergo.connect.RequestNumbersAreBoundedTest} for decimals, it reads the request types of every controller, so
 * a new field is checked the day it is added.
 */
class RequestFieldsAreBoundedTest {

	/** Text that is chosen from a fixed list elsewhere in the code, or never stored: nothing here today. */
	private static final Set<String> REVIEWED = Set.of();

	private final Set<Class<?>> seen = new HashSet<>();

	private final Set<String> unboundedText = new TreeSet<>();

	private final Set<String> unboundedList = new TreeSet<>();

	private final Set<String> untyped = new TreeSet<>();

	private int texts;

	private int lists;

	/** A constrained request body whose parameter is not marked {@code @Valid}: the constraints are never run. */
	@Test
	void everyConstrainedRequestBodyIsValidated() throws Exception {
		var scanner = new ClassPathScanningCandidateComponentProvider(false);
		scanner.addIncludeFilter(new AnnotationTypeFilter(RestController.class));
		List<String> unchecked = new ArrayList<>();
		int bodies = 0;
		for (BeanDefinition bean : scanner.findCandidateComponents("com.ergo.connect")) {
			for (Method method : Class.forName(bean.getBeanClassName()).getDeclaredMethods()) {
				for (Parameter parameter : method.getParameters()) {
					if (parameter.isAnnotationPresent(RequestBody.class)) {
						bodies++;
						boolean marked = parameter.isAnnotationPresent(jakarta.validation.Valid.class)
								|| parameter.isAnnotationPresent(org.springframework.validation.annotation.Validated.class);
						if (!marked && hasConstraints(parameter.getType(), new HashSet<>())) {
							unchecked.add(method.getDeclaringClass().getSimpleName() + "." + method.getName());
						}
					}
				}
			}
		}
		assertThat(bodies).isGreaterThan(100);
		assertThat(unchecked).as("request bodies with constraints but no @Valid").isEmpty();
	}

	private static boolean hasConstraints(Class<?> type, Set<Class<?>> visited) {
		if (type.isPrimitive() || type.isEnum() || !type.getName().startsWith("com.ergo.connect.") || !visited.add(type)) {
			return false;
		}
		java.util.List<java.lang.reflect.AnnotatedElement> members = new ArrayList<>();
		if (type.isRecord()) {
			for (RecordComponent c : type.getRecordComponents()) {
				members.add(c.getAccessor());
				members.add(c.getAnnotatedType());
			}
		}
		for (Field field : type.getDeclaredFields()) {
			members.add(field);
		}
		for (var member : members) {
			for (var annotation : member.getAnnotations()) {
				String name = annotation.annotationType().getName();
				if (name.startsWith("jakarta.validation.constraints.") || name.endsWith(".NotInvisiblyBlank")) {
					return true;
				}
			}
		}
		for (RecordComponent c : type.isRecord() ? type.getRecordComponents() : new RecordComponent[0]) {
			if (hasConstraints(c.getType(), visited)) {
				return true;
			}
		}
		return false;
	}

	@Test
	void everyTextAndListInARequestBodyHasAnUpperLimit() throws Exception {
		var scanner = new ClassPathScanningCandidateComponentProvider(false);
		scanner.addIncludeFilter(new AnnotationTypeFilter(RestController.class));
		for (BeanDefinition bean : scanner.findCandidateComponents("com.ergo.connect")) {
			for (Method method : Class.forName(bean.getBeanClassName()).getDeclaredMethods()) {
				for (Parameter parameter : method.getParameters()) {
					if (parameter.isAnnotationPresent(RequestBody.class) || parameter.isAnnotationPresent(RequestPart.class)) {
						walk(parameter.getAnnotatedType(), parameter, method.getDeclaringClass().getSimpleName() + "."
								+ method.getName());
					}
				}
			}
		}
		System.out.printf("T6 fields: %d texts and %d lists checked in %d request types%n", texts, lists, seen.size());
		assertThat(texts).as("texts found (the scan must see some)").isGreaterThan(100);
		unboundedText.removeAll(REVIEWED);
		unboundedList.removeAll(REVIEWED);
		assertThat(unboundedText).as("String request fields without @Size(max)").isEmpty();
		assertThat(unboundedList).as("List request fields without @Size(max)").isEmpty();
		assertThat(untyped).as("untyped request fields (nothing about them is checked)").isEmpty();
	}

	private static boolean hasMax(AnnotatedElement holder, AnnotatedType type) {
		for (AnnotatedElement e : new AnnotatedElement[] { holder, type }) {
			if (e == null) {
				continue;
			}
			Size size = e.getAnnotation(Size.class);
			if (size != null && size.max() < Integer.MAX_VALUE) {
				return true;
			}
			Pattern pattern = e.getAnnotation(Pattern.class);
			if (pattern != null && !pattern.regexp().matches(".*(\\*|\\+|\\{\\d+,\\}).*")) {
				return true; // a regex with no open-ended repeat can only match short text
			}
		}
		return false;
	}

	private void walk(AnnotatedType type, AnnotatedElement holder, String where) {
		if (type instanceof AnnotatedParameterizedType generic) {
			Class<?> rawType = (Class<?>) ((java.lang.reflect.ParameterizedType) generic.getType()).getRawType();
			if (Collection.class.isAssignableFrom(rawType)) {
				lists++;
				if (!hasMax(holder, type)) {
					unboundedList.add(where);
				}
			}
			if (Map.class.isAssignableFrom(rawType)) {
				lists++;
				if (!hasMax(holder, type)) {
					unboundedList.add(where + " (map)");
				}
			}
			for (AnnotatedType argument : generic.getAnnotatedActualTypeArguments()) {
				walk(argument, argument, where + "<>");
			}
			return;
		}
		if (type instanceof AnnotatedArrayType array) {
			lists++;
			if (!hasMax(holder, type)) {
				unboundedList.add(where + " (array)");
			}
			walk(array.getAnnotatedGenericComponentType(), null, where + "[]");
			return;
		}
		if (!(type.getType() instanceof Class<?> raw)) {
			return;
		}
		if (raw == String.class) {
			texts++;
			if (!hasMax(holder, type)) {
				// a text inside a list is bounded by the list's element annotation or not at all
				unboundedText.add(where);
			}
			return;
		}
		if (raw == Object.class || raw.getName().startsWith("tools.jackson.") || raw.getName().startsWith("com.fasterxml.")) {
			untyped.add(where);
			return;
		}
		if (raw.isEnum() || !raw.getName().startsWith("com.ergo.connect.") || !seen.add(raw)) {
			return;
		}
		if (raw.isRecord()) {
			for (RecordComponent component : raw.getRecordComponents()) {
				walk(component.getAnnotatedType(), component.getAccessor(), raw.getSimpleName() + "." + component.getName());
			}
		}
		else {
			for (Class<?> c = raw; c != null && c != Object.class; c = c.getSuperclass()) {
				for (Field field : c.getDeclaredFields()) {
					if (!Modifier.isStatic(field.getModifiers())) {
						walk(field.getAnnotatedType(), field, c.getSimpleName() + "." + field.getName());
					}
				}
			}
		}
	}

}
