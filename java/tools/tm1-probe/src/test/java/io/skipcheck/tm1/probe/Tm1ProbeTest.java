// SPDX-License-Identifier: Apache-2.0

package io.skipcheck.tm1.probe;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.NavigableMap;
import java.util.Set;
import java.util.TreeMap;

import org.junit.jupiter.api.Test;

import io.skipcheck.tm1.csdl.CsdlDocument;
import io.skipcheck.tm1.csdl.CsdlParser;
import tools.jackson.databind.node.ObjectNode;

class Tm1ProbeTest {

	private static final String METADATA = """
			<edmx:Edmx xmlns:edmx="http://docs.oasis-open.org/odata/ns/edmx" Version="4.0">
			 <edmx:DataServices>
			  <Schema xmlns="http://docs.oasis-open.org/odata/ns/edm" Namespace="ibm.tm1.api.v1" Alias="tm1">
			   <ComplexType Name="Caption"><Property Name="Text" Type="Edm.String"/></ComplexType>
			   <EntityType Name="Dimension"><Key><PropertyRef Name="Name"/></Key>
			    <Property Name="Name" Type="Edm.String" Nullable="false"/>
			   </EntityType>
			   <EntityType Name="Subset"><Key><PropertyRef Name="Name"/></Key>
			    <Property Name="Name" Type="Edm.String" Nullable="false"/>
			   </EntityType>
			   <EntityType Name="Cube"><Key><PropertyRef Name="Name"/></Key>
			    <Property Name="Name" Type="Edm.String" Nullable="false"/>
			   </EntityType>
			   <EntityContainer Name="API"><EntitySet Name="Cubes" EntityType="tm1.Cube"/></EntityContainer>
			  </Schema>
			 </edmx:DataServices>
			</edmx:Edmx>""";

	private static FakeTm1.Reply notAProperty(String type) {
		ObjectNode body = ProbeClient.JSON.createObjectNode();
		body.putObject("error")
			.put("code", "278")
			.put("message", "\"" + Tm1Probe.NO_SUCH_PROPERTY + "\" is not a valid property of type \"" + type + "\".");
		return new FakeTm1.Reply(400, body);
	}

	/**
	 * A cube as TM1 11 has it: Measures is a single-valued navigation that holds nothing
	 * (204), Kept a collection TM1 sends no link for and won't expand, Rules a string,
	 * Caption a complex value.
	 */
	private static FakeTm1.Reply cube(String target) {
		return switch (target) {
			case "Cubes('c')/Measures?$select=" + Tm1Probe.NO_SUCH_PROPERTY -> notAProperty("ibm.tm1.api.v1.Dimension");
			case "Cubes('c')/Measures?$select=Name&$top=1" -> new FakeTm1.Reply(204, null);
			case "Cubes('c')?$select=Measures&$expand=Measures($select=Name)" ->
				FakeTm1.Reply.ok("{\"Measures\": null}");
			case "Cubes('c')/Kept?$select=" + Tm1Probe.NO_SUCH_PROPERTY -> notAProperty("ibm.tm1.api.v1.Subset");
			case "Cubes('c')/Kept?$select=Name&$top=1" ->
				FakeTm1.Reply.ok("{\"@odata.context\": \"../$metadata#Cubes('c')/Kept(Name)\", \"value\": []}");
			case "Cubes('c')?$select=Kept&$expand=Kept($select=Name)" -> FakeTm1.Reply.ok("{\"Name\": \"c\"}");
			case "Cubes('c')/Rules?$select=" + Tm1Probe.NO_SUCH_PROPERTY -> notAProperty("Edm.String");
			// Named, but unreadable: TM1 names the type, then refuses the read
			case "Cubes('c')/Broken?$select=" + Tm1Probe.NO_SUCH_PROPERTY -> notAProperty("ibm.tm1.api.v1.Subset");
			case "Cubes('c')/Broken?$select=Name&$top=1" -> FakeTm1.Reply.refused();
			// A navigation by its link whose type TM1 12 won't name: its path isn't
			// resolved
			case "Cubes('c')/Unresolved?$select=" + Tm1Probe.NO_SUCH_PROPERTY -> new FakeTm1.Reply(404, ProbeClient.JSON
				.readTree("{\"error\": {\"code\": \"278\", \"message\": \"can not be resolved\"}}"));
			case "Cubes('c')/Down?$select=" + Tm1Probe.NO_SUCH_PROPERTY -> new FakeTm1.Reply(503, null);
			case "Cubes('c')/Caption?$select=" + Tm1Probe.NO_SUCH_PROPERTY -> FakeTm1.Reply.ok("{}");
			default -> new FakeTm1.Reply(404, null);
		};
	}

	@Test
	void followsAnUndeclaredNavigationForTheTypeItLeadsTo() throws Exception {
		CsdlDocument metadata = CsdlParser.parse(METADATA);
		Map<String, String> kinds = new TreeMap<>(Map.of("Measures", "navigation", "Kept", "unread", "Rules", "unread",
				"Caption", "unread", "Broken", "unread", "Unresolved", "navigation"));
		Map<String, ProbeReport.Navigation> targets;
		List<String> log = new ArrayList<>();
		try (FakeTm1 tm1 = new FakeTm1(Tm1ProbeTest::cube)) {
			ProbeClient client = new ProbeClient(tm1.url(), "Basic x");
			targets = Tm1Probe.targets(client, metadata, "Cubes('c')", kinds, log::add);
			assertThat(Tm1Probe.targets(client, metadata, null, kinds, log::add)).isEmpty();
		}
		// Found from the type TM1 names, though the navigation holds nothing
		assertThat(targets).containsEntry("Measures", new ProbeReport.Navigation("Dimension", false, true));
		// Sent without a navigation link, so read as unread: a collection, not expanded
		assertThat(targets).containsEntry("Kept", new ProbeReport.Navigation("Subset", true, false));
		// A string, a complex value TM1 doesn't check names in, and what can't be read
		// aren't followed
		assertThat(targets).containsOnlyKeys("Measures", "Kept");
		// What TM1 named a type for, or linked, but couldn't be followed is logged; an
		// unread name TM1 named nothing for isn't
		assertThat(log).hasSize(2)
			.anySatisfy(
					l -> assertThat(l).contains("Cubes('c')/Broken").contains("ibm.tm1.api.v1.Subset").contains("400"))
			.anySatisfy(l -> assertThat(l).contains("Cubes('c')/Unresolved").contains("can not be resolved"));
	}

	private static final String SUBTYPES = """
			<edmx:Edmx xmlns:edmx="http://docs.oasis-open.org/odata/ns/edmx" Version="4.0">
			 <edmx:DataServices>
			  <Schema xmlns="http://docs.oasis-open.org/odata/ns/edm" Namespace="ibm.tm1.api.v1" Alias="tm1">
			   <EntityType Name="Entry"><Key><PropertyRef Name="ID"/></Key>
			    <Property Name="ID" Type="Edm.String" Nullable="false"/>
			   </EntityType>
			   <EntityType Name="Link" BaseType="tm1.Entry"><Property Name="URL" Type="Edm.String"/></EntityType>
			   <EntityType Name="Document" BaseType="tm1.Entry"/>
			   <EntityType Name="Cube"><Key><PropertyRef Name="Name"/></Key>
			    <Property Name="Name" Type="Edm.String" Nullable="false"/>
			   </EntityType>
			   <EntityContainer Name="API"><EntitySet Name="Contents" EntityType="tm1.Entry"/></EntityContainer>
			  </Schema>
			 </edmx:DataServices>
			</edmx:Edmx>""";

	@Test
	void listsEachSubtypeWithItsBaseAndWhetherItWasChecked() {
		Tm1Probe probe = new Tm1Probe(List.of(new ProbeClient("http://127.0.0.1:1/api/v1/", "Basic x")),
				CsdlParser.parse(SUBTYPES), 1, l -> {
				});
		assertThat(probe.subtypes(Set.of("Entry", "Link"))).containsExactly(
				Map.entry("Document", new ProbeReport.Subtype("Entry", false)),
				Map.entry("Link", new ProbeReport.Subtype("Entry", true)));
	}

	@Test
	void leavesASubtypeOnlyTheUndeclaredNamesItsBaseDoesntHave() {
		Tm1Probe probe = new Tm1Probe(List.of(new ProbeClient("http://127.0.0.1:1/api/v1/", "Basic x")),
				CsdlParser.parse(SUBTYPES), 1, l -> {
				});
		Map<String, NavigableMap<String, String>> undeclared = new TreeMap<>();
		undeclared.put("Entry", new TreeMap<>(Map.of("Attributes", "object", "Owner", "navigation")));
		undeclared.put("Link",
				new TreeMap<>(Map.of("Attributes", "object", "Owner", "navigation", "Target", "string")));
		undeclared.put("Document", new TreeMap<>(Map.of("Attributes", "object")));
		undeclared.put("Cube", new TreeMap<>(Map.of("Attributes", "object")));
		ProbeReport.Navigation owner = new ProbeReport.Navigation("Cube", false, true);
		Map<String, NavigableMap<String, ProbeReport.Navigation>> navigations = new TreeMap<>();
		navigations.put("Entry", new TreeMap<>(Map.of("Owner", owner)));
		navigations.put("Link", new TreeMap<>(Map.of("Owner", owner)));
		probe.inherited(undeclared, navigations);
		assertThat(undeclared).containsOnlyKeys("Entry", "Link", "Cube");
		assertThat(undeclared.get("Link")).containsOnlyKeys("Target");
		assertThat(undeclared.get("Entry")).containsOnlyKeys("Attributes", "Owner");
		// Not a subtype: its own, though the same name
		assertThat(undeclared.get("Cube")).containsOnlyKeys("Attributes");
		assertThat(navigations).containsOnlyKeys("Entry");
	}

	@Test
	void failsOnAServerErrorRatherThanTakeItForNoNavigation() throws Exception {
		CsdlDocument metadata = CsdlParser.parse(METADATA);
		try (FakeTm1 tm1 = new FakeTm1(Tm1ProbeTest::cube)) {
			ProbeClient client = new ProbeClient(tm1.url(), "Basic x");
			assertThatThrownBy(() -> Tm1Probe.targets(client, metadata, "Cubes('c')", Map.of("Down", "unread"), l -> {
			})).isInstanceOf(IllegalStateException.class).hasMessageContaining("503");
		}
	}

}
