// SPDX-License-Identifier: Apache-2.0

package io.skipcheck.tm1.client.version;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.List;

import org.junit.jupiter.api.Test;

import io.skipcheck.tm1.client.model.Tm1SupportFacts;

/**
 * {@link Tm1Support}'s own rules. What it answers for each version is in
 * {@code spec/conformance/support.json}, which every client evaluates
 * ({@code SupportConformanceTest}).
 */
class Tm1SupportTest {

	private static final Tm1SupportFact THREADS = new Tm1SupportFact("EntitySet Threads", Tm1SupportStatus.INERT,
			Tm1Version.parse("12.0"), null, List.of(Tm1Version.parse("12.6.7")), "r", "EntitySet Jobs", null);

	@Test
	void refusesAFactForAnotherFeatureOrASupportedAnswerWithAFact() {
		assertThatThrownBy(() -> new Tm1Support("EntitySet Jobs", Tm1SupportStatus.INERT, THREADS, true))
			.isInstanceOf(IllegalArgumentException.class);
		assertThatThrownBy(() -> new Tm1Support("EntitySet Threads", Tm1SupportStatus.SUPPORTED, THREADS, false))
			.isInstanceOf(IllegalArgumentException.class);
	}

	@Test
	void refusesWhatIsntAFeature() {
		for (String notOne : List.of("", "Threads", "EntitySet", "EntitySet Threads extra", "Action Unload",
				"Patch User", "Delete User/Name", "entityset Threads")) {
			assertThatThrownBy(() -> Tm1Support.of(notOne, Tm1Version.parse("12.6.7"), List.of())).as(notOne)
				.isInstanceOf(IllegalArgumentException.class);
		}
	}

	@Test
	void theGeneratedFactsAreAllFeatures() {
		for (Tm1SupportFact fact : Tm1SupportFacts.ALL) {
			assertThat(Tm1Support.of(fact.feature(), null, Tm1SupportFacts.ALL).status()).as(fact.feature())
				.isEqualTo(Tm1SupportStatus.SUPPORTED);
		}
	}

	@Test
	void comparesByValue() {
		assertThat(Tm1Support.of("EntitySet Threads", Tm1Version.parse("12.6.7"), List.of(THREADS)))
			.isEqualTo(new Tm1Support("EntitySet Threads", Tm1SupportStatus.INERT, THREADS, true));
	}

}
