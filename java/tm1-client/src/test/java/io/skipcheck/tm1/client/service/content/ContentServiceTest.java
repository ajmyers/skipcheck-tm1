// SPDX-License-Identifier: Apache-2.0

package io.skipcheck.tm1.client.service.content;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.util.List;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.springframework.core.io.buffer.DataBuffer;
import org.springframework.core.io.buffer.DefaultDataBufferFactory;

import io.skipcheck.tm1.client.conformance.Conformance;
import io.skipcheck.tm1.client.conformance.ConformanceCodec;
import io.skipcheck.tm1.client.conformance.ConformanceTm1;
import io.skipcheck.tm1.client.error.Tm1ConflictException;
import io.skipcheck.tm1.client.error.Tm1NotFoundException;
import io.skipcheck.tm1.client.error.Tm1ProtocolException;
import io.skipcheck.tm1.client.error.Tm1UnsupportedOperationException;
import io.skipcheck.tm1.client.model.CubeReference;
import io.skipcheck.tm1.client.model.CubeReferenceCreate;
import io.skipcheck.tm1.client.model.Document;
import io.skipcheck.tm1.client.model.DocumentCreate;
import io.skipcheck.tm1.client.model.DocumentReference;
import io.skipcheck.tm1.client.model.Entry;
import io.skipcheck.tm1.client.model.Folder;
import io.skipcheck.tm1.client.model.FolderCreate;
import io.skipcheck.tm1.client.model.Link;
import io.skipcheck.tm1.client.model.LinkCreate;
import io.skipcheck.tm1.client.model.LocalizedAttributes;
import io.skipcheck.tm1.client.model.MultipartUpload;
import io.skipcheck.tm1.client.model.MultipartUploadPart;
import io.skipcheck.tm1.client.odata.Filter;
import io.skipcheck.tm1.client.odata.ODataPath;
import io.skipcheck.tm1.client.odata.ODataQuery;
import reactor.core.publisher.Flux;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

/**
 * ContentService against a fake TM1: what each method sends, and how it reads TM1's
 * answer. Every call is recorded to
 * {@code spec/conformance/calls/ContentServiceTest.json}, which the Python, .NET and
 * TypeScript clients replay.
 */
@SuppressWarnings("deprecation") // Entry.ID is deprecated in $metadata, yet it's TM1's
									// key
class ContentServiceTest {

	@RegisterExtension
	static final Conformance conformance = new Conformance();

	static {
		ConformanceCodec.register(ContentPath.class, ContentServiceTest::encode);
	}

	private static final ContentPath PLANNING = ContentPath.applications().child("Planning");

	private static final ContentPath NOTES = PLANNING.child("notes.txt.blob");

	private ConformanceTm1 tm1() {
		return conformance.tm1();
	}

	/**
	 * A path as the factories that make it: {@code applications()}, {@code blobs()},
	 * {@code files()}, {@code home()}, {@code session()}, or {@code root(id)}, then
	 * {@code child(id, scope)} on it for each step.
	 */
	static JsonNode encode(Object value) {
		try {
			Field field = ContentPath.class.getDeclaredField("steps");
			field.setAccessible(true);
			JsonNode node = null;
			for (Object step : (List<?>) field.get(value)) {
				Method idOf = step.getClass().getDeclaredMethod("id");
				Method scopeOf = step.getClass().getDeclaredMethod("scope");
				idOf.setAccessible(true);
				scopeOf.setAccessible(true);
				String id = (String) idOf.invoke(step);
				if (node == null) {
					node = switch (id) {
						case "Applications" -> ConformanceCodec.factory("ContentPath", "applications");
						case "Blobs" -> ConformanceCodec.factory("ContentPath", "blobs");
						case "Files" -> ConformanceCodec.factory("ContentPath", "files");
						case "Home" -> ConformanceCodec.factory("ContentPath", "home");
						case "Session" -> ConformanceCodec.factory("ContentPath", "session");
						default -> ConformanceCodec.factory("ContentPath", "root", id);
					};
				}
				else {
					ObjectNode child = (ObjectNode) ConformanceCodec.factory("ContentPath", "child", id,
							scopeOf.invoke(step));
					((ArrayNode) child.get("args")).insert(0, node);
					node = child;
				}
			}
			return node;
		}
		catch (ReflectiveOperationException e) {
			throw new IllegalStateException(e);
		}
	}

	private static Flux<DataBuffer> bytes(String text) {
		return Flux.defer(
				() -> Flux.just(DefaultDataBufferFactory.sharedInstance.wrap(text.getBytes(StandardCharsets.UTF_8))));
	}

	// Paths: plain Java, nothing sent

	@Test
	void buildsPathsByIdInEachScope() {
		assertThat(ContentPath.applications().path()).hasToString("Contents('Applications')");
		assertThat(ContentPath.blobs().path()).hasToString("Contents('Blobs')");
		assertThat(ContentPath.files().path()).hasToString("Contents('Files')");
		assertThat(ContentPath.home().path()).hasToString("Contents('Home')");
		assertThat(ContentPath.session().path()).hasToString("Contents('Session')");
		assertThat(ContentPath.root("Other").path()).hasToString("Contents('Other')");
		ContentPath mine = PLANNING.child("mine", ContentScope.PRIVATE).child("x.blob");
		assertThat(mine.path())
			.hasToString("Contents('Applications')/Contents('Planning')/PrivateContents('mine')/Contents('x.blob')");
		assertThat(mine).hasToString("Applications/Planning/(private) mine/x.blob");
		assertThat(PLANNING.child("Joe's").path())
			.hasToString("Contents('Applications')/Contents('Planning')/Contents('Joe''s')");
		assertThat(NOTES.inBlobs()).isFalse();
		assertThat(ContentPath.blobs().child("a.txt").inBlobs()).isTrue();
		assertThat(ContentPath.files().child("a.txt").inBlobs()).isFalse();
		assertThat(ContentPath.home().child("a.txt").inBlobs()).isFalse();
		assertThat(ContentPath.session().child("a.txt").inBlobs()).isFalse();
		assertThat(PLANNING.child("x"))
			.isEqualTo(ContentPath.root("Applications").child("Planning").child("x", ContentScope.PUBLIC))
			.hasSameHashCodeAs(ContentPath.root("Applications").child("Planning").child("x", ContentScope.PUBLIC))
			.isNotEqualTo(PLANNING.child("x", ContentScope.PRIVATE));
		assertThat(ContentScope.PUBLIC.navigation()).isEqualTo("Contents");
		assertThat(ContentScope.PRIVATE.navigation()).isEqualTo("PrivateContents");
	}

	@Test
	void findsAChildByTheIdOfTheEntryTmOneReturned() {
		Entry made = new DocumentReference(null, "notes.txt.blob", "notes.txt", null, null, null, null, null);
		assertThat(PLANNING.child(made)).isEqualTo(NOTES);
		assertThat(PLANNING.child(made, ContentScope.PRIVATE))
			.isEqualTo(PLANNING.child("notes.txt.blob", ContentScope.PRIVATE));
		// TM1 12 omits ID and keys entries by Name
		Entry v12Entry = new DocumentReference(null, null, "notes.txt", null, null, null, null, null);
		assertThat(PLANNING.child(v12Entry)).isEqualTo(PLANNING.child("notes.txt"));
		assertThat(PLANNING.child(v12Entry, ContentScope.PRIVATE))
			.isEqualTo(PLANNING.child("notes.txt", ContentScope.PRIVATE));
		Entry emptyIdEntry = new DocumentReference(null, "", "notes.txt", null, null, null, null, null);
		assertThat(PLANNING.child(emptyIdEntry)).isEqualTo(PLANNING.child("notes.txt"));
		for (Entry missing : List.of(new DocumentReference(null, null, null, null, null, null, null, null),
				new DocumentReference(null, "", null, null, null, null, null, null),
				new DocumentReference(null, null, "", null, null, null, null, null),
				new DocumentReference(null, "", "", null, null, null, null, null))) {
			assertThatThrownBy(() -> PLANNING.child(missing)).isInstanceOf(IllegalArgumentException.class);
		}
		assertThatThrownBy(() -> PLANNING.child((Entry) null)).isInstanceOf(NullPointerException.class);
		assertThatThrownBy(() -> PLANNING.child(made, null)).isInstanceOf(NullPointerException.class);
		assertThatThrownBy(() -> PLANNING.child((String) null)).isInstanceOf(NullPointerException.class);
		assertThatThrownBy(() -> PLANNING.child("x", null)).isInstanceOf(NullPointerException.class);
		assertThatThrownBy(() -> ContentPath.root(null)).isInstanceOf(NullPointerException.class);
	}

	// Recorded calls

	@Test
	void listsTheRoots() {
		tm1().json(
				"{\"value\":[{\"@odata.type\":\"#ibm.tm1.api.v1.Folder\",\"ID\":\"Applications\",\"Name\":\"Applications\"},"
						+ "{\"@odata.type\":\"#ibm.tm1.api.v1.Folder\",\"ID\":\"Blobs\",\"Name\":\"Blobs\"}]}");
		List<Entry> roots = conformance.call("contents", "roots", ODataQuery.none());
		assertThat(roots).extracting(Entry::name).containsExactly("Applications", "Blobs");
		assertThat(roots).allMatch(Folder.class::isInstance);
		assertThat(tm1().last().key()).isEqualTo("GET Contents");

		tm1().json("{\"value\":[{\"@odata.type\":\"#ibm.tm1.api.v1.Folder\",\"Name\":\"Blobs\"}]}");
		conformance.call("contents", "roots",
				ODataQuery.none().select("Name").filter(Filter.raw("Name eq 'Blobs'")).orderBy("Name"));
		assertThat(tm1().last().target()).isEqualTo("Contents?$select=Name&$filter=Name%20eq%20'Blobs'&$orderby=Name");
	}

	@Test
	void getsAnEntryOfItsOwnKind() {
		tm1().json(
				"{\"@odata.type\":\"#ibm.tm1.api.v1.Link\",\"ID\":\"ibm.extr\",\"Name\":\"ibm\",\"URL\":\"https://www.ibm.com\"}");
		Entry link = conformance.call("contents", "get", PLANNING.child("ibm.extr"), ODataQuery.none());
		assertThat(link).isInstanceOfSatisfying(Link.class, l -> assertThat(l.url()).isEqualTo("https://www.ibm.com"));
		assertThat(tm1().last().key())
			.isEqualTo("GET Contents('Applications')/Contents('Planning')/Contents('ibm.extr')");

		tm1().json("{\"@odata.type\":\"#ibm.tm1.api.v1.CubeReference\",\"ID\":\"}ClientGroups.cube\","
				+ "\"Name\":\"}ClientGroups\",\"Cube\":{\"Name\":\"}ClientGroups\"}}");
		Entry reference = conformance.call("contents", "get", PLANNING.child("}ClientGroups.cube"),
				ODataQuery.none().select("ID", "Name").expand("tm1.CubeReference/Cube", q -> q.select("Name")));
		assertThat(reference).isInstanceOfSatisfying(CubeReference.class,
				r -> assertThat(r.cube().name()).isEqualTo("}ClientGroups"));
		assertThat(tm1().last().target()).isEqualTo(
				"Contents('Applications')/Contents('Planning')/Contents('%7DClientGroups.cube')?$select=ID,Name&$expand=tm1.CubeReference/Cube($select%3DName)");

		tm1().json("{\"@odata.type\":\"#ibm.tm1.api.v1.Folder\",\"ID\":\"Applications\",\"Name\":\"Applications\"}");
		Entry root = conformance.call("contents", "get", ContentPath.applications(), ODataQuery.none());
		assertThat(root).isInstanceOf(Folder.class);
		assertThat(tm1().last().target()).isEqualTo("Contents('Applications')");
	}

	@Test
	void getsAPrivateEntry() {
		tm1().json("{\"@odata.type\":\"#ibm.tm1.api.v1.Folder\",\"ID\":\"mine\",\"Name\":\"mine\"}");
		conformance.call("contents", "get", PLANNING.child("mine", ContentScope.PRIVATE), ODataQuery.none());
		assertThat(tm1().last().target())
			.isEqualTo("Contents('Applications')/Contents('Planning')/PrivateContents('mine')");
	}

	@Test
	void quotesAndEncodesIds() {
		tm1().json("{\"@odata.type\":\"#ibm.tm1.api.v1.DocumentReference\",\"ID\":\"Joe's plan #1 (50%).txt.blob\"}");
		conformance.call("contents", "get", PLANNING.child("Joe's plan #1 (50%).txt.blob"), ODataQuery.none());
		assertThat(tm1().last().target()).isEqualTo(
				"Contents('Applications')/Contents('Planning')/Contents('Joe''s%20plan%20%231%20%2850%25%29.txt.blob')");

		tm1().json("{\"@odata.type\":\"#ibm.tm1.api.v1.Folder\",\"ID\":\"a/b?c&d\"}");
		conformance.call("contents", "get", ContentPath.root("Applications").child("a/b?c&d"), ODataQuery.none());
		assertThat(tm1().last().target()).isEqualTo("Contents('Applications')/Contents('a%2Fb%3Fc%26d')");
	}

	@Test
	void aMissingEntryIsNotFound() {
		tm1().error(404, "278", "'notes.txt' can not be found in collection of type 'Entry'.");
		Throwable error = conformance.fail("contents", "get", PLANNING.child("notes.txt"), ODataQuery.none());
		assertThat(error).isInstanceOf(Tm1NotFoundException.class);
	}

	@Test
	void listsAFoldersPublicAndPrivateEntries() {
		tm1().json("{\"value\":[{\"@odata.type\":\"#ibm.tm1.api.v1.Link\",\"ID\":\"ibm.extr\",\"Name\":\"ibm\"},"
				+ "{\"@odata.type\":\"#ibm.tm1.api.v1.CubeReference\",\"ID\":\"}ClientGroups.cube\",\"Name\":\"}ClientGroups\","
				+ "\"Cube\":{\"Name\":\"}ClientGroups\"}}]}");
		List<Entry> entries = conformance.call("contents", "contents", PLANNING, ContentScope.PUBLIC,
				ODataQuery.none().expand("tm1.CubeReference/Cube", q -> q.select("Name")));
		assertThat(entries).hasSize(2);
		assertThat(entries.get(1)).isInstanceOf(CubeReference.class);
		assertThat(tm1().last().target()).isEqualTo(
				"Contents('Applications')/Contents('Planning')/Contents?$expand=tm1.CubeReference/Cube($select%3DName)");

		tm1().json("{\"value\":[{\"@odata.type\":\"#ibm.tm1.api.v1.Folder\",\"ID\":\"mine\",\"Name\":\"mine\"}],"
				+ "\"@odata.nextLink\":\"Contents('Applications')/Contents('Planning')/PrivateContents?$skiptoken=1\"}");
		tm1().json("{\"value\":[{\"@odata.type\":\"#ibm.tm1.api.v1.Folder\",\"ID\":\"also\",\"Name\":\"also\"}]}");
		List<Entry> mine = conformance.call("contents", "contents", PLANNING, ContentScope.PRIVATE,
				ODataQuery.none().top(1));
		assertThat(mine).extracting(Entry::id).containsExactly("mine", "also");
		assertThat(tm1().requests()).extracting(ConformanceTm1.Recorded::target)
			.endsWith("Contents('Applications')/Contents('Planning')/PrivateContents?$top=1",
					"Contents('Applications')/Contents('Planning')/PrivateContents?$skiptoken=1");
	}

	@Test
	void aPathIsRequired() {
		assertThat(conformance.fail("contents", "contents", null, ContentScope.PUBLIC, ODataQuery.none()))
			.isInstanceOf(NullPointerException.class);
		assertThat(conformance.fail("contents", "get", null, ODataQuery.none()))
			.isInstanceOf(NullPointerException.class);
		assertThat(conformance.fail("contents", "document", null, ODataQuery.none()))
			.isInstanceOf(NullPointerException.class);
		assertThat(conformance.fail("contents", "copy", NOTES, null, ContentScope.PUBLIC, null))
			.isInstanceOf(NullPointerException.class);
		assertThat(tm1().requests()).isEmpty();
	}

	@Test
	void createsFoldersDocumentsLinksAndReferences() {
		tm1().json(201, "{\"@odata.type\":\"#ibm.tm1.api.v1.Folder\",\"ID\":\"Planning\",\"Name\":\"Planning\"}");
		Entry folder = conformance.call("contents", "create", ContentPath.applications(), ContentScope.PUBLIC,
				FolderCreate.builder().name("Planning").build());
		assertThat(folder).isInstanceOf(Folder.class);
		ConformanceTm1.Recorded post = tm1().last();
		assertThat(post.key()).isEqualTo("POST Contents('Applications')/Contents");
		assertThat(post.header("Content-Type")).isEqualTo("application/json");

		tm1().json(201,
				"{\"@odata.type\":\"#ibm.tm1.api.v1.DocumentReference\",\"ID\":\"notes.txt.blob\",\"Name\":\"notes.txt\"}");
		Entry document = conformance.call("contents", "create", PLANNING, ContentScope.PUBLIC,
				DocumentCreate.builder().name("notes.txt").build());
		assertThat(document).as("a document made in an application is a reference")
			.isInstanceOf(DocumentReference.class);
		assertThat(document.id()).isEqualTo("notes.txt.blob");
		assertThat(PLANNING.child(document)).isEqualTo(NOTES);

		tm1().json(201,
				"{\"@odata.type\":\"#ibm.tm1.api.v1.Link\",\"ID\":\"ibm.extr\",\"Name\":\"ibm\",\"URL\":\"https://www.ibm.com\"}");
		conformance.call("contents", "create", PLANNING, ContentScope.PUBLIC,
				LinkCreate.builder().name("ibm").url("https://www.ibm.com").build());

		tm1().json(201,
				"{\"@odata.type\":\"#ibm.tm1.api.v1.CubeReference\",\"ID\":\"}ClientGroups.cube\",\"Name\":\"}ClientGroups\"}");
		conformance.call("contents", "create", PLANNING, ContentScope.PUBLIC,
				CubeReferenceCreate.builder()
					.name("}ClientGroups")
					.bindCube(ODataPath.of("Cubes").key("}ClientGroups"))
					.build());
		assertThat(tm1().last().json().get("Cube@odata.bind").asString()).isEqualTo("Cubes('%7DClientGroups')");

		tm1().json(201, "{\"@odata.type\":\"#ibm.tm1.api.v1.Folder\",\"ID\":\"mine\",\"Name\":\"mine\"}");
		conformance.call("contents", "create", PLANNING, ContentScope.PRIVATE,
				FolderCreate.builder().name("mine").build());
		assertThat(tm1().last().key()).isEqualTo("POST Contents('Applications')/Contents('Planning')/PrivateContents");
	}

	@Test
	void aNameTakenIsAConflict() {
		tm1().error(409, "1", "An entry named 'Planning' already exists.");
		Throwable error = conformance.fail("contents", "create", ContentPath.applications(), ContentScope.PUBLIC,
				FolderCreate.builder().name("Planning").build());
		assertThat(error).isInstanceOf(Tm1ConflictException.class);
	}

	@Test
	void deletesAnEntry() {
		tm1().status(204);
		Object none = conformance.call("contents", "delete", PLANNING);
		assertThat(none).isNull();
		assertThat(tm1().last().key()).isEqualTo("DELETE Contents('Applications')/Contents('Planning')");

		tm1().error(404, "278", "'gone' can not be found in collection of type 'Entry'.");
		assertThat(conformance.fail("contents", "delete", PLANNING.child("gone", ContentScope.PRIVATE)))
			.isInstanceOf(Tm1NotFoundException.class);
		assertThat(tm1().last().key())
			.isEqualTo("DELETE Contents('Applications')/Contents('Planning')/PrivateContents('gone')");
	}

	@Test
	void findsTheFolderAnEntryIsIn() {
		tm1().json("{\"ID\":\"Planning\",\"Name\":\"Planning\"}");
		Folder folder = conformance.call("contents", "containedBy", PLANNING.child("ibm.extr"),
				ODataQuery.none().select("ID"));
		assertThat(folder.id()).isEqualTo("Planning");
		assertThat(tm1().last().target())
			.isEqualTo("Contents('Applications')/Contents('Planning')/Contents('ibm.extr')/ContainedBy?$select=ID");
	}

	@Test
	void listsAnEntrysLocalizedAttributes() {
		tm1().json("{\"value\":[{\"LocaleID\":\"fr\",\"Attributes\":{\"Caption\":\"Planification\"}}]}");
		List<LocalizedAttributes> attributes = conformance.call("contents", "localizedAttributes", PLANNING,
				ODataQuery.none().filter(Filter.raw("LocaleID eq 'fr'")));
		assertThat(attributes).extracting(LocalizedAttributes::localeID).containsExactly("fr");
		assertThat(tm1().last().target()).isEqualTo(
				"Contents('Applications')/Contents('Planning')/LocalizedAttributes?$filter=LocaleID%20eq%20'fr'");

		tm1().json("{\"value\":[]}");
		List<LocalizedAttributes> none = conformance.call("contents", "localizedAttributes", NOTES, ODataQuery.none());
		assertThat(none).isEmpty();
	}

	@Test
	void copiesAnEntryNamedOrAsItIs() {
		ContentPath other = ContentPath.applications().child("Other");
		tm1().json(201,
				"{\"@odata.type\":\"#ibm.tm1.api.v1.DocumentReference\",\"ID\":\"copy.txt.blob\",\"Name\":\"copy.txt\"}");
		Entry copy = conformance.call("contents", "copy", NOTES, PLANNING, ContentScope.PUBLIC, "copy.txt");
		assertThat(copy.id()).isEqualTo("copy.txt.blob");
		ConformanceTm1.Recorded post = tm1().last();
		assertThat(post.key())
			.isEqualTo("POST Contents('Applications')/Contents('Planning')/Contents('notes.txt.blob')/tm1.Copy");
		assertThat(post.text()).isEqualTo(
				"{\"Target@odata.bind\":\"Contents('Applications')/Contents('Planning')\",\"Private\":false,\"Name\":\"copy.txt\"}");

		tm1().json(201, "{\"@odata.type\":\"#ibm.tm1.api.v1.DocumentReference\",\"ID\":\"notes.txt.blob\"}");
		conformance.call("contents", "copy", NOTES, other.child("mine", ContentScope.PRIVATE), ContentScope.PRIVATE,
				null);
		assertThat(tm1().last().text()).isEqualTo(
				"{\"Target@odata.bind\":\"Contents('Applications')/Contents('Other')/PrivateContents('mine')\",\"Private\":true}");
	}

	@Test
	void movesAnEntry() {
		ContentPath other = ContentPath.applications().child("Other");
		tm1().json("{\"@odata.type\":\"#ibm.tm1.api.v1.Link\",\"ID\":\"ibm.extr\"}");
		Entry moved = conformance.call("contents", "move", PLANNING.child("ibm.extr"), other, ContentScope.PUBLIC,
				null);
		assertThat(moved).isInstanceOf(Link.class);
		ConformanceTm1.Recorded post = tm1().last();
		assertThat(post.key())
			.isEqualTo("POST Contents('Applications')/Contents('Planning')/Contents('ibm.extr')/tm1.Move");
		assertThat(post.text())
			.isEqualTo("{\"Target@odata.bind\":\"Contents('Applications')/Contents('Other')\",\"Private\":false}");

		tm1().json("{\"@odata.type\":\"#ibm.tm1.api.v1.Link\",\"ID\":\"renamed.extr\"}");
		conformance.call("contents", "move", PLANNING.child("ibm.extr"), other, ContentScope.PRIVATE, "renamed");
		assertThat(tm1().last().text()).isEqualTo(
				"{\"Target@odata.bind\":\"Contents('Applications')/Contents('Other')\",\"Private\":true,\"Name\":\"renamed\"}");
	}

	@Test
	void aMoveIntoAMissingFolderIsNotFound() {
		tm1().error(404, "278", "'Nowhere' can not be found in collection of type 'Entry'.");
		Throwable error = conformance.fail("contents", "move", NOTES, ContentPath.applications().child("Nowhere"),
				ContentScope.PUBLIC, null);
		assertThat(error).isInstanceOf(Tm1NotFoundException.class);
	}

	@Test
	void findsTheDocumentBehindAReferenceOrInBlobs() {
		tm1().json("{\"ID\":\"notes_20261122125939.txt\",\"Name\":\"notes_20261122125939.txt\",\"Size\":11,"
				+ "\"LastUpdated\":\"2026-11-22T12:59:39Z\"}");
		Document document = conformance.call("contents", "document", NOTES, ODataQuery.none());
		assertThat(document.size()).isEqualTo(11);
		assertThat(tm1().last().target()).isEqualTo(
				"Contents('Applications')/Contents('Planning')/Contents('notes.txt.blob')/tm1.DocumentReference/Document");

		tm1().json("{\"Size\":11}");
		conformance.call("contents", "document", ContentPath.blobs().child("notes_20261122125939.txt"),
				ODataQuery.none().select("Size"));
		assertThat(tm1().last().target())
			.isEqualTo("Contents('Blobs')/Contents('notes_20261122125939.txt')/tm1.Document?$select=Size");
	}

	@Test
	void readsADocumentsContent() {
		tm1().bytes("hello there".getBytes(StandardCharsets.UTF_8));
		byte[] content = conformance.call("contents", "content", NOTES);
		assertThat(new String(content, StandardCharsets.UTF_8)).isEqualTo("hello there");
		ConformanceTm1.Recorded get = tm1().last();
		assertThat(get.key()).isEqualTo(
				"GET Contents('Applications')/Contents('Planning')/Contents('notes.txt.blob')/tm1.DocumentReference/Document/Content");

		tm1().bytes(new byte[] { 0, 1, 2, (byte) 0xff });
		byte[] blob = conformance.call("contents", "content", ContentPath.blobs().child("notes_1.bin"));
		assertThat(blob).containsExactly(0, 1, 2, 0xff);
		assertThat(tm1().last().target()).isEqualTo("Contents('Blobs')/Contents('notes_1.bin')/tm1.Document/Content");
	}

	@Test
	void anEmptyDocumentHasNoContent() {
		tm1().status(200);
		byte[] content = conformance.call("contents", "content", NOTES);
		assertThat(content).isEmpty();
	}

	@Test
	void uploadsADocumentsContent() {
		tm1().status(204);
		Object none = conformance.call("contents", "upload", NOTES, bytes("hello there"));
		assertThat(none).isNull();
		ConformanceTm1.Recorded put = tm1().last();
		assertThat(put.key()).isEqualTo(
				"PUT Contents('Applications')/Contents('Planning')/Contents('notes.txt.blob')/tm1.DocumentReference/Document/Content");
		assertThat(put.text()).isEqualTo("hello there");

		tm1().status(204);
		conformance.call("contents", "upload", ContentPath.blobs().child("notes_1.txt"), bytes("x"));
		assertThat(tm1().last().key()).isEqualTo("PUT Contents('Blobs')/Contents('notes_1.txt')/tm1.Document/Content");
	}

	@Test
	void findsReadsAndUploadsDocumentsInTm112DirectRoots() {
		ContentPath fileDoc = ContentPath.files().child("reports").child("q1.csv");
		tm1().json("{\"Name\":\"q1.csv\",\"Size\":7}");
		Document doc = conformance.call("contents", "document", fileDoc, ODataQuery.none().select("Name", "Size"));
		assertThat(doc.size()).isEqualTo(7);
		assertThat(tm1().last().target())
			.isEqualTo("Contents('Files')/Contents('reports')/Contents('q1.csv')/tm1.Document?$select=Name,Size");

		tm1().bytes("a,b\n1,2".getBytes(StandardCharsets.UTF_8));
		byte[] fileContent = conformance.call("contents", "content", ContentPath.home().child("scratch.txt"));
		assertThat(new String(fileContent, StandardCharsets.UTF_8)).isEqualTo("a,b\n1,2");
		assertThat(tm1().last().key()).isEqualTo("GET Contents('Home')/Contents('scratch.txt')/tm1.Document/Content");

		tm1().status(204);
		conformance.call("contents", "upload", ContentPath.session().child("temp.bin"), bytes("ok"));
		assertThat(tm1().last().key()).isEqualTo("PUT Contents('Session')/Contents('temp.bin')/tm1.Document/Content");

		// Case-insensitive Applications still routes through DocumentReference; other
		// custom roots route directly to Document
		tm1().json("{\"Size\":4}");
		conformance.call("contents", "document", ContentPath.root("applications").child("Planning").child("notes.txt"),
				ODataQuery.none());
		assertThat(tm1().last().target()).isEqualTo(
				"Contents('applications')/Contents('Planning')/Contents('notes.txt')/tm1.DocumentReference/Document");

		tm1().json("{\"Size\":5}");
		conformance.call("contents", "document", ContentPath.root("Custom").child("data.bin"), ODataQuery.none());
		assertThat(tm1().last().target()).isEqualTo("Contents('Custom')/Contents('data.bin')/tm1.Document");
	}

	@Test
	void uploadsInPartsAndCompletesOnTm1V12() {
		tm1().schema("12.6.0").productVersion("12.6.7");
		ContentPath fileDoc = ContentPath.files().child("reports").child("big.bin");

		tm1().json("{\"UploadID\":\"71cb2ee7\"}");
		MultipartUpload upload = conformance.call("contents", "createMultipartUpload", fileDoc);
		assertThat(upload.uploadID()).isEqualTo("71cb2ee7");
		assertThat(tm1().last().key()).isEqualTo(
				"POST Contents('Files')/Contents('reports')/Contents('big.bin')/tm1.Document/Content/mpu.CreateMultipartUpload");

		tm1().json("{\"@odata.etag\":\"e1\",\"PartNumber\":\"p1\",\"Size\":6}");
		MultipartUploadPart part1 = conformance.call("contents", "uploadPart", fileDoc, "71cb2ee7", bytes("hello "));
		assertThat(part1).isEqualTo(new MultipartUploadPart("e1", "p1", 6L));
		assertThat(tm1().last().key()).isEqualTo(
				"POST Contents('Files')/Contents('reports')/Contents('big.bin')/tm1.Document/Content/!uploads('71cb2ee7')/Parts");
		assertThat(tm1().last().text()).isEqualTo("hello ");

		tm1().json("{\"@odata.etag\":\"e2\",\"PartNumber\":\"p2\",\"Size\":6}");
		MultipartUploadPart part2 = conformance.call("contents", "uploadPart", fileDoc, "71cb2ee7", bytes("world!"));
		assertThat(part2).isEqualTo(new MultipartUploadPart("e2", "p2", 6L));

		tm1().json(
				"{\"value\":[{\"@odata.etag\":\"e1\",\"PartNumber\":\"p1\",\"Size\":6},{\"@odata.etag\":\"e2\",\"PartNumber\":\"p2\",\"Size\":6}]}");
		List<MultipartUploadPart> listed = conformance.call("contents", "multipartUploadParts", fileDoc, "71cb2ee7");
		assertThat(listed).containsExactly(part1, part2);
		assertThat(tm1().last().key()).isEqualTo(
				"GET Contents('Files')/Contents('reports')/Contents('big.bin')/tm1.Document/Content/!uploads('71cb2ee7')/Parts");

		tm1().json("{\"value\":\"430ce34d020724ed75a196dfc2ad67c77772d169\"}");
		String sha1 = conformance.call("contents", "completeMultipartUpload", fileDoc, "71cb2ee7",
				List.of(part1, part2));
		assertThat(sha1).isEqualTo("430ce34d020724ed75a196dfc2ad67c77772d169");
		ConformanceTm1.Recorded complete = tm1().last();
		assertThat(complete.key()).isEqualTo(
				"POST Contents('Files')/Contents('reports')/Contents('big.bin')/tm1.Document/Content/!uploads('71cb2ee7')/mpu.Complete");
		assertThat(complete.json().path("Parts").size()).isEqualTo(2);
		assertThat(complete.json().path("Parts").get(0).path("PartNumber").asString()).isEqualTo("p1");
		assertThat(complete.json().path("Parts").get(0).path("ETag").asString()).isEqualTo("e1");
		assertThat(complete.json().path("Parts").get(1).path("PartNumber").asString()).isEqualTo("p2");
		assertThat(complete.json().path("Parts").get(1).path("ETag").asString()).isEqualTo("e2");

		// DocumentReference under Applications routes through
		// tm1.DocumentReference/Document/Content
		tm1().json("{\"UploadID\":\"30f1383b\"}");
		MultipartUpload refUpload = conformance.call("contents", "createMultipartUpload", NOTES);
		assertThat(refUpload.uploadID()).isEqualTo("30f1383b");
		assertThat(tm1().last().key()).isEqualTo(
				"POST Contents('Applications')/Contents('Planning')/Contents('notes.txt.blob')/tm1.DocumentReference/Document/Content/mpu.CreateMultipartUpload");
	}

	@Test
	void abortsAMultipartUploadOnTm1V12() {
		tm1().schema("12.6.0").productVersion("12.6.7");
		ContentPath fileDoc = ContentPath.files().child("abort.bin");

		tm1().status(204);
		Object none = conformance.call("contents", "abortMultipartUpload", fileDoc, "758f4313");
		assertThat(none).isNull();
		assertThat(tm1().last().key())
			.isEqualTo("DELETE Contents('Files')/Contents('abort.bin')/tm1.Document/Content/!uploads('758f4313')");
	}

	@Test
	void refusesMultipartUploadsOnTm1V11() {
		ContentPath fileDoc = ContentPath.files().child("big.bin");
		Throwable createError = conformance.fail("contents", "createMultipartUpload", fileDoc);
		assertThat(createError).isInstanceOf(Tm1UnsupportedOperationException.class);
		Throwable partError = conformance.fail("contents", "uploadPart", fileDoc, "u1", bytes("x"));
		assertThat(partError).isInstanceOf(Tm1UnsupportedOperationException.class);
		Throwable listError = conformance.fail("contents", "multipartUploadParts", fileDoc, "u1");
		assertThat(listError).isInstanceOf(Tm1UnsupportedOperationException.class);
		Throwable completeError = conformance.fail("contents", "completeMultipartUpload", fileDoc, "u1",
				List.of(new MultipartUploadPart("e1", "p1", null)));
		assertThat(completeError).isInstanceOf(Tm1UnsupportedOperationException.class);
		Throwable abortError = conformance.fail("contents", "abortMultipartUpload", fileDoc, "u1");
		assertThat(abortError).isInstanceOf(Tm1UnsupportedOperationException.class);
		assertThat(tm1().requests()).isEmpty();
	}

	@Test
	void validatesMultipartUploadArguments() {
		ContentPath fileDoc = ContentPath.files().child("big.bin");
		assertThat(conformance.fail("contents", "uploadPart", fileDoc, "  ", bytes("x")))
			.isInstanceOf(IllegalArgumentException.class);
		assertThat(conformance.fail("contents", "multipartUploadParts", fileDoc, "  "))
			.isInstanceOf(IllegalArgumentException.class);
		assertThat(conformance.fail("contents", "completeMultipartUpload", fileDoc, " ",
				List.of(new MultipartUploadPart("e1", "p1", null))))
			.isInstanceOf(IllegalArgumentException.class);
		assertThat(conformance.fail("contents", "completeMultipartUpload", fileDoc, "u1", List.of()))
			.isInstanceOf(IllegalArgumentException.class);
		assertThat(conformance.fail("contents", "completeMultipartUpload", fileDoc, "u1",
				List.of(new MultipartUploadPart("e1", "  ", null))))
			.isInstanceOf(IllegalArgumentException.class);
		assertThat(conformance.fail("contents", "completeMultipartUpload", fileDoc, "u1",
				List.of(new MultipartUploadPart("", "p1", null))))
			.isInstanceOf(IllegalArgumentException.class);
		assertThat(conformance.fail("contents", "abortMultipartUpload", fileDoc, ""))
			.isInstanceOf(IllegalArgumentException.class);
		assertThat(tm1().requests()).isEmpty();
	}

	@Test
	void rejectsMalformedCompleteMultipartUploadResponses() {
		tm1().schema("12.6.0").productVersion("12.6.7");
		ContentPath fileDoc = ContentPath.files().child("big.bin");
		List<MultipartUploadPart> parts = List.of(new MultipartUploadPart("e1", "p1", null));

		tm1().json("{}");
		assertThat(conformance.fail("contents", "completeMultipartUpload", fileDoc, "u1", parts))
			.isInstanceOf(Tm1ProtocolException.class);

		tm1().json("{\"value\":123}");
		assertThat(conformance.fail("contents", "completeMultipartUpload", fileDoc, "u1", parts))
			.isInstanceOf(Tm1ProtocolException.class);

		tm1().status(204);
		assertThat(conformance.fail("contents", "completeMultipartUpload", fileDoc, "u1", parts))
			.isInstanceOf(Tm1ProtocolException.class);
	}

}
