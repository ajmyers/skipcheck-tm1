// SPDX-License-Identifier: Apache-2.0

package io.skipcheck.tm1.client.conformance;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.stream.Stream;

import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.DynamicTest;
import org.junit.jupiter.api.TestFactory;

import io.skipcheck.tm1.client.metadata.MetadataSnapshot;
import io.skipcheck.tm1.client.version.Tm1Capabilities;
import io.skipcheck.tm1.client.version.Tm1Support;
import io.skipcheck.tm1.client.version.Tm1SupportFact;
import io.skipcheck.tm1.client.version.Tm1SupportMode;
import io.skipcheck.tm1.client.version.Tm1SupportStatus;
import io.skipcheck.tm1.client.version.Tm1Version;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * Every case of {@code spec/conformance/support.json}, which the Python, .NET and
 * TypeScript clients evaluate too: what a server's support status is for a feature, from
 * the case's own facts, and its {@code $metadata} where the case has a schema, and what
 * each {@link Tm1SupportMode} does with a call to it.
 */
class SupportConformanceTest {

	private static final Path FILE = Path.of(System.getProperty("tm1.repo"), "spec/conformance/support.json");

	@TestFactory
	Stream<DynamicTest> answersEveryCase() throws IOException {
		JsonNode root = JsonMapper.builder().build().readTree(FILE.toFile());
		assertThat(root.path("specVersion").asInt()).isEqualTo(1);
		List<DynamicTest> tests = new ArrayList<>();
		for (JsonNode c : root.path("cases")) {
			tests.add(DynamicTest.dynamicTest(c.path("id").asString(), () -> check(c)));
		}
		assertThat(tests).isNotEmpty();
		return tests.stream();
	}

	private static void check(JsonNode c) {
		String feature = c.path("feature").asString();
		Tm1Version version = version(c.path("productVersion"));
		List<Tm1SupportFact> facts = new ArrayList<>();
		c.path("facts").forEach(f -> facts.add(fact(f)));
		JsonNode expect = c.path("expect");
		if (expect.has("error")) {
			assertThat(expect.path("error").asString()).isEqualTo("argument");
			assertThatThrownBy(() -> answer(c, feature, version, facts)).isInstanceOf(IllegalArgumentException.class);
			return;
		}
		Tm1Support support = answer(c, feature, version, facts);
		assertThat(support.feature()).isEqualTo(feature);
		assertThat(support.status().name().toLowerCase(Locale.ROOT)).isEqualTo(expect.path("status").asString());
		assertThat(support.certified()).isEqualTo(expect.path("certified").asBoolean());
		JsonNode index = expect.path("fact");
		assertThat(support.fact()).isEqualTo(index.isNull() ? null : facts.get(index.asInt()));
		@Nullable Boolean setting = setting(c.path("condition"));
		JsonNode outcomes = expect.path("outcomes");
		assertThat(outcomes.size()).isEqualTo(Tm1SupportMode.values().length);
		for (Tm1SupportMode mode : Tm1SupportMode.values()) {
			assertThat(mode.outcome(support, setting).name().toLowerCase(Locale.ROOT)).as(mode.name())
				.isEqualTo(outcomes.path(mode.name().toLowerCase(Locale.ROOT)).asString());
		}
	}

	/** A conditional feature's setting: on, off, or unreadable (or no condition). */
	private static @Nullable Boolean setting(JsonNode condition) {
		return switch (condition.isMissingNode() ? "unreadable" : condition.asString()) {
			case "on" -> Boolean.TRUE;
			case "off" -> Boolean.FALSE;
			case "unreadable" -> null;
			default -> throw new IllegalArgumentException("Not a condition: " + condition);
		};
	}

	private static Tm1Support answer(JsonNode c, String feature, @Nullable Tm1Version version,
			List<Tm1SupportFact> facts) {
		if (c.hasNonNull("schema")) {
			return Tm1Capabilities.of(MetadataSnapshot.load(c.path("schema").asString()), version, facts)
				.status(feature);
		}
		return Tm1Support.of(feature, version, facts);
	}

	/** A fact in {@code spec/tm1-api.json}'s support shape. */
	static Tm1SupportFact fact(JsonNode f) {
		List<Tm1Version> observed = new ArrayList<>();
		f.path("observed").forEach(v -> observed.add(Tm1Version.parse(v.asString())));
		return new Tm1SupportFact(f.path("feature").asString(),
				Tm1SupportStatus.valueOf(f.path("status").asString().toUpperCase(Locale.ROOT)), version(f.path("from")),
				version(f.path("before")), observed, f.path("reason").asString(), text(f.path("replacement")),
				text(f.path("condition")));
	}

	private static @Nullable Tm1Version version(JsonNode node) {
		return node.isNull() || node.isMissingNode() ? null : Tm1Version.parse(node.asString());
	}

	private static @Nullable String text(JsonNode node) {
		return node.isNull() || node.isMissingNode() ? null : node.asString();
	}

}
