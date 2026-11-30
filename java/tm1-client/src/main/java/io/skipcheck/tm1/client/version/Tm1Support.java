// SPDX-License-Identifier: Apache-2.0

package io.skipcheck.tm1.client.version;

import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import org.jspecify.annotations.Nullable;

/**
 * What a TM1 server does with one feature: the answer to
 * {@link Tm1Capabilities#status(String)}.
 *
 * <p>
 * A feature is a coverage-gate endpoint ID, such as {@code EntitySet Threads},
 * {@code ActionImport ExecuteMDX}, {@code Action Cube/Unload} or
 * {@code Action Collection(Cube)/Op}, or a write, by verb, type and property path, such
 * as {@code Patch User/Enabled}.
 *
 * @param feature the feature
 * @param status what the server does with it: {@link Tm1SupportStatus#SUPPORTED} if
 * nothing says otherwise
 * @param fact the fact the status comes from, or {@code null} if it comes from the
 * server's {@code $metadata} or no fact covers the feature
 * @param certified whether the status was seen on this very version: the server's own
 * {@code $metadata} says so, or the fact was {@linkplain Tm1SupportFact#observedOn
 * observed} on it. A status extrapolated from other versions isn't, nor is
 * {@link Tm1SupportStatus#SUPPORTED} for want of a fact
 */
public record Tm1Support(String feature, Tm1SupportStatus status, @Nullable Tm1SupportFact fact, boolean certified) {

	private static final String NAME = "[A-Za-z_][A-Za-z0-9_.]*";

	/** An endpoint ID: its kind, then a name, or a type and a name. */
	private static final Pattern ENDPOINT = Pattern.compile("(EntitySet|Singleton|ActionImport|FunctionImport) (" + NAME
			+ ")|(Action|Function|Navigation) (" + NAME + "|Collection\\(" + NAME + "\\))/(" + NAME + ")");

	/** A write: its verb, a type, and a property path. */
	private static final Pattern WRITE = Pattern.compile("(Create|Patch) " + NAME + "(/" + NAME + ")+");

	/**
	 * Checks the components.
	 * @throws IllegalArgumentException if the feature isn't an endpoint ID or a write, or
	 * a fact is given for {@link Tm1SupportStatus#SUPPORTED}, or one for another feature
	 */
	public Tm1Support {
		requireFeature(feature);
		Objects.requireNonNull(status, "status");
		if (fact != null && (status == Tm1SupportStatus.SUPPORTED || !fact.feature().equals(feature))) {
			throw new IllegalArgumentException("A " + status + " answer for " + feature
					+ " can't come from the fact for " + fact.feature() + " (" + fact.status() + ")");
		}
	}

	/**
	 * What the facts say a version does with a feature, without its {@code $metadata}:
	 * the status of the fact whose range holds the version, or
	 * {@link Tm1SupportStatus#SUPPORTED} if none does. Certified if the fact was observed
	 * on that very version. With no version, no fact applies.
	 * @param feature the feature
	 * @param productVersion the server's product version, or {@code null} if not known
	 * @param facts the facts, such as {@code Tm1SupportFacts.ALL}: at most one for the
	 * feature holds any version
	 * @return the answer
	 * @throws IllegalArgumentException if the feature isn't an endpoint ID or a write, or
	 * two facts for it hold the version
	 */
	public static Tm1Support of(String feature, @Nullable Tm1Version productVersion, List<Tm1SupportFact> facts) {
		requireFeature(feature);
		Objects.requireNonNull(facts, "facts");
		if (productVersion == null) {
			return new Tm1Support(feature, Tm1SupportStatus.SUPPORTED, null, false);
		}
		List<Tm1SupportFact> applying = facts.stream()
			.filter(f -> f.feature().equals(feature) && f.appliesTo(productVersion))
			.toList();
		if (applying.size() > 1) {
			throw new IllegalArgumentException(
					"Two facts for " + feature + " hold version " + productVersion + ": " + applying);
		}
		if (applying.isEmpty()) {
			return new Tm1Support(feature, Tm1SupportStatus.SUPPORTED, null, false);
		}
		Tm1SupportFact fact = applying.get(0);
		return new Tm1Support(feature, fact.status(), fact, fact.observedOn(productVersion));
	}

	/**
	 * What a feature that's an endpoint needs the server's {@code $metadata} to define:
	 * the kind and the names, qualified with TM1's {@code tm1} alias where they're a
	 * type's. Empty for a write, which only the facts say anything about.
	 */
	static Optional<Tm1Capability> capability(String feature) {
		Matcher matcher = ENDPOINT.matcher(requireFeature(feature));
		if (!matcher.matches()) {
			return Optional.empty();
		}
		if (matcher.group(1) != null) {
			String name = Objects.requireNonNull(matcher.group(2));
			return Optional.of(switch (matcher.group(1)) {
				case "EntitySet" -> Tm1Capability.entitySet(name);
				case "Singleton" -> Tm1Capability.singleton(name);
				default -> Tm1Capability.unboundOperation(name);
			});
		}
		// An operation bound to a collection is found on its element type
		String type = "tm1." + matcher.group(4).replaceFirst("^Collection\\((.*)\\)$", "$1");
		String name = Objects.requireNonNull(matcher.group(5));
		return Optional.of("Navigation".equals(matcher.group(3)) ? Tm1Capability.property(type, name)
				: Tm1Capability.boundOperation(type, "tm1." + name));
	}

	private static String requireFeature(String feature) {
		Objects.requireNonNull(feature, "feature");
		if (!ENDPOINT.matcher(feature).matches() && !WRITE.matcher(feature).matches()) {
			throw new IllegalArgumentException("Not a feature: '" + feature
					+ "' (expected an endpoint ID such as 'EntitySet Threads' or 'Action Cube/Unload', "
					+ "or a write such as 'Patch User/Enabled')");
		}
		return feature;
	}

}
