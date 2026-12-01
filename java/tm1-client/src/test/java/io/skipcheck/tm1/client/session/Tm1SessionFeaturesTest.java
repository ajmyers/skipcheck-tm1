// SPDX-License-Identifier: Apache-2.0

package io.skipcheck.tm1.client.session;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;

import org.junit.jupiter.api.Test;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.web.reactive.function.client.ClientResponse;

import io.skipcheck.tm1.client.Tm1Request;
import io.skipcheck.tm1.client.error.Tm1UnsupportedOperationException;
import io.skipcheck.tm1.client.metadata.MetadataSnapshot;
import io.skipcheck.tm1.client.model.Tm1Operations;
import io.skipcheck.tm1.client.odata.ODataPath;
import io.skipcheck.tm1.client.odata.ODataQuery;
import io.skipcheck.tm1.client.version.Tm1SupportMode;
import io.skipcheck.tm1.client.version.Tm1SupportStatus;
import io.skipcheck.tm1.client.version.Tm1SupportWarning;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.test.StepVerifier;
import tools.jackson.databind.JsonNode;

/**
 * Each request's features, derived from the request and checked before it's sent (#506),
 * against {@link FakeTm1} serving TM1 12.6.7 and the generated facts.
 */
class Tm1SessionFeaturesTest {

	private static final String VERSION = "GET Server?$select=ProductVersion";

	private final FakeTm1 tm1 = new FakeTm1()
		.on(VERSION, r -> Mono.just(FakeTm1.json(200, "{\"ProductVersion\":\"12.6.7\"}")))
		.on("GET $metadata", r -> Mono.just(xml(MetadataSnapshot.text("12.6.0").orElseThrow())))
		.on("GET ActiveConfiguration/Administration/LegacyTransactionLog", r -> Mono.just(FakeTm1.status(204)))
		.on("GET Threads", r -> Mono.just(FakeTm1.json(200, "{\"value\":[]}")))
		.on("GET Cubes", r -> Mono.just(FakeTm1.json(200, "{\"value\":[]}")))
		.on("PATCH Users('alice')", r -> Mono.just(FakeTm1.status(204)))
		.on("PATCH StaticConfiguration", r -> Mono.just(FakeTm1.status(204)))
		.on("POST Cubes('Sales')/tm1.Unload", r -> Mono.just(FakeTm1.status(204)));

	private final List<Tm1SupportWarning> heard = new CopyOnWriteArrayList<>();

	@Test
	void sendsAReadThatAnswersWithNothingAndWarns() {
		Tm1Session session = tm1.session(Tm1Session.builder().onWarning(heard::add));
		StepVerifier.create(session.stream(Tm1Request.list(ODataPath.of("Threads"), ODataQuery.none(), JsonNode.class)))
			.verifyComplete();
		assertThat(tm1.requests("GET Threads")).hasSize(1);
		assertThat(heard).singleElement().satisfies(w -> {
			assertThat(w.feature()).isEqualTo("EntitySet Threads");
			assertThat(w.status()).isEqualTo(Tm1SupportStatus.INERT);
		});
	}

	@Test
	void refusesAWriteTheVersionRejectsWithoutSendingIt() {
		Tm1Session session = tm1.session();
		StepVerifier
			.create(session.execute(Tm1Request.patch(ODataPath.of("Users").key("alice"), Map.of("Enabled", false))))
			.expectErrorSatisfies(e -> assertThat(e).isInstanceOfSatisfying(Tm1UnsupportedOperationException.class,
					u -> assertThat(u.missing()).isEqualTo("Patch User/Enabled")))
			.verify();
		assertThat(tm1.requests("PATCH Users('alice')")).isEmpty();
	}

	@Test
	void warnsAboutANestedSettingTheVersionDrops() {
		Tm1Session session = tm1.session(Tm1Session.builder().onWarning(heard::add));
		StepVerifier.create(session.execute(Tm1Request.patch(ODataPath.of("StaticConfiguration"),
				Map.of("Administration", Map.of("StartupChores", "Nightly")))))
			.verifyComplete();
		assertThat(tm1.requests("PATCH StaticConfiguration")).hasSize(1);
		assertThat(heard).extracting(Tm1SupportWarning::feature)
			.containsExactly("Patch ServerSettings/Administration/StartupChores");
	}

	@Test
	@SuppressWarnings("deprecation") // Unload is deprecated in TM1 schema 12.0.0, and
										// refused
	void refusesAnOperationTheVersionRefuses() {
		Tm1Session session = tm1.session();
		StepVerifier
			.create(session
				.execute(Tm1Request.post(ODataPath.of("Cubes").key("Sales").action("tm1.Unload"), Map.of(), Void.class)
					.requires(Tm1Operations.CUBE_UNLOAD)))
			.expectErrorSatisfies(e -> assertThat(e).isInstanceOfSatisfying(Tm1UnsupportedOperationException.class,
					u -> assertThat(u.missing()).isEqualTo("Action Cube/Unload")))
			.verify();
		assertThat(tm1.requests("POST Cubes('Sales')/tm1.Unload")).isEmpty();
	}

	@Test
	void sendsEverythingWhenOff() {
		Tm1Session session = tm1.session(Tm1Session.builder().supportMode(Tm1SupportMode.OFF).onWarning(heard::add));
		StepVerifier
			.create(session.execute(Tm1Request.patch(ODataPath.of("Users").key("alice"), Map.of("Enabled", false))))
			.verifyComplete();
		assertThat(tm1.requests("PATCH Users('alice')")).hasSize(1);
		assertThat(heard).isEmpty();
	}

	@Test
	void readsNothingWhenNoFactCouldMatch() {
		StepVerifier
			.create(tm1.session().stream(Tm1Request.list(ODataPath.of("Cubes"), ODataQuery.none(), JsonNode.class)))
			.verifyComplete();
		assertThat(tm1.requests(VERSION)).isEmpty();
		assertThat(tm1.requests("GET $metadata")).isEmpty();
	}

	@Test
	void sendsARequestUncheckedWhenWhatTheCheckNeedsCantBeRead() {
		tm1.on(VERSION, r -> Mono.just(FakeTm1.json(503, "{\"error\":{\"code\":\"\",\"message\":\"Busy\"}}")));
		Tm1Session session = tm1.session(Tm1Session.builder().onWarning(heard::add));
		StepVerifier.create(session.stream(Tm1Request.list(ODataPath.of("Threads"), ODataQuery.none(), JsonNode.class)))
			.verifyComplete();
		assertThat(tm1.requests("GET Threads")).hasSize(1);
		assertThat(heard).isEmpty();
	}

	@Test
	void aBatchedCallIsCheckedAsTheViewThatQueuedItSays() {
		tm1.on("POST $batch", r -> Mono.just(FakeTm1.json(200, "{\"responses\":[{\"id\":\"1\",\"status\":204}]}")));
		Tm1SessionBatch batch = tm1.session().batch();
		Mono<Void> sent = batch.session()
			.withSupportMode(Tm1SupportMode.OFF)
			.execute(Tm1Request.patch(ODataPath.of("Users").key("alice"), Map.of("Enabled", false)));
		StepVerifier.create(Mono.when(batch.run(), sent)).verifyComplete();
		assertThat(FakeTm1.bodyText(tm1.requests("POST $batch").get(0))).contains("Users");
	}

	@Test
	void sendsACallUnderAReadFactThatIsntARead() {
		tm1.on("POST Threads('7')/tm1.CancelOperation", r -> Mono.just(FakeTm1.status(204)));
		Tm1Session session = tm1.session(Tm1Session.builder().supportMode(Tm1SupportMode.STRICT));
		StepVerifier
			.create(session.execute(Tm1Request.post(ODataPath.of("Threads").key("7").action("tm1.CancelOperation"),
					Map.of(), Void.class)))
			.verifyComplete();
		assertThat(tm1.requests("POST Threads('7')/tm1.CancelOperation")).hasSize(1);
	}

	@Test
	void failsOnlyTheRefusedEntryOfABatch() {
		tm1.on("POST $batch", r -> Mono
			.just(FakeTm1.json(200, "{\"responses\":[{\"id\":\"2\",\"status\":200,\"body\":{\"value\":[]}}]}")));
		Tm1SessionBatch batch = tm1.session().batch();
		Mono<Void> refused = batch.session()
			.execute(Tm1Request.patch(ODataPath.of("Users").key("alice"), Map.of("Enabled", false)));
		Flux<JsonNode> cubes = batch.session()
			.stream(Tm1Request.list(ODataPath.of("Cubes"), ODataQuery.none(), JsonNode.class));
		StepVerifier
			.create(Mono.when(batch.run(),
					refused.onErrorResume(Tm1UnsupportedOperationException.class, e -> Mono.empty()), cubes.then()))
			.verifyComplete();
		assertThat(FakeTm1.bodyText(tm1.requests("POST $batch").get(0))).doesNotContain("Users").contains("Cubes");
	}

	private static ClientResponse xml(String body) {
		return ClientResponse.create(HttpStatus.OK)
			.header(HttpHeaders.CONTENT_TYPE, "application/xml")
			.body(body)
			.build();
	}

}
