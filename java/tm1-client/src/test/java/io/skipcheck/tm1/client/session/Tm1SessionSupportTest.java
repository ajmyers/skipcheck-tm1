// SPDX-License-Identifier: Apache-2.0

package io.skipcheck.tm1.client.session;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

import org.junit.jupiter.api.Test;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.web.reactive.function.client.ClientResponse;

import io.skipcheck.tm1.client.error.Tm1UnsupportedOperationException;
import io.skipcheck.tm1.client.metadata.MetadataSnapshot;
import io.skipcheck.tm1.client.version.Tm1SupportMode;
import io.skipcheck.tm1.client.version.Tm1SupportStatus;
import io.skipcheck.tm1.client.version.Tm1SupportWarning;
import io.skipcheck.tm1.client.version.Tm1Version;
import reactor.core.publisher.Mono;
import reactor.test.StepVerifier;

/**
 * Checking calls to features through the session, by its support mode, against
 * {@link FakeTm1} serving TM1 12.6.7 and the generated facts.
 */
class Tm1SessionSupportTest {

	private static final String SETTING = "GET ActiveConfiguration/Administration/LegacyTransactionLog";

	private static final String THREADS = "EntitySet Threads";

	private static final String LOG_ENTRIES = "EntitySet TransactionLogEntries";

	private final FakeTm1 tm1 = new FakeTm1()
		.on("GET Server?$select=ProductVersion", r -> Mono.just(FakeTm1.json(200, "{\"ProductVersion\":\"12.6.7\"}")))
		.on("GET $metadata", r -> Mono.just(xml(MetadataSnapshot.text("12.6.0").orElseThrow())));

	private final List<Tm1SupportWarning> heard = new CopyOnWriteArrayList<>();

	@Test
	void warnsTheListenerOfEachCallAboutWhatIsLost() {
		Tm1Session session = tm1.session(Tm1Session.builder().onWarning(heard::add));
		Tm1SupportWarning threads = new Tm1SupportWarning(THREADS, Tm1SupportStatus.INERT, Tm1Version.parse("12.6.7"),
				"TM1 12 lists running work as jobs.", "EntitySet Jobs", null, true);
		assertThat(session.supportMode()).isEqualTo(Tm1SupportMode.WARN);
		StepVerifier.create(session.checkSupport(List.of(THREADS, "EntitySet Cubes")))
			.assertNext(warnings -> assertThat(warnings).singleElement()
				.usingRecursiveComparison()
				.ignoringFields("reason")
				.isEqualTo(threads))
			.verifyComplete();
		StepVerifier.create(session.checkSupport(List.of(THREADS))).expectNextCount(1).verifyComplete();
		assertThat(heard).extracting(Tm1SupportWarning::feature).containsExactly(THREADS, THREADS);
	}

	@Test
	void refusesWhatTheVersionRejectsWithoutWarning() {
		Tm1Session session = tm1.session(Tm1Session.builder().onWarning(heard::add));
		StepVerifier.create(session.checkSupport(List.of(THREADS, "Patch User/Enabled")))
			.expectErrorSatisfies(e -> assertThat(e).isInstanceOfSatisfying(Tm1UnsupportedOperationException.class,
					u -> assertThat(u.missing()).isEqualTo("Patch User/Enabled")))
			.verify();
		assertThat(heard).as("a refused call isn't warned about").isEmpty();
	}

	@Test
	void eachViewHoldsCallsAsItsModeSays() {
		Tm1Session session = tm1.session(Tm1Session.builder().supportMode(Tm1SupportMode.STRICT));
		StepVerifier.create(session.checkSupport(List.of(THREADS)))
			.expectError(Tm1UnsupportedOperationException.class)
			.verify();
		Tm1Session off = session.withSupportMode(Tm1SupportMode.OFF).withOnWarning(heard::add);
		assertThat(off.supportMode()).isEqualTo(Tm1SupportMode.OFF);
		assertThat(off.withSandbox("Mine").supportMode()).as("other views keep it").isEqualTo(Tm1SupportMode.OFF);
		StepVerifier.create(off.checkSupport(List.of(THREADS, "Patch User/Enabled")))
			.expectNext(List.of())
			.verifyComplete();
		assertThat(heard).isEmpty();
		// $metadata isn't out of date: what it lacks is refused in every mode
		StepVerifier.create(off.checkSupport(List.of("EntitySet Bananas")))
			.expectErrorSatisfies(e -> assertThat(e).isInstanceOfSatisfying(Tm1UnsupportedOperationException.class,
					u -> assertThat(u.missing()).isEqualTo("EntitySet Bananas")))
			.verify();
	}

	@Test
	void readsAConditionalSettingOncePerSession() {
		tm1.on(SETTING, r -> Mono.just(FakeTm1.status(204)));
		Tm1Session session = tm1.session(Tm1Session.builder().onWarning(heard::add));
		StepVerifier.create(Mono.zip(session.checkSupport(List.of(LOG_ENTRIES)),
				session.withSandbox("Mine").checkSupport(List.of(LOG_ENTRIES))))
			.assertNext(both -> {
				assertThat(both.getT1()).singleElement().satisfies(w -> {
					assertThat(w.status()).isEqualTo(Tm1SupportStatus.CONDITIONAL);
					assertThat(w.condition()).isEqualTo("Administration/LegacyTransactionLog");
				});
				assertThat(both.getT2()).hasSize(1);
			})
			.verifyComplete();
		StepVerifier.create(session.withSupportMode(Tm1SupportMode.STRICT).checkSupport(List.of(LOG_ENTRIES)))
			.as("off, it answers with nothing")
			.expectError(Tm1UnsupportedOperationException.class)
			.verify();
		assertThat(tm1.requests(SETTING)).hasSize(1);
	}

	@Test
	void sendsAConditionalFeatureWhoseSettingIsOn() {
		tm1.on(SETTING, r -> Mono.just(FakeTm1.json(200, "{\"value\":\"PT1H\"}")));
		StepVerifier
			.create(tm1.session(Tm1Session.builder().supportMode(Tm1SupportMode.STRICT))
				.checkSupport(List.of(LOG_ENTRIES)))
			.expectNext(List.of())
			.verifyComplete();
	}

	@Test
	void onlyWarnsOfASettingItCantRead() {
		tm1.on(SETTING, r -> Mono.just(FakeTm1.json(403, "{\"error\":{\"code\":\"\",\"message\":\"No\"}}")));
		Tm1Session session = tm1.session(Tm1Session.builder().supportMode(Tm1SupportMode.STRICT));
		StepVerifier.create(session.checkSupport(List.of(LOG_ENTRIES))).expectNextCount(1).verifyComplete();
		StepVerifier.create(session.checkSupport(List.of(LOG_ENTRIES))).expectNextCount(1).verifyComplete();
		assertThat(tm1.requests(SETTING)).as("not tried again").hasSize(1);
	}

	@Test
	void aListenerThatThrowsDoesntFailTheCall() {
		Tm1Session session = tm1.session(Tm1Session.builder().onWarning(w -> {
			throw new IllegalStateException("listener bug");
		}));
		StepVerifier.create(session.checkSupport(List.of(THREADS))).expectNextCount(1).verifyComplete();
	}

	@Test
	void checksNothingWithoutFeatures() {
		StepVerifier.create(tm1.session().checkSupport(List.of())).expectNext(List.of()).verifyComplete();
		assertThat(tm1.requests("GET $metadata")).isEmpty();
	}

	private static ClientResponse xml(String body) {
		return ClientResponse.create(HttpStatus.OK)
			.header(HttpHeaders.CONTENT_TYPE, "application/xml")
			.body(body)
			.build();
	}

}
