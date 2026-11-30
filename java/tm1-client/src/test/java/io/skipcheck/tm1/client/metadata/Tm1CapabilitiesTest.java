// SPDX-License-Identifier: Apache-2.0

package io.skipcheck.tm1.client.metadata;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;

import io.skipcheck.tm1.client.model.Tm1SupportFacts;
import io.skipcheck.tm1.client.version.Tm1Capabilities;
import io.skipcheck.tm1.client.version.Tm1Capability;
import io.skipcheck.tm1.client.version.Tm1Support;
import io.skipcheck.tm1.client.version.Tm1SupportFact;
import io.skipcheck.tm1.client.version.Tm1SupportStatus;
import io.skipcheck.tm1.client.version.Tm1Version;
import io.skipcheck.tm1.csdl.CsdlDocument;

/**
 * Capability checks against the committed snapshot, and against approximate older schemas
 * made from it: the way to test version handling with one TM1 version.
 */
class Tm1CapabilitiesTest {

	private static final Tm1Capability RESERVE = Tm1Capability.boundOperation("tm1.Cube", "tm1.Reserve")
		.since("11.8.34");

	private final Tm1Capabilities current = Tm1Capabilities.of(MetadataSnapshot.load("11.8.35"),
			Tm1Version.parse("11.8.03500.6"));

	private final Tm1Capabilities older = Tm1Capabilities
		.of(ApproximateSchemas.asOf(MetadataSnapshot.load("11.8.35"), "11.8.20"), null);

	@Test
	void findsEachKindOfElement() {
		assertThat(current.supports(Tm1Capability.entitySet("Cubes"))).isTrue();
		assertThat(current.supports(Tm1Capability.entitySet("Bananas"))).isFalse();
		assertThat(current.supports(Tm1Capability.singleton("ActiveSession"))).isTrue();
		assertThat(current.supports(Tm1Capability.singleton("Cubes"))).as("an entity set isn't a singleton").isFalse();
		assertThat(current.supports(Tm1Capability.unboundOperation("ExecuteMDX"))).isTrue();
		assertThat(current.supports(Tm1Capability.unboundOperation("ControlCubes"))).as("a function import").isTrue();
		assertThat(current.supports(RESERVE)).isTrue();
		assertThat(current.supports(Tm1Capability.boundOperation("ibm.tm1.api.v1.Cube", "ibm.tm1.api.v1.Reserve")))
			.as("by namespace rather than alias")
			.isTrue();
		assertThat(current.supports(Tm1Capability.boundOperation("tm1.Dimension", "tm1.CheckRules")))
			.as("bound elsewhere")
			.isFalse();
		assertThat(current.supports(Tm1Capability.property("tm1.Cube", "Rules"))).isTrue();
		assertThat(current.supports(Tm1Capability.property("tm1.Cube", "Views"))).as("a navigation property").isTrue();
		assertThat(current.supports(Tm1Capability.property("tm1.Cube", "Colour"))).isFalse();
	}

	@Test
	void findsOperationsAndPropertiesOfBaseTypes() {
		assertThat(current.supports(Tm1Capability.boundOperation("tm1.Folder", "tm1.Copy")))
			.as("Entry.Copy on a Folder")
			.isTrue();
		assertThat(current.supports(Tm1Capability.property("tm1.NativeView", "Name"))).as("View.Name on a NativeView")
			.isTrue();
	}

	@Test
	void reportsWhatAnOlderServerLacksComparingSchemaVersions() {
		assertThat(older.schemaVersion()).hasValue("11.8.20");
		assertThat(older.supports(RESERVE)).isFalse();
		assertThat(older.supports(Tm1Capability.entitySet("Cubes"))).isTrue();

		assertThat(older.check(RESERVE, "http://tm1:8010/api/v1/")).hasValueSatisfying(e -> {
			assertThat(e.missing()).isEqualTo("Cube.Reserve");
			assertThat(e.getMessage())
				.isEqualTo("Cube.Reserve isn't defined by the TM1 server at http://tm1:8010/api/v1/: "
						+ "it was added in schema 11.8.34, and the server reports schema 11.8.20");
			assertThat(e.mayHaveApplied()).isFalse();
		});
		assertThat(current.check(RESERVE, "x")).isEmpty();
	}

	@Test
	void saysWhatItKnowsWhenTheAddedVersionIsntRecorded() {
		assertThat(current.check(Tm1Capability.entitySet("Bananas"), "http://tm1:8010/api/v1/")).hasValueSatisfying(
				e -> assertThat(e.getMessage()).isEqualTo("entity set Bananas isn't defined by the TM1 server at "
						+ "http://tm1:8010/api/v1/ (the server reports schema 11.8.35, product version 11.8.03500.6)"));
	}

	@Test
	void answersWhatTheServerDoesWithAFeature() {
		Tm1Capabilities v12 = Tm1Capabilities.of(MetadataSnapshot.load("12.6.0"), Tm1Version.parse("12.6.7"),
				Tm1SupportFacts.ALL);
		assertThat(v12.status("EntitySet Threads").status()).isEqualTo(Tm1SupportStatus.INERT);
		assertThat(v12.status("EntitySet Threads").certified()).isTrue();
		assertThat(v12.status("EntitySet Cubes").status()).isEqualTo(Tm1SupportStatus.SUPPORTED);
		assertThat(v12.status("EntitySet Bananas").status()).isEqualTo(Tm1SupportStatus.UNSUPPORTED);
		assertThat(v12.facts()).isEqualTo(Tm1SupportFacts.ALL);
		assertThat(current.status("EntitySet Threads").status()).as("without facts")
			.isEqualTo(Tm1SupportStatus.SUPPORTED);
		assertThat(current.facts()).isEmpty();
	}

	@Test
	void answersEveryEndpointItsMetadataDefinesAsSupported() {
		for (String schema : MetadataSnapshot.MODEL_VERSIONS) {
			CsdlDocument doc = MetadataSnapshot.load(schema);
			Tm1Capabilities capabilities = Tm1Capabilities.of(doc, null);
			for (String endpoint : Endpoints.of(doc)) {
				assertThat(capabilities.status(endpoint).status()).as(schema + ": " + endpoint)
					.isEqualTo(Tm1SupportStatus.SUPPORTED);
			}
		}
	}

	@Test
	void answersEveryGeneratedFactOnAVersionItWasObservedOn() {
		for (Tm1SupportFact fact : Tm1SupportFacts.ALL) {
			for (Tm1Version version : fact.observed()) {
				String schema = version.isBefore(Tm1Version.parse("12")) ? "11.8.35" : "12.6.0";
				Tm1Support support = Tm1Capabilities.of(MetadataSnapshot.load(schema), version, Tm1SupportFacts.ALL)
					.status(fact.feature());
				assertThat(support).as(fact.feature() + " on " + version)
					.isEqualTo(new Tm1Support(fact.feature(), fact.status(), fact, true));
			}
		}
	}

	@Test
	void checksReferencedSchemaNamespaces() {
		Tm1Capabilities v12 = Tm1Capabilities.of(MetadataSnapshot.load("12.6.0"), Tm1Version.parse("12.6.7"));
		Tm1Capability mpu = Tm1Capability.reference("ibm.odata.mpu.v1");
		assertThat(current.supports(mpu)).isFalse();
		assertThat(v12.supports(mpu)).isTrue();
		assertThat(v12.supports(Tm1Capability.reference("ibm.tm1.api.v1"))).isTrue();
		assertThat(current.check(mpu, "http://tm1:8010/api/v1/")).hasValueSatisfying(e -> {
			assertThat(e.missing()).isEqualTo("reference ibm.odata.mpu.v1");
			assertThat(e.getMessage()).contains("reference ibm.odata.mpu.v1 isn't defined by the TM1 server");
		});
	}

}
