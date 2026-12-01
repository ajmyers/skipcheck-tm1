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
