// SPDX-License-Identifier: Apache-2.0

package io.skipcheck.tm1.client.version;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;

import org.junit.jupiter.api.Test;

import io.skipcheck.tm1.client.error.Tm1UnsupportedOperationException;

class Tm1SupportWarningTest {

	private static final Tm1SupportFact THREADS = new Tm1SupportFact("EntitySet Threads", Tm1SupportStatus.INERT,
			Tm1Version.parse("12.0"), null, List.of(Tm1Version.parse("12.6.7")), "TM1 12 lists running work as jobs.",
			"EntitySet Jobs", null);

	@Test
	void carriesTheFactsReasonReplacementAndCertification() {
		Tm1Version version = Tm1Version.parse("12.6.7");
		Tm1SupportWarning warning = Tm1SupportWarning.of(Tm1Support.of("EntitySet Threads", version, List.of(THREADS)),
				version);
		assertThat(warning).isEqualTo(new Tm1SupportWarning("EntitySet Threads", Tm1SupportStatus.INERT, version,
				"TM1 12 lists running work as jobs.", "EntitySet Jobs", null, true));
		assertThat(warning.message()).isEqualTo(
				"EntitySet Threads answers with nothing on TM1 12.6.7: TM1 12 lists running work as jobs. Use EntitySet Jobs instead.");
	}

	@Test
	void saysWhenItWasntSeenOnTheVersion() {
		Tm1Version version = Tm1Version.parse("13.0");
		Tm1SupportWarning warning = Tm1SupportWarning.of(Tm1Support.of("EntitySet Threads", version, List.of(THREADS)),
				version);
		assertThat(warning.certified()).isFalse();
		assertThat(warning.message()).isEqualTo(
				"EntitySet Threads answers with nothing on TM1 13.0 (seen on other versions, not this one): TM1 12 lists running work as jobs. Use EntitySet Jobs instead.");
	}

	@Test
	void refusesWithTheFeatureAsWhatIsMissing() {
		Tm1SupportFact enabled = new Tm1SupportFact("Patch User/Enabled", Tm1SupportStatus.REJECTED,
				Tm1Version.parse("12.0"), null, List.of(Tm1Version.parse("12.6.7")), "TM1 12 refuses it as deprecated.",
				null, null);
		Tm1UnsupportedOperationException refusal = Tm1SupportWarning
			.of(Tm1Support.of("Patch User/Enabled", Tm1Version.parse("12.6.7"), List.of(enabled)),
					Tm1Version.parse("12.6.7"))
			.refusal();
		assertThat(refusal.missing()).isEqualTo("Patch User/Enabled");
		assertThat(refusal.getMessage())
			.isEqualTo("Patch User/Enabled fails the request on TM1 12.6.7: TM1 12 refuses it as deprecated.");
		assertThat(refusal.mayHaveApplied()).isFalse();
	}

	@Test
	void namesTheSettingAConditionalFeatureDependsOn() {
		Tm1SupportFact log = new Tm1SupportFact("EntitySet TransactionLogEntries", Tm1SupportStatus.CONDITIONAL,
				Tm1Version.parse("12.0"), null, List.of(Tm1Version.parse("12.6.7")), "Needs the setting.", null,
				"Administration/LegacyTransactionLog");
		Tm1SupportWarning warning = Tm1SupportWarning
			.of(Tm1Support.of(log.feature(), Tm1Version.parse("12.6.7"), List.of(log)), Tm1Version.parse("12.6.7"));
		assertThat(warning.condition()).isEqualTo("Administration/LegacyTransactionLog");
		assertThat(warning.message()).isEqualTo(
				"EntitySet TransactionLogEntries depends on the setting ActiveConfiguration/Administration/LegacyTransactionLog on TM1 12.6.7: Needs the setting.");
	}

}
