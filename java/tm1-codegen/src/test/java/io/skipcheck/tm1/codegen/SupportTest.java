// SPDX-License-Identifier: Apache-2.0

package io.skipcheck.tm1.codegen;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import org.junit.jupiter.api.Test;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * What each TM1 version supports beyond its {@code $metadata}: the facts, and their
 * checks.
 */
class SupportTest {

	private static final JsonMapper JSON = JsonMapper.builder().build();

	private static final Path SPEC_DIR = Path.of(System.getProperty("tm1.spec")).getParent();

	private static final Path METADATA_DIR = Path.of(System.getProperty("tm1.snapshots").split(",", -1)[0]).getParent();

	private static String probe(String productVersion, String schema, String outcomes) {
		return """
				{"server": {"productVersion": "%s", "schemaVersion": "%s"},
				 "writes": {"User": {"type": "User", "patch": {%s}}}}""".formatted(productVersion, schema, outcomes);
	}

	@Test
	void aWriteOneVersionDropsAndAnotherAppliesIsAFact() {
		List<Support.Fact> facts = Support.fromProbes(List.of(
				probe("12.6.7", "12.6.0",
						"\"Enabled\": {\"outcome\": \"rejected\"}, \"FriendlyName\": {\"outcome\": \"applied\"}"),
				probe("11.8.03500.6", "11.8.35",
						"\"Enabled\": {\"outcome\": \"applied\"}, \"FriendlyName\": {\"outcome\": \"applied\"}")));
		assertThat(facts).singleElement().satisfies(f -> {
			assertThat(f.feature()).isEqualTo("Patch User/Enabled");
			assertThat(f.status()).isEqualTo("rejected");
			// The 11 version behaves otherwise: the range starts at 12's start
			assertThat(f.from()).isEqualTo("12.0");
			assertThat(f.before()).isNull();
			assertThat(f.observed()).containsExactly("12.6.7");
			assertThat(f.evidence()).containsExactly("probe:tm1-probe-12.6.0.json#User.patch.Enabled");
			assertThat(f.source()).isEqualTo("probe");
		});
	}

	@Test
	void aRangeStopsAtTheNearestVersionThatBehavesOtherwise() {
		List<Support.Fact> facts = Support
			.fromProbes(List.of(probe("12.4.0", "12.4.0", "\"Enabled\": {\"outcome\": \"applied\"}"),
					probe("12.5.1", "12.5.0", "\"Enabled\": {\"outcome\": \"ignored\"}"),
					probe("12.6.7", "12.6.0", "\"Enabled\": {\"outcome\": \"ignored\"}"),
					probe("12.7.0", "12.7.0", "\"Enabled\": {\"outcome\": \"applied\"}")));
		assertThat(facts).singleElement().satisfies(f -> {
			assertThat(f.from()).isEqualTo("12.5.1");
			assertThat(f.before()).isEqualTo("12.7.0");
			assertThat(f.observed()).containsExactly("12.5.1", "12.6.7");
		});
	}

	@Test
	void aWriteNoVersionAppliesIsNoFact() {
		assertThat(
				Support.fromProbes(List.of(probe("11.8.03500.6", "11.8.35", "\"IsActive\": {\"outcome\": \"ignored\"}"),
						probe("12.6.7", "12.6.0", "\"IsActive\": {\"outcome\": \"ignored\"}"))))
			.isEmpty();
	}

	@Test
	void anUntestedOutcomeSaysNothing() {
		assertThat(
				Support.fromProbes(List.of(probe("11.8.03500.6", "11.8.35", "\"Enabled\": {\"outcome\": \"applied\"}"),
						probe("12.6.7", "12.6.0", "\"Enabled\": {\"outcome\": \"untested\"}"))))
			.isEmpty();
	}

	@Test
	void aBindingsWriteIsAFactAboutItsNavigationProperty() {
		List<Support.Fact> facts = Support
			.fromProbes(List.of(probe("11.8.03500.6", "11.8.35", "\"Groups@odata.bind\": {\"outcome\": \"applied\"}"),
					probe("12.6.7", "12.6.0", "\"Groups@odata.bind\": {\"outcome\": \"ignored\"}")));
		assertThat(facts).singleElement().satisfies(f -> {
			assertThat(f.feature()).isEqualTo("Patch User/Groups");
			assertThat(f.evidence()).containsExactly("probe:tm1-probe-12.6.0.json#User.patch.Groups@odata.bind");
		});
	}

	@Test
	void refusesTwoProbesOfOneVersion() {
		assertThatThrownBy(
				() -> Support.fromProbes(List.of(probe("12.6.7", "12.6.0", ""), probe("12.6.7.0", "12.6.1", ""))))
			.hasMessageContaining("Two probe files")
			.hasMessageContaining("tm1-probe-12.6.0.json")
			.hasMessageContaining("tm1-probe-12.6.1.json");
	}

	@Test
	void namesTheFactWhoseRangeIsMalformed() {
		assertThatThrownBy(() -> Support.of(List.of(),
				"{\"facts\": [{\"feature\": \"EntitySet Threads\", \"status\": \"inert\", \"from\": \"12.x\", "
						+ "\"observed\": [\"12.6.7\"], \"reason\": \"r\", \"evidence\": [\"observed:x\"]}]}"))
			.isInstanceOf(IllegalArgumentException.class)
			.hasMessageContaining("EntitySet Threads")
			.hasMessageContaining("12.x");
	}

	@Test
	void comparesProductVersionsByTheirNumbers() {
		assertThat(Support.compare("11.8.03500.6", "12.0")).isNegative();
		assertThat(Support.compare("12.10", "12.6.7")).isPositive();
		assertThat(Support.compare("12.0", "12")).isZero();
	}

	@Test
	void refusesMalformedFacts() {
		assertThatThrownBy(
				() -> hand("\"status\": \"broken\", \"observed\": [\"12.6.7\"], \"evidence\": [\"observed:x\"]"))
			.hasMessageContaining("status");
		assertThatThrownBy(() -> hand("\"status\": \"inert\", \"observed\": [\"12.6.7\"], \"evidence\": []"))
			.hasMessageContaining("evidence");
		assertThatThrownBy(
				() -> hand("\"status\": \"inert\", \"observed\": [\"12.6.7\"], \"evidence\": [\"I saw it\"]"))
			.hasMessageContaining("evidence is");
		assertThatThrownBy(
				() -> hand("\"status\": \"inert\", \"observed\": [\"11.8.03500.6\"], \"evidence\": [\"observed:x\"]"))
			.hasMessageContaining("outside its range");
		assertThatThrownBy(
				() -> hand("\"status\": \"conditional\", \"observed\": [\"12.6.7\"], \"evidence\": [\"observed:x\"]"))
			.hasMessageContaining("condition");
	}

	@Test
	void refusesOverlappingFacts() {
		assertThatThrownBy(() -> Support.of(
				List.of(probe("11.8.03500.6", "11.8.35", "\"Enabled\": {\"outcome\": \"applied\"}"),
						probe("12.6.7", "12.6.0", "\"Enabled\": {\"outcome\": \"rejected\"}")),
				"""
						{"facts": [{"feature": "Patch User/Enabled", "status": "ignored", "from": "12.6", "observed": ["12.6.7"],
						  "reason": "r", "evidence": ["observed:x"]}]}"""))
			.hasMessageContaining("overlap");
	}

	/** Every probe and live step a committed fact cites exists. */
	@Test
	void theCommittedFactsCiteEvidenceThatExists() throws IOException {
		JsonNode facts = JSON.readTree(Files.readString(SPEC_DIR.resolve("tm1-support.json"), StandardCharsets.UTF_8))
			.path("facts");
		assertThat(facts.isEmpty()).isFalse();
		Pattern live = Pattern.compile("live:([\\w.-]+\\.json)#(\\d+)");
		for (JsonNode f : facts) {
			for (JsonNode e : f.path("evidence")) {
				Matcher m = live.matcher(e.asString());
				if (m.matches()) {
					Path scenario = SPEC_DIR.resolve("conformance/live").resolve(m.group(1));
					assertThat(scenario).as(e.asString()).exists();
					JsonNode steps = JSON.readTree(Files.readString(scenario, StandardCharsets.UTF_8)).path("steps");
					assertThat(Integer.parseInt(m.group(2))).as(e.asString()).isLessThan(steps.size());
				}
				else if (e.asString().startsWith("probe:")) {
					assertThat(METADATA_DIR.resolve(e.asString().substring(6, e.asString().indexOf('#'))))
						.as(e.asString())
						.exists();
				}
			}
		}
	}

	private static Support hand(String rest) {
		return Support.of(List.of(),
				"{\"facts\": [{\"feature\": \"EntitySet Threads\", \"from\": \"12.0\", \"reason\": \"r\", " + rest
						+ "}]}");
	}

}
