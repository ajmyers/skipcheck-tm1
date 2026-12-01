// SPDX-License-Identifier: Apache-2.0

package io.skipcheck.tm1.probe;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.Test;

class ProbeFixturesTest {

	private static final String CONTEXT = "ProcessDebugContexts('c')";

	private static final String FOLDER = "Contents('Applications')/Contents('SkipcheckProbeFolder')/Contents";

	private static ProbeFixtures.Seeds paused() {
		return new ProbeFixtures.Seeds(Map.of(), Map.of(ProbeFixtures.DEBUG_CONTEXT, CONTEXT));
	}

	@Test
	void endsTheDebugContextByDeletingItsBreakpointsThenContinuing() throws Exception {
		List<String> sent = new CopyOnWriteArrayList<>();
		AtomicInteger continued = new AtomicInteger();
		try (FakeTm1 tm1 = new FakeTm1((method, target, body) -> {
			sent.add(method + " " + target);
			return switch (target) {
				case CONTEXT + "/Breakpoints?$select=ID" -> FakeTm1.Reply.ok("""
						{"value": [{"ID": 1}, {"ID": 3}]}""");
				// It completes once continued twice: TM1 answers a Continue before it's
				// done
				case CONTEXT + "?$select=Status" ->
					FakeTm1.Reply.ok("{\"Status\": \"" + (continued.get() >= 2 ? "Complete" : "Paused") + "\"}");
				case CONTEXT + "/tm1.Continue" -> {
					continued.incrementAndGet();
					yield new FakeTm1.Reply(201, null);
				}
				default -> new FakeTm1.Reply(204, null);
			};
		})) {
			ProbeFixtures.release(new ProbeClient(tm1.url(), "Basic x"), paused());
		}
		// Every breakpoint goes before the context is continued: one left pauses it again
		assertThat(sent).startsWith("GET " + CONTEXT + "/Breakpoints?$select=ID",
				"DELETE " + CONTEXT + "/Breakpoints(1)", "DELETE " + CONTEXT + "/Breakpoints(3)");
		assertThat(continued).hasValue(2);
		assertThat(sent).last().isEqualTo("GET " + CONTEXT + "?$select=Status");
	}

	@Test
	void failsWhenTheDebugContextNeverCompletes() throws Exception {
		try (FakeTm1 tm1 = new FakeTm1((method, target, body) -> target.equals(CONTEXT + "?$select=Status")
				? FakeTm1.Reply.ok("{\"Status\": \"Paused\"}") : new FakeTm1.Reply(204, null))) {
			ProbeClient client = new ProbeClient(tm1.url(), "Basic x");
			assertThatThrownBy(() -> ProbeFixtures.release(client, paused())).isInstanceOf(IllegalStateException.class)
				.hasMessageContaining(CONTEXT)
				.hasMessageContaining("locked");
		}
	}

	/**
	 * A server that takes every fixture, lists the folder's contents as given, has
	 * drillthroughs of both kinds on the drill cube's cells, and starts a debug context
	 * or refuses one.
	 */
	private static FakeTm1.Handler server(String contents, boolean debugs, List<String> log) {
		return (method, target, body) -> {
			log.add(method + " " + target);
			if (method.equals("GET")) {
				return switch (target) {
					case FOLDER -> FakeTm1.Reply.ok(contents);
					case "Cellsets('drill')/Cells?$select=Ordinal&$expand=DrillthroughScripts($select=Name)" ->
						FakeTm1.Reply
							.ok("""
									{"value": [
									 {"Ordinal": 0, "DrillthroughScripts": [{"@odata.type": "#ibm.tm1.api.v1.CubeDrillthrough", "Name": "SkipcheckProbeToCube"}]},
									 {"Ordinal": 1, "DrillthroughScripts": [{"@odata.type": "#ibm.tm1.api.v1.RelationalDrillthrough", "Name": "SkipcheckProbeToSql"}]}]}""");
					case CONTEXT + "/Breakpoints" -> FakeTm1.Reply.ok("""
							{"value": [{"@odata.type": "#ibm.tm1.api.v1.ProcessDebugContextLockBreakpoint", "ID": 3},
							 {"@odata.type": "#ibm.tm1.api.v1.ProcessDebugContextLineBreakpoint", "ID": 10},
							 {"@odata.type": "#ibm.tm1.api.v1.ProcessDebugContextLineBreakpoint", "ID": 9},
							 {"@odata.type": "#ibm.tm1.api.v1.ProcessDebugContextDataBreakpoint", "ID": 2}]}""");
					default -> FakeTm1.Reply.ok("{\"value\": []}");
				};
			}
			if (method.equals("POST") && target.equals("ExecuteMDX")) {
				String id = body != null && body.path("MDX").asString().contains("[SkipcheckProbeDrill]") ? "drill"
						: "cs";
				return new FakeTm1.Reply(201, ProbeClient.JSON.readTree("{\"ID\": \"" + id + "\"}"));
			}
			if (target.equals("Processes('SkipcheckProbePaused')/tm1.Debug")) {
				return debugs ? new FakeTm1.Reply(201, ProbeClient.JSON.readTree("{\"ID\": \"c\"}"))
						: new FakeTm1.Reply(400, ProbeClient.JSON
							.readTree("{\"error\": {\"code\": \"278\", \"message\": \"TI debugging is disabled\"}}"));
			}
			return new FakeTm1.Reply(201, ProbeClient.JSON.createObjectNode());
		};
	}

	@Test
	void seedsAnEntityOfEachSubtypeByItsIdAsTm111ListsIt() throws Exception {
		List<String> sent = new CopyOnWriteArrayList<>();
		ProbeFixtures.Seeds seeds;
		try (FakeTm1 tm1 = new FakeTm1(
				server("""
						{"value": [{"@odata.type": "#ibm.tm1.api.v1.ProcessReference", "ID": "SkipcheckProbeProcessRef.process",
						  "Name": "SkipcheckProbeProcessRef"},
						 {"@odata.type": "#ibm.tm1.api.v1.Link", "ID": "SkipcheckProbeLink.extr", "Name": "SkipcheckProbeLink"}]}""",
						true, sent))) {
			ProbeClient client = new ProbeClient(tm1.url(), "Basic x");
			seeds = ProbeFixtures.create(client, l -> {
			});
			// The debug context is pause's: create leaves nothing locked
			assertThat(sent).noneMatch(s -> s.contains("tm1.Debug"));
			assertThat(seeds.later()).doesNotContainKey(ProbeFixtures.DEBUG_CONTEXT);
			seeds = ProbeFixtures.pause(client, seeds, l -> {
			});
		}
		String folder = FOLDER;
		assertThat(seeds.start()).containsOnly(Map.entry("ibm.tm1.api.v1.Cellset", "Cellsets('cs')"));
		assertThat(seeds.later()).containsOnly(
				Map.entry("ibm.tm1.api.v1.ProcessReference", folder + "('SkipcheckProbeProcessRef.process')"),
				Map.entry("ibm.tm1.api.v1.Link", folder + "('SkipcheckProbeLink.extr')"),
				Map.entry("ibm.tm1.api.v1.CubeDrillthrough",
						"Cellsets('drill')/Cells(0)/DrillthroughScripts('SkipcheckProbeToCube')"),
				Map.entry("ibm.tm1.api.v1.RelationalDrillthrough",
						"Cellsets('drill')/Cells(1)/DrillthroughScripts('SkipcheckProbeToSql')"),
				Map.entry(ProbeFixtures.DEBUG_CONTEXT, CONTEXT),
				// The lowest ID by number: 9, not 10
				Map.entry("ibm.tm1.api.v1.ProcessDebugContextLineBreakpoint", CONTEXT + "/Breakpoints(9)"),
				Map.entry("ibm.tm1.api.v1.ProcessDebugContextDataBreakpoint", CONTEXT + "/Breakpoints(2)"),
				Map.entry("ibm.tm1.api.v1.ProcessDebugContextLockBreakpoint", CONTEXT + "/Breakpoints(3)"));
		// A breakpoint of each kind, each with its own ID
		assertThat(sent).filteredOn(s -> s.equals("POST " + CONTEXT + "/Breakpoints")).hasSize(3);
	}

	@Test
	void seedsByNameWhereTm112ListsNoIdAndGoesOnWithoutADebugContext() throws Exception {
		List<String> sent = new CopyOnWriteArrayList<>();
		List<String> log = new CopyOnWriteArrayList<>();
		ProbeFixtures.Seeds seeds;
		try (FakeTm1 tm1 = new FakeTm1(server("""
				{"value": [{"@odata.type": "#ibm.tm1.api.v1.ProcessReference", "Name": "SkipcheckProbeProcessRef"}]}""",
				false, sent))) {
			ProbeClient client = new ProbeClient(tm1.url(), "Basic x");
			seeds = ProbeFixtures.pause(client, ProbeFixtures.create(client, log::add), log::add);
		}
		assertThat(seeds.later())
			.containsEntry("ibm.tm1.api.v1.ProcessReference",
					"Contents('Applications')/Contents('SkipcheckProbeFolder')/Contents('SkipcheckProbeProcessRef')")
			.doesNotContainKey(ProbeFixtures.DEBUG_CONTEXT)
			.containsKey("ibm.tm1.api.v1.CubeDrillthrough");
		assertThat(log).singleElement().asString().contains("debug context").contains("TI debugging is disabled");
		assertThat(sent).noneMatch(s -> s.contains("/Breakpoints"));
	}

	@Test
	void takesAContextForEndedOnAnyAnswerButRunningPausedOrNone() {
		// TM1's statuses: Unknown, Running, Paused, Complete
		assertThat(ProbeFixtures.ended(200, "Complete")).isTrue();
		assertThat(ProbeFixtures.ended(200, "Unknown")).isTrue();
		assertThat(ProbeFixtures.ended(404, "")).isTrue();
		assertThat(ProbeFixtures.ended(400, "")).isTrue();
		assertThat(ProbeFixtures.ended(200, "Running")).isFalse();
		assertThat(ProbeFixtures.ended(200, "Paused")).isFalse();
		// What says nothing of the context: the session refused, a throttle, a server
		// error, no answer
		assertThat(ProbeFixtures.ended(401, "")).isFalse();
		assertThat(ProbeFixtures.ended(429, "")).isFalse();
		assertThat(ProbeFixtures.ended(503, "")).isFalse();
		assertThat(ProbeFixtures.ended(0, "")).isFalse();
	}

	@Test
	void endsAContextTm1NoLongerHasWithoutContinuingIt() throws Exception {
		List<String> sent = new CopyOnWriteArrayList<>();
		try (FakeTm1 tm1 = new FakeTm1((method, target, body) -> {
			sent.add(method + " " + target);
			return new FakeTm1.Reply(400, ProbeClient.JSON.readTree("{\"error\": {\"code\": \"278\"}}"));
		})) {
			ProbeFixtures.release(new ProbeClient(tm1.url(), "Basic x"), paused());
		}
		assertThat(sent).noneMatch(s -> s.contains("tm1.Continue"));
	}

	@Test
	void leavesThePausedProcessWhenItsContextDidntEnd() throws Exception {
		List<String> sent = new CopyOnWriteArrayList<>();
		try (FakeTm1 tm1 = new FakeTm1((method, target, body) -> {
			sent.add(method + " " + target);
			return method.equals("GET") ? FakeTm1.Reply.ok("{\"value\": []}") : new FakeTm1.Reply(204, null);
		})) {
			ProbeClient client = new ProbeClient(tm1.url(), "Basic x");
			ProbeFixtures.delete(client, true);
			assertThat(sent).contains("DELETE Processes('SkipcheckProbeDebug')")
				.doesNotContain("DELETE Processes('SkipcheckProbePaused')");
			ProbeFixtures.delete(client);
			assertThat(sent).contains("DELETE Processes('SkipcheckProbePaused')");
		}
	}

	@Test
	void releasesNothingWithoutADebugContext() throws Exception {
		List<String> sent = new CopyOnWriteArrayList<>();
		try (FakeTm1 tm1 = new FakeTm1((method, target, body) -> {
			sent.add(method + " " + target);
			return new FakeTm1.Reply(204, null);
		})) {
			ProbeFixtures.release(new ProbeClient(tm1.url(), "Basic x"),
					new ProbeFixtures.Seeds(Map.of("ibm.tm1.api.v1.Cellset", "Cellsets('x')"), Map.of()));
		}
		assertThat(sent).isEmpty();
	}

}
