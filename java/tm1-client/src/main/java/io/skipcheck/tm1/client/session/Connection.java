// SPDX-License-Identifier: Apache-2.0

package io.skipcheck.tm1.client.session;

import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.LongSupplier;

import org.jspecify.annotations.Nullable;
import org.springframework.core.io.buffer.DataBuffer;
import org.springframework.core.io.buffer.DataBufferUtils;
import org.springframework.core.io.buffer.DefaultDataBufferFactory;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.web.reactive.function.client.ClientResponse;
import org.springframework.web.reactive.function.client.WebClient;

import io.micrometer.common.KeyValue;
import io.micrometer.observation.Observation;
import io.micrometer.observation.ObservationRegistry;
import io.skipcheck.tm1.client.Tm1Operation;
import io.skipcheck.tm1.client.Tm1Request;
import io.skipcheck.tm1.client.auth.Tm1Authenticator;
import io.skipcheck.tm1.client.error.ODataError;
import io.skipcheck.tm1.client.error.Tm1ApiException;
import io.skipcheck.tm1.client.error.Tm1ErrorClassifier;
import io.skipcheck.tm1.client.error.Tm1ErrorKind;
import io.skipcheck.tm1.client.error.Tm1ProtocolException;
import io.skipcheck.tm1.client.error.Tm1TransportException;
import io.skipcheck.tm1.client.error.Tm1UnsupportedOperationException;
import io.skipcheck.tm1.client.model.Tm1SupportFacts;
import io.skipcheck.tm1.client.odata.ODataCollectionDecoder;
import io.skipcheck.tm1.client.odata.ODataJson;
import io.skipcheck.tm1.client.odata.ODataPath;
import io.skipcheck.tm1.client.odata.ODataQuery;
import io.skipcheck.tm1.client.odata.Utf8Repair;
import io.skipcheck.tm1.client.version.Tm1Capabilities;
import io.skipcheck.tm1.client.version.Tm1Capability;
import io.skipcheck.tm1.client.version.Tm1Dialect;
import io.skipcheck.tm1.client.version.Tm1Support;
import io.skipcheck.tm1.client.version.Tm1SupportFact;
import io.skipcheck.tm1.client.version.Tm1SupportMode;
import io.skipcheck.tm1.client.version.Tm1SupportOutcome;
import io.skipcheck.tm1.client.version.Tm1SupportStatus;
import io.skipcheck.tm1.client.version.Tm1SupportWarning;
import io.skipcheck.tm1.client.version.Tm1Version;
import io.skipcheck.tm1.csdl.CsdlDocument;
import io.skipcheck.tm1.csdl.CsdlParseException;
import io.skipcheck.tm1.csdl.CsdlParser;
import lombok.extern.slf4j.Slf4j;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.netty.http.client.HttpClientRequest;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

/**
 * The state every view of one {@link Tm1Session} shares: the HTTP client, the
 * credentials, and the TM1 session itself (its cookie, the login in progress, whether
 * it's closed).
 *
 * <p>
 * State changes (starting a login, replacing a failed one, closing) happen under this
 * object's lock. They only swap references, never wait for I/O, so the lock is never held
 * across a request.
 */
@Slf4j
final class Connection {

	static final String COOKIE = "TM1SessionId";
	static final String SESSION_CONTEXT = "TM1-SessionContext";

	static final String IMPERSONATE = "TM1-Impersonate";

	private static final long NOT_REFUSED = Long.MIN_VALUE;

	private static final Tm1Request<JsonNode> VERSION = Tm1Request.get(ODataPath.of("Server"),
			ODataQuery.none().select("ProductVersion"), JsonNode.class);

	private static final Tm1Request<String> METADATA = Tm1Request.text(ODataPath.metadata())
		.withHeader(HttpHeaders.ACCEPT, "application/xml");

	private static final String LOGIN_PATH = "ActiveSession?$select=ID";

	private static final byte[] EMPTY_OBJECT = { '{', '}' };

	private final WebClient web;

	private final String root;

	private final URI closeUri;

	private final @Nullable URI authSessionUri;

	private final String cookieName;

	private final boolean checksMetadata;

	private final Tm1Authenticator authenticator;

	private final @Nullable String applicationUser;

	private final @Nullable String sessionContext;

	private final @Nullable String impersonate;

	private final LongSupplier nanoTime;

	private final Tm1Timeouts timeouts;

	private final Tm1ErrorClassifier classifier;

	private final ObjectMapper mapper;

	private final ObservationRegistry observations;

	/**
	 * The current login, or null if none has started (or the last one failed). Guarded by
	 * this.
	 */
	private @Nullable Attempt attempt;

	/**
	 * The version read for the current login, and which login it was. Guarded by this.
	 */
	private @Nullable Mono<Tm1Version> version;

	private @Nullable Attempt versionFor;

	private final CapabilitiesCache capabilitiesCache;

	/** Requests running now: see {@link #isBusy()}. */
	private final AtomicInteger running = new AtomicInteger();

	/** Logged once per connection if TM1 ignores {@code Prefer: wait=<N>}. */
	private final AtomicBoolean loggedIgnoredAsyncWait = new AtomicBoolean();

	/** The features whose warning was logged: once per feature per session. */
	private final Set<String> loggedFeatures = ConcurrentHashMap.newKeySet();

	/** Logged once per connection if no support fact was seen on a version this new. */
	private final AtomicBoolean loggedUncertified = new AtomicBoolean();

	/**
	 * Each server setting a conditional feature depends on, read once per session: on,
	 * off, or empty if it couldn't be read.
	 */
	private final Map<String, Mono<Optional<Boolean>>> settings = new ConcurrentHashMap<>();

	/** Set once by {@link #close()}. Guarded by this. */
	private boolean closed;

	/** What {@link #close()} returns, once called. Guarded by this. */
	private @Nullable Mono<Void> closing;

	Connection(WebClient web, String root, Tm1Dialect dialect, Tm1Authenticator authenticator,
			@Nullable String sessionContext, @Nullable String impersonate, Tm1Timeouts timeouts,
			Tm1ErrorClassifier classifier, ObjectMapper mapper, ObservationRegistry observations, LongSupplier nanoTime,
			CapabilitiesCache capabilitiesCache) {
		this.web = Objects.requireNonNull(web, "web");
		this.root = Objects.requireNonNull(root, "root");
		this.closeUri = URI.create(Objects.requireNonNull(dialect, "dialect").closeUrl(root));
		this.authSessionUri = dialect.authSessionUrl(root).map(URI::create).orElse(null);
		this.cookieName = Objects.requireNonNull(dialect.sessionCookieName(), "sessionCookieName");
		this.checksMetadata = dialect.checksMetadata();
		this.authenticator = Objects.requireNonNull(authenticator, "authenticator");
		this.applicationUser = authenticator.applicationUser().orElse(null);
		if (this.applicationUser != null) {
			checkApplicationUser(this.applicationUser);
			if (impersonate != null) {
				throw new IllegalStateException(
						"TM1 12 application authentication doesn't support TM1-Impersonate (TM1 ignores the header): pass the user to Tm1Authenticator.application(clientId, clientSecret, user) instead");
			}
			if (this.authSessionUri == null) {
				throw new IllegalStateException(
						"TM1 application authentication requires a TM1 12 dialect (Tm1Dialect.v12)");
			}
		}
		this.sessionContext = sessionContext;
		this.impersonate = impersonate;
		this.nanoTime = Objects.requireNonNull(nanoTime, "nanoTime");
		this.capabilitiesCache = Objects.requireNonNull(capabilitiesCache, "capabilitiesCache");
		this.timeouts = Objects.requireNonNull(timeouts, "timeouts");
		this.classifier = Objects.requireNonNull(classifier, "classifier");
		this.mapper = Objects.requireNonNull(mapper, "mapper");
		this.observations = Objects.requireNonNull(observations, "observations");
	}

	static String checkApplicationUser(String user) {
		if (user.isBlank()) {
			throw new IllegalArgumentException("application user must not be blank");
		}
		for (int i = 0; i < user.length(); i++) {
			if (Character.isISOControl(user.charAt(i))) {
				throw new IllegalArgumentException("application user must not contain control characters");
			}
		}
		return user;
	}

	String root() {
		return root;
	}

	/**
	 * Whether a request is running: sent, or waiting for the login, and not yet answered
	 * in full, failed or cancelled. An async request counts until its result is read.
	 */
	boolean isBusy() {
		return running.get() > 0;
	}

	synchronized boolean isClosed() {
		return closed;
	}

	/**
	 * The logged-in session, logging in first if needed. Concurrent callers share one
	 * login.
	 */
	Mono<LoggedIn> session() {
		return Mono.defer(() -> current().login);
	}

	/**
	 * The server's product version, read from {@code Server} inside the session (an
	 * anonymous read would open a session of its own). Read once per login: a server that
	 * restarted, perhaps upgraded, makes the session log in again.
	 */
	Mono<Tm1Version> version() {
		return Mono.defer(() -> {
			synchronized (this) {
				Attempt now = current();
				if (version == null || versionFor != now) {
					AtomicReference<Mono<Tm1Version>> self = new AtomicReference<>();
					Mono<Tm1Version> read = execute(VERSION).map(server -> {
						JsonNode text = server.get("ProductVersion");
						if (text == null || !text.isString()) {
							throw new Tm1ProtocolException("TM1 didn't report its ProductVersion", null, "GET",
									uri(VERSION.relativeUri()).toString(), null);
						}
						return Tm1Version.parse(text.asString());
					}).doOnError(e -> forgetVersion(self.get())).cache();
					self.set(read);
					version = read;
					versionFor = now;
				}
				return version;
			}
		});
	}

	/**
	 * What the server supports, from its {@code $metadata}, fetched once per server
	 * version and shared with every session built from the same settings.
	 */
	Mono<Tm1Capabilities> capabilities() {
		if (!checksMetadata) {
			return execute(VERSION).flatMap(server -> {
				JsonNode text = server.get("ProductVersion");
				String raw = text != null && text.isString() ? text.asString() : "";
				@Nullable Tm1Version parsed = tryParseVersion(raw);
				return capabilitiesCache.get(root, raw,
						() -> metadata().map(doc -> Tm1Capabilities.of(doc, parsed, List.of())));
			});
		}
		return version().flatMap(v -> capabilitiesCache.get(root, v,
				() -> metadata().map(doc -> Tm1Capabilities.of(doc, v, Tm1SupportFacts.ALL))));
	}

	private static @Nullable Tm1Version tryParseVersion(String text) {
		if (text.isBlank()) {
			return null;
		}
		try {
			return Tm1Version.parse(text);
		}
		catch (IllegalArgumentException e) {
			return null;
		}
	}

	/**
	 * The request as it can be sent to this server: it fails with
	 * {@link Tm1UnsupportedOperationException} if the server doesn't define what it
	 * {@linkplain Tm1Request#requirement() needs}. For a request that names its
	 * {@linkplain Tm1Request#operation() operation}, each of the action's parameters its
	 * body sends (as JSON) or each of the function's parameters its path sends is checked
	 * against the server's definition too. One the server lacks fails the same way,
	 * unless an action parameter has a {@linkplain Tm1Request#parameterDefaults()
	 * default} matching what the body sends, in which case it's left out of the body.
	 */
	<T> Mono<Tm1Request<T>> prepare(Tm1Request<T> request) {
		Optional<Tm1Capability> needed = request.requirement();
		if (!checksMetadata || needed.isEmpty()) {
			return Mono.just(request);
		}
		return capabilities().flatMap(c -> {
			Optional<Tm1UnsupportedOperationException> missing = c.check(needed.get(), root);
			if (missing.isPresent()) {
				return Mono.error(missing.get());
			}
			Optional<Tm1Operation> operation = request.operation();
			if (operation.isEmpty()) {
				return Mono.just(request);
			}
			// Most servers define every parameter: then there's nothing to check, and the
			// body needn't be read
			if (operation.get()
				.parameters()
				.stream()
				.allMatch(parameter -> c.supportsParameter(needed.get(), parameter.name()))) {
				return Mono.just(request);
			}
			if (operation.get().kind() == Tm1Operation.Kind.FUNCTION) {
				Set<String> sent = functionParameters(request.path().toString(), operation.get());
				for (Tm1Operation.Parameter parameter : operation.get().parameters()) {
					String name = parameter.name();
					if (sent.contains(name) && !c.supportsParameter(needed.get(), name)) {
						return Mono.error(c.checkParameter(needed.get(), name, root).orElseThrow());
					}
				}
				return Mono.just(request);
			}
			Object body = request.body();
			if (operation.get().kind() != Tm1Operation.Kind.ACTION || body == null || body instanceof byte[]
					|| body instanceof Tm1Request.Bytes) {
				return Mono.just(request);
			}
			// The body as it's written, whatever it was built as (a map, a model, a
			// tree), and
			// written as it is when sent, failing the same way
			if (!(mapper.readTree(json(body)) instanceof ObjectNode sent)) {
				return Mono.just(request);
			}
			boolean changed = false;
			for (Tm1Operation.Parameter parameter : operation.get().parameters()) {
				String name = parameter.name();
				if ((!sent.has(name) && !sent.has(name + "@odata.bind")) || c.supportsParameter(needed.get(), name)) {
					continue;
				}
				Object leftOut = request.parameterDefaults().get(name);
				// Both read from the JSON they're written as, so a Long default matches a
				// body's 5:
				// valueToTree keeps the Java type (LongNode), reading back gives IntNode
				if (sent.has(name + "@odata.bind") || leftOut == null
						|| !mapper.readTree(json(leftOut)).equals(sent.get(name))) {
					return Mono.error(c.checkParameter(needed.get(), name, root).orElseThrow());
				}
				sent.remove(name);
				changed = true;
			}
			return Mono.just(changed ? request.withBody(sent) : request);
		});
	}

	/**
	 * Checks calls to features against what the server's version does with them, as the
	 * policy's mode says: fails with the {@link Tm1UnsupportedOperationException} of the
	 * first feature it refuses, or gives the warnings for the call, which the listener
	 * has heard, each once, and the log, once per feature per session. A conditional
	 * feature's setting is read the first time it's needed. A request's own features are
	 * checked by {@link #checkRequest}, against the facts alone.
	 * @param features the features the call uses
	 * @param policy the view's mode and listener
	 * @return the warnings, or the refusal
	 */
	Mono<List<Tm1SupportWarning>> checkSupport(List<String> features, SupportPolicy policy) {
		if (!checksMetadata || features.isEmpty()) {
			return Mono.just(List.of());
		}
		return capabilities().flatMap(c -> {
			c.productVersion().ifPresent(v -> noteUncertified(v, c.facts()));
			return Flux.fromIterable(features).concatMap(feature -> {
				Tm1Support support = c.status(feature);
				@Nullable Tm1SupportFact fact = support.fact();
				@Nullable String condition = fact == null ? null : fact.condition();
				Mono<Optional<Boolean>> setting = support.status() == Tm1SupportStatus.CONDITIONAL && condition != null
						&& policy.mode() != Tm1SupportMode.OFF ? setting(condition) : Mono.just(Optional.empty());
				return setting.map(on -> new Checked(support, policy.mode().outcome(support, on.orElse(null))));
			}).collectList().flatMap(checked -> decided(checked, c.productVersion().orElse(null), policy));
		});
	}

	/**
	 * Checks a request's features before it's sent, as the policy's mode says: the
	 * request, or the refusal. The features are derived from the request
	 * ({@link RequestFeatures}) and checked against the support facts only, never
	 * {@code $metadata}, whose checks {@link #prepare} has made. Nothing is read unless a
	 * derived feature could be a fact's; then the version, and {@code $metadata} for a
	 * write's type. {@link Tm1SupportMode#OFF} checks nothing.
	 * @param request the request, as {@link #prepare} left it
	 * @param policy the view's mode and listener
	 * @return the request, or the refusal
	 */
	<T> Mono<Tm1Request<T>> checkRequest(Tm1Request<T> request, SupportPolicy policy) {
		if (!checksMetadata || policy.mode() == Tm1SupportMode.OFF) {
			return Mono.just(request);
		}
		// The body is read only for a write whose properties could matter: most requests
		// skip it
		RequestFeatures derived = RequestFeatures.of(request, this::tree);
		if (!derived.couldMatch(Tm1SupportFacts.ALL)) {
			return Mono.just(request);
		}
		Mono<List<String>> features = derived.writeCouldMatch(Tm1SupportFacts.ALL)
				? capabilities().map(c -> derived.features(c.metadata())) : Mono.just(derived.features(null));
		return Mono.zip(features, version())
			// What the check needs couldn't be read (a transient error, a reply without a
			// version): the request goes out unchecked, as it did before the check, and
			// fails on its own if the server is really gone
			.map(Optional::of)
			.onErrorResume(e -> {
				log.debug("Couldn't read what checking {} needs, so it's sent unchecked", request, e);
				return Mono.just(Optional.empty());
			})
			.flatMap(both -> both.isEmpty() ? Mono.just(List.<Tm1SupportWarning>of())
					: checkFacts(both.get().getT1(), both.get().getT2(), policy))
			.thenReturn(request);
	}

	/** A body as it's written, or {@code null} if it isn't JSON or isn't a body. */
	private @Nullable JsonNode tree(@Nullable Object body) {
		if (body == null || body instanceof byte[] || body instanceof Tm1Request.Bytes) {
			return null;
		}
		try {
			return mapper.readTree(json(body));
		}
		catch (JacksonException | IllegalArgumentException e) {
			// Not JSON: there are no properties to check, and sending fails as it would
			return null;
		}
	}

	/** Checks features against the support facts alone, for {@link #checkRequest}. */
	private Mono<List<Tm1SupportWarning>> checkFacts(List<String> features, Tm1Version version, SupportPolicy policy) {
		noteUncertified(version, Tm1SupportFacts.ALL);
		List<Tm1Support> supports = new ArrayList<>();
		for (String feature : new LinkedHashSet<>(features)) {
			try {
				supports.add(Tm1Support.of(feature, version, Tm1SupportFacts.ALL));
			}
			catch (IllegalArgumentException e) {
				// Not a feature, such as a property name outside the grammar: nothing to
				// check
			}
		}
		return Flux.fromIterable(supports).concatMap(support -> {
			@Nullable Tm1SupportFact fact = support.fact();
			@Nullable String condition = fact == null ? null : fact.condition();
			Mono<Optional<Boolean>> setting = support.status() == Tm1SupportStatus.CONDITIONAL && condition != null
					? setting(condition) : Mono.just(Optional.empty());
			return setting.map(on -> new Checked(support, policy.mode().outcome(support, on.orElse(null))));
		}).collectList().flatMap(checked -> decided(checked, version, policy));
	}

	/** The refusal of the first refused feature, or the warnings, which are heard. */
	private Mono<List<Tm1SupportWarning>> decided(List<Checked> checked, @Nullable Tm1Version version,
			SupportPolicy policy) {
		for (Checked check : checked) {
			if (check.outcome() == Tm1SupportOutcome.REFUSE) {
				return Mono.error(Tm1SupportWarning.of(check.support(), version).refusal());
			}
		}
		List<Tm1SupportWarning> warnings = checked.stream()
			.filter(check -> check.outcome() == Tm1SupportOutcome.WARN)
			.map(check -> Tm1SupportWarning.of(check.support(), version))
			.toList();
		warnings.forEach(warning -> warn(warning, policy.listener()));
		return Mono.just(warnings);
	}

	private record Checked(Tm1Support support, Tm1SupportOutcome outcome) {
	}

	private void warn(Tm1SupportWarning warning, @Nullable Consumer<Tm1SupportWarning> listener) {
		if (loggedFeatures.add(warning.feature())) {
			log.warn("{}", warning.message());
		}
		if (listener != null) {
			try {
				listener.accept(warning);
			}
			catch (RuntimeException e) {
				// The caller's listener can't fail the call: the warning is about the
				// call
				log.warn("The support warning listener failed on {}", warning.feature(), e);
			}
		}
	}

	/** Logs once if the server's version is newer than every one a fact was seen on. */
	private void noteUncertified(Tm1Version version, List<Tm1SupportFact> facts) {
		if (loggedUncertified.get()) {
			return;
		}
		facts.stream()
			.flatMap(fact -> fact.observed().stream())
			.max(Tm1Version::compareTo)
			.filter(newest -> newest.isBefore(version) && loggedUncertified.compareAndSet(false, true))
			.ifPresent(newest -> log.warn(
					"No support fact was seen on TM1 {} at {}: the newest seen is {}. Refusals the facts extrapolate to it are only warnings.",
					version, root, newest));
	}

	/**
	 * Whether a server setting is on, read from {@code ActiveConfiguration} once per
	 * session, with concurrent callers sharing the read: empty if it couldn't be read,
	 * which isn't tried again. A setting is off when it's unset (TM1 answers 204),
	 * {@code null}, {@code false}, {@code 0} or empty, and on otherwise: TM1 12's
	 * {@code Administration/LegacyTransactionLog} is a duration, such as {@code PT1H}.
	 */
	Mono<Optional<Boolean>> setting(String path) {
		return settings.computeIfAbsent(path, p -> {
			ODataPath at = ODataPath.of("ActiveConfiguration");
			for (String segment : p.split("/", -1)) {
				at = at.nav(segment);
			}
			return execute(Tm1Request.get(at, ODataQuery.none(), JsonNode.class))
				.map(node -> Optional.of(isOn(node.has("value") ? node.get("value") : node)))
				.defaultIfEmpty(Optional.of(false))
				.onErrorResume(e -> {
					log.warn("Couldn't read TM1's setting ActiveConfiguration/{} at {}: {}", p, root, e.toString());
					return Mono.just(Optional.empty());
				})
				.cache();
		});
	}

	private static boolean isOn(@Nullable JsonNode value) {
		if (value == null || value.isNull() || value.isMissingNode()) {
			return false;
		}
		if (value.isBoolean()) {
			return value.asBoolean();
		}
		if (value.isNumber()) {
			return value.asDouble() != 0;
		}
		return !value.isString() || !value.asString().isEmpty();
	}

	/**
	 * Parameter names written inside the function call segment matching
	 * {@code operation}, e.g. {@code TailTransactionLog(StartTime=...)}.
	 */
	private static Set<String> functionParameters(String path, Tm1Operation operation) {
		int query = path.indexOf('?');
		String bare = query < 0 ? path : path.substring(0, query);
		int end = bare.length();
		while (end > 0) {
			int slash = bare.lastIndexOf('/', end - 1);
			String segment = bare.substring(slash + 1, end);
			end = slash;
			int open = segment.indexOf('(');
			if (open <= 0 || !segment.endsWith(")")) {
				continue;
			}
			String call = segment.substring(0, open);
			if (!call.equals(operation.name()) && !call.equals(operation.importName())) {
				continue;
			}
			String inner = segment.substring(open + 1, segment.length() - 1);
			if (inner.isEmpty()) {
				return Set.of();
			}
			Set<String> names = new LinkedHashSet<>();
			boolean quoted = false;
			int start = 0;
			for (int i = 0; i <= inner.length(); i++) {
				char ch = i < inner.length() ? inner.charAt(i) : ',';
				if (ch == '\'') {
					quoted = !quoted;
				}
				else if (ch == ',' && !quoted) {
					int eq = inner.indexOf('=', start);
					if (eq > start && eq < i) {
						names.add(inner.substring(start, eq).trim());
					}
					start = i + 1;
				}
			}
			return names;
		}
		return Set.of();
	}

	private Mono<CsdlDocument> metadata() {
		URI uri = uri(METADATA.relativeUri());
		return execute(METADATA).map(xml -> {
			try {
				return CsdlParser.parse(xml);
			}
			catch (CsdlParseException e) {
				throw new Tm1ProtocolException("TM1 sent $metadata that isn't valid CSDL", null, "GET", uri.toString(),
						e);
			}
		});
	}

	// Identity on purpose: forget the read only if it's the one that failed
	@SuppressWarnings("ReferenceEquality")
	private synchronized void forgetVersion(@Nullable Mono<Tm1Version> failed) {
		if (version == failed) {
			version = null;
			versionFor = null;
		}
	}

	/** The JSON mapper the session reads and writes with. */
	ObjectMapper mapper() {
		return mapper;
	}

	/** Sends one request and reads a single response: an entity, text, or nothing. */
	<T> Mono<T> execute(Tm1Request<T> request) {
		URI uri = uri(request.relativeUri());
		return exchange(request, uri, response -> read(request, uri, response).flux()).next();
	}

	/**
	 * Sends a collection request and streams its items, following
	 * {@code @odata.nextLink}.
	 *
	 * <p>
	 * Each page is its own exchange, decoded as it arrives. The next page is only
	 * requested once the previous response is complete and its connection back in the
	 * pool, so a collection of many pages doesn't hold a connection for its whole length.
	 */
	<T> Flux<T> stream(Tm1Request<T> request) {
		if (request.response() == Tm1Request.Response.BYTES) {
			return exchange(request, uri(request.relativeUri()),
					response -> response.bodyToFlux(DataBuffer.class).map(request.type()::cast));
		}
		return page(request, uri(request.relativeUri()));
	}

	/**
	 * Closes the TM1 session: waits for a login in progress, then sends
	 * {@code tm1.Close}. Does nothing if no login ever started. Afterwards the connection
	 * refuses requests. Every call returns the same result.
	 */
	Mono<Void> close() {
		return Mono.defer(() -> {
			synchronized (this) {
				if (closing == null) {
					closed = true;
					Attempt last = attempt;
					attempt = null;
					closing = (last == null ? Mono.<Void>empty() : last.close()).cache();
				}
				return closing;
			}
		});
	}

	private synchronized Attempt current() {
		if (closed) {
			throw new Tm1SessionClosedException(root);
		}
		if (attempt == null || (attempt.refusedAt != NOT_REFUSED && !attempt.refusedRecently())) {
			attempt = new Attempt(null, "initial");
		}
		return attempt;
	}

	/**
	 * The login to replay on after {@code expired} saw a 401. The first request to report
	 * it starts a new login; requests that report the same expired login later share that
	 * one. TM1 opened a session along with the 401, so the new login logs that one in (by
	 * sending its cookie) rather than opening another.
	 */
	private synchronized Attempt relogin(Attempt expired, @Nullable String seedCookie) {
		if (closed) {
			throw new Tm1SessionClosedException(root);
		}
		if (attempt != null && attempt.refusedRecently()) {
			return attempt;
		}
		if (attempt == expired || attempt == null || attempt.refusedAt != NOT_REFUSED) {
			log.info("TM1 session at {} expired or was closed on the server; logging in again", root);
			attempt = new Attempt(seedCookie, "relogin");
		}
		return attempt;
	}

	/**
	 * Handles a failed login. One TM1 refused (400, 401 or 403: wrong credentials, an
	 * unknown or disabled user, impersonation not allowed) is kept for
	 * {@link Tm1Timeouts#refusedLogin()}, so requests meanwhile fail at once with the
	 * same error: each login attempt leaves a session behind on TM1, and retrying a
	 * refusal at once would pile them up. Any other failure, such as TM1 being
	 * unreachable, is forgotten, so the next request tries again.
	 */
	private synchronized void failed(Attempt failed, Throwable error) {
		if (attempt != failed) {
			return;
		}
		if (isRefusal(error) && !timeouts.refusedLogin().isZero()) {
			failed.refusedAt = nanoTime.getAsLong();
			log.warn("TM1 at {} refused the login as {}{}; not trying again for {}", root, authenticator.describe(),
					impersonate == null ? "" : " impersonating a user", timeouts.refusedLogin());
		}
		else {
			attempt = null;
		}
	}

	private static boolean isRefusal(Throwable error) {
		if (!(error instanceof Tm1ApiException api)) {
			return false;
		}
		int status = api.status();
		return status == 400 || status == 401 || status == 403;
	}

	private <T> Flux<T> page(Tm1Request<T> request, URI uri) {
		return items(request,
				exchange(request, uri, response -> ODataCollectionDecoder.decode(response.bodyToFlux(DataBuffer.class),
						mapper, request.type(), request.method().name(), uri.toString())));
	}

	/**
	 * The items of one decoded page, then those of the pages after it, if it has a next
	 * link.
	 */
	private <T> Flux<T> items(Tm1Request<T> request, Flux<ODataCollectionDecoder.Event<T>> events) {
		return Flux.defer(() -> {
			String[] next = new String[1];
			Flux<T> items = events.handle((event, sink) -> {
				if (event instanceof ODataCollectionDecoder.Event.Item<T> item && item.value() != null) {
					sink.next(item.value());
				}
				else if (event instanceof ODataCollectionDecoder.Event.Control<T> control
						&& ODataJson.NEXT_LINK.equals(control.name()) && control.value().isString()) {
					next[0] = control.value().asString();
				}
			});
			// Next links are opaque: resolved against the service root, never changed
			// (OData Part 1 §11.2.6.7)
			return items.concatWith(Flux.defer(
					() -> next[0] == null ? Flux.empty() : page(nextPage(request), URI.create(root).resolve(next[0]))));
		});
	}

	/**
	 * The headers of a request that a collection's next page leaves off, in lower case:
	 * those about a body, which the page's GET doesn't have, and the conditions on the
	 * first request's resource (RFC 9110 §13.1), which aren't about the page. Every
	 * client leaves off the same ones.
	 */
	private static final Set<String> NOT_ON_A_NEXT_PAGE = Set.of("content-type", "content-length", "if-match",
			"if-none-match", "if-modified-since", "if-unmodified-since", "if-range");

	/**
	 * What follows a page's next link: a GET with no body, whatever the first request
	 * was, with its timeout and its headers but those in {@link #NOT_ON_A_NEXT_PAGE}. The
	 * link names a page to read; sending an action's POST to it would run the action
	 * again, or be refused (#414).
	 */
	private static <T> Tm1Request<T> nextPage(Tm1Request<T> request) {
		Tm1Request<T> next = Tm1Request.list(request.path(), ODataQuery.none(), request.type());
		for (Map.Entry<String, String> header : request.headers().entrySet()) {
			if (!NOT_ON_A_NEXT_PAGE.contains(header.getKey().toLowerCase(Locale.ROOT))) {
				next = next.withHeader(header.getKey(), header.getValue());
			}
		}
		return request.timeout().map(next::withTimeout).orElse(next);
	}

	/**
	 * Sends {@code request} on the logged-in session, and hands a successful response to
	 * {@code onSuccess}.
	 *
	 * <p>
	 * A 401 means the session expired or was killed. Then the session logs in again, once
	 * for all the requests that saw it expire, and the request is replayed <b>once</b>,
	 * POSTs included: TM1 refuses a request on a dead session before running it, so the
	 * replay can't run it twice ({@code Tm1SessionBehaviorTest} pins this). A 401 on the
	 * replay is final, so a server that keeps refusing can't cause a loop of logins.
	 */
	private <T, R> Flux<R> exchange(Tm1Request<T> request, URI uri, Function<ClientResponse, Flux<R>> onSuccess) {
		Flux<R> exchange = Flux.defer(() -> {
			Attempt used = current();
			return used.login.flatMapMany(session -> send(request, uri, session, onSuccess))
				.onErrorResume(Expired.class, expired -> relogin(used, expired.cookie).login
					.flatMapMany(session -> send(request, uri, session, onSuccess)));
		}).onErrorMap(Expired.class, expired -> unauthenticated(request, uri));
		return Flux.defer(() -> {
			running.incrementAndGet();
			return exchange.doFinally(signal -> running.decrementAndGet());
		});
	}

	private <T, R> Flux<R> send(Tm1Request<T> request, URI uri, LoggedIn session,
			Function<ClientResponse, Flux<R>> onSuccess) {
		String method = request.method().name();
		return Flux.defer(() -> {
			long start = System.nanoTime();
			log.debug("Sending {} {}", method, uri);
			WebClient.RequestBodySpec spec = web.method(request.method()).uri(uri).headers(h -> {
				odataHeaders(h, request.response());
				request.headers().forEach(h::set);
			})
				.cookie(cookieName, session.cookie())
				.httpRequest(r -> responseTimeout(r.getNativeRequest(), request.timeout().orElse(timeouts.request())));
			Object body = request.body();
			WebClient.RequestHeadersSpec<?> ready;
			if (body == null) {
				ready = spec;
			}
			else if (body instanceof Tm1Request.Bytes bytes) {
				if (authSessionUri != null && request.method().equals(HttpMethod.PUT)) {
					// TM1 12 accepts chunked PUT uploads, so stream without buffering the
					// whole content in memory
					ready = spec.contentType(MediaType.APPLICATION_OCTET_STREAM)
						.body(bytes.content(), DataBuffer.class);
				}
				else {
					// TM1 (11.8) refuses a chunked body with 400, so the bytes are
					// gathered and sent with their length
					ready = spec.contentType(MediaType.APPLICATION_OCTET_STREAM)
						.body(DataBufferUtils.join(bytes.content())
							.defaultIfEmpty(DefaultDataBufferFactory.sharedInstance.allocateBuffer(0)),
								DataBuffer.class);
				}
			}
			else {
				ready = spec.contentType(MediaType.APPLICATION_JSON).bodyValue(json(body));
			}
			return ready.<R>exchangeToFlux(response -> {
				int status = response.statusCode().value();
				log.debug("Received {} for {} {} after {} ms", status, method, uri,
						Duration.ofNanos(System.nanoTime() - start).toMillis());
				if (status == 401) {
					return response.releaseBody().thenMany(Flux.<R>error(new Expired(sessionCookie(response))));
				}
				if (status >= 400) {
					return this.<R>error(response, method, uri).flux();
				}
				if (status >= 300) {
					return response.releaseBody()
						.thenMany(Flux.<R>error(unexpectedStatus(status,
								response.headers().asHttpHeaders().getFirst(HttpHeaders.LOCATION), method, uri)));
				}
				return onSuccess.apply(response);
			});
		})
			.onErrorMap(e -> !(e instanceof Expired),
					e -> Transport.map(e, method, uri.toString(), request.isIdempotent()));
	}

	private <T> Mono<T> read(Tm1Request<T> request, URI uri, ClientResponse response) {
		return switch (request.response()) {
			case NONE -> response.releaseBody().then(Mono.empty());
			// Joined like SINGLE rather than bodyToMono(String), whose codec refuses
			// bodies over
			// 256 KB: $metadata alone is about 1 MB
			case TEXT -> DataBufferUtils.join(response.bodyToFlux(DataBuffer.class)).map(buffer -> {
				try {
					return request.type().cast(buffer.toString(StandardCharsets.UTF_8));
				}
				finally {
					DataBufferUtils.release(buffer);
				}
			});
			case SINGLE -> DataBufferUtils.join(response.bodyToFlux(DataBuffer.class)).map(buffer -> {
				try {
					byte[] bytes = new byte[buffer.readableByteCount()];
					buffer.read(bytes);
					return mapper.readValue(Utf8Repair.whole(bytes), request.type());
				}
				catch (JacksonException e) {
					throw new Tm1ProtocolException(
							"TM1 sent a response that isn't valid JSON for " + request.type().getSimpleName(), null,
							request.method().name(), uri.toString(), e);
				}
				finally {
					DataBufferUtils.release(buffer);
				}
			});
			default -> Mono.error(new IllegalArgumentException(
					request.response() + " responses are streamed: use stream(), not execute()"));
		};
	}

	/**
	 * The exception for an error response, from its OData error body, or its text if it's
	 * a plain-text error, so the classifier's message rules apply to both.
	 */
	private Mono<Throwable> errorOf(ClientResponse response, String method, URI uri) {
		int status = response.statusCode().value();
		return bytes(response).map(body -> errorFrom(status, body, method, uri));
	}

	/**
	 * A response's whole body, empty if it has none. Joined from its buffers rather than
	 * read with {@code bodyToMono(byte[].class)}, whose codec refuses bodies over 256 KB.
	 */
	private static Mono<byte[]> bytes(ClientResponse response) {
		return DataBufferUtils.join(response.bodyToFlux(DataBuffer.class)).map(buffer -> {
			try {
				byte[] bytes = new byte[buffer.readableByteCount()];
				buffer.read(bytes);
				return bytes;
			}
			finally {
				DataBufferUtils.release(buffer);
			}
		}).defaultIfEmpty(new byte[0]);
	}

	/** The exception for an error status and its body, wherever the body came from. */
	Tm1ApiException errorFrom(int status, byte[] body, String method, URI uri) {
		return Tm1ApiException.of(status, parseError(body), method, uri.toString(), classifier);
	}

	private @Nullable ODataError parseError(byte[] body) {
		if (body.length == 0) {
			return null;
		}
		ODataError error = null;
		try {
			error = ODataError.from(mapper.readTree(body));
		}
		catch (JacksonException e) {
			// Not JSON: TM1 sends some errors as plain text, read below
		}
		return error != null ? error : ODataError.fromText(new String(body, StandardCharsets.UTF_8));
	}

	/**
	 * Reads a response that arrived whole, as a status and body: the result an async
	 * monitor unwraps, or an item of a batch. An error status becomes its exception, as
	 * for a response on the wire.
	 */
	<T> Flux<T> decode(Tm1Request<T> request, URI uri, int status, byte[] body) {
		String method = request.method().name();
		if (status >= 400) {
			return Flux.error(errorFrom(status, body, method, uri));
		}
		if (status >= 300) {
			return Flux.error(unexpectedStatus(status, null, method, uri));
		}
		return switch (request.response()) {
			case NONE -> Flux.empty();
			case TEXT -> Flux.just(request.type().cast(new String(body, StandardCharsets.UTF_8)));
			case BYTES -> Flux.just(request.type().cast(DefaultDataBufferFactory.sharedInstance.wrap(body)));
			case SINGLE -> {
				if (body.length == 0) {
					yield Flux.empty();
				}
				try {
					yield Flux.just(mapper.readValue(Utf8Repair.whole(body), request.type()));
				}
				catch (JacksonException e) {
					yield Flux.error(new Tm1ProtocolException(
							"TM1 sent a response that isn't valid JSON for " + request.type().getSimpleName(), null,
							method, uri.toString(), e));
				}
			}
			// A next link is followed with ordinary requests, as stream() does: the rest
			// of the collection isn't part of the async result or the batch
			case COLLECTION -> items(request,
					ODataCollectionDecoder.decode(Flux.just(DefaultDataBufferFactory.sharedInstance.wrap(body)), mapper,
							request.type(), method, uri.toString()));
		};
	}

	/**
	 * Sends {@code request} with {@code Prefer: respond-async} (and {@code wait=<N>} when
	 * requested). If TM1 accepts it (202, with the monitor's {@code Location}), polls the
	 * monitor every {@code every} until it holds the result — an {@code application/http}
	 * message on TM1 11, or a direct body with an {@code Asyncresult} header on TM1 12 —
	 * and reads that as the request's response. If TM1 answers at once, reads that.
	 * Cancelling before the result deletes the monitor, which stops the work on TM1.
	 * Completed TM1 12 monitors are also deleted on a best-effort basis after reading.
	 */
	<T> Flux<T> async(Tm1Request<T> request, Duration every, @Nullable Duration wait) {
		URI uri = uri(request.relativeUri());
		return exchange(withPrefer(request, wait), uri, response -> {
			if (response.statusCode().value() != 202) {
				// TM1 answered at once: read it as an ordinary response
				return request.response() == Tm1Request.Response.COLLECTION
						? bytes(response).flatMapMany(body -> decode(request, uri, response.statusCode().value(), body))
						: read(request, uri, response).flux();
			}
			if (wait != null) {
				List<String> applied = response.headers().header("Preference-Applied");
				if (!hasWaitApplied(applied) && loggedIgnoredAsyncWait.compareAndSet(false, true)) {
					log.debug(
							"TM1 at {} did not apply Prefer wait={}s (Preference-Applied: {}); continuing with async polling",
							root, wait.toSeconds(), applied.isEmpty() ? "<absent>" : String.join(", ", applied));
				}
			}
			String location = response.headers().asHttpHeaders().getFirst(HttpHeaders.LOCATION);
			if (location == null) {
				return response.releaseBody()
					.thenMany(Flux.error(new Tm1ProtocolException("TM1 accepted an async request without a Location",
							null, request.method().name(), uri.toString(), null)));
			}
			// The Location is relative to the request's URL: ../_async('id')
			return response.releaseBody().thenMany(monitor(request, uri, uri.resolve(location), every));
		});
	}

	private static <T> Tm1Request<T> withPrefer(Tm1Request<T> request, @Nullable Duration wait) {
		List<String> kept = new ArrayList<>();
		List<String> preferKeys = new ArrayList<>();
		for (var entry : request.headers().entrySet()) {
			if (!entry.getKey().equalsIgnoreCase("Prefer")) {
				continue;
			}
			preferKeys.add(entry.getKey());
			for (String rawToken : splitPreferTokens(entry.getValue())) {
				String name = preferTokenName(rawToken);
				if (!name.isEmpty() && !name.equals("respond-async") && !name.equals("wait")) {
					kept.add(rawToken);
				}
			}
		}
		kept.add("respond-async");
		if (wait != null) {
			kept.add("wait=" + wait.toSeconds());
		}
		String merged = String.join(", ", kept);
		if (preferKeys.isEmpty()) {
			return request.withHeader("Prefer", merged);
		}
		Tm1Request<T> updated = request;
		for (String key : preferKeys) {
			updated = updated.withHeader(key, merged);
		}
		return updated;
	}

	static boolean hasWaitApplied(List<String> headers) {
		for (String header : headers) {
			for (String rawToken : splitPreferTokens(header)) {
				int semi = rawToken.indexOf(';');
				String main = (semi < 0 ? rawToken : rawToken.substring(0, semi)).trim();
				int eq = main.indexOf('=');
				if (eq > 0 && main.substring(0, eq).trim().equalsIgnoreCase("wait")
						&& !main.substring(eq + 1).trim().isEmpty()) {
					return true;
				}
			}
		}
		return false;
	}

	private static List<String> splitPreferTokens(String header) {
		List<String> tokens = new ArrayList<>();
		StringBuilder current = new StringBuilder();
		boolean inQuotes = false;
		boolean escaped = false;
		for (int i = 0; i < header.length(); i++) {
			char c = header.charAt(i);
			if (escaped) {
				current.append(c);
				escaped = false;
			}
			else if (c == '\\' && inQuotes) {
				current.append(c);
				escaped = true;
			}
			else if (c == '"') {
				current.append(c);
				inQuotes = !inQuotes;
			}
			else if (c == ',' && !inQuotes) {
				String token = current.toString().trim();
				if (!token.isEmpty()) {
					tokens.add(token);
				}
				current.setLength(0);
			}
			else {
				current.append(c);
			}
		}
		String last = current.toString().trim();
		if (!last.isEmpty()) {
			tokens.add(last);
		}
		return tokens;
	}

	private static String preferTokenName(String rawToken) {
		int semi = rawToken.indexOf(';');
		String main = (semi < 0 ? rawToken : rawToken.substring(0, semi)).trim();
		int eq = main.indexOf('=');
		return (eq < 0 ? main : main.substring(0, eq)).trim().toLowerCase(Locale.ROOT);
	}

	private <T> Flux<T> monitor(Tm1Request<T> request, URI uri, URI monitor, Duration every) {
		Tm1Request<DataBuffer> poll = Tm1Request.bytes(ODataPath.link(URI.create(root).relativize(monitor).getPath()));
		AtomicBoolean finished = new AtomicBoolean();
		Mono<AsyncResult> once = exchange(poll, monitor, response -> {
			int status = response.statusCode().value();
			if (status == 202) {
				return response.releaseBody().thenMany(Flux.<AsyncResult>empty());
			}
			HttpHeaders headers = response.headers().asHttpHeaders();
			String contentType = headers.getFirst(HttpHeaders.CONTENT_TYPE);
			String asyncResultHeader = headers.getFirst(AsyncResult.ASYNC_RESULT_HEADER);
			return bytes(response).map(body -> AsyncResult.fromResponse(contentType, asyncResultHeader, body)).flux();
		}).next();
		Flux<T> result = Mono.defer(() -> once)
			.repeatWhenEmpty(Integer.MAX_VALUE, polls -> polls.concatMap(n -> Mono.delay(every)))
			.doOnNext(unwrapped -> finished.set(true))
			.flatMap(unwrapped -> unwrapped.shouldDeleteMonitor() ? deleteMonitor(poll, monitor).thenReturn(unwrapped)
					: Mono.just(unwrapped))
			.flatMapMany(unwrapped -> decode(request, uri, unwrapped.status(), unwrapped.body()));
		// Deleting the monitor before the result is what stops the work on TM1
		return Flux.usingWhen(Mono.just(monitor), m -> result, m -> Mono.empty(), (m, e) -> Mono.empty(),
				m -> finished.get() ? Mono.empty() : deleteMonitor(poll, m));
	}

	private Mono<Void> deleteMonitor(Tm1Request<?> poll, URI monitor) {
		return exchange(Tm1Request.delete(poll.path()), monitor,
				response -> response.releaseBody().<Void>thenMany(Flux.empty()))
			.then()
			.onErrorResume(e -> {
				log.debug("Couldn't delete the async monitor {}", monitor, e);
				return Mono.empty();
			});
	}

	private <R> Mono<R> error(ClientResponse response, String method, URI uri) {
		return errorOf(response, method, uri).flatMap(Mono::error);
	}

	// Login and close

	private Mono<LoggedIn> login(@Nullable String seedCookie, String reason) {
		URI targetUri = applicationUser != null && authSessionUri != null ? authSessionUri : uri(LOGIN_PATH);
		String targetMethod = applicationUser != null ? "POST" : "GET";
		// The authenticator's own failures (say, a passport it couldn't get) reach the
		// caller unchanged; only the login request's are mapped. It gets the login's
		// timeout too: it may ask another server (Cognos, for a passport), and one that
		// never answers would otherwise hold every request, and close(), for ever.
		Mono<LoggedIn> login = authenticator.authorization()
			.switchIfEmpty(Mono.error(() -> new IllegalStateException(
					"The authenticator " + authenticator.describe() + " supplied no credentials")))
			.timeout(timeouts.login(),
					Mono.error(() -> new Tm1TransportException(Tm1TransportException.Phase.CONNECT, true, targetMethod,
							targetUri.toString(),
							new TimeoutException("The authenticator " + authenticator.describe()
									+ " supplied no credentials within " + timeouts.login()))))
			.flatMap(authorization -> applicationUser != null && authSessionUri != null
					? sendApplicationLogin(authSessionUri, authorization, applicationUser)
					: sendLogin(targetUri, authorization, seedCookie));
		return observe("tm1.session.login", "tm1 login", reason, login)
			.doOnNext(session -> log.info("Logged in to TM1 at {} as {} (session {}, {})", root,
					authenticator.describe(), session.sessionId(), reason))
			.doOnError(e -> log.debug("Login to TM1 at {} failed", root, e));
	}

	private Mono<LoggedIn> sendApplicationLogin(URI authUri, String authorization, String user) {
		return Mono.defer(() -> web.post().uri(authUri).headers(h -> {
			odataHeaders(h, Tm1Request.Response.SINGLE);
			h.set(HttpHeaders.AUTHORIZATION, authorization);
		})
			.httpRequest(r -> responseTimeout(r.getNativeRequest(), timeouts.login()))
			.contentType(MediaType.APPLICATION_JSON)
			.bodyValue(json(Map.of("User", user)))
			.exchangeToMono(response -> {
				int status = response.statusCode().value();
				if (status == 401) {
					return bytes(response).flatMap(body -> Mono.error(Tm1ApiException.of(401,
							Tm1ErrorKind.CREDENTIAL_REJECTED, parseError(body), "POST", authUri.toString())));
				}
				if (status >= 400) {
					return error(response, "POST", authUri);
				}
				if (status >= 300) {
					return response.releaseBody()
						.then(Mono.error(unexpectedStatus(status,
								response.headers().asHttpHeaders().getFirst(HttpHeaders.LOCATION), "POST", authUri)));
				}
				String cookie = sessionCookie(response);
				return response.releaseBody().then(Mono.defer(() -> {
					if (cookie == null) {
						return Mono.error(new Tm1ProtocolException(
								"TM1 accepted the application login but set no " + cookieName + " cookie", null, "POST",
								authUri.toString(), null));
					}
					return Mono.just(cookie);
				}));
			}))
			.onErrorMap(e -> Transport.map(e, "POST", authUri.toString(), true))
			.flatMap(this::activateApplicationSession);
	}

	private Mono<LoggedIn> activateApplicationSession(String cookie) {
		URI activeUri = uri(LOGIN_PATH);
		return Mono.defer(() -> web.get().uri(activeUri).headers(h -> {
			odataHeaders(h, Tm1Request.Response.SINGLE);
			if (sessionContext != null) {
				h.set(SESSION_CONTEXT, HeaderText.utf8(sessionContext));
			}
		})
			.cookie(cookieName, cookie)
			.httpRequest(r -> responseTimeout(r.getNativeRequest(), timeouts.login()))
			.exchangeToMono(response -> {
				int status = response.statusCode().value();
				if (status == 401) {
					return bytes(response).flatMap(body -> Mono.error(Tm1ApiException.of(401,
							Tm1ErrorKind.CREDENTIAL_REJECTED, parseError(body), "GET", activeUri.toString())));
				}
				if (status >= 400) {
					return error(response, "GET", activeUri);
				}
				if (status >= 300) {
					return response.releaseBody()
						.then(Mono.error(unexpectedStatus(status,
								response.headers().asHttpHeaders().getFirst(HttpHeaders.LOCATION), "GET", activeUri)));
				}
				String refreshed = sessionCookie(response);
				String effective = refreshed != null ? refreshed : cookie;
				return bytes(response).map(body -> loggedIn(effective, body, activeUri));
			})).onErrorMap(e -> Transport.map(e, "GET", activeUri.toString(), true));
	}

	private Mono<LoggedIn> sendLogin(URI uri, String authorization, @Nullable String seedCookie) {
		return Mono.defer(() -> {
			WebClient.RequestHeadersSpec<?> spec = web.get().uri(uri).headers(h -> {
				odataHeaders(h, Tm1Request.Response.SINGLE);
				h.set(HttpHeaders.AUTHORIZATION, authorization);
				if (impersonate != null) {
					// At login only: TM1 decides the identity then and ignores the header
					// on later
					// requests (Tm1ImpersonationBehaviorTest)
					h.set(IMPERSONATE, HeaderText.utf8(impersonate));
				}
				if (sessionContext != null) {
					h.set(SESSION_CONTEXT, HeaderText.utf8(sessionContext));
				}
			}).httpRequest(r -> responseTimeout(r.getNativeRequest(), timeouts.login()));
			if (seedCookie != null) {
				// Log in the session TM1 opened for a 401, rather than opening another
				spec = spec.cookie(cookieName, seedCookie);
			}
			return spec.exchangeToMono(response -> {
				int status = response.statusCode().value();
				if (status == 401) {
					// TM1 answers a disabled impersonated user exactly like wrong
					// credentials
					if (impersonate != null) {
						ODataError why = new ODataError("",
								"The credentials were refused, or the user being impersonated (" + impersonate
										+ ") is disabled",
								null, List.of(), null);
						return response.releaseBody()
							.then(Mono.error(Tm1ApiException.of(401, Tm1ErrorKind.CREDENTIAL_REJECTED, why, "GET",
									uri.toString())));
					}
					return bytes(response).flatMap(body -> Mono.error(Tm1ApiException.of(401,
							Tm1ErrorKind.CREDENTIAL_REJECTED, parseError(body), "GET", uri.toString())));
				}
				if (status >= 400) {
					return errorOf(response, "GET", uri).flatMap(e -> Mono.error(impersonationError(e, uri)));
				}
				if (status >= 300) {
					return response.releaseBody()
						.then(Mono.error(unexpectedStatus(status,
								response.headers().asHttpHeaders().getFirst(HttpHeaders.LOCATION), "GET", uri)));
				}
				String cookie = sessionCookie(response);
				String value = cookie != null ? cookie : seedCookie;
				return bytes(response).map(body -> loggedIn(value, body, uri));
			});
		}).onErrorMap(e -> Transport.map(e, "GET", uri.toString(), true));
	}

	/**
	 * A login that impersonates and gets a 400 or 403 was refused for the impersonation:
	 * the user doesn't exist (400), or the logged-in user may not impersonate them (403).
	 * The classifier recognizes TM1 11.8's messages; this keeps the kind right if another
	 * version words them differently.
	 */
	private Throwable impersonationError(Throwable error, URI uri) {
		if (impersonate == null || !(error instanceof Tm1ApiException api)) {
			return error;
		}
		if (api.status() == 400 && api.kind() != Tm1ErrorKind.UNKNOWN_USER) {
			return Tm1ApiException.of(400, Tm1ErrorKind.UNKNOWN_USER, api.error(), "GET", uri.toString());
		}
		if (api.status() == 403 && api.kind() != Tm1ErrorKind.IMPERSONATION_REFUSED) {
			return Tm1ApiException.of(403, Tm1ErrorKind.IMPERSONATION_REFUSED, api.error(), "GET", uri.toString());
		}
		return error;
	}

	private LoggedIn loggedIn(@Nullable String cookie, byte[] body, URI uri) {
		if (cookie == null) {
			throw new Tm1ProtocolException("TM1 accepted the login but set no " + cookieName + " cookie", null, "GET",
					uri.toString(), null);
		}
		try {
			JsonNode id = mapper.readTree(body).get("ID");
			if (id == null || !id.canConvertToLong()) {
				throw new Tm1ProtocolException("TM1 accepted the login but didn't return the session ID", null, "GET",
						uri.toString(), null);
			}
			return new LoggedIn(cookie, id.asLong());
		}
		catch (JacksonException e) {
			throw new Tm1ProtocolException("TM1 accepted the login but its response isn't JSON", null, "GET",
					uri.toString(), e);
		}
	}

	private Mono<Void> sendClose(LoggedIn session) {
		URI uri = closeUri;
		Mono<Void> close = web.post().uri(uri).headers(h -> {
			odataHeaders(h, Tm1Request.Response.SINGLE);
			// TM1 sometimes drops the connection that carried a close, so the next
			// request to
			// reuse it gets no response at all. Don't put it back in the pool.
			h.set(HttpHeaders.CONNECTION, "close");
		})
			.cookie(cookieName, session.cookie())
			.httpRequest(r -> responseTimeout(r.getNativeRequest(), timeouts.close()))
			.contentType(MediaType.APPLICATION_JSON)
			.bodyValue(EMPTY_OBJECT)
			.exchangeToMono(response -> {
				int status = response.statusCode().value();
				log.debug("Received {} for POST {}", status, uri);
				// 401: the session was already gone (killed, or timed out), which is what
				// close wants
				if (status < 300 || status == 401) {
					return response.releaseBody();
				}
				if (status < 400) {
					return response.releaseBody()
						.then(Mono.error(unexpectedStatus(status,
								response.headers().asHttpHeaders().getFirst(HttpHeaders.LOCATION), "POST", uri)));
				}
				return error(response, "POST", uri);
			})
			.onErrorMap(e -> Transport.map(e, "POST", uri.toString(), true));
		return observe("tm1.session.close", "tm1 close", "close", close)
			.doOnSuccess(v -> log.info("Closed TM1 session {} at {}", session.sessionId(), root))
			.doOnError(
					e -> log.warn("Couldn't close TM1 session {} at {}: {}", session.sessionId(), root, e.toString()));
	}

	private static Tm1ProtocolException unexpectedStatus(int status, @Nullable String location, String method,
			URI uri) {
		String message = location != null && !location.isBlank()
				? "TM1 answered with unexpected redirect " + status + " to " + location
				: "TM1 answered with unexpected status " + status;
		return new Tm1ProtocolException(message, null, method, uri.toString(), null);
	}

	// Helpers

	URI uri(String relative) {
		// Already encoded by ODataPath and ODataQuery: never through a URI template,
		// which would
		// read the braces in TM1 control object names as variables
		return URI.create(root + relative);
	}

	private static void odataHeaders(HttpHeaders headers, Tm1Request.Response response) {
		headers.set("OData-Version", "4.0");
		headers.set("OData-MaxVersion", "4.0");
		headers.set(HttpHeaders.ACCEPT, accept(response));
	}

	/** The media types a request accepts, by how its response is read. */
	static String accept(Tm1Request.Response response) {
		return switch (response) {
			case TEXT -> "text/plain, application/json";
			case BYTES -> "*/*";
			default -> MediaType.APPLICATION_JSON_VALUE;
		};
	}

	private static void responseTimeout(Object nativeRequest, Duration timeout) {
		// Only Reactor Netty supports an idle timeout per request; other connectors use
		// their own settings
		if (nativeRequest instanceof HttpClientRequest netty) {
			netty.responseTimeout(timeout);
		}
	}

	byte[] json(Object body) {
		if (body instanceof byte[] bytes) {
			return bytes;
		}
		if (body instanceof Map<?, ?> map && map.isEmpty()) {
			return EMPTY_OBJECT;
		}
		try {
			return mapper.writeValueAsBytes(body);
		}
		catch (JacksonException e) {
			throw new IllegalArgumentException(
					"The request body can't be written as JSON: " + body.getClass().getName(), e);
		}
	}

	private @Nullable String sessionCookie(ClientResponse response) {
		return cookie(response, cookieName);
	}

	/**
	 * The {@code TM1SessionId} a response sets, found by name among all its
	 * {@code Set-Cookie} headers, or null. A cookie being expired ({@code Max-Age=0}, as
	 * {@code tm1.Close} sends) doesn't count. Parsed from the headers rather than through
	 * the connector's cookie support, so it works the same with any connector.
	 */
	static @Nullable String cookie(ClientResponse response) {
		return cookie(response, COOKIE);
	}

	static @Nullable String cookie(ClientResponse response, String name) {
		for (String header : response.headers().header(HttpHeaders.SET_COOKIE)) {
			String[] parts = header.split(";", -1);
			int eq = parts[0].indexOf('=');
			if (eq < 0 || !parts[0].substring(0, eq).trim().equals(name)) {
				continue;
			}
			String value = parts[0].substring(eq + 1).trim();
			boolean expired = false;
			for (int i = 1; i < parts.length; i++) {
				expired |= parts[i].trim().replace(" ", "").equalsIgnoreCase("Max-Age=0");
			}
			if (!value.isEmpty() && !expired) {
				return value;
			}
		}
		return null;
	}

	private Tm1ApiException unauthenticated(Tm1Request<?> request, URI uri) {
		return Tm1ApiException.of(401, Tm1ErrorKind.UNAUTHENTICATED, null, request.method().name(), uri.toString());
	}

	private <T> Mono<T> observe(String name, String contextualName, String reason, Mono<T> work) {
		return Mono.defer(() -> {
			Observation observation = Observation.createNotStarted(name, observations)
				.contextualName(contextualName)
				.lowCardinalityKeyValue(KeyValue.of("tm1.reason", reason))
				.start();
			return work.doOnError(observation::error).doFinally(signal -> observation.stop());
		});
	}

	/**
	 * One login and what it led to: shared by every request until it fails or the session
	 * expires.
	 */
	private final class Attempt {

		final Mono<LoggedIn> login;

		/** When TM1 refused this login ({@link System#nanoTime()} scale), or never. */
		volatile long refusedAt = NOT_REFUSED;

		Attempt(@Nullable String seedCookie, String reason) {
			// cache(): concurrent requests share one login. A failed login is forgotten,
			// so
			// the next request tries again, unless TM1 refused it: then it's kept for a
			// while
			// (see failed()).
			this.login = Mono.defer(() -> login(seedCookie, reason)).doOnError(e -> failed(this, e)).cache();
		}

		/**
		 * Whether TM1 refused this login recently enough that it shouldn't be tried
		 * again.
		 */
		boolean refusedRecently() {
			long at = refusedAt;
			return at != NOT_REFUSED && nanoTime.getAsLong() - at < timeouts.refusedLogin().toNanos();
		}

		/**
		 * Waits for this login if it's in progress, then closes the session. A failed
		 * login leaves nothing to close.
		 */
		Mono<Void> close() {
			return login.onErrorResume(e -> Mono.empty()).flatMap(Connection.this::sendClose);
		}

	}

	/**
	 * A 401 on an established session: the session expired or was killed. Internal, never
	 * seen by callers.
	 */
	static final class Expired extends RuntimeException {

		private static final long serialVersionUID = 1L;

		/** The cookie of the session TM1 opened along with the 401, or null. */
		final transient @Nullable String cookie;

		Expired(@Nullable String cookie) {
			super("TM1 session expired", null, false, false);
			this.cookie = cookie;
		}

	}

}
