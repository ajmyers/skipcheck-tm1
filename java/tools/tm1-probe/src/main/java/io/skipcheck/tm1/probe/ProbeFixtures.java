// SPDX-License-Identifier: Apache-2.0

package io.skipcheck.tm1.probe;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.function.Consumer;

import tools.jackson.databind.JsonNode;

/**
 * The objects the probe creates, so that every type it can reach has an entity to walk
 * through and read: a dimension with a consolidation, attributes, an alias, an alternate
 * hierarchy and subsets; a measures dimension; a cube with rules, a value and both kinds
 * of view; processes with an ASCII and a view data source; a chore with a task; a group
 * and a user; cube and process attributes; a sandbox; an annotation; a cellset. Every
 * name starts with {@value #PREFIX}, and {@link #delete} removes them all.
 *
 * <p>
 * Then, for types the walk through {@code $metadata}'s navigations doesn't reach, the
 * entities to start from ({@link #create}'s seeds): a paused debug context, with a
 * breakpoint of each kind, a cell with a cube and a relational drillthrough, and an
 * entity of each kind of content. A seed of a subtype is an entity of it, where TM1
 * checks names against the entity's own type. A debug context holds its process locked
 * until it ends: {@link #release} ends it, before anything else touches the fixtures.
 */
public final class ProbeFixtures {

	/** What every fixture's name starts with. */
	public static final String PREFIX = "SkipcheckProbe";

	private static final String DIM = PREFIX + "Dim";

	private static final String CUBE = PREFIX + "Cube";

	private static final String H = "Dimensions('" + DIM + "')/Hierarchies('" + DIM + "')";

	private static final List<String[]> STEPS = List.of(step("POST", "Dimensions", """
			{"Name": "%1$sDim", "Hierarchies": [{"Name": "%1$sDim",
			 "Elements": [{"Name": "%1$sA", "Type": "Numeric"}, {"Name": "%1$sB", "Type": "Numeric"},
			              {"Name": "%1$sTotal", "Type": "Consolidated"}],
			 "Edges": [{"ParentName": "%1$sTotal", "ComponentName": "%1$sA", "Weight": 1},
			           {"ParentName": "%1$sTotal", "ComponentName": "%1$sB", "Weight": 1}]}]}"""),
			step("POST", H + "/ElementAttributes", """
					{"Name": "%1$sText", "Type": "String"}"""), step("POST", H + "/ElementAttributes", """
					{"Name": "%1$sAlias", "Type": "Alias"}"""), step("POST", "Dimensions('%1$sDim')/Hierarchies", """
					{"Name": "%1$sAlternate", "Elements": [{"Name": "%1$sA", "Type": "Numeric"}]}"""),
			step("POST", H + "/Subsets", """
					{"Name": "%1$sStatic", "Elements@odata.bind": [
					 "Dimensions('%1$sDim')/Hierarchies('%1$sDim')/Elements('%1$sA')",
					 "Dimensions('%1$sDim')/Hierarchies('%1$sDim')/Elements('%1$sTotal')"]}"""),
			step("POST", H + "/Subsets", """
					{"Name": "%1$sDynamic", "Expression": "{TM1SUBSETALL([%1$sDim])}"}"""),
			step("POST", "Dimensions",
					"""
							{"Name": "%1$sMeasures", "Hierarchies": [{"Name": "%1$sMeasures",
							 "Elements": [{"Name": "%1$sValue", "Type": "Numeric"}, {"Name": "%1$sNote", "Type": "String"}]}]}"""),
			// A dimension no fixture cube has, for a binding to add
			step("POST", "Dimensions", """
					{"Name": "%1$sOther", "Hierarchies": [{"Name": "%1$sOther",
					 "Elements": [{"Name": "%1$sO", "Type": "Numeric"}, {"Name": "%1$sP", "Type": "Numeric"}]}]}"""),
			// A named subset on the measures, for a view's rows to bind
			step("POST", "Dimensions('%1$sMeasures')/Hierarchies('%1$sMeasures')/Subsets", """
					{"Name": "%1$sMeasureSet", "Expression": "{[%1$sMeasures].[%1$sValue]}"}"""),
			step("POST", "Dimensions('%1$sMeasures')/Hierarchies('%1$sMeasures')/Subsets", """
					{"Name": "%1$sMeasureAll", "Expression": "{TM1SUBSETALL([%1$sMeasures])}"}"""),
			step("POST", "Dimensions('%1$sOther')/Hierarchies('%1$sOther')/Subsets", """
					{"Name": "%1$sOtherSet", "Expression": "{TM1SUBSETALL([%1$sOther])}"}"""),
			step("POST", "Cubes",
					"""
							{"Name": "%1$sCube", "Dimensions@odata.bind": ["Dimensions('%1$sDim')", "Dimensions('%1$sMeasures')"],
							 "Rules": "['%1$sA', '%1$sValue'] = N: 5;"}"""),
			// A cube with a dimension on no axis, for a native view's titles
			step("POST", "Cubes",
					"""
							{"Name": "%1$sTitled", "Dimensions@odata.bind": ["Dimensions('%1$sDim')", "Dimensions('%1$sMeasures')",
							 "Dimensions('%1$sOther')"]}"""),
			step("POST", "Cubes('%1$sCube')/Views",
					"""
							{"@odata.type": "ibm.tm1.api.v1.NativeView", "Name": "%1$sNative",
							 "Columns": [{"Subset@odata.bind": "Dimensions('%1$sDim')/Hierarchies('%1$sDim')/Subsets('%1$sStatic')"}],
							 "Rows": [{"Subset": {"Hierarchy@odata.bind": "Dimensions('%1$sMeasures')/Hierarchies('%1$sMeasures')",
							                      "Expression": "{TM1SUBSETALL([%1$sMeasures])}"}}],
							 "Titles": []}"""),
			step("POST", "Cubes('%1$sCube')/Views", """
					{"@odata.type": "ibm.tm1.api.v1.MDXView", "Name": "%1$sMdx",
					 "MDX": "SELECT {[%1$sDim].[%1$sDim].[%1$sA]} ON 0 FROM [%1$sCube]"}"""),
			step("POST", "Cubes('%1$sCube')/tm1.Update", """
					{"Cells": [{"Tuple@odata.bind": [
					 "Dimensions('%1$sDim')/Hierarchies('%1$sDim')/Elements('%1$sB')",
					 "Dimensions('%1$sMeasures')/Hierarchies('%1$sMeasures')/Elements('%1$sValue')"]}],
					 "Value": "3"}"""),
			step("POST", "Processes",
					"""
							{"Name": "%1$sAscii", "PrologProcedure": "x = 1;",
							 "Parameters": [{"Name": "pValue", "Prompt": "A value", "Value": "1", "Type": "String"}],
							 "DataSource": {"Type": "ASCII", "asciiDecimalSeparator": ".", "asciiDelimiterChar": ",",
							  "asciiDelimiterType": "Character", "asciiHeaderRecords": 1, "asciiQuoteCharacter": "\\"",
							  "asciiThousandSeparator": ",", "dataSourceNameForClient": "probe.csv",
							  "dataSourceNameForServer": "probe.csv"},
							 "Variables": [{"Name": "vText", "Type": "String", "Position": 1, "StartByte": 0, "EndByte": 0}]}"""),
			step("POST", "Processes",
					"""
							{"Name": "%1$sView",
							 "DataSource": {"Type": "TM1CubeView", "dataSourceNameForServer": "%1$sCube",
							  "dataSourceNameForClient": "%1$sCube", "view": "%1$sNative"},
							 "Variables": [{"Name": "vDim", "Type": "String", "Position": 1, "StartByte": 0, "EndByte": 0},
							               {"Name": "vMeasure", "Type": "String", "Position": 2, "StartByte": 0, "EndByte": 0},
							               {"Name": "Value", "Type": "Numeric", "Position": 3, "StartByte": 0, "EndByte": 0}]}"""),
			// A process that fails, run once, for an error log to bind to
			// A process to debug, for breakpoints
			step("POST", "Processes", """
					{"Name": "%1$sDebug", "PrologProcedure": "x = 1;\\r\\ny = 2;\\r\\nz = 3;\\r\\n"}"""),
			// Another, paused in a debug context while the names are probed, that nothing
			// else touches: the context holds it locked
			step("POST", "Processes", """
					{"Name": "%1$sPaused", "PrologProcedure": "x = 1;\\r\\ny = 2;\\r\\nz = 3;\\r\\n"}"""),
			step("POST", "Processes", """
					{"Name": "%1$sFail", "PrologProcedure": "ProcessError;\\r\\n"}"""),
			step("POST", "Processes('%1$sFail')/tm1.ExecuteWithReturn", "{}"),
			step("POST", "Processes('%1$sAscii')/tm1.ExecuteWithReturn", """
					{"Parameters": [{"Name": "pValue", "Value": "1"}]}"""),
			step("POST", "Chores",
					"""
							{"Name": "%1$sChore", "StartTime": "2026-01-01T00:00:00Z", "DSTSensitive": false, "Active": false,
							 "ExecutionMode": "SingleCommit", "Frequency": "P1DT00H00M00S",
							 "Tasks": [{"Process@odata.bind": "Processes('%1$sAscii')", "Parameters": [{"Name": "pValue", "Value": "1"}]}]}"""),
			// Another chore, for a reference to be bound to instead
			step("POST", "Chores", """
					{"Name": "%1$sChore2", "StartTime": "2026-01-01T00:00:00Z", "DSTSensitive": false, "Active": false,
					 "ExecutionMode": "SingleCommit", "Frequency": "P1DT00H00M00S", "Tasks": []}"""),
			step("POST", "Groups", """
					{"Name": "%1$sGroup"}"""), step("POST", "Users", """
					{"Name": "%1$sUser", "Password": "probe", "Groups@odata.bind": ["Groups('%1$sGroup')"]}"""),
			step("POST", "CubeAttributes", """
					{"Name": "%1$sCubeAttribute", "Type": "String"}"""), step("POST", "ProcessAttributes", """
					{"Name": "%1$sProcessAttribute", "Type": "String"}"""), step("POST", "Sandboxes", """
					{"Name": "%1$sSandbox"}"""),
			// Content to read a folder and a link from, and a cube's translations
			step("POST", "Contents('Applications')/Contents", """
					{"@odata.type": "#ibm.tm1.api.v1.Folder", "Name": "%1$sFolder"}"""),
			// TM1 keeps links out of the root folder
			step("POST", "Contents('Applications')/Contents('%1$sFolder')/Contents", """
					{"@odata.type": "#ibm.tm1.api.v1.Link", "Name": "%1$sLink", "URL": "https://example.com/probe"}"""),
			// One of each reference, and a document, for their cases to read
			step("POST", "Contents('Applications')/Contents('%1$sFolder')/Contents",
					"""
							{"@odata.type": "#ibm.tm1.api.v1.CubeReference", "Name": "%1$sCubeRef", "Cube@odata.bind": "Cubes('%1$sCube')"}"""),
			step("POST", "Contents('Applications')/Contents('%1$sFolder')/Contents",
					"""
							{"@odata.type": "#ibm.tm1.api.v1.DimensionReference", "Name": "%1$sDimensionRef", "Dimension@odata.bind": "Dimensions('%1$sDim')"}"""),
			step("POST", "Contents('Applications')/Contents('%1$sFolder')/Contents",
					"""
							{"@odata.type": "#ibm.tm1.api.v1.ProcessReference", "Name": "%1$sProcessRef", "Process@odata.bind": "Processes('%1$sAscii')"}"""),
			step("POST", "Contents('Applications')/Contents('%1$sFolder')/Contents",
					"""
							{"@odata.type": "#ibm.tm1.api.v1.ChoreReference", "Name": "%1$sChoreRef", "Chore@odata.bind": "Chores('%1$sChore')"}"""),
			step("POST", "Contents('Applications')/Contents('%1$sFolder')/Contents",
					"""
							{"@odata.type": "#ibm.tm1.api.v1.SubsetReference", "Name": "%1$sSubsetRef", "Subset@odata.bind": "Dimensions('%1$sDim')/Hierarchies('%1$sDim')/Subsets('%1$sStatic')"}"""),
			step("POST", "Contents('Applications')/Contents('%1$sFolder')/Contents",
					"""
							{"@odata.type": "#ibm.tm1.api.v1.ViewReference", "Name": "%1$sViewRef", "View@odata.bind": "Cubes('%1$sCube')/Views('%1$sNative')"}"""),
			step("POST", "Contents('Applications')/Contents('%1$sFolder')/Contents", """
					{"@odata.type": "#ibm.tm1.api.v1.Document", "Name": "%1$sDoc"}"""),
			step("POST", "Cubes('%1$sCube')/LocalizedAttributes", """
					{"LocaleID": "fr", "Attributes": {"%1$sCubeAttribute": "Le cube"}}"""), step("POST", "Annotations",
					"""
							{"Text": "A probe note",
							 "ApplicationContext": [{"Facet@odata.bind": "ApplicationContextFacets('}Cubes')", "Value": "%1$sCube"}],
							 "DimensionalContext@odata.bind": [
							  "Dimensions('%1$sDim')/Hierarchies('%1$sDim')/Members('%1$sB')",
							  "Dimensions('%1$sMeasures')/Hierarchies('%1$sMeasures')/Members('%1$sValue')"],
							 "objectName": "%1$sCube"}"""));

	private static final List<String> DELETES = List.of("Chores('%1$sChore')", "Chores('%1$sChore2')",
			"Processes('%1$sAscii')", "Processes('%1$sView')", "Processes('%1$sFail')", "Processes('%1$sDebug')",
			"Processes('%1$sPaused')", "Cubes('%1$sCube')", "Cubes('%1$sTitled')", "Cubes('%1$sDrill')",
			"Processes('}Drill_%1$sToCube')", "Processes('}Drill_%1$sToSql')", "Dimensions('%1$sDim')",
			"Dimensions('%1$sMeasures')", "Dimensions('%1$sOther')", "Users('%1$sUser')", "Groups('%1$sGroup')",
			"CubeAttributes('%1$sCubeAttribute')", "ProcessAttributes('%1$sProcessAttribute')",
			"Sandboxes('%1$sSandbox')", // TM1
										// gives
										// a
										// link
										// the
										// ID
										// of
										// its
										// name
										// and
										// .extr
			"Contents('Applications')/Contents('%1$sFolder')/Contents('%1$sLink.extr')",
			"Contents('Applications')/Contents('%1$sFolder')/Contents('%1$sLink')",
			"Contents('Applications')/Contents('%1$sFolder')");

	private ProbeFixtures() {
	}

	private static String[] step(String method, String path, String body) {
		return new String[] { method, path, body };
	}

	/** The process a debug context holds, in {@link #DELETES}. */
	private static final String PAUSED = "Processes('%1$sPaused')";

	/** The seed of the paused debug context, which {@link #release} ends. */
	static final String DEBUG_CONTEXT = "ibm.tm1.api.v1.ProcessDebugContext";

	/** A breakpoint of each kind, each with its own ID: two without one conflict. */
	private static final List<String> BREAKPOINTS = List.of("""
			{"@odata.type": "#ibm.tm1.api.v1.ProcessDebugContextLineBreakpoint", "ID": 1, "Enabled": true,
			 "ProcessName": "%1$sPaused", "Procedure": "Prolog", "LineNumber": 2}""", """
			{"@odata.type": "#ibm.tm1.api.v1.ProcessDebugContextDataBreakpoint", "ID": 2, "Enabled": true,
			 "VariableName": "y"}""", """
			{"@odata.type": "#ibm.tm1.api.v1.ProcessDebugContextLockBreakpoint", "ID": 3, "Enabled": true,
			 "ObjectName": "%1$sPaused", "ObjectType": "Process", "LockMode": "Write"}""");

	/**
	 * A cube whose cells drill through to a cube view (A) and to a relational source (B),
	 * for a cell's scripts to be one of each kind. Its own cube, as the cases read the
	 * other cubes. The relational one is never run: that needs an ODBC source.
	 */
	private static final List<String[]> DRILLS = List.of(step("POST", "Processes", """
			{"Name": "}Drill_%1$sToCube", "EpilogProcedure": "ReturnViewHandle('%1$sCube', '%1$sNative');\\r\\n"}"""),
			step("POST", "Processes", """
					{"Name": "}Drill_%1$sToSql", "DataSource": {"Type": "ODBC", "dataSourceNameForServer": "%1$sNone",
					 "query": "SELECT 1"}, "EpilogProcedure": "ReturnSQLTableHandle;\\r\\n"}"""), step("POST", "Cubes",
					"""
							{"Name": "%1$sDrill", "Dimensions@odata.bind": ["Dimensions('%1$sDim')", "Dimensions('%1$sMeasures')"],
							 "DrillthroughRules": "['%1$sA'] = S: '%1$sToCube';\\r\\n['%1$sB'] = S: '%1$sToSql';\\r\\n"}"""));

	/**
	 * Entities for the walk to start from ({@link ProbePaths#find(Map, Map)}), by
	 * qualified type name.
	 *
	 * @param start what TM1 doesn't list, to walk from with the entity sets: the cellset
	 * @param later what the walk goes on from once it's done, for types it didn't reach:
	 * the debug context, and an entity of each subtype the fixtures hold
	 */
	public record Seeds(Map<String, String> start, Map<String, String> later) {

		/**
		 * Copies the maps.
		 */
		public Seeds {
			start = Map.copyOf(start);
			later = Map.copyOf(later);
		}

	}

	/**
	 * Creates the fixtures, after deleting any a previous run left, and what the walk
	 * starts from for the types it doesn't reach: an entity of each subtype the fixtures
	 * hold. Those are made where TM1 allows: one it refuses is logged, and its types go
	 * unchecked. The debug context is {@link #pause}'s, once every server's fixtures are
	 * made, so a failure here leaves nothing locked.
	 * @param client the server's client
	 * @param log where a refusal of what's made for the seeds goes
	 * @return the entities to start walking from
	 * @throws IllegalStateException if TM1 refuses a fixture
	 */
	public static Seeds create(ProbeClient client, Consumer<String> log) {
		delete(client);
		for (String[] step : STEPS) {
			String path = step[1].formatted(PREFIX);
			JsonNode body = ProbeClient.JSON.readTree(step[2].formatted(PREFIX));
			ProbeClient.Answer answer = client.send(step[0], path, body);
			if (!answer.ok()) {
				throw new IllegalStateException("TM1 refused a fixture: " + step[0] + " " + path + " answered "
						+ answer.status() + ": " + answer.body());
			}
		}
		ProbeClient.Answer cellset = client.send("POST", "ExecuteMDX",
				ProbeClient.JSON.readTree(
						"""
								{"MDX": "SELECT {[%1$sDim].[%1$sDim].[%1$sA], [%1$sDim].[%1$sDim].[%1$sB]} ON 0, {[%1$sMeasures].[%1$sValue]} ON 1 FROM [%1$sCube]"}"""
							.formatted(PREFIX)));
		JsonNode id = cellset.body() == null ? null : cellset.body().get("ID");
		if (!cellset.ok() || id == null) {
			throw new IllegalStateException(
					"TM1 refused the fixture cellset: " + cellset.status() + ": " + cellset.body());
		}
		Map<String, String> later = new TreeMap<>();
		// TM1 11 finds a content by its ID (x.process), TM1 12 by its name, and lists no
		// ID
		bySubtype(client, "Contents('Applications')/Contents('" + PREFIX + "Folder')/Contents", List.of("ID", "Name"),
				later, log);
		drills(client, later, log);
		return new Seeds(Map.of("ibm.tm1.api.v1.Cellset", "Cellsets('" + id.asString() + "')"), later);
	}

	/**
	 * Starts a debug context on {@value #PREFIX}Paused, with a breakpoint of each kind,
	 * for the walk to start from. It holds the process locked until {@link #release} ends
	 * it. One TM1 refuses is logged, and its types go unchecked.
	 * @param client the server's client
	 * @param seeds what {@link #create} returned
	 * @param log where a refusal goes
	 * @return the seeds, with the debug context and its breakpoints if TM1 started one
	 */
	public static Seeds pause(ProbeClient client, Seeds seeds, Consumer<String> log) {
		Map<String, String> later = new TreeMap<>(seeds.later());
		debug(client, later, log);
		return new Seeds(seeds.start(), later);
	}

	/**
	 * Ends the paused debug context, if {@link #pause} started one: deletes its
	 * breakpoints, then continues it until it's no longer running or paused, or TM1 no
	 * longer has it. Only that releases its process: closing the session doesn't, and a
	 * later change of the process waits until TM1 restarts.
	 * @param client the server's client
	 * @param seeds what {@link #pause} returned
	 * @throws IllegalStateException if the context is still running or paused after about
	 * ten seconds, or TM1 doesn't say
	 */
	public static void release(ProbeClient client, Seeds seeds) {
		String context = seeds.later().get(DEBUG_CONTEXT);
		if (context == null) {
			return;
		}
		ProbeClient.Answer breakpoints = client.get(context + "/Breakpoints?$select=ID");
		if (breakpoints.ok() && breakpoints.body() != null) {
			for (JsonNode breakpoint : breakpoints.body().path("value")) {
				client.send("DELETE", context + "/Breakpoints(" + breakpoint.path("ID").asString() + ")", null);
			}
		}
		String last = "";
		for (int attempt = 0; attempt < 100; attempt++) {
			ProbeClient.Answer answer = client.get(context + "?$select=Status");
			String status = answer.ok() && answer.body() != null ? answer.body().path("Status").asString("") : "";
			if (ended(answer.status(), status)) {
				return;
			}
			last = answer.status() + (status.isEmpty() ? "" : " " + status);
			// Only a paused one takes a Continue: a running one is on its way
			if (status.equals("Paused")) {
				client.send("POST", context + "/tm1.Continue", ProbeClient.JSON.createObjectNode());
			}
			try {
				Thread.sleep(100);
			}
			catch (InterruptedException e) {
				Thread.currentThread().interrupt();
				throw new IllegalStateException("Interrupted ending the debug context " + context, e);
			}
		}
		throw new IllegalStateException("The debug context " + context + " didn't end (last " + last + "): " + PREFIX
				+ "Paused stays locked until TM1 restarts");
	}

	/**
	 * Whether a debug context has ended, by what TM1 answers a read of its status: a
	 * refusal that says it isn't there (a 4xx but a refusal of the session or a
	 * throttle), or a status other than {@code Running} and {@code Paused}
	 * ({@code Complete}, {@code Unknown}). A server error, or no answer, says nothing.
	 */
	static boolean ended(int httpStatus, String status) {
		if (httpStatus >= 400 && httpStatus < 500) {
			return httpStatus != 401 && httpStatus != 403 && httpStatus != 408 && httpStatus != 429;
		}
		if (httpStatus < 200 || httpStatus >= 300) {
			return false;
		}
		return !status.equals("Running") && !status.equals("Paused");
	}

	/** A cell's drillthrough scripts, one of each kind. */
	private static void drills(ProbeClient client, Map<String, String> seeds, Consumer<String> log) {
		for (String[] step : DRILLS) {
			if (!sent(client, step[0], step[1].formatted(PREFIX), step[2].formatted(PREFIX), log)) {
				return;
			}
		}
		ProbeClient.Answer cellset = client.send("POST", "ExecuteMDX",
				ProbeClient.JSON.readTree(
						"""
								{"MDX": "SELECT {[%1$sDim].[%1$sDim].[%1$sA], [%1$sDim].[%1$sDim].[%1$sB]} ON 0, {[%1$sMeasures].[%1$sValue]} ON 1 FROM [%1$sDrill]"}"""
							.formatted(PREFIX)));
		JsonNode id = cellset.body() == null ? null : cellset.body().get("ID");
		if (!cellset.ok() || id == null) {
			log.accept("TM1 refused the drillthrough cellset: " + cellset.status() + ": " + cellset.body());
			return;
		}
		String cells = "Cellsets('" + id.asString() + "')/Cells";
		ProbeClient.Answer answer = client.get(cells + "?$select=Ordinal&$expand=DrillthroughScripts($select=Name)");
		if (!answer.ok() || answer.body() == null) {
			log.accept("TM1 didn't list the drillthrough cells: " + answer.status() + ": " + answer.body());
			return;
		}
		for (JsonNode cell : answer.body().path("value")) {
			for (JsonNode script : cell.path("DrillthroughScripts")) {
				seed(seeds, script.path("@odata.type").asString(""), cells + "(" + cell.path("Ordinal").asString()
						+ ")/DrillthroughScripts('" + script.path("Name").asString().replace("'", "''") + "')");
			}
		}
	}

	/** A paused debug context, and a breakpoint of each kind in it. */
	private static void debug(ProbeClient client, Map<String, String> seeds, Consumer<String> log) {
		ProbeClient.Answer started = client.send("POST", "Processes('" + PREFIX + "Paused')/tm1.Debug",
				ProbeClient.JSON.createObjectNode());
		JsonNode id = started.body() == null ? null : started.body().get("ID");
		if (!started.ok() || id == null) {
			log.accept("TM1 refused a debug context: " + started.status() + ": " + started.body());
			return;
		}
		String context = "ProcessDebugContexts('" + id.asString() + "')";
		// Before the breakpoints, so a refused one still ends the context
		seeds.put(DEBUG_CONTEXT, context);
		for (String breakpoint : BREAKPOINTS) {
			sent(client, "POST", context + "/Breakpoints", breakpoint.formatted(PREFIX), log);
		}
		bySubtype(client, context + "/Breakpoints", List.of("ID"), seeds, log);
	}

	/** Whether TM1 took a request; one it refused is logged. */
	private static boolean sent(ProbeClient client, String method, String path, String body, Consumer<String> log) {
		ProbeClient.Answer answer = client.send(method, path, ProbeClient.JSON.readTree(body));
		if (!answer.ok()) {
			log.accept("TM1 refused " + method + " " + path + " (" + answer.status() + ": " + answer.body()
					+ "): its types go unchecked");
		}
		return answer.ok();
	}

	/**
	 * Seeds a member of a collection per {@code @odata.type} it lists, by the first of
	 * {@code keys} it has: the first in key order, so the same server gives the same
	 * paths.
	 */
	private static void bySubtype(ProbeClient client, String collection, List<String> keys, Map<String, String> seeds,
			Consumer<String> log) {
		ProbeClient.Answer answer = client.get(collection);
		if (!answer.ok() || answer.body() == null) {
			log.accept("TM1 didn't list " + collection + " (" + answer.status() + ": " + answer.body()
					+ "): its types go unchecked");
			return;
		}
		List<JsonNode[]> members = new ArrayList<>();
		for (JsonNode member : answer.body().path("value")) {
			keys.stream()
				.map(member::get)
				.filter(v -> v != null && !v.isNull())
				.findFirst()
				.ifPresent(key -> members.add(new JsonNode[] { key, member }));
		}
		// Numbers in numeric order (a breakpoint's ID), before strings in theirs
		members.sort(Comparator.comparing((JsonNode[] m) -> !m[0].isNumber())
			.thenComparing(m -> m[0].isNumber() ? m[0].decimalValue() : BigDecimal.ZERO)
			.thenComparing(m -> m[0].isNumber() ? "" : m[0].asString()));
		for (JsonNode[] m : members) {
			String literal = m[0].isString() ? "'" + m[0].asString().replace("'", "''") + "'" : m[0].asString();
			seed(seeds, m[1].path("@odata.type").asString(""), collection + "(" + literal + ")");
		}
	}

	/** An entity to start from for its type, the first given. */
	private static void seed(Map<String, String> seeds, String odataType, String path) {
		if (!odataType.isEmpty()) {
			seeds.putIfAbsent(odataType.startsWith("#") ? odataType.substring(1) : odataType, path);
		}
	}

	/**
	 * Deletes the fixtures; missing ones are skipped.
	 * @param client the server's client
	 */
	public static void delete(ProbeClient client) {
		delete(client, false);
	}

	/**
	 * Deletes the fixtures; missing ones are skipped.
	 * @param client the server's client
	 * @param locked whether {@value #PREFIX}Paused is still held by a debug context
	 * {@link #release} couldn't end: it's left, as deleting it would wait until TM1
	 * restarts
	 */
	public static void delete(ProbeClient client, boolean locked) {
		// Deleting the cube leaves its annotations behind
		ProbeClient.Answer annotations = client.get("Annotations");
		if (annotations.ok() && annotations.body() != null) {
			for (JsonNode a : annotations.body().path("value")) {
				if (CUBE.equals(a.path("objectName").asString(""))) {
					client.send("DELETE", "Annotations('" + a.path("ID").asString() + "')", null);
				}
			}
		}
		for (String path : DELETES) {
			if (locked && path.equals(PAUSED)) {
				continue;
			}
			client.send("DELETE", path.formatted(PREFIX), null);
		}
	}

}
