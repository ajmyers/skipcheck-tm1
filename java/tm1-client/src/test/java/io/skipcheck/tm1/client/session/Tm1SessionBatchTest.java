// SPDX-License-Identifier: Apache-2.0

package io.skipcheck.tm1.client.session;

import static io.skipcheck.tm1.client.session.FakeTm1.json;
import static org.assertj.core.api.Assertions.assertThat;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;
import org.springframework.web.reactive.function.client.ClientRequest;

import io.skipcheck.tm1.client.Tm1Request;
import io.skipcheck.tm1.client.error.Tm1NotFoundException;
import io.skipcheck.tm1.client.error.Tm1ProtocolException;
import io.skipcheck.tm1.client.odata.ODataPath;
import io.skipcheck.tm1.client.odata.ODataQuery;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.test.StepVerifier;
import tools.jackson.databind.JsonNode;

/**
 * Tm1Session.batch: requests queued, sent as one JSON $batch, each with its own result.
 */
class Tm1SessionBatchTest {

	private static final String BATCH = "POST $batch";

	@Test
	void sendsQueuedRequestsTogetherAndHandsEachItsResult() {
		FakeTm1 tm1 = new FakeTm1().on(BATCH, request -> Mono.just(json(200, """
				{"responses":[
				 {"id":"1","status":200,"body":{"Name":"Sales"}},
				 {"id":"2","status":404,"body":{"error":{"code":"278","message":"'Nope' can not be found"}}},
				 {"id":"3","status":200,"body":{"value":[{"Name":"a"},{"Name":"b"}]}},
				 {"id":"4","status":204}
				]}""")));
		Tm1SessionBatch batch = tm1.session().batch();
		Tm1Session queued = batch.session();
		Mono<JsonNode> sales = queued
			.execute(Tm1Request.get(ODataPath.of("Cubes").key("Sales"), ODataQuery.none(), JsonNode.class));
		Mono<JsonNode> nope = queued
			.execute(Tm1Request.get(ODataPath.of("Cubes").key("Nope"), ODataQuery.none(), JsonNode.class));
		List<JsonNode> listed = new ArrayList<>();
		queued.stream(Tm1Request.list(ODataPath.of("Cubes"), ODataQuery.none(), JsonNode.class)).subscribe(listed::add);
		Mono<Void> deleted = queued.execute(Tm1Request.delete(ODataPath.of("Cubes").key("Old")));
		assertThat(batch.size()).isEqualTo(4);
		assertThat(tm1.requests(BATCH)).as("nothing sent before run").isEmpty();

		StepVerifier.create(batch.run()).verifyComplete();
		StepVerifier.create(sales)
			.assertNext(c -> assertThat(c.path("Name").asString()).isEqualTo("Sales"))
			.verifyComplete();
		StepVerifier.create(nope).expectError(Tm1NotFoundException.class).verify();
		StepVerifier.create(deleted).verifyComplete();
		assertThat(listed).extracting(n -> n.path("Name").asString()).containsExactly("a", "b");

		assertThat(tm1.requests(BATCH)).as("one $batch").hasSize(1);
	}

	@Test
	void refusesCallsAfterItRan() {
		FakeTm1 tm1 = new FakeTm1().on(BATCH, request -> Mono.just(json(200, "{\"responses\":[]}")));
		Tm1SessionBatch batch = tm1.session().batch();
		StepVerifier.create(batch.run()).verifyComplete();
		StepVerifier.create(batch.session().execute(Tm1Request.delete(ODataPath.of("Cubes").key("x"))))
			.expectError(IllegalStateException.class)
			.verify();
		StepVerifier.create(batch.run()).expectError(IllegalStateException.class).verify();
	}

	@Test
	void refusesACallWhoseBodyCantBeWrittenAndStillRunsTheRest() {
		FakeTm1 tm1 = new FakeTm1().on(BATCH,
				request -> Mono.just(json(200, "{\"responses\":[{\"id\":\"1\",\"status\":204}]}")));
		Tm1SessionBatch batch = tm1.session().batch();
		Mono<Void> deleted = batch.session().execute(Tm1Request.delete(ODataPath.of("Cubes").key("Old")));
		Mono<JsonNode> unwritable = batch.session()
			.execute(Tm1Request.post(ODataPath.of("Cubes"), "not json".getBytes(StandardCharsets.UTF_8),
					JsonNode.class));

		StepVerifier.create(unwritable).expectError(IllegalArgumentException.class).verify(Duration.ofSeconds(5));
		assertThat(batch.size()).as("never queued").isEqualTo(1);
		StepVerifier.create(batch.run()).expectComplete().verify(Duration.ofSeconds(5));
		StepVerifier.create(deleted).expectComplete().verify(Duration.ofSeconds(5));
	}

	@Test
	void failsEveryCallWhenTm1AnswersTheBatchWithNoBody() {
		FakeTm1 tm1 = new FakeTm1().on(BATCH, request -> Mono.just(FakeTm1.status(200)));
		Tm1SessionBatch batch = tm1.session().batch();
		Mono<Void> first = batch.session().execute(Tm1Request.delete(ODataPath.of("Cubes").key("a")));
		Mono<Void> second = batch.session().execute(Tm1Request.delete(ODataPath.of("Cubes").key("b")));

		StepVerifier.create(batch.run()).expectComplete().verify(Duration.ofSeconds(5));
		StepVerifier.create(first).expectError(Tm1ProtocolException.class).verify(Duration.ofSeconds(5));
		StepVerifier.create(second).expectError(Tm1ProtocolException.class).verify(Duration.ofSeconds(5));
	}

	@Test
	void followsANextLinkInAnAnswer() {
		FakeTm1 tm1 = new FakeTm1().on(BATCH, request -> Mono.just(json(200, """
				{"responses":[
				 {"id":"1","status":200,"body":{"value":[{"Name":"a"}],"@odata.nextLink":"Cubes?$skiptoken=2"}}
				]}""")))
			.on("GET Cubes?$skiptoken=2", request -> Mono.just(json(200, "{\"value\":[{\"Name\":\"b\"}]}")));
		Tm1SessionBatch batch = tm1.session().batch();
		Flux<String> names = batch.session()
			.stream(Tm1Request.list(ODataPath.of("Cubes"), ODataQuery.none(), JsonNode.class))
			.map(cube -> cube.path("Name").asString());

		StepVerifier.create(batch.run()).expectComplete().verify(Duration.ofSeconds(5));
		StepVerifier.create(names).expectNext("a", "b").expectComplete().verify(Duration.ofSeconds(5));
	}

	/**
	 * A next link in a batch's answer is followed outside the batch, as in
	 * {@code Tm1SessionTest.followsANextLinkWithAGetWithoutTheBody}: with a GET, with no
	 * body, the request's headers but those about a body and its conditions, and its
	 * timeout.
	 */
	@Test
	void followsANextLinkInABatchWithAGetWithoutTheBody() {
		String next = "GET Cubes('Sales')/tm1.CheckFeeders?$skiptoken=2";
		FakeTm1 tm1 = new FakeTm1()
			.on(BATCH,
					request -> Mono.just(json(200,
							"""
									{"responses":[
									 {"id":"1","status":200,"body":{"value":[{"Name":"a"}],"@odata.nextLink":"Cubes('Sales')/tm1.CheckFeeders?$skiptoken=2"}}
									]}""")))
			.on(next, request -> Mono.just(json(200, "{\"value\":[{\"Name\":\"b\"}]}")));
		Tm1Request<JsonNode> check = Tm1Request
			.postList(ODataPath.of("Cubes").key("Sales").action("tm1.CheckFeeders"), Map.of(), JsonNode.class)
			.withHeader("X-Trace", "t1")
			.withHeader("If-Match", "*")
			.withHeader("Content-Type", "application/json")
			.withTimeout(Duration.ofSeconds(10));
		Tm1SessionBatch batch = tm1.session().batch();
		Flux<String> names = batch.session().stream(check).map(d -> d.path("Name").asString());

		StepVerifier.create(batch.run()).expectComplete().verify(Duration.ofSeconds(5));
		StepVerifier.create(names).expectNext("a", "b").expectComplete().verify(Duration.ofSeconds(5));

		assertThat(tm1.requests()).extracting(FakeTm1::key)
			.containsOnlyOnce(BATCH, next)
			.doesNotContain("POST Cubes('Sales')/tm1.CheckFeeders?$skiptoken=2");
		ClientRequest page = tm1.requests(next).get(0);
		assertThat(FakeTm1.bodyText(page)).isEmpty();
		assertThat(page.headers().getContentType()).isNull();
		assertThat(page.headers().getFirst("If-Match")).isNull();
		assertThat(page.headers().getFirst("X-Trace")).isEqualTo("t1");
		assertThat(FakeTm1.responseTimeout(page)).isEqualTo(Duration.ofSeconds(10));
	}

	@Test
	void splitsABigQueue() {
		FakeTm1 tm1 = new FakeTm1().on(BATCH, request -> Mono.just(json(200, "{\"responses\":[]}")));
		Tm1SessionBatch batch = tm1.session().batch();
		for (int i = 0; i < 5; i++) {
			batch.session().execute(Tm1Request.delete(ODataPath.of("Cubes").key("c" + i))).subscribe(null, e -> {
			});
		}
		StepVerifier.create(batch.run(2)).verifyComplete();
		assertThat(tm1.requests(BATCH)).hasSize(3);
	}

}
