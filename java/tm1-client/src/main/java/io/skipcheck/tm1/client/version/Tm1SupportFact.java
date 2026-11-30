// SPDX-License-Identifier: Apache-2.0

package io.skipcheck.tm1.client.version;

import java.util.List;
import java.util.Objects;

import org.jspecify.annotations.Nullable;

/**
 * What a range of TM1 versions does with a feature, beyond what their {@code $metadata}
 * says: a declared endpoint that answers with nothing, a write a version drops or
 * refuses. The generated model's {@code Tm1SupportFacts.ALL} holds every fact, from
 * {@code spec/tm1-api.json}'s {@code support} section, which is checked against real
 * servers; every client has the same facts.
 *
 * @param feature the feature: a coverage-gate endpoint ID such as
 * {@code EntitySet Threads}, or a write, by verb, type and property path, such as
 * {@code Patch User/Enabled} or {@code Patch ServerSettings/Administration/StartupChores}
 * @param status what the versions do with it
 * @param from the first version it holds for, or {@code null} for every earlier one
 * @param before the version it no longer holds from, or {@code null} for every later one
 * @param observed the versions it was seen on: the range extrapolates from them
 * @param reason what TM1 does, in words
 * @param replacement the feature to use instead, or {@code null}
 * @param condition for {@link Tm1SupportStatus#CONDITIONAL}: the server setting it
 * depends on, as a path in {@code ActiveConfiguration}, such as
 * {@code Administration/LegacyTransactionLog}; otherwise {@code null}
 */
public record Tm1SupportFact(String feature, Tm1SupportStatus status, @Nullable Tm1Version from,
		@Nullable Tm1Version before, List<Tm1Version> observed, String reason, @Nullable String replacement,
		@Nullable String condition) {

	/**
	 * Checks the components, and copies {@code observed}.
	 * @throws IllegalArgumentException if the status is
	 * {@link Tm1SupportStatus#SUPPORTED}, which no fact says: a supported feature has no
	 * fact
	 */
	public Tm1SupportFact {
		Objects.requireNonNull(feature, "feature");
		Objects.requireNonNull(status, "status");
		Objects.requireNonNull(reason, "reason");
		if (status == Tm1SupportStatus.SUPPORTED) {
			throw new IllegalArgumentException(
					feature + ": a fact's status isn't SUPPORTED; a supported feature has no fact");
		}
		observed = List.copyOf(observed);
	}

	/**
	 * Whether the fact holds for a version: it's in {@code [from, before)}.
	 * @param version the server's product version
	 * @return whether it's in the range
	 */
	public boolean appliesTo(Tm1Version version) {
		Objects.requireNonNull(version, "version");
		return (from == null || version.isAtLeast(from)) && (before == null || version.isBefore(before));
	}

	/**
	 * Whether the fact was seen on this very version, compared as versions are (so
	 * {@code 11.8.3500.6} is {@code 11.8.03500.6}), rather than extrapolated to it.
	 * @param version the server's product version
	 * @return whether it's one of {@link #observed()}
	 */
	public boolean observedOn(Tm1Version version) {
		Objects.requireNonNull(version, "version");
		return observed.contains(version);
	}

}
