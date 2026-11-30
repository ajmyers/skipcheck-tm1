// SPDX-License-Identifier: Apache-2.0

package io.skipcheck.tm1.codegen;

import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeMap;
import java.util.regex.Pattern;

import org.jspecify.annotations.Nullable;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * What each TM1 version does that its {@code $metadata} can't say (#494): which declared
 * endpoints answer with nothing, which writes a version accepts and drops, or refuses.
 * Exported as {@code spec/tm1-api.json}'s {@code support} section, which every client
 * generates its table of facts from.
 *
 * <p>
 * Two sources:
 * <ul>
 * <li>the probe files ({@code tm1-probe-<schema>.json}): a write a version
 * {@code ignored} or {@code rejected}, where another probed version applied it, becomes a
 * fact about the versions that didn't. A write no version applies isn't one: no write
 * type offers it;</li>
 * <li>{@code spec/tm1-support.json}, by hand, for what the probe can't find, each fact
 * with its evidence.</li>
 * </ul>
 *
 * <p>
 * A probe fact's range reaches as far as the probes say, and no further: up to (not
 * including) the nearest probed version that behaves otherwise. Where that version is of
 * another major version, the range stops at that major version's start ({@code 12.0}), so
 * a fact found on 12.6.7 covers the TM1 12 versions before it too. That's an
 * extrapolation, which is why every fact also lists the versions it was {@code observed}
 * on.
 *
 * @param facts the facts, by feature, then range
 */
public record Support(List<Fact> facts) {

	/**
	 * The statuses a fact can give a feature (it's supported when no fact says
	 * otherwise).
	 */
	public static final List<String> STATUSES = List.of("unsupported", "inert", "ignored", "rejected", "conditional",
			"partial");

	/** Write outcomes the probe records that count as the write taking effect. */
	private static final Set<String> APPLIES = Set.of("applied", "transformed", "accepted", "writeOnly");

	/** Write outcomes that become a fact, when another version applies the write. */
	private static final Set<String> FAILS = Set.of("ignored", "rejected");

	private static final Pattern EVIDENCE = Pattern
		.compile("(probe:[^#\\s]+#\\S+|live:[\\w.-]+\\.json#\\d+|observed:\\S.*)");

	private static final Pattern VERSION = Pattern.compile("\\d+(\\.\\d+)*");

	private static final JsonMapper JSON = JsonMapper.builder().build();

	/** No facts. */
	public static final Support NONE = new Support(List.of());

	/**
	 * A fact: what a range of TM1 versions does with a feature.
	 *
	 * @param feature the feature: a coverage-gate endpoint ID
	 * ({@code EntitySet Threads}), or a write, by verb, type and property path
	 * ({@code Patch User/Enabled},
	 * {@code Patch ServerSettings/Administration/StartupChores})
	 * @param status one of {@link #STATUSES}
	 * @param from the first product version it holds for, or null for every earlier one
	 * @param before the product version it no longer holds from, or null for every later
	 * one
	 * @param observed the product versions it was seen on
	 * @param reason what TM1 does, in words
	 * @param replacement the feature to use instead, or null
	 * @param condition for a conditional fact: the server setting it depends on, as a
	 * path in {@code ActiveConfiguration} ({@code Administration/LegacyTransactionLog})
	 * @param evidence where it was seen: {@code probe:<file>#<case>},
	 * {@code live:<scenario>.json#<step>} or {@code observed:<what>}
	 * @param source {@code probe} or {@code hand}
	 */
	public record Fact(String feature, String status, @Nullable String from, @Nullable String before,
			List<String> observed, String reason, @Nullable String replacement, @Nullable String condition,
			List<String> evidence, String source) {

		/**
		 * Checks the fact.
		 * @throws IllegalArgumentException if it's malformed
		 */
		public Fact {
			Objects.requireNonNull(feature, "feature");
			observed = List.copyOf(observed);
			evidence = List.copyOf(evidence);
			if (!STATUSES.contains(status)) {
				throw new IllegalArgumentException(
						feature + ": a fact's status is one of " + STATUSES + ", not " + status);
			}
			if ("conditional".equals(status) != (condition != null)) {
				throw new IllegalArgumentException(feature + ": a conditional fact, and only one, names its condition");
			}
			if (reason == null || reason.isBlank()) {
				throw new IllegalArgumentException(feature + ": a fact needs a reason");
			}
			if (evidence.isEmpty()) {
				throw new IllegalArgumentException(feature + ": a fact needs evidence");
			}
			for (String e : evidence) {
				if (!EVIDENCE.matcher(e).matches()) {
					throw new IllegalArgumentException(feature + ": evidence is probe:<file>#<case>, "
							+ "live:<scenario>.json#<step> or observed:<what>, not " + e);
				}
			}
			if (observed.isEmpty()) {
				throw new IllegalArgumentException(feature + ": a fact lists the versions it was observed on");
			}
			// The range first: within() compares by parsing, which a malformed version
			// would
			// fail without naming the fact
			if (from != null) {
				version(feature, from);
			}
			if (before != null) {
				version(feature, before);
			}
			for (String v : observed) {
				version(feature, v);
				if (!within(v, from, before)) {
					throw new IllegalArgumentException(
							feature + ": observed on " + v + ", outside its range " + range(from, before));
				}
			}
			if (from != null && before != null && compare(from, before) >= 0) {
				throw new IllegalArgumentException(feature + ": an empty range " + range(from, before));
			}
		}

		private static void version(String feature, String v) {
			if (!VERSION.matcher(v).matches()) {
				throw new IllegalArgumentException(feature + ": not a product version: " + v);
			}
		}

		/**
		 * Whether this fact's range overlaps another's.
		 * @param other the other fact
		 * @return whether some version is in both
		 */
		boolean overlaps(Fact other) {
			boolean belowOther = before != null && other.from != null && compare(before, other.from) <= 0;
			boolean aboveOther = from != null && other.before != null && compare(other.before, from) <= 0;
			return !belowOther && !aboveOther;
		}

	}

	/** Copies and sorts the facts, and checks no two facts for a feature overlap. */
	public Support {
		List<Fact> sorted = new ArrayList<>(facts);
		sorted.sort(Comparator.comparing(Fact::feature)
			.thenComparing(f -> f.from() == null ? "" : f.from(), Support::compare));
		for (int i = 0; i < sorted.size(); i++) {
			for (int j = i + 1; j < sorted.size() && sorted.get(j).feature().equals(sorted.get(i).feature()); j++) {
				if (sorted.get(i).overlaps(sorted.get(j))) {
					throw new IllegalArgumentException("Two facts for " + sorted.get(i).feature() + " overlap: "
							+ range(sorted.get(i).from(), sorted.get(i).before()) + " (" + sorted.get(i).source()
							+ ") and " + range(sorted.get(j).from(), sorted.get(j).before()) + " ("
							+ sorted.get(j).source() + ")");
				}
			}
		}
		facts = List.copyOf(sorted);
	}

	/**
	 * The facts bundled with the generator ({@code spec/tm1-support.json}, copied onto
	 * the classpath by the build), with those the probe files show.
	 * @param probes the probe files' contents, in any order
	 * @return the facts
	 */
	public static Support bundled(List<String> probes) {
		try (InputStream in = Support.class.getResourceAsStream("/tm1-support.json")) {
			if (in == null) {
				throw new IllegalStateException("tm1-support.json isn't on the classpath");
			}
			return of(probes, new String(in.readAllBytes(), StandardCharsets.UTF_8));
		}
		catch (IOException e) {
			throw new UncheckedIOException(e);
		}
	}

	/**
	 * The facts the probe files show, with the hand-written ones.
	 * @param probes the probe files' contents, in any order
	 * @param hand the content of a {@code tm1-support.json}
	 * @return the facts
	 * @throws IllegalArgumentException if a fact is malformed, or two overlap
	 */
	public static Support of(List<String> probes, String hand) {
		List<Fact> facts = new ArrayList<>(fromProbes(probes));
		for (JsonNode f : JSON.readTree(hand).path("facts")) {
			facts.add(new Fact(f.path("feature").asString(null), f.path("status").asString(""),
					f.path("from").asString(null), f.path("before").asString(null), strings(f.path("observed")),
					f.path("reason").asString(null), f.path("replacement").asString(null),
					f.path("condition").asString(null), strings(f.path("evidence")), "hand"));
		}
		return new Support(facts);
	}

	/**
	 * The write facts the probe files show.
	 * @param probes the probe files' contents
	 * @return the facts
	 */
	static List<Fact> fromProbes(List<String> probes) {
		// feature -> product version -> outcome, and the case each outcome came from
		Map<String, Map<String, String>> outcomes = new TreeMap<>();
		Map<String, Map<String, String>> cases = new TreeMap<>();
		Map<String, String> files = new TreeMap<>(Support::compare);
		for (String probe : probes) {
			JsonNode root = JSON.readTree(probe);
			String version = root.path("server").path("productVersion").asString("");
			String schema = root.path("server").path("schemaVersion").asString("");
			if (version.isEmpty()) {
				continue;
			}
			// Two probes of one version would merge, and a fact could cite the wrong file
			String other = files.put(version, "tm1-probe-" + schema + ".json");
			if (other != null) {
				throw new IllegalArgumentException("Two probe files are of TM1 " + version
						+ " (or versions that compare equal): " + other + " and tm1-probe-" + schema + ".json");
			}
			for (Map.Entry<String, JsonNode> c : root.path("writes").properties()) {
				String type = c.getValue().path("type").asString(c.getKey().split("/", -1)[0]);
				for (String verb : List.of("post", "patch")) {
					for (Map.Entry<String, JsonNode> p : c.getValue().path(verb).properties()) {
						// A binding's write (Cube@odata.bind) is a write of its
						// navigation property
						String feature = (verb.equals("post") ? "Create " : "Patch ") + type + "/"
								+ p.getKey().replace("@odata.bind", "");
						String outcome = p.getValue().path("outcome").asString("untested");
						Map<String, String> byVersion = outcomes.computeIfAbsent(feature,
								k -> new TreeMap<>(Support::compare));
						String before = byVersion.get(version);
						String merged = before == null ? outcome : Writes.most(before, outcome);
						byVersion.put(version, merged);
						if (merged.equals(outcome)) {
							cases.computeIfAbsent(feature, k -> new TreeMap<>(Support::compare))
								.put(version, c.getKey() + "." + verb + "." + p.getKey());
						}
					}
				}
			}
		}
		List<Fact> facts = new ArrayList<>();
		outcomes.forEach((feature, byVersion) -> {
			List<Map.Entry<String, String>> known = byVersion.entrySet()
				.stream()
				.filter(e -> APPLIES.contains(e.getValue()) || FAILS.contains(e.getValue()))
				.toList();
			if (known.stream().noneMatch(e -> APPLIES.contains(e.getValue()))) {
				return;
			}
			for (int i = 0; i < known.size(); i++) {
				String outcome = known.get(i).getValue();
				if (!FAILS.contains(outcome) || (i > 0 && known.get(i - 1).getValue().equals(outcome))) {
					continue;
				}
				int last = i;
				while (last + 1 < known.size() && known.get(last + 1).getValue().equals(outcome)) {
					last++;
				}
				List<String> observed = new ArrayList<>();
				List<String> evidence = new ArrayList<>();
				for (int k = i; k <= last; k++) {
					String v = known.get(k).getKey();
					observed.add(v);
					String probeCase = cases.getOrDefault(feature, Map.of()).get(v);
					if (probeCase == null) {
						throw new IllegalStateException(feature + ": no probe case for TM1 " + v);
					}
					evidence.add("probe:" + files.get(v) + "#" + probeCase);
				}
				String first = known.get(i).getKey();
				String end = known.get(last).getKey();
				String from = i == 0 ? null : bound(known.get(i - 1).getKey(), first);
				String before = last + 1 == known.size() ? null : bound(known.get(last + 1).getKey(), end);
				facts.add(new Fact(feature, outcome, from, before, observed, reason(outcome, observed, known), null,
						null, evidence, "probe"));
			}
		});
		return facts;
	}

	/**
	 * Where a range starts or stops, between the version {@code other} that behaves
	 * otherwise and {@code edge}, the range's nearest observed version: {@code edge}'s
	 * major version's start when the two are of different major versions, else the later
	 * of the two.
	 */
	private static String bound(String other, String edge) {
		String a = major(other);
		String b = major(edge);
		if (!a.equals(b)) {
			return (compare(edge, other) > 0 ? b : a) + ".0";
		}
		return compare(edge, other) > 0 ? edge : other;
	}

	private static String reason(String outcome, List<String> observed, List<Map.Entry<String, String>> known) {
		List<String> applies = known.stream()
			.filter(e -> APPLIES.contains(e.getValue()))
			.map(Map.Entry::getKey)
			.toList();
		return (outcome.equals("ignored") ? "Accepted and left unchanged" : "Refused: the whole request fails")
				+ " on TM1 " + String.join(", ", observed) + "; applied on TM1 " + String.join(", ", applies)
				+ " (probed).";
	}

	/**
	 * Compares product versions by their numbers, segment by segment
	 * ({@code 11.8.03500.6 < 12.0 < 12.6.7}); a missing segment counts as 0.
	 * @param a one version
	 * @param b another
	 * @return negative, zero or positive, as for a comparator
	 */
	public static int compare(String a, String b) {
		String[] x = a.split("\\.", -1);
		String[] y = b.split("\\.", -1);
		for (int i = 0; i < Math.max(x.length, y.length); i++) {
			long p = i < x.length && !x[i].isEmpty() ? Long.parseLong(x[i]) : 0;
			long q = i < y.length && !y[i].isEmpty() ? Long.parseLong(y[i]) : 0;
			if (p != q) {
				return Long.compare(p, q);
			}
		}
		return 0;
	}

	static boolean within(String version, @Nullable String from, @Nullable String before) {
		return (from == null || compare(version, from) >= 0) && (before == null || compare(version, before) < 0);
	}

	private static String range(@Nullable String from, @Nullable String before) {
		return "[" + (from == null ? "" : from) + ", " + (before == null ? "" : before) + ")";
	}

	private static String major(String version) {
		return version.split("\\.", -1)[0];
	}

	private static List<String> strings(JsonNode array) {
		List<String> out = new ArrayList<>();
		array.forEach(n -> out.add(n.asString()));
		return out;
	}

}
