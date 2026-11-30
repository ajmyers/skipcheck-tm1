// SPDX-License-Identifier: Apache-2.0

package io.skipcheck.tm1.client.version;

/**
 * What a client does with a call to a feature, by its {@link Tm1Support} and the
 * {@link Tm1SupportMode}: {@linkplain Tm1SupportMode#outcome the outcome}.
 */
public enum Tm1SupportOutcome {

	/** Sends the call, saying nothing. */
	SEND,

	/** Sends the call, and warns the caller with a {@link Tm1SupportWarning}. */
	WARN,

	/**
	 * Refuses the call before sending it, with a
	 * {@link io.skipcheck.tm1.client.error.Tm1UnsupportedOperationException}.
	 */
	REFUSE

}
