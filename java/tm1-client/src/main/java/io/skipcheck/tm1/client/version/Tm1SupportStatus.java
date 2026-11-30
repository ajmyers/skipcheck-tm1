// SPDX-License-Identifier: Apache-2.0

package io.skipcheck.tm1.client.version;

/**
 * What a TM1 version does with a feature that its {@code $metadata} can't say: one of
 * {@link Tm1SupportFact}'s statuses. A feature no fact covers is supported, as far as
 * this client knows.
 */
public enum Tm1SupportStatus {

	/** The version refuses it: the request fails. */
	UNSUPPORTED,

	/** The version answers, but with nothing: a read gives no rows, whatever there is. */
	INERT,

	/** The version accepts the write, and leaves the property as it was. */
	IGNORED,

	/** The version refuses the write: the whole request fails. */
	REJECTED,

	/**
	 * It depends on a server setting ({@link Tm1SupportFact#condition()}): with it set,
	 * the feature is supported; without it, it's inert.
	 */
	CONDITIONAL,

	/**
	 * It depends on the arguments: some work, some fail
	 * ({@link Tm1SupportFact#reason()}).
	 */
	PARTIAL

}
