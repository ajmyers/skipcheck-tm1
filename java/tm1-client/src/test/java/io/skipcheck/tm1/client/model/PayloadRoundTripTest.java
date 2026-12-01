// SPDX-License-Identifier: Apache-2.0

package io.skipcheck.tm1.client.model;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.OffsetDateTime;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.stream.Stream;

import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * JSON captured from a real TM1 ({@link PayloadCaptureTest}) decodes into the generated
 * model and encodes back to the same JSON, with the session's default mapper.
 *
 * <p>
 * "The same" allows for what the model deliberately doesn't keep: control information
 * other than {@code @odata.etag} and {@code @odata.type}, and nulls (null components
 * aren't sent). Values compare by meaning, so {@code P0DT00H00M00S} and {@code PT0S}, or
 * {@code 1} and {@code 1.0}, are the same. A property TM1 sent that didn't come back is
 * one the model doesn't know, and must be listed in {@link #UNKNOWN}.
 */
class PayloadRoundTripTest {

	private static final Path PAYLOADS = Path.of("src/test/resources/payloads");

	private static final JsonMapper JSON = JsonMapper.builder().build();

	/** Properties TM1 sends that {@code $metadata} doesn't declare, by payload. */
	private static final Map<String, Set<String>> UNKNOWN = Map.of();

	// Configuration is deprecated (since schema 11.0.0, no reason given) but still served
	@SuppressWarnings("deprecation")
	private static final Map<String, Class<?>> TYPES = types();

	@SuppressWarnings("deprecation")
	private static Map<String, Class<?>> types() {
		Map<String, Class<?>> map = new LinkedHashMap<>();
		map.put("server", Server.class);
		map.put("configuration", Configuration.class);
		map.put("static-configuration", ServerSettings.class);
		map.put("active-session", Session.class);
		map.put("users", User.class);
		map.put("groups", Group.class);
		map.put("dimension", Dimension.class);
		map.put("members", Member.class);
		map.put("cube", Cube.class);
		map.put("views", View.class);
		map.put("process", Process.class);
		map.put("chore", Chore.class);
		map.put("threads", Thread.class);
		map.put("contents", Entry.class);
		map.put("cellset", Cellset.class);
		map.put("metrics", Metric.class);
		map.put("chore-execute-result", ChoreExecuteResult.class);
		return Map.copyOf(map);
	}

	static Stream<Arguments> payloads() throws IOException {
		List<Path> versions;
		try (Stream<Path> dirs = Files.list(PAYLOADS)) {
			versions = dirs.filter(Files::isDirectory)
				.sorted(Comparator.comparing(p -> p.getFileName().toString()))
				.toList();
		}
		assertThat(versions.stream().map(p -> p.getFileName().toString()).toList()).contains("11.8.35", "12.6.0");
		List<Arguments> cases = new ArrayList<>();
		for (Path dir : versions) {
			String version = dir.getFileName().toString();
			List<Path> files;
			try (Stream<Path> json = Files.list(dir)) {
				files = json.filter(p -> p.getFileName().toString().endsWith(".json"))
					.sorted(Comparator.comparing(p -> p.getFileName().toString()))
					.toList();
			}
			assertThat(files).as("payload files in " + version).isNotEmpty();
			for (Path file : files) {
				String name = file.getFileName().toString();
				String payload = name.substring(0, name.length() - ".json".length());
				Class<?> type = TYPES.get(payload);
				assertThat(type).as("model type for payload " + version + "/" + payload).isNotNull();
				cases.add(Arguments.of(version, payload, type));
			}
		}
		return cases.stream();
	}

	@ParameterizedTest(name = "{0}/{1}")
	@MethodSource("payloads")
	void decodesAndEncodesBackToTheSameJson(String version, String payload, Class<?> type) throws IOException {
		JsonNode original = read(version, payload);
		List<String> differences = new ArrayList<>();
		Set<String> unknown = new TreeSet<>();
		JsonNode items = original.get("value");
		if (items != null && items.isArray()) {
			assertThat(items).as("a collection with something in it").isNotEmpty();
			for (int i = 0; i < items.size(); i++) {
				compare(items.get(i), roundTrip(items.get(i), type), "value[" + i + "]", differences, unknown);
			}
		}
		else {
			compare(original, roundTrip(original, type), "", differences, unknown);
		}
		assertThat(differences).as("what changed in the round trip").isEmpty();
		Set<String> allowed = UNKNOWN.getOrDefault(version + "/" + payload, UNKNOWN.getOrDefault(payload, Set.of()));
		assertThat(unknown).as("properties the model doesn't know").containsExactlyInAnyOrderElementsOf(allowed);
	}

	private static JsonNode roundTrip(JsonNode json, Class<?> type) {
		Object value = JSON.treeToValue(json, type);
		assertThat(value).isInstanceOf(type);
		return JSON.valueToTree(value);
	}

	private static void compare(JsonNode original, JsonNode written, String path, List<String> differences,
			Set<String> unknown) {
		if (original.isObject()) {
			if (!written.isObject()) {
				differences.add(path + ": " + original + " became " + written);
				return;
			}
			for (Map.Entry<String, JsonNode> property : original.properties()) {
				String name = property.getKey();
				String at = path + "/" + name;
				JsonNode back = written.get(name);
				if (name.startsWith("@odata.") && !name.equals("@odata.etag") && !name.equals("@odata.type")) {
					continue;
				}
				if (property.getValue().isNull()) {
					if (back != null && !back.isNull()) {
						differences.add(at + ": null became " + back);
					}
				}
				else if (back == null) {
					unknown.add(at.replaceAll("\\[\\d+]", "[]"));
				}
				else {
					compare(property.getValue(), back, at, differences, unknown);
				}
			}
			for (Map.Entry<String, JsonNode> property : written.properties()) {
				if (!original.has(property.getKey()) && !property.getKey().equals("@odata.type")) {
					differences.add(path + "/" + property.getKey() + ": written, but TM1 didn't send it");
				}
			}
		}
		else if (original.isArray()) {
			if (!written.isArray() || written.size() != original.size()) {
				differences.add(path + ": " + original + " became " + written);
				return;
			}
			for (int i = 0; i < original.size(); i++) {
				compare(original.get(i), written.get(i), path + "[" + i + "]", differences, unknown);
			}
		}
		else if (!same(original, written)) {
			differences.add(path + ": " + original + " became " + written);
		}
	}

	private static boolean same(JsonNode original, JsonNode written) {
		if (original.equals(written)) {
			return true;
		}
		if (original.isNumber() && written.isNumber()) {
			return original.decimalValue().compareTo(written.decimalValue()) == 0;
		}
		if (original.isString() && written.isString()) {
			String a = original.stringValue();
			String b = written.stringValue();
			try {
				return OffsetDateTime.parse(a).isEqual(OffsetDateTime.parse(b));
			}
			catch (DateTimeParseException notADateTime) {
				// try a duration
			}
			try {
				return Duration.parse(a).equals(Duration.parse(b));
			}
			catch (DateTimeParseException notADuration) {
				return false;
			}
		}
		return false;
	}

	private static JsonNode read(String version, String payload) throws IOException {
		try (InputStream in = PayloadRoundTripTest.class
			.getResourceAsStream("/payloads/" + version + "/" + payload + ".json")) {
			assertThat(in).as(version + "/" + payload).isNotNull();
			return JSON.readTree(in);
		}
	}

}
