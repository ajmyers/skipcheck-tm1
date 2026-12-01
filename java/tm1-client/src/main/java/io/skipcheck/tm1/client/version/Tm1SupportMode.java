// SPDX-License-Identifier: Apache-2.0

package io.skipcheck.tm1.client.version;

import java.util.Objects;

import org.jspecify.annotations.Nullable;

/**
 * How strictly a client holds calls to what the connected TM1 version does: a feature the
 * server would refuse anyway is refused before sending, and one it would accept and then
 * drop or answer with nothing is sent with a warning.
 *
 * <p>
 * What the server's own {@code $metadata} lacks ({@link Tm1SupportStatus#UNSUPPORTED}
 * with no fact) is refused in every mode: the modes govern the support facts, which can
 * be out of date, not {@code $metadata}, which can't. {@link Tm1SupportStatus#PARTIAL}
 * depends on the call's arguments, so it's never held in any mode.
 */
public enum Tm1SupportMode {

	/**
	 * The default. A refusal the facts certify for this version is refused; one they only
	 * extrapolate to it is sent with a warning, as is a read that answers with nothing
	 * ({@link Tm1SupportStatus#INERT}) and a write that's dropped
	 * ({@link Tm1SupportStatus#IGNORED}).
	 */
	WARN,

	/**
	 * For tests and CI: every warning of {@link #WARN} is a refusal instead, except a
	 * {@link Tm1SupportStatus#CONDITIONAL} feature whose setting couldn't be read, which
	 * is only ever a warning.
	 */
	STRICT,

	/**
	 * The escape hatch for facts that are out of date: every call is sent, and the facts
	 * aren't checked.
	 */
	OFF;

	/**
	 * What this mode does with a call to a feature.
	 * @param support what the server does with the feature
	 * @param setting for a {@link Tm1SupportStatus#CONDITIONAL} feature, whether the
	 * setting it depends on is on, or {@code null} if it couldn't be read; ignored
	 * otherwise
	 * @return whether the call is sent, sent with a warning, or refused
	 */
	public Tm1SupportOutcome outcome(Tm1Support support, @Nullable Boolean setting) {
		Objects.requireNonNull(support, "support");
		Tm1SupportStatus status = support.status();
		// From $metadata, not the facts: the server doesn't declare it, whatever the mode
		if (status == Tm1SupportStatus.UNSUPPORTED && support.fact() == null) {
			return Tm1SupportOutcome.REFUSE;
		}
		if (this == OFF) {
			return Tm1SupportOutcome.SEND;
		}
		Tm1SupportOutcome warned = switch (status) {
			case SUPPORTED, PARTIAL -> Tm1SupportOutcome.SEND;
			case INERT, IGNORED -> Tm1SupportOutcome.WARN;
			case UNSUPPORTED, REJECTED -> support.certified() ? Tm1SupportOutcome.REFUSE : Tm1SupportOutcome.WARN;
			// On, it works; off, it answers with nothing, as INERT
			case CONDITIONAL -> Boolean.TRUE.equals(setting) ? Tm1SupportOutcome.SEND : Tm1SupportOutcome.WARN;
		};
		boolean unread = status == Tm1SupportStatus.CONDITIONAL && setting == null;
		return this == STRICT && warned == Tm1SupportOutcome.WARN && !unread ? Tm1SupportOutcome.REFUSE : warned;
	}

}
