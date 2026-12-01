// SPDX-License-Identifier: Apache-2.0

package io.skipcheck.tm1.client.error;

import lombok.Getter;

/**
 * The connected server doesn't define or do what a request needs, so the client didn't
 * send it. Raised before any request, from one of two sources:
 * <ul>
 * <li>what a request needs, checked against the server's own {@code $metadata}: the
 * message says what's missing and, when known, the schema version that added it, next to
 * the schema version the server reports;</li>
 * <li>the features a call uses, checked as
 * {@link io.skipcheck.tm1.client.version.Tm1SupportMode} says: a feature the server's
 * version refuses or rejects, by the support facts, or one its {@code $metadata} doesn't
 * declare. Then what's missing is the feature, such as {@code Patch User/Enabled}, and
 * the message gives the version, the reason and any replacement.</li>
 * </ul>
 */
public final class Tm1UnsupportedOperationException extends Tm1Exception {

	private static final long serialVersionUID = 1L;

	/**
	 * What's missing, as described in the message, such as {@code Cube.Reserve}, or the
	 * refused feature, such as {@code Patch User/Enabled}.
	 * @return the description
	 */
	@Getter
	private final String missing;

	/**
	 * Creates the exception.
	 * @param message the full message
	 * @param missing what's missing, such as {@code Cube.Reserve}
	 */
	public Tm1UnsupportedOperationException(String message, String missing) {
		super(message, null, null, null);
		this.missing = missing;
	}

	/** False: the server won't gain the operation by trying again. */
	@Override
	public boolean isRetryable() {
		return false;
	}

	/** False: nothing was sent. */
	@Override
	public boolean mayHaveApplied() {
		return false;
	}

}
