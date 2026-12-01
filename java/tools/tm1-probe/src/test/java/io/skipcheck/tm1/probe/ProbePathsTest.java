// SPDX-License-Identifier: Apache-2.0

package io.skipcheck.tm1.probe;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.Map;

import org.junit.jupiter.api.Test;

import io.skipcheck.tm1.csdl.CsdlDocument;
import io.skipcheck.tm1.csdl.CsdlParser;

class ProbePathsTest {

	private static final String METADATA = """
			<edmx:Edmx xmlns:edmx="http://docs.oasis-open.org/odata/ns/edmx" Version="4.0">
			 <edmx:DataServices>
			  <Schema xmlns="http://docs.oasis-open.org/odata/ns/edm" Namespace="ibm.tm1.api.v1" Alias="tm1">
			   <EntityType Name="Cube"><Key><PropertyRef Name="Name"/></Key>
			    <Property Name="Name" Type="Edm.String" Nullable="false"/>
			    <NavigationProperty Name="Views" Type="Collection(tm1.View)" ContainsTarget="true"/>
			   </EntityType>
			   <EntityType Name="View"><Key><PropertyRef Name="Name"/></Key>
			    <Property Name="Name" Type="Edm.String" Nullable="false"/>
			   </EntityType>
			   <EntityType Name="Hidden"><Key><PropertyRef Name="ID"/></Key>
			    <Property Name="ID" Type="Edm.String" Nullable="false"/>
			   </EntityType>
			   <EntityContainer Name="API">
			    <EntitySet Name="Cubes" EntityType="tm1.Cube"/>
			   </EntityContainer>
			  </Schema>
			 </edmx:DataServices>
			</edmx:Edmx>""";

	/** A server with a control cube and a fixture cube; views don't check names. */
	private static FakeTm1.Reply serve(String target) {
		return switch (target) {
			case "Cubes?$top=100" -> FakeTm1.Reply.ok("""
					{"value": [{"Name": "}Control"}, {"Name": "Other"}, {"Name": "SkipcheckProbeCube"}]}""");
			case "Cubes?$top=1&$select=Name" -> FakeTm1.Reply.ok("{}");
			case "Cubes('SkipcheckProbeCube')/Views?$top=100" -> FakeTm1.Reply.ok("""
					{"value": [{"@odata.id": "Cubes('SkipcheckProbeCube')/Views('v')", "Name": "v"}]}""");
			default -> target.startsWith("Cubes('SkipcheckProbeCube')/Views") && target.contains("$select=")
					? FakeTm1.Reply.ok("{}") : FakeTm1.Reply.refused();
		};
	}

	private static final String SUBTYPES = """
			<edmx:Edmx xmlns:edmx="http://docs.oasis-open.org/odata/ns/edmx" Version="4.0">
			 <edmx:DataServices>
			  <Schema xmlns="http://docs.oasis-open.org/odata/ns/edm" Namespace="ibm.tm1.api.v1" Alias="tm1">
			   <EntityType Name="Entry"><Key><PropertyRef Name="ID"/></Key>
			    <Property Name="ID" Type="Edm.String" Nullable="false"/>
			   </EntityType>
			   <EntityType Name="Link" BaseType="tm1.Entry">
			    <Property Name="URL" Type="Edm.String"/>
			    <NavigationProperty Name="Owner" Type="tm1.Owner"/>
			   </EntityType>
			   <EntityType Name="Owner"><Key><PropertyRef Name="Name"/></Key>
			    <Property Name="Name" Type="Edm.String" Nullable="false"/>
			   </EntityType>
			   <EntityType Name="Log"><Key><PropertyRef Name="ID"/></Key>
			    <Property Name="ID" Type="Edm.Int64" Nullable="false"/>
			    <NavigationProperty Name="Details" Type="Collection(tm1.Detail)"/>
			    <NavigationProperty Name="Rows" Type="Collection(tm1.Row)"/>
			   </EntityType>
			   <EntityType Name="Detail"><Key><PropertyRef Name="ID"/></Key>
			    <Property Name="ID" Type="Edm.Int64" Nullable="false"/>
			   </EntityType>
			   <EntityType Name="Row" OpenType="true"><Key><PropertyRef Name="Ordinal"/></Key>
			    <Property Name="Ordinal" Type="Edm.Int64" Nullable="false"/>
			   </EntityType>
			   <EntityContainer Name="API">
			    <EntitySet Name="Contents" EntityType="tm1.Entry"/>
			    <EntitySet Name="Owners" EntityType="tm1.Owner"/>
			    <EntitySet Name="Logs" EntityType="tm1.Log"/>
			   </EntityContainer>
			  </Schema>
			 </edmx:DataServices>
			</edmx:Edmx>""";

	/**
	 * Contents lists a link, which the walk only sees as an entry; a link's own path is
	 * checked against the link. Owners holds one owner. A log can't be addressed (501),
	 * so its details are only read in a $expand from Logs; its rows take any name.
	 */
	private static FakeTm1.Reply subtypes(String target) {
		return switch (target) {
			case "Contents?$top=100" -> FakeTm1.Reply.ok("""
					{"value": [{"@odata.type": "#ibm.tm1.api.v1.Link", "ID": "l.extr"}]}""");
			case "Contents?$top=1&$select=ID", "Contents('l.extr')", "Contents('l.extr')?$select=ID",
					"Owners?$top=1&$select=Name", "Owners('SkipcheckProbeOwner')",
					"Contents('l.extr')/Owner?$select=Name", "Logs?$top=1&$select=ID",
					"Logs?$top=1&$select=ID&$expand=Details($select=ID)",
					"Logs?$top=1&$select=ID&$expand=Rows($select=Ordinal)",
					"Logs?$top=1&$select=ID&$expand=Rows($select=" + PropertyNameOracle.NO_SUCH_PROPERTY + ")" ->
				FakeTm1.Reply.ok("{}");
			case "Owners?$top=100" -> FakeTm1.Reply.ok("""
					{"value": [{"Name": "SkipcheckProbeOwner"}]}""");
			case "Logs?$top=100" -> FakeTm1.Reply.ok("""
					{"value": [{"ID": 7}]}""");
			case "Logs(7)/Details?$top=1&$select=ID", "Logs(7)/Details?$top=100" ->
				new FakeTm1.Reply(501, ProbeClient.JSON.readTree("{\"error\": {\"code\": \"278\"}}"));
			default -> FakeTm1.Reply.refused();
		};
	}

	@Test
	void walksOnFromASubtypesEntityOnceTheWalkIsDone() throws Exception {
		CsdlDocument metadata = CsdlParser.parse(SUBTYPES);
		try (FakeTm1 tm1 = new FakeTm1(ProbePathsTest::subtypes)) {
			ProbeClient client = new ProbeClient(tm1.url(), "Basic x");
			Map<String, ProbePaths.Reach> reach = new ProbePaths(metadata, client, new PropertyNameOracle(client, 1),
					"SkipcheckProbe")
				.find(Map.of(), Map.of("ibm.tm1.api.v1.Link", "Contents('l.extr')"));
			// Checked at its own entity, where TM1 checks names against the link
			assertThat(reach.get("Link")).isEqualTo(new ProbePaths.Reach("Contents('l.extr')", "Contents('l.extr')"));
			assertThat(reach.get("Entry")).isEqualTo(new ProbePaths.Reach("Contents?$top=1", "Contents('l.extr')"));
			// The walk found the owner first: the link's navigation to one doesn't change
			// that
			assertThat(reach.get("Owner"))
				.isEqualTo(new ProbePaths.Reach("Owners?$top=1", "Owners('SkipcheckProbeOwner')"));
		}
	}

	@Test
	void readsANavigationsNamesInAnExpandWhereItsPathAnswersNothing() throws Exception {
		CsdlDocument metadata = CsdlParser.parse(SUBTYPES);
		try (FakeTm1 tm1 = new FakeTm1(ProbePathsTest::subtypes)) {
			ProbeClient client = new ProbeClient(tm1.url(), "Basic x");
			Map<String, ProbePaths.Reach> reach = new ProbePaths(metadata, client, new PropertyNameOracle(client, 1),
					"SkipcheckProbe")
				.find(Map.of());
			assertThat(reach.get("Detail")).isEqualTo(new ProbePaths.Reach(
					"Logs?$top=1&$select=ID&$expand=Details($select=" + PropertyNameOracle.NAME + ")", null));
			// Answered, but any name goes: unverifiable, not unreached
			assertThat(reach.get("Row")).isEqualTo(new ProbePaths.Reach(null, null, true));
			// Without a link's entity, nothing leads to it
			assertThat(reach.get("Link")).isEqualTo(new ProbePaths.Reach(null, null));
		}
	}

	@Test
	void walksFromTheEntitySetsThroughTheFixtures() throws Exception {
		CsdlDocument metadata = CsdlParser.parse(METADATA);
		try (FakeTm1 tm1 = new FakeTm1(ProbePathsTest::serve)) {
			ProbeClient client = new ProbeClient(tm1.url(), "Basic x");
			Map<String, ProbePaths.Reach> reach = new ProbePaths(metadata, client, new PropertyNameOracle(client, 1),
					"SkipcheckProbe")
				.find(Map.of());
			assertThat(reach).containsOnlyKeys("Cube", "Hidden", "View");
			assertThat(reach.get("Cube"))
				.isEqualTo(new ProbePaths.Reach("Cubes?$top=1", "Cubes('SkipcheckProbeCube')"));
			// Found, but TM1 accepts any name there
			assertThat(reach.get("View"))
				.isEqualTo(new ProbePaths.Reach(null, "Cubes('SkipcheckProbeCube')/Views('v')"));
			assertThat(reach.get("Hidden")).isEqualTo(new ProbePaths.Reach(null, null));
		}
	}

}
