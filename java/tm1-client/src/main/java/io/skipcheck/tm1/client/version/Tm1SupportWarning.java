// SPDX-License-Identifier: Apache-2.0

package io.skipcheck.tm1.client.version;

import java.util.Objects;

import org.jspecify.annotations.Nullable;

import io.skipcheck.tm1.client.error.Tm1UnsupportedOperationException;

/**
 * A call the connected TM1 version may not do what the caller expects with, sent anyway
 * because {@link Tm1SupportMode} says so: a read that answers with nothing, a write
 * that's dropped, or a refusal the facts only extrapolate to this version.
 *
 * @param feature the feature, such as {@code EntitySet Threads}
 * @param status what the server does with it
 * @param productVersion the server's product version, or {@code null} if not known
 * @param reason what TM1 does, in words
 * @param replacement the feature to use instead, or {@code null}
 * @param condition for {@link Tm1SupportStatus#CONDITIONAL}: the server setting it
 * depends on, as a path in {@code ActiveConfiguration}; otherwise {@code null}
 * @param certified whether the status was seen on this very version, rather than
 * extrapolated from others
 */
public record Tm1SupportWarning(String feature, Tm1SupportStatus status, @Nullable Tm1Version productVersion,
		String reason, @Nullable String replacement, @Nullable String condition, boolean certified) {

	/**
	 * Checks the components.
	 */
	public Tm1SupportWarning {
		Objects.requireNonNull(feature, "feature");
		Objects.requireNonNull(status, "status");
		Objects.requireNonNull(reason, "reason");
	}

	/**
	 * The warning for a support answer, with the fact's reason, replacement and
	 * condition.
	 * @param support what the server does with the feature
	 * @param productVersion the server's product version, or {@code null} if not known
	 * @return the warning
	 */
	public static Tm1SupportWarning of(Tm1Support support, @Nullable Tm1Version productVersion) {
		Objects.requireNonNull(support, "support");
		Tm1SupportFact fact = support.fact();
		String reason = fact != null ? fact.reason() : "The server's $metadata doesn't declare it.";
		return new Tm1SupportWarning(support.feature(), support.status(), productVersion, reason,
				fact == null ? null : fact.replacement(), fact == null ? null : fact.condition(), support.certified());
	}

	/**
	 * The warning in words, such as {@code EntitySet Threads answers with nothing on TM1
	 * 12.6.7: TM1 12 lists running work as jobs. Use EntitySet Jobs instead.}
	 * @return the message
	 */
	public String message() {
		String does = switch (status) {
			case SUPPORTED -> "is supported";
			case UNSUPPORTED -> "is refused";
			case INERT -> "answers with nothing";
			case IGNORED -> "is accepted and dropped";
			case REJECTED -> "fails the request";
			case CONDITIONAL -> "depends on the setting ActiveConfiguration/" + condition;
			case PARTIAL -> "depends on its arguments";
		};
		StringBuilder message = new StringBuilder(feature).append(' ')
			.append(does)
			.append(" on TM1 ")
			.append(productVersion == null ? "(version unknown)" : productVersion);
		if (!certified) {
			message.append(" (seen on other versions, not this one)");
		}
		message.append(": ").append(reason);
		if (replacement != null) {
			message.append(" Use ").append(replacement).append(" instead.");
		}
		return message.toString();
	}

	/**
	 * The refusal of a call to the feature, before sending it.
	 * @return the exception, whose {@code missing} is the feature
	 */
	public Tm1UnsupportedOperationException refusal() {
		return new Tm1UnsupportedOperationException(message(), feature);
	}

}
