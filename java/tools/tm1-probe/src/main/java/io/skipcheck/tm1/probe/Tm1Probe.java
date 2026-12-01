// SPDX-License-Identifier: Apache-2.0

package io.skipcheck.tm1.probe;

import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.NavigableMap;
import java.util.NavigableSet;
import java.util.Objects;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.concurrent.CompletionService;
import java.util.concurrent.ConcurrentSkipListMap;
import java.util.concurrent.ConcurrentSkipListSet;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorCompletionService;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import org.jspecify.annotations.Nullable;

import io.skipcheck.tm1.csdl.CsdlDocument;
import io.skipcheck.tm1.csdl.CsdlEntityType;
import io.skipcheck.tm1.csdl.CsdlNavigationProperty;
import io.skipcheck.tm1.csdl.CsdlProperty;
import io.skipcheck.tm1.csdl.CsdlStructuredType;
import tools.jackson.databind.JsonNode;

/**
 * The probe: what TM1 does that its {@code $metadata} doesn't say.
 *
 * <ol>
 * <li>Fixtures on every server ({@link ProbeFixtures}).</li>
 * <li>Candidate names: those in the server's binary ({@link BinaryNames}), the names an
 * earlier probe found, and every name {@code $metadata} declares.</li>
 * <li>A path per entity type ({@link ProbePaths}), on each server.</li>
 * <li>Every candidate in a {@code $select} at each path ({@link PropertyNameOracle}), the
 * servers sharing the types. What TM1 accepts that the type doesn't declare is
 * undeclared, and is read from an entity for the kind of value it holds. One that's a
 * navigation is followed, for the entity type it leads to.</li>
 * <li>The writes ({@link WriteProbe}), on the first server, with the undeclared
 * properties selected too.</li>
 * </ol>
 */
public final class Tm1Probe {

	private final List<ProbeClient> servers;

	private final CsdlDocument metadata;

	private final int parallelism;

	private final int batchSize;

	private final Consumer<String> log;

	/**
	 * A probe of one server, or of several identical ones, which share the types between
	 * them. One TM1 (11.8) answers about 35,000 names a second however many requests it's
	 * sent at once, so more servers are the way to go faster. Identical servers give the
	 * same answers, so the report doesn't depend on how many there were.
	 * @param servers a client for each server: the same TM1 version, from the same source
	 * @param metadata the servers' {@code $metadata}
	 * @param parallelism how many batches to send each server at once
	 * @param log where progress goes
	 */
	public Tm1Probe(List<ProbeClient> servers, CsdlDocument metadata, int parallelism, Consumer<String> log) {
		this(servers, metadata, parallelism, ProbeClient.BATCH_LIMIT, log);
	}

	/**
	 * A probe with a custom {@code $batch} size.
	 * @param servers a client for each server: the same TM1 version, from the same source
	 * @param metadata the servers' {@code $metadata}
	 * @param parallelism how many batches to send each server at once
	 * @param batchSize requests per {@code $batch}
	 * @param log where progress goes
	 */
	public Tm1Probe(List<ProbeClient> servers, CsdlDocument metadata, int parallelism, int batchSize,
			Consumer<String> log) {
		if (servers.isEmpty()) {
			throw new IllegalArgumentException("No server to probe");
		}
		this.servers = List.copyOf(servers);
		this.metadata = metadata;
		this.parallelism = parallelism;
		this.batchSize = batchSize;
		this.log = log;
	}

	/**
	 * Reads the server's {@code ProductVersion}.
	 * @return the product version, or empty if unavailable
	 */
	public String productVersion() {
		String productVersion = "";
		JsonNode product = servers.get(0).get("Configuration/ProductVersion").body();
		if (product != null) {
			productVersion = product.path("value").asString("");
		}
		if (productVersion.isEmpty()) {
			JsonNode server = servers.get(0).get("Server?$select=ProductVersion").body();
			if (server != null) {
				productVersion = server.path("ProductVersion").asString("");
			}
		}
		return productVersion;
	}

	/**
	 * Runs the probe: creates the fixtures on every server, probes, and deletes them.
	 * @param binary the servers' {@code bin64/tm1s.exe}
	 * @param earlier names earlier probes found, to try whatever the binary holds
	 * @return what it found
	 */
	public ProbeReport run(byte[] binary, Collection<String> earlier) {
		return run(binary, earlier, true);
	}

	/**
	 * Runs the probe, optionally skipping extraction from {@code binary} (probing only
	 * {@code earlier} and declared names, plus all write and collection cases).
	 * @param binary the servers' {@code bin64/tm1s.exe} (still hashed for the report)
	 * @param earlier names earlier probes found
	 * @param extractBinary whether to extract all candidate names from {@code binary}
	 * @return what it found
	 */
	public ProbeReport run(byte[] binary, Collection<String> earlier, boolean extractBinary) {
		String productVersion = productVersion();
		String schemaVersion = metadata.schemaVersion().orElse("");

		NavigableSet<String> candidates = new TreeSet<>(extractBinary ? BinaryNames.extract(binary) : Set.of());
		candidates.addAll(earlier);
		metadata.structuredTypes().forEach(t -> declared(t).forEach(candidates::add));
		log.accept(candidates.size() + " candidate names, " + servers.size() + " server(s)");

		NavigableMap<String, NavigableMap<String, String>> undeclared = new ConcurrentSkipListMap<>();
		NavigableMap<String, NavigableSet<String>> refused = new ConcurrentSkipListMap<>();
		NavigableSet<String> unverifiable = new ConcurrentSkipListSet<>();
		NavigableSet<String> unreached = new ConcurrentSkipListSet<>();
		NavigableSet<String> checked = new ConcurrentSkipListSet<>();
		NavigableMap<String, NavigableMap<String, ProbeReport.Navigation>> navigations = new ConcurrentSkipListMap<>();
		WriteProbe.Result writes;
		// Per server, whether its paused process is still locked by a debug context
		boolean[] locked = new boolean[servers.size()];
		Throwable failure = null;
		try {
			// Debug contexts only once every server's fixtures are made: a failure making
			// them leaves nothing paused
			List<ProbeFixtures.Seeds> seeds = new ArrayList<>(
					onEachServer(client -> ProbeFixtures.create(client, log)));
			try {
				for (int s = 0; s < servers.size(); s++) {
					// Locked until it's known no context started: one whose ID was lost
					// would still hold the process
					locked[s] = true;
					seeds.set(s, ProbeFixtures.pause(servers.get(s), seeds.get(s), log));
					locked[s] = seeds.get(s).later().containsKey(ProbeFixtures.DEBUG_CONTEXT);
				}
				onEachServer(client -> {
					int share = servers.indexOf(client);
					probe(share, seeds.get(share), candidates, undeclared, navigations, refused, unverifiable,
							unreached, checked);
					return Boolean.TRUE;
				});
			}
			catch (Throwable t) {
				release(seeds, locked, t);
				throw t;
			}
			// Before anything else touches the fixtures: the paused process is locked. A
			// context that won't end is logged, not thrown: the names are probed, and
			// nothing else uses its process
			release(seeds, locked, null);
			inherited(undeclared, navigations);
			// After the names: the writes select the undeclared properties too
			writes = new WriteProbe(servers.get(0), metadata, undeclared, navigations, WriteProbe.bundledCases(),
					ProbeFixtures.PREFIX, log)
				.run();
		}
		catch (Throwable t) {
			failure = t;
			throw t;
		}
		finally {
			boolean interrupted = Thread.interrupted();
			try {
				for (int s = 0; s < servers.size(); s++) {
					ProbeClient client = servers.get(s);
					try {
						if (locked[s]) {
							log.accept("Leaving " + ProbeFixtures.PREFIX + "Paused on server " + (s + 1)
									+ ": its debug context didn't end, and deleting it would wait until TM1 restarts");
						}
						ProbeFixtures.delete(client, locked[s]);
					}
					catch (Throwable cleanupError) {
						if (failure != null) {
							failure.addSuppressed(cleanupError);
						}
						else {
							log.accept("Fixture cleanup failed: " + cleanupError.getMessage());
						}
					}
				}
			}
			finally {
				if (interrupted) {
					Thread.currentThread().interrupt();
				}
			}
		}
		return new ProbeReport(productVersion, schemaVersion, sha256(binary), candidates.size(), undeclared, refused,
				unverifiable, unreached, writes.writes(), writes.collections(), navigations, subtypes(checked));
	}

	/**
	 * Ends each server's paused debug context, every one tried whatever another does, and
	 * marks it unlocked. One that won't end stays marked: it's added to {@code failure}
	 * where there is one, else logged.
	 * @param locked per server, whether its paused process is still locked
	 * @param failure what's already failing, or null
	 */
	void release(List<ProbeFixtures.Seeds> seeds, boolean[] locked, @Nullable Throwable failure) {
		for (int s = 0; s < servers.size(); s++) {
			if (!locked[s]) {
				continue;
			}
			try {
				ProbeFixtures.release(servers.get(s), seeds.get(s));
				locked[s] = false;
			}
			catch (RuntimeException e) {
				if (failure != null) {
					failure.addSuppressed(e);
				}
				else {
					log.accept("Server " + (s + 1) + ": " + e.getMessage());
				}
			}
		}
	}

	/**
	 * Every entity type with a base type, its base, and whether its names were checked.
	 * @param checked the types whose names were checked
	 */
	NavigableMap<String, ProbeReport.Subtype> subtypes(Set<String> checked) {
		NavigableMap<String, ProbeReport.Subtype> subtypes = new TreeMap<>();
		metadata.structuredTypes().forEach(t -> {
			if (t instanceof CsdlEntityType entity && entity.baseType() != null) {
				String base = entity.baseType();
				subtypes.put(entity.name(), new ProbeReport.Subtype(base.substring(base.lastIndexOf('.') + 1),
						checked.contains(entity.name())));
			}
		});
		return subtypes;
	}

	/**
	 * Drops from each subtype what a type it derives from has: TM1 accepts a base type's
	 * undeclared names at a subtype's path too, and they're the base's. Done once every
	 * server's share is in, as a base and its subtype can be on different servers.
	 */
	void inherited(Map<String, NavigableMap<String, String>> undeclared,
			Map<String, NavigableMap<String, ProbeReport.Navigation>> navigations) {
		for (String type : List.copyOf(undeclared.keySet())) {
			Set<String> bases = new TreeSet<>();
			metadata.structuredTypes()
				.filter(t -> t instanceof CsdlEntityType && t.name().equals(type))
				.findFirst()
				.map(t -> metadata.typeHierarchy(metadata.qualifiedName(t).orElse(t.name())))
				.orElse(List.of())
				.stream()
				.filter(t -> !t.name().equals(type))
				.forEach(t -> bases.addAll(undeclared.getOrDefault(t.name(), new TreeMap<>()).keySet()));
			if (bases.isEmpty()) {
				continue;
			}
			NavigableMap<String, String> own = new TreeMap<>(undeclared.get(type));
			own.keySet().removeAll(bases);
			if (own.isEmpty()) {
				undeclared.remove(type);
			}
			else {
				undeclared.put(type, own);
			}
			NavigableMap<String, ProbeReport.Navigation> led = navigations.get(type);
			if (led != null) {
				NavigableMap<String, ProbeReport.Navigation> kept = new TreeMap<>(led);
				kept.keySet().removeAll(bases);
				if (kept.isEmpty()) {
					navigations.remove(type);
				}
				else {
					navigations.put(type, kept);
				}
			}
		}
	}

	/**
	 * Probes the writes alone, on the first server, with what an earlier run found: its
	 * undeclared properties are selected, and its other findings kept. For working on the
	 * write cases ({@code TM1_PROBE_ONLY=writes}): the names take far longer, and don't
	 * change with the cases.
	 * @param earlier the committed report for this server's schema version
	 * @return the earlier report with the new writes
	 */
	public ProbeReport runWrites(ProbeReport earlier) {
		ProbeClient first = servers.get(0);
		try {
			// No debug context: the writes start their own, and the names aren't probed
			ProbeFixtures.create(first, log);
			return earlier.withWrites(new WriteProbe(first, metadata, earlier.undeclared(), earlier.targets(),
					WriteProbe.bundledCases(), ProbeFixtures.PREFIX, log)
				.run());
		}
		finally {
			ProbeFixtures.delete(first);
		}
	}

	/**
	 * Runs something on every server at once; each one's result, in the servers' order.
	 * Cancels all remaining servers immediately if any fails.
	 */
	private <T> List<T> onEachServer(Function<ProbeClient, T> task) {
		record Indexed<T>(int index, T value) {
		}
		List<@Nullable T> results = new ArrayList<>(servers.size());
		for (int i = 0; i < servers.size(); i++) {
			results.add(null);
		}
		ExecutorService pool = Executors.newFixedThreadPool(servers.size());
		try {
			CompletionService<Indexed<T>> completion = new ExecutorCompletionService<>(pool);
			for (int i = 0; i < servers.size(); i++) {
				int idx = i;
				ProbeClient server = servers.get(i);
				completion.submit(() -> new Indexed<>(idx, task.apply(server)));
			}
			for (int i = 0; i < servers.size(); i++) {
				Indexed<T> done = completion.take().get();
				results.set(done.index(), done.value());
			}
			return results.stream().map(Objects::requireNonNull).toList();
		}
		catch (InterruptedException e) {
			Thread.currentThread().interrupt();
			throw new IllegalStateException("Interrupted", e);
		}
		catch (ExecutionException e) {
			throw new IllegalStateException("The probe failed", e.getCause());
		}
		finally {
			pool.shutdownNow();
			boolean wasInterrupted = Thread.interrupted();
			try {
				pool.awaitTermination(5, TimeUnit.SECONDS);
			}
			catch (InterruptedException e) {
				wasInterrupted = true;
			}
			finally {
				if (wasInterrupted) {
					Thread.currentThread().interrupt();
				}
			}
		}
	}

	/**
	 * One server's share of the names: the types whose index, in name order, is
	 * {@code share} modulo the servers.
	 */
	private void probe(int share, ProbeFixtures.Seeds seeds, Set<String> candidates,
			Map<String, NavigableMap<String, String>> undeclared,
			Map<String, NavigableMap<String, ProbeReport.Navigation>> navigations,
			Map<String, NavigableSet<String>> refused, Set<String> unverifiable, Set<String> unreached,
			Set<String> checked) {
		ProbeClient client = servers.get(share);
		PropertyNameOracle oracle = new PropertyNameOracle(client, parallelism, batchSize);
		NavigableMap<String, ProbePaths.Reach> reach = new ProbePaths(metadata, client, oracle, ProbeFixtures.PREFIX)
			.find(seeds.start(), seeds.later());
		List<Map.Entry<String, ProbePaths.Reach>> types = List.copyOf(reach.entrySet());
		long verifiable = types.stream().filter(e -> e.getValue().path() != null).count();
		if (share == 0) {
			log.accept(verifiable + " verifiable entity type(s) out of " + types.size());
		}
		for (int t = share; t < types.size(); t += servers.size()) {
			String type = types.get(t).getKey();
			ProbePaths.Reach where = types.get(t).getValue();
			String path = where.path();
			boolean found = where.entity() != null || where.answered();
			if (path == null) {
				// A subtype is reported under subtypes, checked or not
				if (!subtype(type)) {
					(found ? unverifiable : unreached).add(type);
				}
				log.accept(type + ": " + (found ? "TM1 doesn't check names" : "no path found"));
				continue;
			}
			checked.add(type);
			long started = System.nanoTime();
			Set<String> declared = declared(type);
			NavigableSet<String> accepted = oracle.accepted(path, candidates);
			NavigableSet<String> extra = new TreeSet<>(accepted);
			extra.removeAll(declared);
			NavigableSet<String> missing = new TreeSet<>(declared);
			missing.removeAll(accepted);
			if (!extra.isEmpty()) {
				NavigableMap<String, String> kinds = kinds(client, where.entity(), extra);
				NavigableMap<String, ProbeReport.Navigation> targets = targets(client, metadata, where.entity(), kinds,
						log);
				targets.keySet().forEach(n -> kinds.put(n, "navigation"));
				undeclared.put(type, kinds);
				if (!targets.isEmpty()) {
					navigations.put(type, targets);
				}
			}
			if (!missing.isEmpty()) {
				refused.put(type, missing);
			}
			long seconds = (System.nanoTime() - started) / 1_000_000_000L;
			log.accept(type + " at " + path + " (" + seconds + "s): undeclared " + extra
					+ (missing.isEmpty() ? "" : ", declared but refused " + missing));
		}
	}

	/** The kind of JSON value each property holds in an entity. */
	private static NavigableMap<String, String> kinds(ProbeClient client, @Nullable String entity, Set<String> names) {
		NavigableMap<String, String> kinds = new TreeMap<>();
		names.forEach(n -> kinds.put(n, "unread"));
		if (entity == null) {
			return kinds;
		}
		ProbeClient.Answer answer = client.get(PropertyNameOracle.select(entity, String.join(",", names)));
		JsonNode body = answer.body();
		if (!answer.ok() || body == null) {
			return kinds;
		}
		for (String name : names) {
			JsonNode value = body.get(name);
			if (value != null) {
				kinds.put(name, kind(value));
			}
			else if (body.has(name + "@odata.navigationLink")) {
				kinds.put(name, "navigation");
			}
		}
		return kinds;
	}

	/** A name no type has, to make TM1 name the type a path leads to. */
	static final String NO_SUCH_PROPERTY = "SkipcheckProbeNoSuchProperty";

	private static final Pattern NOT_A_PROPERTY_OF = Pattern
		.compile("\"" + NO_SUCH_PROPERTY + "\" is not a valid property of type \"([^\"]+)\"");

	/**
	 * Where each undeclared navigation leads, and each unread property that turns out to
	 * be one (TM1 sends no navigation link for some, such as
	 * {@code Hierarchy/ViewPrivateSubsets}), read by following it from an entity. One it
	 * can't follow is logged and left out: its kind stays as read.
	 * @throws IllegalStateException if TM1 answers with a server error, or refuses the
	 * probe's session
	 */
	static NavigableMap<String, ProbeReport.Navigation> targets(ProbeClient client, CsdlDocument metadata,
			@Nullable String entity, Map<String, String> kinds, Consumer<String> log) {
		NavigableMap<String, ProbeReport.Navigation> targets = new TreeMap<>();
		if (entity == null) {
			return targets;
		}
		kinds.forEach((name, kind) -> {
			if (kind.equals("navigation") || kind.equals("unread")) {
				ProbeReport.Navigation target = follow(client, metadata, entity, name, kind.equals("navigation"), log);
				if (target != null) {
					targets.put(name, target);
				}
			}
		});
		return targets;
	}

	/**
	 * Where a property of an entity leads, if it's a navigation: the type TM1 names when
	 * a {@code $select} at its path names a property no type has (so it's found even
	 * where the navigation holds nothing), an entity type in {@code $metadata}; then
	 * whether reading its first member gives a collection, and whether a {@code $expand}
	 * of it gives its value. Null for a structural property (TM1 names an {@code Edm} or
	 * complex type, or answers 200), or a path TM1 can't resolve (TM1 12 accepts
	 * {@code User/PrivateSubsets} in a {@code $select}, and answers 404 at its path).
	 * Each null is logged where it's a navigation by its link, or TM1 named a type.
	 * @throws IllegalStateException if TM1 answers with a server error, or refuses the
	 * probe's session
	 */
	static ProbeReport.@Nullable Navigation follow(ProbeClient client, CsdlDocument metadata, String entity,
			String name, boolean linked, Consumer<String> log) {
		String at = entity + "/" + name;
		String typedAt = PropertyNameOracle.select(at, NO_SUCH_PROPERTY);
		ProbeClient.Answer typed = reachable(client.get(typedAt), typedAt);
		JsonNode message = typed.body() == null ? null : typed.body().path("error").get("message");
		Matcher named = message == null ? null : NOT_A_PROPERTY_OF.matcher(message.asString());
		if (typed.ok() || named == null || !named.find()) {
			if (linked) {
				log.accept(at + ": a navigation, not followed: TM1 named no type for it (" + typed.status()
						+ (message == null ? "" : ", " + message.asString()) + ")");
			}
			return null;
		}
		String qualified = named.group(1);
		String simple = qualified.substring(qualified.lastIndexOf('.') + 1);
		CsdlEntityType target = metadata.structuredTypes()
			.filter(t -> t instanceof CsdlEntityType && t.name().equals(simple))
			.map(CsdlEntityType.class::cast)
			.findFirst()
			.orElse(null);
		if (target == null) {
			if (linked) {
				log.accept(at + ": a navigation, not followed: TM1 named " + qualified
						+ ", which isn't an entity type in $metadata");
			}
			return null;
		}
		String key = target.key().isEmpty() ? null : target.key().get(0);
		// The first member at most, where it's a collection: TM1 11 takes $top on a
		// single-valued navigation too
		String readAt = PropertyNameOracle.select(at, key == null ? "*" : key) + "&$top=1";
		ProbeClient.Answer read = reachable(client.get(readAt), readAt);
		boolean collection;
		if (read.status() == 204) {
			// A single-valued navigation that holds nothing
			collection = false;
		}
		else if (read.ok() && read.body() != null) {
			JsonNode body = read.body();
			collection = body.path("value").isArray() && !body.path("@odata.context").asString("").endsWith("/$entity");
		}
		else {
			log.accept(at + ": TM1 named " + qualified + " for it, but reading it answered " + read.status()
					+ ": not followed");
			return null;
		}
		String expandAt = PropertyNameOracle.select(entity, name) + "&$expand=" + name
				+ (key == null ? "" : "($select=" + key + ")");
		ProbeClient.Answer expanded = reachable(client.get(expandAt), expandAt);
		boolean expands = expanded.ok() && expanded.body() != null && expanded.body().has(name);
		return new ProbeReport.Navigation(simple, collection, expands);
	}

	/**
	 * The answer, unless it says nothing about the path: a server error, or a refusal of
	 * the probe's session, which would otherwise read as "not a navigation".
	 */
	private static ProbeClient.Answer reachable(ProbeClient.Answer answer, String path) {
		int status = answer.status();
		if (status == 0 || status == 401 || status == 403 || status == 429 || status >= 500) {
			throw new IllegalStateException("Unexpected status " + status + " following " + path);
		}
		return answer;
	}

	static String kind(JsonNode value) {
		if (value.isNull()) {
			return "null";
		}
		if (value.isString()) {
			return "string";
		}
		if (value.isBoolean()) {
			return "boolean";
		}
		if (value.isNumber()) {
			return "number";
		}
		return value.isArray() ? "array" : "object";
	}

	private boolean subtype(String simpleName) {
		return metadata.structuredTypes()
			.anyMatch(t -> t instanceof CsdlEntityType e && e.name().equals(simpleName) && e.baseType() != null);
	}

	private Set<String> declared(String simpleName) {
		return metadata.structuredTypes()
			.filter(t -> t instanceof CsdlEntityType && t.name().equals(simpleName))
			.findFirst()
			.map(this::declared)
			.orElse(Set.of());
	}

	/** The properties a type and its base types declare, navigation ones included. */
	private Set<String> declared(CsdlStructuredType type) {
		Set<String> names = new TreeSet<>();
		String qualified = metadata.qualifiedName(type).orElse(type.name());
		for (CsdlStructuredType t : metadata.typeHierarchy(qualified)) {
			t.properties().stream().map(CsdlProperty::name).forEach(names::add);
			t.navigationProperties().stream().map(CsdlNavigationProperty::name).forEach(names::add);
		}
		return names;
	}

	static String sha256(byte[] bytes) {
		try {
			return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
		}
		catch (NoSuchAlgorithmException e) {
			throw new IllegalStateException("SHA-256 is part of every JDK", e);
		}
	}

	/**
	 * The names earlier probes found, from their report files.
	 * @param reports each report file's content
	 * @return the names
	 */
	public static NavigableSet<String> earlierNames(List<String> reports) {
		NavigableSet<String> names = new TreeSet<>();
		reports.forEach(r -> names.addAll(ProbeReport.undeclaredNames(r)));
		return names;
	}

}
