// SPDX-License-Identifier: Apache-2.0

package io.skipcheck.tm1.testcontainers;

import java.util.ArrayList;
import java.util.IdentityHashMap;
import java.util.List;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * What's left to do once a container stops: removing a network an engine made and left
 * under it, which Docker wouldn't remove while the container was on it. Each action is
 * kept once for its key (a network), however often it's asked for, and run once, at the
 * container's next stop, as Python's containers do.
 */
final class AfterStop {

	private static final Logger LOG = LoggerFactory.getLogger(AfterStop.class);

	// By identity: one action for a network, whatever the network's equals says
	private final IdentityHashMap<Object, Runnable> actions = new IdentityHashMap<>();

	synchronized void put(Object key, Runnable action) {
		actions.put(key, action);
	}

	/**
	 * Runs and forgets what was asked for. Whatever an action says, the container is
	 * stopped: a network Docker won't remove doesn't fail the stop.
	 */
	void run() {
		List<Runnable> pending;
		synchronized (this) {
			pending = new ArrayList<>(actions.values());
			actions.clear();
		}
		for (Runnable action : pending) {
			try {
				action.run();
			}
			catch (RuntimeException e) {
				LOG.debug("Couldn't clean up after a stopped container", e);
			}
		}
	}

}
