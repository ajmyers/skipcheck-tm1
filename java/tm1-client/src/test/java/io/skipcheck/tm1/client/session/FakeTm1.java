// SPDX-License-Identifier: Apache-2.0

package io.skipcheck.tm1.client.session;

import java.lang.reflect.Proxy;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Function;

import org.reactivestreams.Publisher;
import org.springframework.core.io.buffer.DataBuffer;
import org.springframework.core.io.buffer.DataBufferFactory;
import org.springframework.core.io.buffer.DataBufferUtils;
import org.springframework.core.io.buffer.DefaultDataBufferFactory;
import org.springframework.http.HttpCookie;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.client.reactive.AbstractClientHttpRequest;
import org.springframework.http.codec.HttpMessageWriter;
import org.springframework.http.server.reactive.ServerHttpRequest;
import org.springframework.util.LinkedMultiValueMap;
import org.springframework.util.MultiValueMap;
import org.springframework.web.reactive.function.BodyInserter;
import org.springframework.web.reactive.function.client.ClientRequest;
import org.springframework.web.reactive.function.client.ClientResponse;
import org.springframework.web.reactive.function.client.ExchangeFunction;
import org.springframework.web.reactive.function.client.ExchangeStrategies;
import org.springframework.web.reactive.function.client.WebClient;

import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.netty.http.client.HttpClientRequest;

/**
 * A stand-in for TM1 behind WebClient, for unit tests of the session: answers requests by
 * {@code METHOD path?query} with canned responses, and records every request.
 *
 * <p>
 * Unless told otherwise, a login ({@code GET ActiveSession?$select=ID}) succeeds with
 * cookie {@code c1} and session ID 1, the next with {@code c2} and 2, and so on (a login
 * that sends a cookie keeps it, as with TM1), and {@code tm1.Close} answers 204.
 */
final class FakeTm1 implements ExchangeFunction {

	static final String ROOT = "http://tm1.test/api/v1/";
	static final String LOGIN = "GET ActiveSession?$select=ID";
	static final String CLOSE = "POST ActiveSession/tm1.Close";

	private final Map<String, List<Function<ClientRequest, Mono<ClientResponse>>>> handlers = new ConcurrentHashMap<>();

	private final List<ClientRequest> requests = new CopyOnWriteArrayList<>();

	private int logins;

	FakeTm1() {
		on(LOGIN, request -> {
			int n;
			synchronized (this) {
				n = ++logins;
			}
			// Like TM1: a login that sends a cookie logs that session in, and sets no new
			// cookie
			return Mono.just(cookie(request) != null ? json(200, "{\"ID\":" + n + "}")
					: json(200, "{\"ID\":" + n + "}", "TM1SessionId=c" + n + "; Path=/api/; HttpOnly"));
		});
		on(CLOSE, request -> Mono.just(ClientResponse.create(HttpStatus.NO_CONTENT).build()));
	}

	/** Answers {@code key} with {@code handler} from now on. */
	FakeTm1 on(String key, Function<ClientRequest, Mono<ClientResponse>> handler) {
		handlers.put(key, new ArrayList<>(List.of(handler)));
		return this;
	}

	/**
	 * Answers {@code key} with each handler once, in order, then keeps using the last
	 * one.
	 */
	@SafeVarargs
	final FakeTm1 onEach(String key, Function<ClientRequest, Mono<ClientResponse>>... answers) {
		List<Function<ClientRequest, Mono<ClientResponse>>> list = new ArrayList<>();
		for (Function<ClientRequest, Mono<ClientResponse>> answer : answers) {
			list.add(answer);
		}
		handlers.put(key, list);
		return this;
	}

	Tm1Session session() {
		return session(Tm1Session.builder());
	}

	Tm1Session session(Tm1Session.Builder builder) {
		return sessionWithOwnCredentials(builder.basicAuth("admin", "apple"));
	}

	/** A session from {@code builder}, which sets its own credentials. */
	Tm1Session sessionWithOwnCredentials(Tm1Session.Builder builder) {
		return builder.baseUrl(ROOT).webClient(WebClient.builder().exchangeFunction(this)).build();
	}

	@Override
	public Mono<ClientResponse> exchange(ClientRequest request) {
		requests.add(request);
		String key = key(request);
		List<Function<ClientRequest, Mono<ClientResponse>>> answers = handlers.get(key);
		if (answers == null) {
			return Mono.just(json(404, "{\"error\":{\"code\":\"278\",\"message\":\"No fake for " + key + "\"}}"));
		}
		Function<ClientRequest, Mono<ClientResponse>> answer;
		synchronized (answers) {
			answer = answers.size() > 1 ? answers.remove(0) : answers.get(0);
		}
		return Mono.defer(() -> answer.apply(request));
	}

	List<ClientRequest> requests() {
		return requests;
	}

	List<ClientRequest> requests(String key) {
		return requests.stream().filter(r -> key(r).equals(key)).toList();
	}

	static String key(ClientRequest request) {
		String uri = request.url().toString();
		return request.method().name() + " " + (uri.startsWith(ROOT) ? uri.substring(ROOT.length()) : uri);
	}

	/** The request's Cookie header, or null. */
	static String cookie(ClientRequest request) {
		List<String> cookies = request.cookies().get(Connection.COOKIE);
		return cookies == null || cookies.isEmpty() ? null : cookies.get(0);
	}

	static String authorization(ClientRequest request) {
		return request.headers().getFirst(HttpHeaders.AUTHORIZATION);
	}

	/** Captures the request's body as UTF-8 text. */
	static String bodyText(ClientRequest request) {
		Sink sink = new Sink(request, null);
		BodyInserter.Context context = new BodyInserter.Context() {
			@Override
			public List<HttpMessageWriter<?>> messageWriters() {
				return ExchangeStrategies.withDefaults().messageWriters();
			}

			@Override
			public Optional<ServerHttpRequest> serverRequest() {
				return Optional.empty();
			}

			@Override
			public Map<String, Object> hints() {
				return Map.of();
			}
		};
		request.body().insert(sink, context).block();
		return sink.captured.get();
	}

	/**
	 * The response timeout the session set on the request (Reactor Netty's, which the
	 * fake's requests never reach), or null if it set none.
	 */
	static Duration responseTimeout(ClientRequest request) {
		AtomicReference<Duration> set = new AtomicReference<>();
		Object netty = Proxy.newProxyInstance(HttpClientRequest.class.getClassLoader(),
				new Class<?>[] { HttpClientRequest.class }, (proxy, method, args) -> {
					if (method.getName().equals("responseTimeout")) {
						set.set((Duration) args[0]);
						return proxy;
					}
					throw new UnsupportedOperationException(method.getName());
				});
		request.httpRequest().accept(new Sink(request, netty));
		return set.get();
	}

	/** A request on no connection, that keeps the body written to it. */
	private static final class Sink extends AbstractClientHttpRequest {

		private final ClientRequest request;

		private final Object nativeRequest;

		final AtomicReference<String> captured = new AtomicReference<>("");

		Sink(ClientRequest request, Object nativeRequest) {
			this.request = request;
			this.nativeRequest = nativeRequest;
		}

		@Override
		public HttpMethod getMethod() {
			return request.method();
		}

		@Override
		public URI getURI() {
			return request.url();
		}

		@Override
		public DataBufferFactory bufferFactory() {
			return DefaultDataBufferFactory.sharedInstance;
		}

		@Override
		@SuppressWarnings({ "TypeParameterUnusedInFormals", "unchecked" })
		public <T> T getNativeRequest() {
			if (nativeRequest == null) {
				throw new UnsupportedOperationException();
			}
			return (T) nativeRequest;
		}

		@Override
		protected void applyHeaders() {
		}

		@Override
		protected void applyCookies() {
		}

		@Override
		protected HttpHeaders initReadOnlyHeaders() {
			return HttpHeaders.readOnlyHttpHeaders(new HttpHeaders());
		}

		@Override
		public MultiValueMap<String, HttpCookie> getCookies() {
			return new LinkedMultiValueMap<>();
		}

		@Override
		public Mono<Void> writeWith(Publisher<? extends DataBuffer> body) {
			return DataBufferUtils.join(Flux.from(body)).doOnNext(buffer -> {
				try {
					captured.set(buffer.toString(StandardCharsets.UTF_8));
				}
				finally {
					DataBufferUtils.release(buffer);
				}
			}).then();
		}

		@Override
		public Mono<Void> writeAndFlushWith(Publisher<? extends Publisher<? extends DataBuffer>> body) {
			return writeWith(Flux.from(body).flatMap(Flux::from));
		}

		@Override
		public Mono<Void> setComplete() {
			return Mono.empty();
		}

	}

	static ClientResponse json(int status, String body, String... setCookies) {
		ClientResponse.Builder builder = ClientResponse.create(HttpStatus.valueOf(status))
			.header(HttpHeaders.CONTENT_TYPE, "application/json");
		for (String cookie : setCookies) {
			builder.header(HttpHeaders.SET_COOKIE, cookie);
		}
		return builder.body(body).build();
	}

	static ClientResponse status(int status, String... setCookies) {
		ClientResponse.Builder builder = ClientResponse.create(HttpStatus.valueOf(status));
		for (String cookie : setCookies) {
			builder.header(HttpHeaders.SET_COOKIE, cookie);
		}
		return builder.build();
	}

	static ClientResponse text(String body) {
		return ClientResponse.create(HttpStatus.OK).header(HttpHeaders.CONTENT_TYPE, "text/plain").body(body).build();
	}

}
