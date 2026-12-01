// SPDX-License-Identifier: Apache-2.0

package io.skipcheck.tm1.client.session;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.function.Function;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import org.jspecify.annotations.Nullable;
import org.springframework.http.HttpMethod;

import io.skipcheck.tm1.client.Tm1Operation;
import io.skipcheck.tm1.client.Tm1Request;
import io.skipcheck.tm1.client.version.Tm1SupportFact;
import io.skipcheck.tm1.csdl.CsdlDocument;
import io.skipcheck.tm1.csdl.CsdlEntityContainer;
import tools.jackson.databind.JsonNode;

/**
 * The features a request uses, derived from the request itself rather than tagged at its
 * call site (#506): its operation, the endpoint its first path segment names, and the
 * properties a write sets. Derived without I/O. A write's type comes from
 * {@code $metadata} later, in {@link #features(CsdlDocument)}.
 *
 * <p>
 * A guess of the wrong kind ({@code Singleton Threads} for an entity set) matches no
 * fact, which is all these are checked against. Requests deeper than one entity or
 * singleton aren't checked for writes: their type would need the whole path typed.
 *
 * @param endpoints the endpoint IDs: the operation's, and the first segment's as each
 * kind it could be
 * @param verb {@code Patch} or {@code Create} for a write to a set, an entity or a
 * singleton, or {@code null}
 * @param target the entity set or singleton written to, or {@code null}
 * @param keyed whether the write's target has a key, so it's one entity
 * @param properties every property path the write's body sets, such as
 * {@code Administration/StartupChores}
 */
record RequestFeatures(List<String> endpoints, @Nullable String verb, @Nullable String target, boolean keyed,
		List<String> properties) {

	/** The first segment's name, and whether parentheses follow it. */
	private static final Pattern FIRST = Pattern.compile("([A-Za-z_][A-Za-z0-9_]*)(\\()?");

	static RequestFeatures of(Tm1Request<?> request, Function<@Nullable Object, @Nullable JsonNode> written) {
		List<String> endpoints = new ArrayList<>();
		request.operation().map(RequestFeatures::endpoint).ifPresent(endpoints::add);
		String path = request.path().toString();
		int end = segmentEnd(path);
		Matcher first = FIRST.matcher(path.substring(0, end));
		if (!first.lookingAt()) {
			return new RequestFeatures(List.copyOf(endpoints), null, null, false, List.of());
		}
		String name = first.group(1);
		boolean parens = first.group(2) != null;
		boolean alone = end == path.length() || path.charAt(end) == '?';
		HttpMethod method = request.method();
		// A read of the set, an entity, or one of TM1's options on them (!delta, $count):
		// not
		// a navigation or a bound operation under them, which a read fact says nothing of
		boolean option = !alone && path.charAt(end) == '/' && end + 1 < path.length()
				&& (path.charAt(end + 1) == '!' || path.charAt(end + 1) == '$');
		boolean read = HttpMethod.GET.equals(method) && (alone || option);
		if (read) {
			endpoints.add("EntitySet " + name);
			endpoints.add("Singleton " + name);
		}
		if (parens && HttpMethod.GET.equals(method)) {
			endpoints.add("FunctionImport " + name);
		}
		if (HttpMethod.POST.equals(method) && alone && !parens) {
			endpoints.add("ActionImport " + name);
		}
		String verb = !alone ? null : HttpMethod.PATCH.equals(method) ? "Patch"
				: HttpMethod.POST.equals(method) && !parens ? "Create" : null;
		List<String> properties = new ArrayList<>();
		// Only now, for a write that could matter, is the body written
		JsonNode body = verb == null ? null : written.apply(request.body());
		if (body != null && body.isObject()) {
			walk(body, "", properties);
		}
		return verb == null || properties.isEmpty()
				? new RequestFeatures(List.copyOf(endpoints), null, null, false, List.of())
				: new RequestFeatures(List.copyOf(endpoints), verb, name, parens, List.copyOf(properties));
	}

	/**
	 * Whether any of these could be one of the facts' features, whatever the write's
	 * type: if not, nothing need be read to check the request.
	 */
	boolean couldMatch(List<Tm1SupportFact> facts) {
		return facts.stream().anyMatch(fact -> endpoints.contains(fact.feature())) || writeCouldMatch(facts);
	}

	/**
	 * Whether a property the write sets could be one of the facts' write features,
	 * whatever its type: only then is {@code $metadata} read, for the type.
	 */
	boolean writeCouldMatch(List<Tm1SupportFact> facts) {
		if (verb == null) {
			return false;
		}
		for (Tm1SupportFact fact : facts) {
			String feature = fact.feature();
			int slash = feature.indexOf('/');
			if (feature.startsWith(verb + " ") && slash > 0 && properties.contains(feature.substring(slash + 1))) {
				return true;
			}
		}
		return false;
	}

	/**
	 * The features, the write's with its target's type: {@code Create} into an entity
	 * set, {@code Patch} of one entity or a singleton. Without {@code $metadata}, or for
	 * a target it doesn't type, the endpoints alone.
	 */
	List<String> features(@Nullable CsdlDocument metadata) {
		if (verb == null || target == null || metadata == null) {
			return endpoints;
		}
		Optional<String> type = typeOf(metadata, target, verb, keyed);
		if (type.isEmpty()) {
			return endpoints;
		}
		List<String> features = new ArrayList<>(endpoints);
		properties.forEach(property -> features.add(verb + " " + type.get() + "/" + property));
		return features;
	}

	private static Optional<String> typeOf(CsdlDocument metadata, String target, String verb, boolean keyed) {
		Optional<CsdlEntityContainer> container = metadata.entityContainer();
		if (container.isEmpty()) {
			return Optional.empty();
		}
		for (CsdlEntityContainer.EntitySet set : container.get().entitySets()) {
			if (set.name().equals(target) && ("Create".equals(verb) != keyed)) {
				return Optional.of(simple(set.entityType()));
			}
		}
		for (CsdlEntityContainer.Singleton singleton : container.get().singletons()) {
			if (singleton.name().equals(target) && "Patch".equals(verb) && !keyed) {
				return Optional.of(simple(singleton.type()));
			}
		}
		return Optional.empty();
	}

	private static String endpoint(Tm1Operation operation) {
		String binding = operation.bindingType();
		if (binding != null && binding.startsWith("Collection(") && binding.endsWith(")")) {
			String kind = operation.kind() == Tm1Operation.Kind.ACTION ? "Action" : "Function";
			return kind + " Collection(" + simple(binding.substring(11, binding.length() - 1)) + ")/"
					+ simple(operation.name());
		}
		return operation.endpoint();
	}

	/**
	 * Every property path an object sets, recursing into objects; not arrays, nor
	 * annotations.
	 */
	private static void walk(JsonNode object, String prefix, List<String> out) {
		for (Map.Entry<String, JsonNode> property : object.properties()) {
			String name = property.getKey();
			if (name.indexOf('@') >= 0 || name.indexOf('/') >= 0) {
				continue;
			}
			out.add(prefix + name);
			if (property.getValue().isObject()) {
				walk(property.getValue(), prefix + name + "/", out);
			}
		}
	}

	/**
	 * Where the first segment ends: at a slash or query outside parentheses and quotes.
	 */
	private static int segmentEnd(String path) {
		int depth = 0;
		boolean quoted = false;
		for (int i = 0; i < path.length(); i++) {
			char c = path.charAt(i);
			if (c == '\'') {
				quoted = !quoted;
			}
			else if (!quoted && c == '(') {
				depth++;
			}
			else if (!quoted && c == ')') {
				depth--;
			}
			else if (!quoted && depth == 0 && (c == '/' || c == '?')) {
				return i;
			}
		}
		return path.length();
	}

	private static String simple(String qualified) {
		return qualified.substring(qualified.lastIndexOf('.') + 1);
	}

	@Override
	public String toString() {
		return "RequestFeatures" + endpoints
				+ (verb == null ? "" : " " + verb.toLowerCase(Locale.ROOT) + " " + target + properties);
	}

}