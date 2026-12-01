// SPDX-License-Identifier: Apache-2.0

package io.skipcheck.tm1.client.session;

import java.util.Objects;
import java.util.function.Consumer;

import org.jspecify.annotations.Nullable;

import io.skipcheck.tm1.client.version.Tm1SupportMode;
import io.skipcheck.tm1.client.version.Tm1SupportWarning;

/**
 * How a view of a session holds calls to what its server's version does: the mode, and
 * who hears the warnings beyond the log.
 *
 * @param mode the mode
 * @param listener the caller's listener, or {@code null} for the log alone
 */
record SupportPolicy(Tm1SupportMode mode, @Nullable Consumer<Tm1SupportWarning> listener) {

	/** {@link Tm1SupportMode#WARN}, heard by the log alone. */
	static final SupportPolicy DEFAULT = new SupportPolicy(Tm1SupportMode.WARN, null);

	SupportPolicy {
		Objects.requireNonNull(mode, "mode");
	}

	SupportPolicy withMode(Tm1SupportMode mode) {
		return new SupportPolicy(mode, listener);
	}

	SupportPolicy withListener(Consumer<Tm1SupportWarning> listener) {
		return new SupportPolicy(mode, Objects.requireNonNull(listener, "listener"));
	}

}
