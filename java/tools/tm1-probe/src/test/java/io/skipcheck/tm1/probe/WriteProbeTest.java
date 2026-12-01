// SPDX-License-Identifier: Apache-2.0

package io.skipcheck.tm1.probe;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.Test;

import io.skipcheck.tm1.csdl.CsdlDocument;
import io.skipcheck.tm1.csdl.CsdlParser;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

class WriteProbeTest {

	private static final String METADATA = """
			<edmx:Edmx xmlns:edmx="http://docs.oasis-open.org/odata/ns/edmx" Version="4.0">
			 <edmx:DataServices>
			  <Schema xmlns="http://docs.oasis-open.org/odata/ns/edm" Namespace="ibm.tm1.api.v1" Alias="tm1">
			   <ComplexType Name="Item"><Property Name="Name" Type="Edm.String"/></ComplexType>
			   <EntityType Name="Thing"><Key><PropertyRef Name="Name"/></Key>
			    <Property Name="Name" Type="Edm.String" Nullable="false"/>
			    <Property Name="Kept" Type="Edm.String"/>
			    <Property Name="Dropped" Type="Edm.Boolean"/>
			    <Property Name="Refused" Type="Edm.Int32"/>
			    <Property Name="Derived" Type="Edm.String"/>
			    <Property Name="Normalised" Type="Edm.String"/>
			    <Property Name="Items" Type="Collection(tm1.Item)"/>
			    <Property Name="Hidden" Type="Edm.String"/>
			   </EntityType>
			   <EntityContainer Name="API"><EntitySet Name="Things" EntityType="tm1.Thing"/></EntityContainer>
			  </Schema>
			 </edmx:DataServices>
			</edmx:Edmx>""";

	private static final String CASES = """
			{"cases": [{"id": "Thing", "type": "Thing", "collection": "Things", "source": "Things('{p}Source')", "base": {}}],
			 "collections": [{"id": "Thing/Items", "collection": "Things",
			   "create": {"Name": "{name}", "Items": [{"Name": "a"}, {"Name": "b"}]},
			   "patch": {"Items": [{"Name": "c"}]}, "read": "Items", "key": "Name"}]}""";

	private static final Pattern ENTITY = Pattern.compile("Things\\('([^']*)'\\)(.*)");

	/**
	 * A server where Kept is applied, Dropped ignored, Refused refused, Derived made from
	 * the name, Normalised stored upper case, a PATCH of Name ignored, and a PATCH of
	 * Items replaces them.
	 */
	static final class Things implements FakeTm1.Handler {

		final Map<String, ObjectNode> things = new LinkedHashMap<>();

		Things() {
			things.put("PSource", (ObjectNode) ProbeClient.JSON.readTree(
					"""
							{"Name": "PSource", "Kept": "k", "Dropped": true, "Refused": 5, "Derived": "d", "Normalised": "n", "Items": []}"""));
		}

		@Override
		public FakeTm1.Reply handle(String method, String target, @Nullable JsonNode body) {
			if (method.equals("POST") && target.equals("Things")) {
				if (body == null || body.has("Refused")) {
					return FakeTm1.Reply.refused();
				}
				ObjectNode thing = ProbeClient.JSON.createObjectNode();
				String name = body.path("Name").asString();
				thing.put("Name", name);
				thing.put("Kept", body.path("Kept").asString(""));
				thing.put("Dropped", false);
				thing.put("Refused", 0);
				thing.put("Derived", "derived-" + name);
				thing.put("Normalised", body.path("Normalised").asString("").toUpperCase(Locale.ROOT));
				thing.set("Items", body.has("Items") ? body.get("Items") : ProbeClient.JSON.createArrayNode());
				things.put(name, thing);
				return new FakeTm1.Reply(201, thing);
			}
			Matcher m = ENTITY.matcher(target);
			if (!m.matches()) {
				return new FakeTm1.Reply(404, null);
			}
			ObjectNode thing = things.get(m.group(1));
			if (thing == null || m.group(2).startsWith("/")) {
				return new FakeTm1.Reply(404, null);
			}
			return switch (method) {
				case "GET" -> new FakeTm1.Reply(200, thing);
				case "DELETE" -> {
					things.remove(m.group(1));
					yield new FakeTm1.Reply(204, null);
				}
				case "PATCH" -> {
					if (body == null || body.has("Refused")) {
						yield FakeTm1.Reply.refused();
					}
					if (body.has("Kept")) {
						thing.set("Kept", body.get("Kept"));
					}
					if (body.has("Normalised")) {
						thing.put("Normalised", body.get("Normalised").asString().toUpperCase(Locale.ROOT));
					}
					if (body.has("Items")) {
						thing.set("Items", body.get("Items"));
					}
					yield new FakeTm1.Reply(200, thing);
				}
				default -> new FakeTm1.Reply(405, null);
			};
		}

	}

	private static WriteProbe.Result probe() throws Exception {
		return probe(new ArrayList<>());
	}

	private static WriteProbe.Result probe(List<String> log) throws Exception {
		CsdlDocument metadata = CsdlParser.parse(METADATA);
		try (FakeTm1 tm1 = new FakeTm1(new Things())) {
			ProbeClient client = new ProbeClient(tm1.url(), "Basic x");
			return new WriteProbe(client, metadata, Map.of(), ProbeClient.JSON.readTree(CASES), "P", log::add).run();
		}
	}

	private static final String USER_METADATA = """
			<edmx:Edmx xmlns:edmx="http://docs.oasis-open.org/odata/ns/edmx" Version="4.0">
			 <edmx:DataServices>
			  <Schema xmlns="http://docs.oasis-open.org/odata/ns/edm" Namespace="ibm.tm1.api.v1" Alias="tm1">
			   <EntityType Name="User"><Key><PropertyRef Name="Name"/></Key>
			    <Property Name="Name" Type="Edm.String" Nullable="false"/>
			    <Property Name="Password" Type="Edm.String"/>
			   </EntityType>
			   <EntityContainer Name="API"><EntitySet Name="Users" EntityType="tm1.User"/></EntityContainer>
			  </Schema>
			 </edmx:DataServices>
			</edmx:Edmx>""";

	private static final Pattern USER = Pattern.compile("Users\\('([^']*)'\\)");

	/**
	 * Users whose password is never read back, and who sign in ({@code ActiveUser}) with
	 * the one set: in a create, and in a PATCH unless {@code patchIgnored}.
	 */
	static final class Users implements FakeTm1.Handler {

		final Map<String, String> passwords = new LinkedHashMap<>();

		final boolean patchIgnored;

		Users(boolean patchIgnored) {
			this.patchIgnored = patchIgnored;
			passwords.put("PSource", "");
		}

		@Override
		public FakeTm1.Reply handle(String method, String target, @Nullable JsonNode body) {
			if (target.equals("ActiveUser")) {
				String auth = FakeTm1.AUTHORIZATION.get();
				for (Map.Entry<String, String> user : passwords.entrySet()) {
					String basic = "Basic " + Base64.getEncoder()
						.encodeToString((user.getKey() + ":" + user.getValue()).getBytes(StandardCharsets.UTF_8));
					if (basic.equals(auth)) {
						return FakeTm1.Reply.ok("{\"Name\": \"" + user.getKey() + "\"}");
					}
				}
				return new FakeTm1.Reply(401, null);
			}
			if (method.equals("POST") && target.equals("Users") && body != null) {
				passwords.put(body.path("Name").asString(), body.path("Password").asString(""));
				return FakeTm1.Reply.ok("{\"Name\": \"" + body.path("Name").asString() + "\"}");
			}
			Matcher m = USER.matcher(target.replaceAll("\\?.*", ""));
			if (!m.matches() || !passwords.containsKey(m.group(1))) {
				return new FakeTm1.Reply(404, null);
			}
			return switch (method) {
				case "GET" -> FakeTm1.Reply.ok("{\"Name\": \"" + m.group(1) + "\"}");
				case "DELETE" -> {
					passwords.remove(m.group(1));
					yield new FakeTm1.Reply(204, null);
				}
				case "PATCH" -> {
					if (!patchIgnored && body != null && body.has("Password")) {
						passwords.put(m.group(1), body.path("Password").asString());
					}
					yield new FakeTm1.Reply(204, null);
				}
				default -> new FakeTm1.Reply(405, null);
			};
		}

	}

	private static JsonNode user(boolean patchIgnored) throws Exception {
		CsdlDocument metadata = CsdlParser.parse(USER_METADATA);
		String cases = """
				{"cases": [{"id": "User", "type": "User", "collection": "Users", "source": "Users('{p}Source')", "base": {},
				  "secrets": {"Password": ["one", "two"]}}]}""";
		try (FakeTm1 tm1 = new FakeTm1(new Users(patchIgnored))) {
			ProbeClient client = new ProbeClient(tm1.url(), "Basic x");
			return new WriteProbe(client, metadata, Map.of(), ProbeClient.JSON.readTree(cases), "P", s -> {
			}).run().writes().get("User");
		}
	}

	private static String outcome(JsonNode node) {
		return node.path("outcome").asString();
	}

	@Test
	void classifiesWhatAPostAndAPatchDoWithEachProperty() throws Exception {
		JsonNode thing = probe().writes().get("Thing");
		assertThat(outcome(thing.path("postRead"))).isEqualTo("rejected");
		assertThat(thing.path("postRead").path("code").asString()).isEqualTo("278");
		assertThat(outcome(thing.path("minimal"))).isEqualTo("accepted");
		assertThat(thing.path("required").size()).isZero();
		for (String method : List.of("post", "patch")) {
			JsonNode m = thing.path(method);
			// Hidden isn't in the read: probed all the same, as every property the type
			// has is
			assertThat(m.propertyNames()).containsExactly("Derived", "Dropped", "Hidden", "Items", "Kept", "Normalised",
					"Refused");
			assertThat(outcome(m.path("Hidden"))).as(method).isEqualTo("ignored");
			assertThat(outcome(m.path("Kept"))).as(method).isEqualTo("applied");
			assertThat(outcome(m.path("Dropped"))).as(method).isEqualTo("ignored");
			assertThat(outcome(m.path("Refused"))).as(method).isEqualTo("rejected");
			assertThat(m.path("Refused").path("status").asInt()).isEqualTo(400);
			// Made from the name, whatever was sent: the same as without it
			assertThat(outcome(m.path("Derived"))).as(method).isEqualTo("ignored");
			assertThat(outcome(m.path("Normalised"))).as(method).isEqualTo("transformed");
			// The fixture holds the default, and no collection value can be made up
			assertThat(outcome(m.path("Items"))).as(method).isEqualTo("untested");
		}
		assertThat(outcome(thing.path("patchNull").path("Kept"))).isEqualTo("accepted");
		assertThat(outcome(thing.path("patchNull").path("Refused"))).isEqualTo("rejected");
		assertThat(outcome(thing.path("rename"))).isEqualTo("ignored");
	}

	@Test
	void logsWhatATransformedWriteSentAndReadBack() throws Exception {
		List<String> log = new ArrayList<>();
		probe(log);
		assertThat(log).anySatisfy(l -> assertThat(l).startsWith("transformed: POST Things Normalised: sent \""))
			.anySatisfy(l -> assertThat(l).startsWith("transformed: PATCH Things Normalised: sent \""));
	}

	@Test
	void checksASecretItCantReadBackBySigningInWithIt() throws Exception {
		JsonNode applied = user(false);
		assertThat(outcome(applied.path("post").path("Password"))).isEqualTo("applied");
		assertThat(outcome(applied.path("patch").path("Password"))).isEqualTo("applied");
		assertThat(applied.path("post").path("Password").path("verifiedBy").asString()).isEqualTo("signIn");
		JsonNode ignored = user(true);
		assertThat(outcome(ignored.path("post").path("Password"))).isEqualTo("applied");
		assertThat(outcome(ignored.path("patch").path("Password"))).as("still signs in with the first")
			.isEqualTo("ignored");
	}

	private static final String PAL_METADATA = """
			<edmx:Edmx xmlns:edmx="http://docs.oasis-open.org/odata/ns/edmx" Version="4.0">
			 <edmx:DataServices>
			  <Schema xmlns="http://docs.oasis-open.org/odata/ns/edm" Namespace="ibm.tm1.api.v1" Alias="tm1">
			   <EntityType Name="Pal"><Key><PropertyRef Name="Name"/></Key>
			    <Property Name="Name" Type="Edm.String" Nullable="false"/>
			    <NavigationProperty Name="Friends" Type="Collection(tm1.Pal)"/>
			    <NavigationProperty Name="Best" Type="tm1.Pal"/>
			    <NavigationProperty Name="Rivals" Type="Collection(tm1.Rival)"/>
			   </EntityType>
			   <EntityType Name="Rival"><Key><PropertyRef Name="Name"/></Key>
			    <Property Name="Name" Type="Edm.String" Nullable="false"/>
			   </EntityType>
			   <EntityContainer Name="API"><EntitySet Name="Pals" EntityType="tm1.Pal"/></EntityContainer>
			  </Schema>
			 </edmx:DataServices>
			</edmx:Edmx>""";

	private static final Pattern PAL = Pattern.compile("Pals\\('([^']*)'\\)(/\\w+)?");

	/**
	 * Pals whose Friends a create binds or nests, and a PATCH binds (and refuses to
	 * nest); Best is ignored either way.
	 */
	static final class Pals implements FakeTm1.Handler {

		final Map<String, List<String>> friends = new LinkedHashMap<>();

		Pals() {
			friends.put("PSource", new ArrayList<>());
			friends.put("PTarget", new ArrayList<>());
		}

		private void add(String pal, JsonNode body, boolean nest) {
			body.path("Friends@odata.bind").forEach(p -> friends.get(pal).add(WriteProbe.keyOf(p.asString())));
			if (nest) {
				for (JsonNode nested : body.path("Friends")) {
					String name = nested.path("Name").asString();
					friends.put(name, new ArrayList<>());
					friends.get(pal).add(name);
				}
			}
		}

		@Override
		public FakeTm1.Reply handle(String method, String target, @Nullable JsonNode body) {
			if (method.equals("POST") && target.equals("Pals") && body != null) {
				String name = body.path("Name").asString();
				friends.put(name, new ArrayList<>());
				add(name, body, true);
				return FakeTm1.Reply.ok("{\"Name\": \"" + name + "\"}");
			}
			Matcher m = PAL.matcher(target.replaceAll("\\?.*", ""));
			if (!m.matches() || !friends.containsKey(m.group(1))) {
				return new FakeTm1.Reply(404, null);
			}
			String pal = m.group(1);
			if (m.group(2) != null) {
				if (m.group(2).equals("/Best")) {
					return new FakeTm1.Reply(204, null);
				}
				if (m.group(2).equals("/Rivals")) {
					return FakeTm1.Reply.ok("{\"value\": []}");
				}
				StringBuilder value = new StringBuilder();
				for (String f : friends.get(pal)) {
					value.append(value.isEmpty() ? "" : ",").append("{\"Name\": \"").append(f).append("\"}");
				}
				return FakeTm1.Reply.ok("{\"value\": [" + value + "]}");
			}
			return switch (method) {
				case "GET" -> FakeTm1.Reply.ok("{\"Name\": \"" + pal + "\"}");
				case "DELETE" -> {
					friends.remove(pal);
					yield new FakeTm1.Reply(204, null);
				}
				case "PATCH" -> {
					if (body != null && body.has("Friends")) {
						yield FakeTm1.Reply.refused();
					}
					if (body != null) {
						add(pal, body, false);
					}
					yield new FakeTm1.Reply(204, null);
				}
				default -> new FakeTm1.Reply(405, null);
			};
		}

	}

	@Test
	void probesEachNavigationBoundAndNestedInACreateAndAPatch() throws Exception {
		CsdlDocument metadata = CsdlParser.parse(PAL_METADATA);
		String cases = """
				{"targets": {"Pal": "Pals('{p}Target')"},
				 "cases": [{"id": "Pal", "type": "Pal", "collection": "Pals", "source": "Pals('{p}Source')", "base": {}}]}""";
		Pals pals = new Pals();
		JsonNode navigations;
		try (FakeTm1 tm1 = new FakeTm1(pals)) {
			ProbeClient client = new ProbeClient(tm1.url(), "Basic x");
			navigations = new WriteProbe(client, metadata, Map.of(), ProbeClient.JSON.readTree(cases), "P", s -> {
			}).run().writes().get("Pal").path("navigations");
		}
		assertThat(navigations.propertyNames()).containsExactly("Best", "Friends", "Rivals");
		JsonNode friends = navigations.path("Friends");
		assertThat(outcome(friends.path("post").path("bind"))).isEqualTo("applied");
		assertThat(outcome(friends.path("post").path("nested"))).isEqualTo("applied");
		assertThat(outcome(friends.path("patch").path("bind"))).isEqualTo("applied");
		assertThat(outcome(friends.path("patch").path("nested"))).isEqualTo("rejected");
		JsonNode best = navigations.path("Best");
		for (String method : List.of("post", "patch")) {
			assertThat(outcome(best.path(method).path("bind"))).as(method).isEqualTo("ignored");
			assertThat(outcome(best.path(method).path("nested"))).as(method).isEqualTo("ignored");
			// Nothing to bind a Rival to, nor a case to nest one from
			assertThat(outcome(navigations.path("Rivals").path(method).path("bind"))).isEqualTo("untested");
			assertThat(outcome(navigations.path("Rivals").path(method).path("nested"))).isEqualTo("untested");
		}
		// Every object a try made, nested ones included, is gone
		assertThat(pals.friends.keySet()).containsExactlyInAnyOrder("PSource", "PTarget");
	}

	@Test
	void sendsWhatTheCasesPatchWithCarriesInEveryPatch() throws Exception {
		// A server that refuses a PATCH without a ticket, as TM1 refuses a task PATCH
		// without its process's parameters
		List<String> tickets = new ArrayList<>();
		JsonNode thing = ticketed("""
				, "patchWith": {"Ticket": "{name}"}, "values": {"Items": [{"Name": "a"}]}""", tickets);
		assertThat(outcome(thing.path("patch").path("Kept"))).isEqualTo("applied");
		assertThat(outcome(thing.path("patch").path("Dropped"))).isEqualTo("ignored");
		assertThat(outcome(thing.path("patch").path("Normalised"))).isEqualTo("transformed");
		assertThat(outcome(thing.path("patchNull").path("Kept"))).isEqualTo("accepted");
		// A nested field's PATCH carries it too
		assertThat(outcome(thing.path("patch").path("Items/Name"))).isEqualTo("applied");
		// Each PATCH carried it, with the name of the object it was sent to
		assertThat(tickets).isNotEmpty().allSatisfy(t -> assertThat(t).matches("Things\\('(PW\\d+)'\\) \\1"));
		// Without it, the server refuses each
		JsonNode refused = ticketed("""
				, "values": {"Items": [{"Name": "a"}]}""", new ArrayList<>());
		assertThat(outcome(refused.path("patch").path("Kept"))).isEqualTo("rejected");
		assertThat(outcome(refused.path("patch").path("Items/Name"))).isEqualTo("rejected");
	}

	private static JsonNode ticketed(String more, List<String> tickets) throws Exception {
		String cases = """
				{"cases": [{"id": "Thing", "type": "Thing", "collection": "Things", "source": "Things('{p}Source')",
				  "base": {}%s}]}""".formatted(more);
		Things things = new Things();
		try (FakeTm1 tm1 = new FakeTm1((method, target, body) -> {
			if (method.equals("PATCH")) {
				if (body == null || !body.has("Ticket")) {
					return FakeTm1.Reply.refused();
				}
				tickets.add(target.replaceAll("\\?.*", "") + " " + body.path("Ticket").asString());
			}
			return things.handle(method, target, body);
		})) {
			ProbeClient client = new ProbeClient(tm1.url(), "Basic x");
			return new WriteProbe(client, CsdlParser.parse(METADATA), Map.of(), ProbeClient.JSON.readTree(cases), "P",
					s -> {
					})
				.run()
				.writes()
				.get("Thing");
		}
	}

	@Test
	void nestsTheCasesOwnBodyNamingItsHolderWithWhatGoesWithIt() throws Exception {
		// A server that takes a nested friend only naming the pal it's nested in, and
		// with
		// a club in the same body, as TM1 takes an element's edge only from its parent,
		// and a hierarchy's with its elements
		CsdlDocument metadata = CsdlParser.parse(PAL_METADATA);
		String cases = """
				{"targets": {"Pal": "Pals('{p}Target')"},
				 "cases": [{"id": "Pal", "type": "Pal", "collection": "Pals", "source": "Pals('{p}Source')", "base": {},
				  "nest": {"Friends": {"body": {"Name": "{name}", "Holder": "{holder}"}, "with": {"Club": "{p}Club"}}},
				  "patchWith": {"Ticket": "{name}"}}]}""";
		List<String> patched = new ArrayList<>();
		List<String> sent = new ArrayList<>();
		Pals pals = new Pals();
		JsonNode navigations;
		try (FakeTm1 tm1 = new FakeTm1((method, target, body) -> {
			if (method.equals("POST") && body != null && body.has("Friends")) {
				JsonNode friend = body.path("Friends").path(0);
				sent.add(body.path("Name").asString() + " " + friend.path("Holder").asString() + " "
						+ body.path("Club").asString());
				if (!friend.path("Holder").asString().equals(body.path("Name").asString()) || !body.has("Club")) {
					return FakeTm1.Reply.refused();
				}
			}
			if (method.equals("PATCH") && body != null) {
				String pal = target.replaceAll("^Pals\\('([^']*)'\\).*", "$1");
				JsonNode friend = body.path("Friends").path(0);
				patched.add(pal + " " + body.path("Ticket").asString() + " "
						+ (body.has("Friends") ? friend.path("Holder").asString() + " " + body.path("Club").asString()
								: body.has("Friends@odata.bind") ? "bound" : "other"));
			}
			return pals.handle(method, target, body);
		})) {
			ProbeClient client = new ProbeClient(tm1.url(), "Basic x");
			navigations = new WriteProbe(client, metadata, Map.of(), ProbeClient.JSON.readTree(cases), "P", s -> {
			}).run().writes().get("Pal").path("navigations");
		}
		// Every PATCH, bound or nested, carries the case's patchWith; a nested one names
		// its
		// holder and carries what goes with it
		assertThat(patched).anySatisfy(p -> assertThat(p).matches("(PW\\d+) \\1 bound"))
			.anySatisfy(p -> assertThat(p).matches("(PW\\d+) \\1 \\1 PClub"))
			.allSatisfy(p -> assertThat(p).matches("(PW\\d+) \\1 .*"));
		assertThat(outcome(navigations.path("Friends").path("post").path("nested"))).isEqualTo("applied");
		assertThat(outcome(navigations.path("Friends").path("patch").path("nested"))).isEqualTo("rejected");
		// Another navigation still nests what the cases' nest or a case makes
		assertThat(outcome(navigations.path("Best").path("post").path("nested"))).isEqualTo("ignored");
		assertThat(sent).isNotEmpty().allSatisfy(s -> assertThat(s).matches("(PW\\d+) \\1 PClub"));
	}

	@Test
	void undoesOnlyWhatItsPrepareMadeAndEndsTheCaseWhereAStepFails() throws Exception {
		// A leftover cleared (optional: its 404 is no matter), a mark made, and a step
		// refused: the case ends with that outcome, and only the mark is undone
		String cases = """
				{"cases": [{"id": "Thing", "type": "Thing", "collection": "Things", "source": "Things('{p}Source')", "base": {},
				  "prepare": [{"method": "DELETE", "path": "Marks('{p}Left')", "optional": true},
				   {"method": "POST", "path": "Marks", "body": {}, "undo": [{"method": "DELETE", "path": "Marks('{p}Mark')"}]},
				   {"method": "POST", "path": "Refused", "body": {}, "undo": [{"method": "DELETE", "path": "Refused('{p}No')"}]}]}]}""";
		List<String> sent = new ArrayList<>();
		JsonNode thing = prepared(cases, sent, new ArrayList<>());
		assertThat(outcome(thing.path("prepare"))).isEqualTo("rejected");
		assertThat(thing.has("post")).as("the case didn't run").isFalse();
		assertThat(sent).containsExactly("DELETE Marks('PLeft')", "POST Marks", "POST Refused",
				"DELETE Marks('PMark')");
	}

	@Test
	void endsTheCaseWhenACaptureFindsNothing() throws Exception {
		String cases = """
				{"cases": [{"id": "Thing", "type": "Thing", "collection": "Things", "source": "Things('{source}')", "base": {},
				  "prepare": [{"method": "GET", "path": "Empty", "capture": {"field": "Name", "as": "source"}}],
				  "finish": [{"method": "POST", "path": "Marks('{source}')/Close", "body": {}}, {"method": "POST", "path": "Marks", "body": {}}]}]}""";
		List<String> sent = new ArrayList<>();
		JsonNode thing = prepared(cases, sent, new ArrayList<>());
		assertThat(outcome(thing.path("prepare"))).isEqualTo("untested");
		assertThat(thing.path("prepare").path("why").asString()).isEqualTo("captured no source");
		assertThat(sent).as("nothing created with an empty name").noneMatch(s -> s.startsWith("POST Things"));
		// Nothing captured to close; the other finish step still runs
		assertThat(sent).containsExactly("GET Empty", "POST Marks");
	}

	@Test
	void logsAndRecordsAFinishStepThatFails() throws Exception {
		// A DELETE of something already gone is no failure; a refused step is
		String cases = """
				{"cases": [{"id": "Thing", "type": "Thing", "collection": "Things", "source": "Things('{p}Source')", "base": {},
				  "prepare": [{"method": "POST", "path": "Marks", "body": {}}],
				  "finish": [{"method": "DELETE", "path": "Marks('{p}Gone')"}, {"method": "POST", "path": "Refused", "body": {}}]}]}""";
		List<String> log = new ArrayList<>();
		JsonNode thing = prepared(cases, new ArrayList<>(), log);
		assertThat(outcome(thing.path("minimal"))).isEqualTo("accepted");
		assertThat(outcome(thing.path("finish"))).isEqualTo("rejected");
		assertThat(log).anySatisfy(l -> assertThat(l).startsWith("finish failed: POST Refused"))
			.noneSatisfy(l -> assertThat(l).contains("Marks('PGone')"));
	}

	/**
	 * The Thing case on a server that also takes POST Marks, answers Marks DELETEs 404,
	 * refuses anything at Refused, and lists nothing at Empty; each request but the
	 * Things' own is recorded.
	 */
	private static JsonNode prepared(String cases, List<String> sent, List<String> log) throws Exception {
		Things things = new Things();
		try (FakeTm1 tm1 = new FakeTm1((method, target, body) -> {
			if (target.startsWith("Marks") || target.startsWith("Refused") || target.startsWith("Empty")) {
				sent.add(method + " " + target);
				return target.startsWith("Refused") ? FakeTm1.Reply.refused()
						: target.startsWith("Empty") ? FakeTm1.Reply.ok("{\"value\": []}")
								: method.equals("DELETE") ? new FakeTm1.Reply(404, null) : FakeTm1.Reply.ok("{}");
			}
			if (method.equals("POST") && target.startsWith("Things")) {
				sent.add(method + " " + target);
			}
			return things.handle(method, target, body);
		})) {
			ProbeClient client = new ProbeClient(tm1.url(), "Basic x");
			return new WriteProbe(client, CsdlParser.parse(METADATA), Map.of(), ProbeClient.JSON.readTree(cases), "P",
					log::add)
				.run()
				.writes()
				.get("Thing");
		}
	}

	@Test
	void startsAPatchsObjectWithWhatTheCasesNestGivesSoAReplaceShows() throws Exception {
		// A server whose PATCH of nested friends replaces them
		String nest = """
				"nest": {"Friends": {"body": {"Name": "{name}"}%s}}""";
		assertThat(outcome(palFriendsPatch(nest.formatted("")))).as("from none").isEqualTo("applied");
		assertThat(outcome(palFriendsPatch(nest.formatted(", \"start\": {\"Friends\": [{\"Name\": \"{p}Old\"}]}"))))
			.as("from one of its own")
			.isEqualTo("replaces");
	}

	private static JsonNode palFriendsPatch(String nest) throws Exception {
		String cases = """
				{"targets": {"Pal": "Pals('{p}Target')"},
				 "cases": [{"id": "Pal", "type": "Pal", "collection": "Pals", "source": "Pals('{p}Source')", "base": {}, %s}]}"""
			.formatted(nest);
		Pals pals = new Pals();
		try (FakeTm1 tm1 = new FakeTm1((method, target, body) -> {
			if (method.equals("PATCH") && body != null && body.has("Friends")) {
				List<String> now = new ArrayList<>();
				body.path("Friends").forEach(f -> now.add(f.path("Name").asString()));
				pals.friends.put(target.replaceAll("^Pals\\('([^']*)'\\).*", "$1"), now);
				return new FakeTm1.Reply(204, null);
			}
			return pals.handle(method, target, body);
		})) {
			ProbeClient client = new ProbeClient(tm1.url(), "Basic x");
			return new WriteProbe(client, CsdlParser.parse(PAL_METADATA), Map.of(), ProbeClient.JSON.readTree(cases),
					"P", s -> {
					})
				.run()
				.writes()
				.get("Pal")
				.path("navigations")
				.path("Friends")
				.path("patch")
				.path("nested");
		}
	}

	@Test
	void capturesAFieldOfAListsFirstMember() throws Exception {
		// The source found by a query, as a document is found in a folder by its name
		String cases = """
				{"cases": [{"id": "Thing", "type": "Thing", "collection": "Things", "source": "Things('{source}')", "base": {},
				  "prepare": [{"method": "GET", "path": "Things?$filter=Name eq '{p}Source'&$select=Name",
				   "capture": {"field": "Name", "as": "source"}}]}]}""";
		Things things = new Things();
		JsonNode thing;
		try (FakeTm1 tm1 = new FakeTm1((method, target, body) -> {
			if (method.equals("GET") && target.startsWith("Things?")) {
				return FakeTm1.Reply.ok("{\"value\": [{\"Name\": \"PSource\"}]}");
			}
			return things.handle(method, target, body);
		})) {
			ProbeClient client = new ProbeClient(tm1.url(), "Basic x");
			thing = new WriteProbe(client, CsdlParser.parse(METADATA), Map.of(), ProbeClient.JSON.readTree(cases), "P",
					s -> {
					})
				.run()
				.writes()
				.get("Thing");
		}
		assertThat(thing.has("source")).as("the source was found").isFalse();
		assertThat(outcome(thing.path("minimal"))).isEqualTo("accepted");
		assertThat(outcome(thing.path("post").path("Kept"))).isEqualTo("applied");
	}

	@Test
	void probesAnUndeclaredNavigationTheNameProbeFollowedAsADeclaredOne() throws Exception {
		// Best isn't declared: the name probe found it, and where it leads
		CsdlDocument metadata = CsdlParser
			.parse(PAL_METADATA.replace("<NavigationProperty Name=\"Best\" Type=\"tm1.Pal\"/>", ""));
		String cases = """
				{"targets": {"Pal": "Pals('{p}Target')"},
				 "cases": [{"id": "Pal", "type": "Pal", "collection": "Pals", "source": "Pals('{p}Source')", "base": {}}]}""";
		List<String> sent = new ArrayList<>();
		Pals pals = new Pals();
		JsonNode navigations;
		try (FakeTm1 tm1 = new FakeTm1((method, target, body) -> {
			if (body != null && body.has("Best@odata.bind")) {
				sent.add(method + " " + body.path("Best@odata.bind").asString());
			}
			return pals.handle(method, target, body);
		})) {
			ProbeClient client = new ProbeClient(tm1.url(), "Basic x");
			navigations = new WriteProbe(client, metadata, Map.of("Pal", Map.of("Best", "navigation")),
					Map.of("Pal", Map.of("Best", new ProbeReport.Navigation("Pal", false, true))),
					ProbeClient.JSON.readTree(cases), "P", s -> {
					})
				.run()
				.writes()
				.get("Pal")
				.path("navigations");
		}
		assertThat(navigations.propertyNames()).containsExactly("Best", "Friends", "Rivals");
		for (String method : List.of("post", "patch")) {
			assertThat(outcome(navigations.path("Best").path(method).path("bind"))).as(method).isEqualTo("ignored");
			assertThat(outcome(navigations.path("Best").path(method).path("nested"))).as(method).isEqualTo("ignored");
		}
		// Bound to the cases' target for its type, in a create and in a PATCH
		assertThat(sent).containsExactly("POST Pals('PTarget')", "PATCH Pals('PTarget')");
	}

	private static final String TASK_METADATA = """
			<edmx:Edmx xmlns:edmx="http://docs.oasis-open.org/odata/ns/edmx" Version="4.0">
			 <edmx:DataServices>
			  <Schema xmlns="http://docs.oasis-open.org/odata/ns/edm" Namespace="ibm.tm1.api.v1" Alias="tm1">
			   <EntityType Name="Task"><Key><PropertyRef Name="Step"/></Key>
			    <Property Name="Step" Type="Edm.Int32" Nullable="false"/>
			    <Property Name="Note" Type="Edm.String"/>
			   </EntityType>
			   <ComplexType Name="Admin"><Property Name="Language" Type="Edm.String"/><Property Name="Port" Type="Edm.Int32"/><Property Name="Secret" Type="Edm.String"/><Property Name="Vanishing" Type="Edm.String"/></ComplexType>
			   <ComplexType Name="Settings"><Property Name="Admin" Type="tm1.Admin"/><Property Name="Fixed" Type="Edm.Boolean"/></ComplexType>
			   <EntityContainer Name="API"><EntitySet Name="Tasks" EntityType="tm1.Task"/></EntityContainer>
			  </Schema>
			 </edmx:DataServices>
			</edmx:Edmx>""";

	/**
	 * Tasks whose Step the server assigns, each made after a setup request (a Log), and
	 * settings whose Language a PATCH changes and whose Fixed it ignores.
	 */
	static final class Tasks implements FakeTm1.Handler {

		final Map<Integer, String> tasks = new LinkedHashMap<>();

		final List<String> logs = new ArrayList<>();

		final ObjectNode settings = (ObjectNode) ProbeClient.JSON
			.readTree("{\"Admin\": {\"Language\": \"en\", \"Port\": 1, \"Vanishing\": \"v\"}, \"Fixed\": false}");

		int next = 1;

		/**
		 * Whether a PATCH of Admin's Port locks the probe out (ActiveUser refuses it).
		 */
		boolean portLocksOut;

		boolean lockedOut;

		Tasks() {
			tasks.put(0, "first");
		}

		@Override
		public FakeTm1.Reply handle(String method, String target, @Nullable JsonNode body) {
			String path = target.replaceAll("\\?.*", "");
			if (path.equals("ActiveUser")) {
				return lockedOut ? new FakeTm1.Reply(401, null) : FakeTm1.Reply.ok("{\"Name\": \"Admin\"}");
			}
			if (path.equals("Settings")) {
				if (method.equals("PATCH") && body != null) {
					if (body.has("Admin")) {
						body.get("Admin").properties().forEach(e -> {
							// Secret is taken but never returned; Port can lock the probe
							// out
							if (e.getKey().equals("Port") && portLocksOut) {
								lockedOut = true;
							}
							ObjectNode admin = (ObjectNode) settings.get("Admin");
							// Vanishing reads back only while it holds what it started
							// with
							if (e.getKey().equals("Vanishing") && !e.getValue().asString().equals("v")) {
								admin.remove("Vanishing");
							}
							else if (!e.getKey().equals("Secret")) {
								admin.set(e.getKey(), e.getValue());
							}
						});
					}
					return new FakeTm1.Reply(204, null);
				}
				return new FakeTm1.Reply(200, settings);
			}
			if (method.equals("POST") && path.equals("Logs") && body != null) {
				logs.add(body.path("Name").asString());
				return new FakeTm1.Reply(201, null);
			}
			if (method.equals("DELETE") && path.startsWith("Logs('")) {
				logs.remove(WriteProbe.keyOf(path));
				return new FakeTm1.Reply(204, null);
			}
			if (method.equals("POST") && path.equals("Tasks") && body != null) {
				int step = next++;
				tasks.put(step, body.path("Note").asString(""));
				return FakeTm1.Reply.ok("{\"Step\": " + step + ", \"Note\": \"" + tasks.get(step) + "\"}");
			}
			Matcher m = Pattern.compile("Tasks\\((\\d+)\\)").matcher(path);
			if (!m.matches() || !tasks.containsKey(Integer.valueOf(m.group(1)))) {
				return new FakeTm1.Reply(404, null);
			}
			int step = Integer.parseInt(m.group(1));
			return switch (method) {
				case "GET" -> FakeTm1.Reply.ok("{\"Step\": " + step + ", \"Note\": \"" + tasks.get(step) + "\"}");
				case "DELETE" -> {
					tasks.remove(step);
					yield new FakeTm1.Reply(204, null);
				}
				case "PATCH" -> {
					if (body != null && body.has("Note")) {
						tasks.put(step, body.path("Note").asString());
					}
					yield new FakeTm1.Reply(204, null);
				}
				default -> new FakeTm1.Reply(405, null);
			};
		}

	}

	@Test
	void findsWhatItMadeByTheKeyTm1AssignsAndRunsEachTrysSetupAndTeardown() throws Exception {
		String cases = """
				{"cases": [{"id": "Task", "type": "Task", "collection": "Tasks", "source": "Tasks(0)", "named": false,
				  "assigned": "Step", "base": {"Note": "n"},
				  "setup": [{"method": "POST", "path": "Logs", "body": {"Name": "{name}"}}],
				  "teardown": [{"method": "DELETE", "path": "Logs('{name}')"}]}]}""";
		Tasks tasks = new Tasks();
		JsonNode task;
		try (FakeTm1 tm1 = new FakeTm1(tasks)) {
			ProbeClient client = new ProbeClient(tm1.url(), "Basic x");
			task = new WriteProbe(client, CsdlParser.parse(TASK_METADATA), Map.of(), ProbeClient.JSON.readTree(cases),
					"P", s -> {
					})
				.run()
				.writes()
				.get("Task");
		}
		assertThat(outcome(task.path("minimal"))).isEqualTo("accepted");
		// The key isn't probed; the rest is, on what each create made
		assertThat(task.path("post").propertyNames()).containsExactly("Note");
		assertThat(outcome(task.path("post").path("Note"))).isEqualTo("applied");
		assertThat(outcome(task.path("patch").path("Note"))).isEqualTo("applied");
		assertThat(task.has("rename")).as("found by its key, not by a name").isFalse();
		assertThat(tasks.tasks).containsOnlyKeys(0);
		assertThat(tasks.logs).as("every setup torn down").isEmpty();
	}

	@Test
	void patchesASingletonsSettingsOneByOneAndSetsEachBack() throws Exception {
		String cases = """
				{"cases": [{"id": "Settings", "type": "Settings", "singleton": true, "source": "Settings",
				  "skip": ["Admin/Port"]}]}""";
		Tasks server = new Tasks();
		JsonNode settings;
		try (FakeTm1 tm1 = new FakeTm1(server)) {
			ProbeClient client = new ProbeClient(tm1.url(), "Basic x");
			settings = new WriteProbe(client, CsdlParser.parse(TASK_METADATA), Map.of(),
					ProbeClient.JSON.readTree(cases), "P", s -> {
					})
				.run()
				.writes()
				.get("Settings");
		}
		JsonNode patch = settings.path("patch");
		// Secret is declared but never read, so it's not written: it couldn't be set back
		assertThat(patch.propertyNames()).containsExactly("Admin/Language", "Admin/Secret", "Admin/Vanishing", "Fixed");
		assertThat(outcome(patch.path("Admin/Secret"))).isEqualTo("untested");
		assertThat(server.settings.path("Admin").has("Secret")).as("never written").isFalse();
		// Vanishing is taken, then not read back
		assertThat(outcome(patch.path("Admin/Vanishing"))).isEqualTo("unread");
		assertThat(server.settings.path("Admin").path("Vanishing").asString()).as("set back").isEqualTo("v");
		assertThat(outcome(patch.path("Admin/Language"))).isEqualTo("applied");
		assertThat(outcome(patch.path("Fixed"))).isEqualTo("ignored");
		assertThat(server.settings.path("Admin").path("Language").asString()).as("set back").isEqualTo("en");
	}

	@Test
	void stopsNamingASettingAfterWhichItCantSignIn() throws Exception {
		String cases = """
				{"cases": [{"id": "Settings", "type": "Settings", "singleton": true, "source": "Settings"}]}""";
		Tasks server = new Tasks();
		server.portLocksOut = true;
		try (FakeTm1 tm1 = new FakeTm1(server)) {
			ProbeClient client = new ProbeClient(tm1.url(), "Basic x");
			WriteProbe probe = new WriteProbe(client, CsdlParser.parse(TASK_METADATA), Map.of(),
					ProbeClient.JSON.readTree(cases), "P", s -> {
					});
			assertThatThrownBy(probe::run).isInstanceOf(IllegalStateException.class).hasMessageContaining("Admin/Port");
		}
	}

	@Test
	void tellsAReplacingCollectionFromAnAppendingOne() throws Exception {
		assertThat(outcome(probe().collections().get("Thing/Items"))).isEqualTo("replaces");
	}

	@Test
	void tearsDownWhatACollectionCasesPatchMade() throws Exception {
		String cases = """
				{"collections": [{"id": "Thing/Items", "collection": "Things",
				   "create": {"Name": "{name}", "Items": [{"Name": "a"}]},
				   "patch": {"Items": [{"Name": "{p}Made"}]}, "read": "Items", "key": "Name",
				   "teardown": [{"method": "DELETE", "path": "Things('{p}Made')"}]}]}""";
		Things things = new Things();
		List<String> sent = new ArrayList<>();
		try (FakeTm1 tm1 = new FakeTm1((method, target, body) -> {
			sent.add(method + " " + target);
			return things.handle(method, target, body);
		})) {
			ProbeClient client = new ProbeClient(tm1.url(), "Basic x");
			new WriteProbe(client, CsdlParser.parse(METADATA), Map.of(), ProbeClient.JSON.readTree(cases), "P", s -> {
			}).run();
		}
		// Before the create, for what an earlier run left, and after the object's delete
		int firstTeardown = sent.indexOf("DELETE Things('PMade')");
		int lastTeardown = sent.lastIndexOf("DELETE Things('PMade')");
		int lastDelete = -1;
		for (int i = 0; i < sent.size(); i++) {
			if (sent.get(i).matches("DELETE Things\\('PW\\d+'\\)")) {
				lastDelete = i;
			}
		}
		assertThat(firstTeardown).isNotEqualTo(lastTeardown);
		assertThat(firstTeardown).isLessThan(sent.indexOf("POST Things"));
		assertThat(lastDelete).isGreaterThan(sent.indexOf("POST Things"));
		assertThat(lastTeardown).isGreaterThan(lastDelete);
	}

	@Test
	void bindsTheUserTheProbeSignsInAs() throws Exception {
		String cases = """
				{"collections": [{"id": "Thing/Items", "collection": "Things",
				   "create": {"Name": "{name}", "Items": [{"Name": "a"}]},
				   "patch": {"Items": [{"Name": "Users('{user}')"}]}, "read": "Items", "key": "Name"}]}""";
		Things things = new Things();
		List<String> patches = new ArrayList<>();
		try (FakeTm1 tm1 = new FakeTm1((method, target, body) -> {
			if (method.equals("GET") && target.equals("ActiveUser?$select=Name")) {
				return new FakeTm1.Reply(200, ProbeClient.JSON.readTree("{\"Name\": \"O'Me\"}"));
			}
			if (method.equals("PATCH")) {
				patches.add(String.valueOf(body));
			}
			return things.handle(method, target, body);
		})) {
			ProbeClient client = new ProbeClient(tm1.url(), "Basic x");
			new WriteProbe(client, CsdlParser.parse(METADATA), Map.of(), ProbeClient.JSON.readTree(cases), "P", s -> {
			}).run();
		}
		// Quoted for a key in a path
		assertThat(patches).singleElement().asString().contains("Users('O''Me')");
	}

	@Test
	void isTheSameEveryRun() throws Exception {
		assertThat(probe()).isEqualTo(probe());
	}

	@Test
	void probesEachFieldOfAStructuredValueByItsPath() throws Exception {
		String cases = """
				{"cases": [{"id": "Thing", "type": "Thing", "collection": "Things", "source": "Things('{p}Source')",
				  "base": {}, "values": {"Items": [{"Name": "first"}]}}]}""";
		JsonNode thing;
		try (FakeTm1 tm1 = new FakeTm1(new Things())) {
			ProbeClient client = new ProbeClient(tm1.url(), "Basic x");
			thing = new WriteProbe(client, CsdlParser.parse(METADATA), Map.of(), ProbeClient.JSON.readTree(cases), "P",
					s -> {
					})
				.run()
				.writes()
				.get("Thing");
		}
		// The first item's Name, changed and read back, in a create and a PATCH
		assertThat(outcome(thing.path("post").path("Items/Name"))).isEqualTo("applied");
		assertThat(outcome(thing.path("patch").path("Items/Name"))).isEqualTo("applied");
	}

	private static final String POINT_METADATA = """
			<edmx:Edmx xmlns:edmx="http://docs.oasis-open.org/odata/ns/edmx" Version="4.0">
			 <edmx:DataServices>
			  <Schema xmlns="http://docs.oasis-open.org/odata/ns/edm" Namespace="ibm.tm1.api.v1" Alias="tm1">
			   <EntityType Name="Point"><Key><PropertyRef Name="ID"/></Key>
			    <Property Name="ID" Type="Edm.Int32" Nullable="false"/>
			    <Property Name="Label" Type="Edm.String"/>
			   </EntityType>
			   <EntityContainer Name="API"/>
			  </Schema>
			 </edmx:DataServices>
			</edmx:Edmx>""";

	/**
	 * Points that live in a session a POST to Sessions starts, keyed by an ID the caller
	 * picks; a Label of "bad" is refused; Close ends the session on its second call.
	 */
	static final class Points implements FakeTm1.Handler {

		final Map<Integer, String> points = new LinkedHashMap<>();

		int closes;

		boolean open;

		@Override
		public FakeTm1.Reply handle(String method, String target, @Nullable JsonNode body) {
			String path = target.replaceAll("\\?.*", "");
			if (method.equals("POST") && path.equals("Sessions")) {
				open = true;
				closes = 0;
				return FakeTm1.Reply.ok("{\"ID\": \"s1\"}");
			}
			if (method.equals("POST") && path.equals("Sessions('s1')/tm1.Close")) {
				closes++;
				open = closes < 2;
				return FakeTm1.Reply.ok("{\"Status\": \"" + (open ? "Running" : "Complete") + "\"}");
			}
			if (method.equals("POST") && path.equals("Sessions('s1')/Points") && body != null) {
				if (body.path("Label").asString("").equals("bad")) {
					return new FakeTm1.Reply(400,
							ProbeClient.JSON.readTree("{\"error\": {\"code\": \"278\", \"message\": \"Bad label\"}}"));
				}
				points.put(body.path("ID").asInt(), body.path("Label").asString(""));
				return FakeTm1.Reply.ok("{\"ID\": " + body.path("ID").asInt() + "}");
			}
			Matcher m = Pattern.compile("Sessions\\('s1'\\)/Points\\((\\d+)\\)").matcher(path);
			if (!m.matches() || !points.containsKey(Integer.valueOf(m.group(1)))) {
				return new FakeTm1.Reply(404, null);
			}
			int id = Integer.parseInt(m.group(1));
			return switch (method) {
				case "GET" -> FakeTm1.Reply.ok("{\"ID\": " + id + ", \"Label\": \"" + points.get(id) + "\"}");
				case "DELETE" -> {
					points.remove(id);
					yield new FakeTm1.Reply(204, null);
				}
				case "PATCH" -> {
					if (body != null && body.has("Label")) {
						points.put(id, body.path("Label").asString());
					}
					yield new FakeTm1.Reply(204, null);
				}
				default -> new FakeTm1.Reply(405, null);
			};
		}

	}

	@Test
	void probesInWhatItPreparesByKeysItPicksAndFinishesAfter() throws Exception {
		String cases = """
				{"cases": [{"id": "Point", "type": "Point", "collection": "Sessions('{context}')/Points",
				  "source": "Sessions('{context}')/Points(0)", "named": false, "numbered": "ID", "base": {"Label": "a"},
				  "prepare": [{"method": "POST", "path": "Sessions", "body": {}, "capture": {"field": "ID", "as": "context"}},
				   {"method": "POST", "path": "Sessions('{context}')/Points", "body": {"ID": 0, "Label": "source"}}],
				  "finish": [{"method": "DELETE", "path": "Sessions('{context}')/Points(0)"},
				   {"method": "POST", "path": "Sessions('{context}')/tm1.Close", "body": {}, "until": {"field": "Status", "is": "Complete"}}]},
				 {"id": "Refused", "type": "Point", "collection": "Sessions('{context}')/Points",
				  "source": "Sessions('{context}')/Points(0)", "named": false, "numbered": "ID", "base": {"Label": "a"},
				  "values": {"Label": "bad"},
				  "prepare": [{"method": "POST", "path": "Sessions", "body": {}, "capture": {"field": "ID", "as": "context"}},
				   {"method": "POST", "path": "Sessions('{context}')/Points", "body": {"ID": 0, "Label": "source"}}],
				  "finish": [{"method": "DELETE", "path": "Sessions('{context}')/Points(0)"},
				   {"method": "POST", "path": "Sessions('{context}')/tm1.Close", "body": {}, "until": {"field": "Status", "is": "Complete"}}]}]}""";
		Points points = new Points();
		List<String> log = new ArrayList<>();
		JsonNode point;
		try (FakeTm1 tm1 = new FakeTm1(points)) {
			ProbeClient client = new ProbeClient(tm1.url(), "Basic x");
			point = new WriteProbe(client, CsdlParser.parse(POINT_METADATA), Map.of(), ProbeClient.JSON.readTree(cases),
					"P", log::add)
				.run()
				.writes()
				.get("Point");
		}
		assertThat(outcome(point.path("minimal"))).isEqualTo("accepted");
		assertThat(outcome(point.path("post").path("Label"))).isEqualTo("applied");
		assertThat(outcome(point.path("patch").path("Label"))).isEqualTo("applied");
		assertThat(points.points).as("every point made, the source too, removed").isEmpty();
		assertThat(points.closes).as("each session closed until it says Complete").isEqualTo(2);
		assertThat(points.open).isFalse();
		// A refused write is logged with what was sent and TM1's message
		assertThat(log).anySatisfy(l -> assertThat(l).startsWith("refused: POST Sessions('s1')/Points Label: sent ")
			.endsWith("Bad label"));
	}

	@Test
	void readsTheKeyABindingPathNamesLast() {
		assertThat(WriteProbe.keyOf("Dimensions('D')/Hierarchies('D')/Elements('A')")).isEqualTo("A");
		assertThat(WriteProbe.keyOf("Users('O''Neil')")).isEqualTo("O'Neil");
		assertThat(WriteProbe.keyOf("Chores('C')/Tasks(0)")).isEqualTo("0");
		assertThat(WriteProbe.keyOf("Edges(ParentName='T',ComponentName='A')")).isEqualTo("A");
	}

	@Test
	void comparesNumbersByValueAndObjectsByTheFieldsSent() {
		JsonNode one = ProbeClient.JSON.readTree("1");
		JsonNode oneDecimal = ProbeClient.JSON.readTree("1.0");
		assertThat(WriteProbe.contains(oneDecimal, one)).isTrue();
		JsonNode sent = ProbeClient.JSON.readTree("{\"Type\": \"ASCII\"}");
		JsonNode read = ProbeClient.JSON.readTree("{\"Type\": \"ASCII\", \"asciiHeaderRecords\": 1}");
		assertThat(WriteProbe.contains(read, sent)).isTrue();
		assertThat(WriteProbe.same(read, sent)).isFalse();
		assertThat(WriteProbe.contains(ProbeClient.JSON.readTree("[1, 2]"), ProbeClient.JSON.readTree("[1]")))
			.isFalse();
	}

	@Test
	void fallsBackToNameWhenAssignedKeyIsAbsentAndSupportsSourceArrayFallback() throws Exception {
		String metadata = """
				<edmx:Edmx xmlns:edmx="http://docs.oasis-open.org/odata/ns/edmx" Version="4.0">
				 <edmx:DataServices>
				  <Schema xmlns="http://docs.oasis-open.org/odata/ns/edm" Namespace="ibm.tm1.api.v1" Alias="tm1">
				   <EntityType Name="Link"><Key><PropertyRef Name="ID"/></Key>
				    <Property Name="ID" Type="Edm.String"/>
				    <Property Name="Name" Type="Edm.String" Nullable="false"/>
				    <Property Name="URL" Type="Edm.String"/>
				   </EntityType>
				   <EntityContainer Name="API"><EntitySet Name="Links" EntityType="tm1.Link"/></EntityContainer>
				  </Schema>
				 </edmx:DataServices>
				</edmx:Edmx>""";
		String cases = """
				{"cases": [{"id": "Link", "type": "Link", "collection": "Links",
				  "source": ["Links('{p}Link.extr')", "Links('{p}Link')"],
				  "assigned": "ID", "base": {"URL": "https://a.example"}}]}""";
		Map<String, ObjectNode> links = new LinkedHashMap<>();
		links.put("PLink",
				(ObjectNode) ProbeClient.JSON.readTree("{\"Name\": \"PLink\", \"URL\": \"https://s.example\"}"));
		try (FakeTm1 tm1 = new FakeTm1((method, target, body) -> {
			String path = target.replaceAll("\\?.*", "");
			if (method.equals("POST") && path.equals("Links") && body != null) {
				String name = body.path("Name").asString();
				ObjectNode created = ProbeClient.JSON.createObjectNode();
				created.put("Name", name);
				created.put("URL", body.path("URL").asString(""));
				links.put(name, created);
				return new FakeTm1.Reply(201, created);
			}
			Matcher m = Pattern.compile("Links\\('([^']*)'\\)").matcher(path);
			if (!m.matches() || !links.containsKey(m.group(1))) {
				return new FakeTm1.Reply(404, null);
			}
			ObjectNode link = links.get(m.group(1));
			return switch (method) {
				case "GET" -> new FakeTm1.Reply(200, link);
				case "PATCH" -> {
					if (body != null && body.has("URL")) {
						link.put("URL", body.path("URL").asString());
					}
					yield new FakeTm1.Reply(204, null);
				}
				case "DELETE" -> {
					links.remove(m.group(1));
					yield new FakeTm1.Reply(204, null);
				}
				default -> new FakeTm1.Reply(405, null);
			};
		})) {
			ProbeClient client = new ProbeClient(tm1.url(), "Basic x");
			JsonNode out = new WriteProbe(client, CsdlParser.parse(metadata), Map.of(),
					ProbeClient.JSON.readTree(cases), "P", l -> {
					})
				.run()
				.writes()
				.get("Link");
			assertThat(out.has("source")).isFalse();
			assertThat(outcome(out.path("minimal"))).isEqualTo("accepted");
			assertThat(outcome(out.path("patch").path("URL"))).isEqualTo("applied");
			assertThat(links).containsOnlyKeys("PLink");
		}
	}

	@Test
	void skipsNavigationsFromSchemaVersionAndUsesPerNavigationTargets() throws Exception {
		String metadataV12 = """
				<edmx:Edmx xmlns:edmx="http://docs.oasis-open.org/odata/ns/edmx" Version="4.0">
				 <edmx:DataServices>
				  <Schema xmlns="http://docs.oasis-open.org/odata/ns/edm" Namespace="ibm.tm1.api.v1" Alias="tm1">
				   <Annotation Term="Core.SchemaVersion" String="12.6.0"/>
				   <EntityType Name="Dim"><Key><PropertyRef Name="Name"/></Key>
				    <Property Name="Name" Type="Edm.String" Nullable="false"/>
				   </EntityType>
				   <EntityType Name="Box"><Key><PropertyRef Name="Name"/></Key>
				    <Property Name="Name" Type="Edm.String" Nullable="false"/>
				    <NavigationProperty Name="First" Type="tm1.Dim"/>
				    <NavigationProperty Name="Second" Type="tm1.Dim"/>
				    <NavigationProperty Name="Crashy" Type="tm1.Dim"/>
				   </EntityType>
				   <EntityContainer Name="API">
				    <EntitySet Name="Dims" EntityType="tm1.Dim"/>
				    <EntitySet Name="Boxes" EntityType="tm1.Box"/>
				   </EntityContainer>
				  </Schema>
				 </edmx:DataServices>
				</edmx:Edmx>""";
		String cases = """
				{"targets": {"Dim": "Dims('Default')"},
				 "cases": [{"id": "Box", "type": "Box", "collection": "Boxes", "source": "Boxes('{p}Box')", "base": {},
				  "targets": {"First": "Dims('One')", "Second": "Dims('Two')"},
				  "skipNavigations": {"Crashy": {"from": "12.0.0", "why": "crashes v12"}}}]}""";
		List<String> boundFirst = new ArrayList<>();
		List<String> boundSecond = new ArrayList<>();
		List<String> requested = new ArrayList<>();
		Map<String, ObjectNode> boxes = new LinkedHashMap<>();
		boxes.put("PBox", (ObjectNode) ProbeClient.JSON.readTree("{\"Name\": \"PBox\"}"));
		try (FakeTm1 tm1 = new FakeTm1((method, target, body) -> {
			requested.add(method + " " + target);
			String path = target.replaceAll("\\?.*", "");
			if (method.equals("POST") && path.equals("Boxes") && body != null) {
				if (body.has("First@odata.bind")) {
					boundFirst.add(body.path("First@odata.bind").asString());
				}
				if (body.has("Second@odata.bind")) {
					boundSecond.add(body.path("Second@odata.bind").asString());
				}
				ObjectNode b = ProbeClient.JSON.createObjectNode().put("Name", body.path("Name").asString());
				boxes.put(body.path("Name").asString(), b);
				return new FakeTm1.Reply(201, b);
			}
			Matcher m = Pattern.compile("Boxes\\('([^']*)'\\)(.*)").matcher(path);
			if (!m.matches() || !boxes.containsKey(m.group(1))) {
				return new FakeTm1.Reply(404, null);
			}
			return switch (method) {
				case "GET" ->
					m.group(2).isEmpty() ? new FakeTm1.Reply(200, boxes.get(m.group(1))) : new FakeTm1.Reply(404, null);
				case "PATCH" -> new FakeTm1.Reply(204, null);
				case "DELETE" -> {
					boxes.remove(m.group(1));
					yield new FakeTm1.Reply(204, null);
				}
				default -> new FakeTm1.Reply(405, null);
			};
		})) {
			ProbeClient client = new ProbeClient(tm1.url(), "Basic x");
			JsonNode navs = new WriteProbe(client, CsdlParser.parse(metadataV12), Map.of(),
					ProbeClient.JSON.readTree(cases), "P", l -> {
					})
				.run()
				.writes()
				.get("Box")
				.path("navigations");
			assertThat(boundFirst).contains("Dims('One')");
			assertThat(boundSecond).contains("Dims('Two')");
			assertThat(navs.path("Crashy").path("post").path("bind").path("outcome").asString()).isEqualTo("untested");
			assertThat(navs.path("Crashy").path("post").path("bind").path("why").asString()).isEqualTo("crashes v12");
			assertThat(requested).noneMatch(r -> r.contains("Crashy"));
			// Below the skip threshold (11.8.35 < 12.0.0), Crashy is still probed
			requested.clear();
			JsonNode v11Navs = new WriteProbe(client, CsdlParser.parse(metadataV12.replace("12.6.0", "11.8.35")),
					Map.of(), ProbeClient.JSON.readTree(cases), "P", l -> {
					})
				.run()
				.writes()
				.get("Box")
				.path("navigations");
			assertThat(v11Navs.path("Crashy").path("post").path("bind").has("why")).isFalse();
			assertThat(requested).anyMatch(r -> r.contains("Crashy"));
		}
		assertThat(WriteProbe.versionAtLeast("12.6.0", "12.0.0")).isTrue();
		assertThat(WriteProbe.versionAtLeast("11.8.35", "12.0.0")).isFalse();
		assertThat(WriteProbe.versionAtLeast("12.0", "12.0.0")).isTrue();
		assertThat(WriteProbe.versionAtLeast("", "12.0.0")).isFalse();
		assertThat(WriteProbe.versionAtLeast("", "")).isTrue();
	}

	@Test
	void failsFastWhenServerAnswers503() throws Exception {
		try (FakeTm1 tm1 = new FakeTm1((method, target, body) -> new FakeTm1.Reply(503,
				ProbeClient.JSON.readTree("{\"error\": {\"message\": \"replica down\"}}")))) {
			ProbeClient client = new ProbeClient(tm1.url(), "Basic x");
			assertThatThrownBy(() -> new WriteProbe(client, CsdlParser.parse(METADATA), Map.of(),
					ProbeClient.JSON.readTree(CASES), "P", l -> {
					})
				.run()).isInstanceOf(IllegalStateException.class).hasMessageContaining("503");
		}
	}

}
