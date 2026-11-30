// SPDX-License-Identifier: Apache-2.0

package io.skipcheck.tm1.client.version;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;

import org.junit.jupiter.api.Test;

class Tm1SupportModeTest {

	private static final Tm1Version V12 = Tm1Version.parse("12.6.7");

	private static final Tm1Version V13 = Tm1Version.parse("13.0");

	@Test
	void warnsAboutWhatIsLostAndRefusesWhatWouldFail() {
		assertThat(outcomes(fact("EntitySet Threads", Tm1SupportStatus.INERT), V12, null))
			.containsExactly(Tm1SupportOutcome.WARN, Tm1SupportOutcome.REFUSE, Tm1SupportOutcome.SEND);
		assertThat(outcomes(fact("Patch Cube/Rules", Tm1SupportStatus.IGNORED), V12, null))
			.containsExactly(Tm1SupportOutcome.WARN, Tm1SupportOutcome.REFUSE, Tm1SupportOutcome.SEND);
		assertThat(outcomes(fact("Patch User/Enabled", Tm1SupportStatus.REJECTED), V12, null))
			.containsExactly(Tm1SupportOutcome.REFUSE, Tm1SupportOutcome.REFUSE, Tm1SupportOutcome.SEND);
		assertThat(outcomes(fact("Action Cube/Unload", Tm1SupportStatus.UNSUPPORTED), V12, null))
			.containsExactly(Tm1SupportOutcome.REFUSE, Tm1SupportOutcome.REFUSE, Tm1SupportOutcome.SEND);
	}

	@Test
	void onlyWarnsOfARefusalNotSeenOnTheVersion() {
		assertThat(outcomes(fact("Patch User/Enabled", Tm1SupportStatus.REJECTED), V13, null))
			.containsExactly(Tm1SupportOutcome.WARN, Tm1SupportOutcome.REFUSE, Tm1SupportOutcome.SEND);
	}

	@Test
	void refusesWhatTheMetadataLacksInEveryMode() {
		Tm1Support missing = new Tm1Support("EntitySet Jobs", Tm1SupportStatus.UNSUPPORTED, null, true);
		for (Tm1SupportMode mode : Tm1SupportMode.values()) {
			assertThat(mode.outcome(missing, null)).as(mode.name()).isEqualTo(Tm1SupportOutcome.REFUSE);
		}
	}

	@Test
	void sendsWhatIsSupportedOrPartialInEveryMode() {
		Tm1Support supported = Tm1Support.of("EntitySet Cubes", V12, List.of());
		assertThat(outcomes(supported, null)).containsOnly(Tm1SupportOutcome.SEND);
		assertThat(outcomes(fact("ActionImport ExecuteMDXStatement", Tm1SupportStatus.PARTIAL), V12, null))
			.containsOnly(Tm1SupportOutcome.SEND);
	}

	@Test
	void holdsAConditionalFeatureByItsSetting() {
		Tm1SupportFact conditional = new Tm1SupportFact("EntitySet TransactionLogEntries", Tm1SupportStatus.CONDITIONAL,
				Tm1Version.parse("12.0"), null, List.of(V12), "Needs the setting.", null,
				"Administration/LegacyTransactionLog");
		Tm1Support support = Tm1Support.of(conditional.feature(), V12, List.of(conditional));
		assertThat(outcomes(support, true)).containsOnly(Tm1SupportOutcome.SEND);
		assertThat(outcomes(support, false)).containsExactly(Tm1SupportOutcome.WARN, Tm1SupportOutcome.REFUSE,
				Tm1SupportOutcome.SEND);
		// A setting that can't be read is never a refusal
		assertThat(outcomes(support, null)).containsExactly(Tm1SupportOutcome.WARN, Tm1SupportOutcome.WARN,
				Tm1SupportOutcome.SEND);
	}

	private static List<Tm1SupportOutcome> outcomes(Tm1SupportFact fact, Tm1Version version, Boolean setting) {
		return outcomes(Tm1Support.of(fact.feature(), version, List.of(fact)), setting);
	}

	private static List<Tm1SupportOutcome> outcomes(Tm1Support support, Boolean setting) {
		return List.of(Tm1SupportMode.WARN.outcome(support, setting), Tm1SupportMode.STRICT.outcome(support, setting),
				Tm1SupportMode.OFF.outcome(support, setting));
	}

	private static Tm1SupportFact fact(String feature, Tm1SupportStatus status) {
		return new Tm1SupportFact(feature, status, Tm1Version.parse("12.0"), null, List.of(V12), "Because.", null,
				null);
	}

}
