// SPDX-License-Identifier: Apache-2.0

package io.skipcheck.tm1.client.version;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.Test;

import io.skipcheck.tm1.client.model.Tm1SupportFacts;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

class Tm1SupportFactTest {

	private static Tm1SupportFact fact(@Nullable String from, @Nullable String before) {
		return new Tm1SupportFact("EntitySet Threads", Tm1SupportStatus.INERT,
				from == null ? null : Tm1Version.parse(from), before == null ? null : Tm1Version.parse(before),
				List.of(Tm1Version.parse("12.6.7")), "r", null, null);
	}

	@Test
	void appliesFromItsFirstVersionUpToNotIncludingItsLast() {
		Tm1SupportFact fact = fact("12.0", "12.7");
		assertThat(fact.appliesTo(Tm1Version.parse("11.8.03500.6"))).isFalse();
		assertThat(fact.appliesTo(Tm1Version.parse("12"))).isTrue();
		assertThat(fact.appliesTo(Tm1Version.parse("12.6.7"))).isTrue();
		assertThat(fact.appliesTo(Tm1Version.parse("12.7.0"))).isFalse();
		assertThat(fact.appliesTo(Tm1Version.parse("12.10"))).isFalse();
	}

	@Test
	void refusesAFactWithoutItsFeatureOrReason() {
		List<Tm1Version> observed = List.of(Tm1Version.parse("12.6.7"));
		assertThatThrownBy(
				() -> new Tm1SupportFact(null, Tm1SupportStatus.INERT, null, null, observed, "r", null, null))
			.isInstanceOf(NullPointerException.class);
		assertThatThrownBy(() -> new Tm1SupportFact("EntitySet Threads", Tm1SupportStatus.INERT, null, null, observed,
				null, null, null))
			.isInstanceOf(NullPointerException.class);
	}

	@Test
	void refusesTheSupportedStatus() {
		assertThatThrownBy(() -> new Tm1SupportFact("EntitySet Threads", Tm1SupportStatus.SUPPORTED, null, null,
				List.of(), "r", null, null))
			.isInstanceOf(IllegalArgumentException.class);
	}

	@Test
	void isObservedOnTheVersionsItListsComparedAsVersions() {
		Tm1SupportFact fact = new Tm1SupportFact("Patch Link/URL", Tm1SupportStatus.REJECTED, null,
				Tm1Version.parse("12.0"), List.of(Tm1Version.parse("11.8.03500.6")), "r", null, null);
		assertThat(fact.observedOn(Tm1Version.parse("11.8.3500.6"))).isTrue();
		assertThat(fact.observedOn(Tm1Version.parse("11.8.03500.6.0"))).isTrue();
		assertThat(fact.observedOn(Tm1Version.parse("11.8.02900.8"))).isFalse();
	}

	@Test
	void comparesByValue() {
		assertThat(fact("12.0", null)).isEqualTo(fact("12.0", null)).hasSameHashCodeAs(fact("12.0", null));
		assertThat(fact("12.0", null)).isNotEqualTo(fact("12.1", null));
	}

	@Test
	void anOpenEndReachesEveryVersionThatWay() {
		assertThat(fact(null, "12.0").appliesTo(Tm1Version.parse("11.8.02900.8"))).isTrue();
		assertThat(fact("12.0", null).appliesTo(Tm1Version.parse("99"))).isTrue();
	}

	/** The generated facts are the spec's support section, in its order. */
	@Test
	void theGeneratedFactsAreTheSpecs() throws IOException {
		JsonNode support = JsonMapper.builder()
			.build()
			.readTree(Files.readString(Path.of(System.getProperty("tm1.spec")), StandardCharsets.UTF_8))
			.path("support");
		List<String> expected = new ArrayList<>();
		for (JsonNode f : support) {
			List<String> observed = new ArrayList<>();
			f.path("observed").forEach(v -> observed.add(v.asString()));
			expected.add(String.join("|", f.path("feature").asString(),
					f.path("status").asString().toUpperCase(Locale.ROOT), f.path("from").asString("-"),
					f.path("before").asString("-"), String.join(",", observed), f.path("reason").asString(),
					f.path("replacement").asString("-"), f.path("condition").asString("-")));
		}
		List<String> generated = Tm1SupportFacts.ALL.stream()
			.map(f -> String.join("|", f.feature(), f.status().name(), f.from() == null ? "-" : f.from().toString(),
					f.before() == null ? "-" : f.before().toString(),
					String.join(",", f.observed().stream().map(Tm1Version::toString).toList()), f.reason(),
					f.replacement() == null ? "-" : f.replacement(), f.condition() == null ? "-" : f.condition()))
			.toList();
		assertThat(expected).isNotEmpty();
		assertThat(generated).containsExactlyElementsOf(expected);
	}

}
