// SPDX-License-Identifier: Apache-2.0

package io.skipcheck.tm1.probe;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.function.Consumer;
import java.util.stream.Stream;

import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;

import io.skipcheck.tm1.csdl.CsdlDocument;
import io.skipcheck.tm1.csdl.CsdlParser;
import io.skipcheck.tm1.testcontainers.RequiresTm1;
import io.skipcheck.tm1.testcontainers.RequiresTm1Engine;
import io.skipcheck.tm1.testcontainers.Tm1Database;
import io.skipcheck.tm1.testcontainers.Tm1EngineContainer;
import io.skipcheck.tm1.testcontainers.Tm1Login;
import io.skipcheck.tm1.testcontainers.Tm1ServerContainer;

/**
 * Probes a TM1 server (11.x via {@link Tm1ServerContainer}, or 12.x via
 * {@link Tm1EngineContainer}) and writes {@code tm1-probe-<schema version>.json} beside
 * the {@code $metadata} snapshot. Runs only when asked: {@code ./gradlew probeTm1}, with
 * a TM1 source set as for the other TM1 tests (see
 * {@code java/tools/tm1-probe/README.md}).
 */
@EnabledIfEnvironmentVariable(named = "TM1_PROBE", matches = "true")
class ProbeRunTm1Test {

	/**
	 * {@code writes} to probe the writes alone, keeping the committed report's other
	 * findings (one server is enough).
	 */
	static final String ONLY = "TM1_PROBE_ONLY";

	/** How many servers/databases to probe with; 4 unless set. */
	static final String SERVERS = "TM1_PROBE_SERVERS";

	/**
	 * Where the server's binary is in a tm1-server container, whatever the TM1 source.
	 */
	static final String BINARY = "/opt/ibm/cognos/tm1_64/bin64/tm1s.exe";

	/**
	 * Where the database engine binary is in a tm1-engine container.
	 */
	static final String ENGINE_BINARY = "/opt/ibm/tm1-engine/bin/tm1/bin64/tm1s.exe";

	@Nested
	@RequiresTm1
	class Server {

		@Test
		void probesTheServer(Tm1ServerContainer tm1) throws IOException {
			Path dir = Path.of(System.getProperty("tm1.probe.metadataDir"));
			byte[] binary = tm1.copyFileFromContainer(BINARY, InputStream::readAllBytes);
			int count = serverCount();
			List<Tm1ServerContainer> extra = new ArrayList<>();
			for (int i = 1; i < count; i++) {
				extra.add(new Tm1ServerContainer(tm1.getSource()));
			}
			List<ProbeClient> clients = new ArrayList<>();
			try {
				extra.parallelStream().forEach(Tm1ServerContainer::start);
				clients.add(new ProbeClient(tm1.getRestUrl(), tm1.getAuthorization()));
				for (Tm1ServerContainer server : extra) {
					clients.add(new ProbeClient(server.getRestUrl(), server.getAuthorization()));
				}
				runProbe(dir, binary, clients);
			}
			finally {
				closeAll(clients, extra, Tm1ServerContainer::stop);
			}
		}

	}

	@Nested
	@RequiresTm1Engine
	class Engine {

		@Test
		void probesTheEngine(Tm1EngineContainer engine) throws IOException {
			Path dir = Path.of(System.getProperty("tm1.probe.metadataDir"));
			byte[] binary = engine.copyFileFromContainer(ENGINE_BINARY, InputStream::readAllBytes);
			int count = serverCount();
			// Separate Tm1EngineContainers rather than multiple databases in one engine:
			// each container has its own batch-handler.exe and tm1-gateway.exe, so
			// throughput scales linearly with containers.
			List<Tm1EngineContainer> extra = new ArrayList<>();
			for (int i = 1; i < count; i++) {
				extra.add(new Tm1EngineContainer(engine.getSource()));
			}
			List<ProbeClient> clients = new ArrayList<>();
			try {
				extra.parallelStream().forEach(Tm1EngineContainer::start);
				clients.add(engineClient(engine.database(Tm1EngineContainer.DEFAULT_DATABASE)));
				for (Tm1EngineContainer other : extra) {
					clients.add(engineClient(other.database(Tm1EngineContainer.DEFAULT_DATABASE)));
				}
				runProbe(dir, binary, clients, 8, 500);
			}
			finally {
				closeAll(clients, extra, Tm1EngineContainer::stop);
			}
		}

		private static ProbeClient engineClient(Tm1Database db) {
			Tm1Login login = db.login();
			String basic = "Basic " + Base64.getEncoder()
				.encodeToString((login.getClientId() + ":" + login.getClientSecret()).getBytes(StandardCharsets.UTF_8));
			String cookie = login.session(basic);
			String closeUrl = db.getEngine().getUrl() + db.getInstance() + "/api/v1/ActiveSession/tm1s.Close";
			return ProbeClient.withCookie(db.getRestUrl(), cookie, closeUrl);
		}

	}

	private static <C> void closeAll(List<ProbeClient> clients, List<C> containers, Consumer<C> stop) {
		for (ProbeClient client : clients) {
			try {
				client.close();
			}
			catch (RuntimeException ignored) {
				// Best-effort session close before container teardown
			}
		}
		for (C container : containers) {
			try {
				stop.accept(container);
			}
			catch (RuntimeException ignored) {
				// Stop every extra container even if one fails
			}
		}
	}

	private static String onlyMode() {
		String only = System.getenv(ONLY);
		if (only == null || only.isEmpty()) {
			return "";
		}
		if (!"writes".equals(only) && !"known".equals(only)) {
			throw new IllegalArgumentException(
					"Unsupported " + ONLY + " value '" + only + "': expected 'writes', 'known', or unset");
		}
		return only;
	}

	private static int serverCount() {
		String only = onlyMode();
		return "writes".equals(only) || "known".equals(only) ? 1
				: Integer.parseInt(System.getenv().getOrDefault(SERVERS, "4"));
	}

	private static void runProbe(Path dir, byte[] binary, List<ProbeClient> clients) throws IOException {
		runProbe(dir, binary, clients, 4, ProbeClient.BATCH_LIMIT);
	}

	private static void runProbe(Path dir, byte[] binary, List<ProbeClient> clients, int parallelism, int batchSize)
			throws IOException {
		List<String> earlier = new ArrayList<>();
		try (Stream<Path> files = Files.list(dir)) {
			for (Path f : files.filter(f -> f.getFileName().toString().matches("tm1-probe-.*\\.json"))
				.sorted()
				.toList()) {
				earlier.add(Files.readString(f, StandardCharsets.UTF_8));
			}
		}
		CsdlDocument metadata = CsdlParser.parse(clients.get(0).text("$metadata"));
		Tm1Probe probe = new Tm1Probe(clients, metadata, parallelism, batchSize, System.out::println);
		ProbeReport report;
		String only = onlyMode();
		boolean writesOnly = "writes".equals(only);
		if (writesOnly) {
			// The writes alone, on the committed report's names (or an empty seed report
			// if probing writes before the first full name scan)
			String schemaVersion = metadata.schemaVersion().orElse("");
			Path committed = dir.resolve(ProbeReport.fileName(schemaVersion));
			ProbeReport base = Files.exists(committed)
					? ProbeReport.fromJson(Files.readString(committed, StandardCharsets.UTF_8))
					: new ProbeReport(probe.productVersion(), schemaVersion, Tm1Probe.sha256(binary), 0,
							new TreeMap<>(), new TreeMap<>(), new TreeSet<>(), new TreeSet<>(), new TreeMap<>(),
							new TreeMap<>());
			report = probe.runWrites(base);
		}
		else if ("known".equals(only)) {
			report = probe.run(binary, Tm1Probe.earlierNames(earlier), false);
		}
		else {
			report = probe.run(binary, Tm1Probe.earlierNames(earlier));
		}
		Path file = dir.resolve(ProbeReport.fileName(report.schemaVersion()));
		Files.writeString(file, report.toJson(), StandardCharsets.UTF_8);
		System.out.println("Wrote " + file);
		if (!writesOnly) {
			assertThat(report.undeclared()).isNotEmpty();
		}
	}

}
