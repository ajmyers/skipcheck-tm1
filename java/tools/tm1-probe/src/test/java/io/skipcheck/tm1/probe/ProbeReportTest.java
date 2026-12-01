// SPDX-License-Identifier: Apache-2.0

package io.skipcheck.tm1.probe;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.List;
import java.util.Map;
import java.util.NavigableMap;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;

import org.junit.jupiter.api.Test;

import tools.jackson.databind.JsonNode;

class ProbeReportTest {

	private static ProbeReport report() {
		return new ProbeReport("11.8.03500.6", "11.8.35", "ab12", 3,
				new TreeMap<>(Map.of("Subset", new TreeMap<>(Map.of("ExpandAbove", "boolean", "Alias", "string")),
						"Process", new TreeMap<>(Map.of("UIData", "string")))),
				new TreeMap<>(), new TreeSet<>(Set.of("View", "Annotation")), new TreeSet<>(Set.of("GitPlan")),
				new TreeMap<>(), new TreeMap<>());
	}

	private static ProbeReport withNavigations() {
		return new ProbeReport("11.8.03500.6", "11.8.35", "ab12", 3,
				new TreeMap<>(Map.of("Cube",
						new TreeMap<>(Map.of("MeasuresDimension", "navigation", "Hidden", "navigation")))),
				new TreeMap<>(), new TreeSet<>(), new TreeSet<>(), new TreeMap<>(), new TreeMap<>(),
				new TreeMap<>(Map.of("Cube", new TreeMap<>(
						Map.of("MeasuresDimension", new ProbeReport.Navigation("Dimension", false, true))))));
	}

	@Test
	void writesWhereAFollowedNavigationLeadsBesideItsKind() {
		String json = withNavigations().toJson();
		JsonNode cube = ProbeClient.JSON.readTree(json).path("undeclared").path("Cube");
		JsonNode measures = cube.path("MeasuresDimension");
		assertThat(measures.path("json").asString()).isEqualTo("navigation");
		assertThat(measures.path("type").asString()).isEqualTo("Dimension");
		assertThat(measures.path("collection").asBoolean(true)).isFalse();
		assertThat(measures.path("expand").asBoolean()).isTrue();
		// One the probe couldn't follow keeps its kind alone
		assertThat(cube.path("Hidden").propertyNames()).containsExactly("json");
		ProbeReport read = ProbeReport.fromJson(json);
		assertThat(read.targets()).isEqualTo(withNavigations().targets());
		assertThat(read.toJson()).isEqualTo(json);
		assertThat(read.withWrites(new WriteProbe.Result(new TreeMap<>(), new TreeMap<>())).targets())
			.isEqualTo(withNavigations().targets());
	}

	@Test
	void refusesToProbeTheWritesAloneOnAVersion2Report() {
		// It has no navigation targets: writing it as version 3 would claim they were
		// looked for
		String v2 = report().toJson()
			.replace("\"probeVersion\" : " + ProbeReport.PROBE_VERSION, "\"probeVersion\" : 2");
		assertThat(v2).contains("\"probeVersion\" : 2");
		assertThatThrownBy(() -> ProbeReport.fromJson(v2)).isInstanceOf(IllegalArgumentException.class)
			.hasMessageContaining("TM1_PROBE_ONLY=known");
		// Its names are still read, for the next probe
		assertThat(Tm1Probe.earlierNames(List.of(v2))).containsExactly("Alias", "ExpandAbove", "UIData");
	}

	@Test
	void refusesATargetThatIsntAnUndeclaredNavigation() {
		NavigableMap<String, NavigableMap<String, ProbeReport.Navigation>> stray = new TreeMap<>(Map.of("Subset",
				new TreeMap<>(Map.of("Alias", new ProbeReport.Navigation("Dimension", false, false)))));
		assertThatThrownBy(() -> new ProbeReport("11.8.03500.6", "11.8.35", "ab12", 3, report().undeclared(),
				new TreeMap<>(), new TreeSet<>(), new TreeSet<>(), new TreeMap<>(), new TreeMap<>(), stray))
			.isInstanceOf(IllegalArgumentException.class)
			.hasMessageContaining("Subset/Alias");
		NavigableMap<String, NavigableMap<String, ProbeReport.Navigation>> unknownType = new TreeMap<>(Map.of("Cube",
				new TreeMap<>(Map.of("MeasuresDimension", new ProbeReport.Navigation("Dimension", false, true)))));
		assertThatThrownBy(() -> new ProbeReport("11.8.03500.6", "11.8.35", "ab12", 3, report().undeclared(),
				new TreeMap<>(), new TreeSet<>(), new TreeSet<>(), new TreeMap<>(), new TreeMap<>(), unknownType))
			.isInstanceOf(IllegalArgumentException.class)
			.hasMessageContaining("Cube/MeasuresDimension");
	}

	@Test
	void writesSortedJsonThatDependsOnlyOnWhatWasFound() {
		String json = report().toJson();
		assertThat(json).isEqualTo(report().toJson()).endsWith("}\n");
		JsonNode root = ProbeClient.JSON.readTree(json);
		assertThat(root.path("probeVersion").asInt()).isEqualTo(ProbeReport.PROBE_VERSION);
		assertThat(root.path("server").path("schemaVersion").asString()).isEqualTo("11.8.35");
		assertThat(root.path("undeclared").propertyNames()).containsExactly("Process", "Subset");
		assertThat(root.path("undeclared").path("Subset").propertyNames()).containsExactly("Alias", "ExpandAbove");
		assertThat(root.path("undeclared").path("Subset").path("Alias").path("json").asString()).isEqualTo("string");
		assertThat(root.path("unverifiable").values()).extracting(JsonNode::asString)
			.containsExactly("Annotation", "View");
	}

	@Test
	void readsBackTheReportItWroteAndTakesNewWrites() {
		String json = report().toJson();
		assertThat(ProbeReport.fromJson(json).toJson()).isEqualTo(json);
		JsonNode applied = ProbeClient.JSON.readTree("{\"post\": {\"Kept\": {\"outcome\": \"applied\"}}}");
		ProbeReport rewritten = ProbeReport.fromJson(json)
			.withWrites(new WriteProbe.Result(new TreeMap<>(Map.of("Thing", applied)), new TreeMap<>()));
		assertThat(rewritten.writes()).containsOnlyKeys("Thing");
		assertThat(rewritten.undeclared()).isEqualTo(report().undeclared());
		assertThatThrownBy(() -> ProbeReport.fromJson("{\"probeVersion\": 1}"))
			.isInstanceOf(IllegalArgumentException.class);
	}

	@Test
	void readsBackTheNamesForTheNextProbe() {
		assertThat(Tm1Probe.earlierNames(List.of(report().toJson()))).containsExactly("Alias", "ExpandAbove", "UIData");
	}

	@Test
	void refusesAFormatItDoesNotKnow() {
		assertThatThrownBy(() -> ProbeReport.undeclaredNames("{\"probeVersion\": 99}"))
			.isInstanceOf(IllegalArgumentException.class)
			.hasMessageContaining("99");
	}

	@Test
	void writesTheSubtypesApartFromWhatWasntReached() {
		NavigableMap<String, ProbeReport.Subtype> subtypes = new TreeMap<>(Map.of("ProcessReference",
				new ProbeReport.Subtype("Entry", true), "NativeView", new ProbeReport.Subtype("View", false)));
		ProbeReport withSubtypes = new ProbeReport("11.8.03500.6", "11.8.35", "ab12", 3, report().undeclared(),
				new TreeMap<>(), new TreeSet<>(Set.of("View")), new TreeSet<>(Set.of("GitPlan")), new TreeMap<>(),
				new TreeMap<>(), new TreeMap<>(), subtypes);
		String json = withSubtypes.toJson();
		JsonNode root = ProbeClient.JSON.readTree(json);
		assertThat(root.path("subtypes").propertyNames()).containsExactly("NativeView", "ProcessReference");
		assertThat(root.path("subtypes").path("ProcessReference").path("base").asString()).isEqualTo("Entry");
		assertThat(root.path("subtypes").path("ProcessReference").path("checked").asBoolean()).isTrue();
		assertThat(root.path("subtypes").path("NativeView").path("checked").asBoolean(true)).isFalse();
		ProbeReport read = ProbeReport.fromJson(json);
		assertThat(read.subtypes()).isEqualTo(subtypes);
		assertThat(read.toJson()).isEqualTo(json);
		assertThat(read.withWrites(new WriteProbe.Result(new TreeMap<>(), new TreeMap<>())).subtypes())
			.isEqualTo(subtypes);
		// A subtype is listed once, under subtypes
		assertThatThrownBy(() -> new ProbeReport("11.8.03500.6", "11.8.35", "ab12", 3, report().undeclared(),
				new TreeMap<>(), new TreeSet<>(Set.of("NativeView")), new TreeSet<>(), new TreeMap<>(), new TreeMap<>(),
				new TreeMap<>(), subtypes))
			.isInstanceOf(IllegalArgumentException.class)
			.hasMessageContaining("NativeView");
		assertThatThrownBy(() -> new ProbeReport("11.8.03500.6", "11.8.35", "ab12", 3, report().undeclared(),
				new TreeMap<>(), new TreeSet<>(), new TreeSet<>(Set.of("ProcessReference")), new TreeMap<>(),
				new TreeMap<>(), new TreeMap<>(), subtypes))
			.isInstanceOf(IllegalArgumentException.class)
			.hasMessageContaining("ProcessReference");
	}

	@Test
	void refusesToProbeTheWritesAloneOnAVersion3Report() {
		// It has no subtypes: written as version 4, they'd read as none
		String v3 = report().toJson()
			.replace("\"probeVersion\" : " + ProbeReport.PROBE_VERSION, "\"probeVersion\" : 3");
		assertThat(v3).contains("\"probeVersion\" : 3");
		assertThatThrownBy(() -> ProbeReport.fromJson(v3)).isInstanceOf(IllegalArgumentException.class)
			.hasMessageContaining("TM1_PROBE_ONLY=known");
		assertThat(Tm1Probe.earlierNames(List.of(v3))).containsExactly("Alias", "ExpandAbove", "UIData");
	}

	@Test
	void namesTheFileByTheSchemaVersion() {
		assertThat(ProbeReport.fileName("11.8.35")).isEqualTo("tm1-probe-11.8.35.json");
	}

}
