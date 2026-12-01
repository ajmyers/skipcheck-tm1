// SPDX-License-Identifier: Apache-2.0

package io.skipcheck.tm1.probe;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.Deque;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.NavigableMap;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;

import org.jspecify.annotations.Nullable;

import io.skipcheck.tm1.csdl.CsdlDocument;
import io.skipcheck.tm1.csdl.CsdlEntityContainer;
import io.skipcheck.tm1.csdl.CsdlEntityType;
import io.skipcheck.tm1.csdl.CsdlNavigationProperty;
import io.skipcheck.tm1.csdl.CsdlProperty;
import io.skipcheck.tm1.csdl.CsdlStructuredType;
import tools.jackson.databind.JsonNode;

/**
 * Finds, for each entity type, a path where TM1 checks {@code $select} names, and an
 * entity of it to read values from.
 *
 * <p>
 * It walks from the entity sets and singletons through the navigation properties
 * {@code $metadata} declares, breadth first and in name order, so the same server gives
 * the same paths. Through a collection it picks an entity named with the fixtures' prefix
 * first, then any but a control object ({@code }Cubes}), then a control object.
 *
 * <p>
 * A type the walk found no checked path to is then tried in a {@code $expand} from a
 * collection of the type that holds it
 * ({@code AuditLogEntries?$top=1&$expand=AuditDetails($select=…)}): TM1 checks names
 * there too, and answers it where an entity of the collection can't be addressed
 * ({@code AuditLogEntries(1)} is 501) or the collection is empty.
 */
public final class ProbePaths {

	/** The deepest path walked, in segments. */
	static final int MAX_DEPTH = 8;

	private final CsdlDocument metadata;

	private final ProbeClient client;

	private final PropertyNameOracle oracle;

	private final String prefix;

	/**
	 * Where to probe a type.
	 *
	 * @param path a path where TM1 checks {@code $select} names, or null if none was
	 * found
	 * @param entity a path to one entity of the type, or null if none was found
	 * @param answered whether TM1 answered a {@code $select} at some path of the type
	 * without checking its names, though no entity was found: in a {@code $expand} of an
	 * open type ({@code Rowsets?$expand=Rows($select=…)})
	 */
	public record Reach(@Nullable String path, @Nullable String entity, boolean answered) {

		/**
		 * Where to probe a type, as the walk through entities finds it.
		 * @param path a path where TM1 checks {@code $select} names, or null if none
		 * @param entity a path to one entity of the type, or null if none was found
		 */
		public Reach(@Nullable String path, @Nullable String entity) {
			this(path, entity, false);
		}

	}

	/**
	 * A path finder.
	 * @param metadata the server's {@code $metadata}
	 * @param client the server's client
	 * @param oracle checks whether TM1 checks names at a path
	 * @param prefix the fixtures' names start with this
	 */
	public ProbePaths(CsdlDocument metadata, ProbeClient client, PropertyNameOracle oracle, String prefix) {
		this.metadata = metadata;
		this.client = client;
		this.oracle = oracle;
		this.prefix = prefix;
	}

	private record Step(String path, String type, boolean collection) {
	}

	/**
	 * Walks the server.
	 * @param seeds entities to start from, by qualified type name, such as a cellset the
	 * fixtures made (TM1 lists none)
	 * @return what was found, by the type's simple name, for every entity type
	 * {@code $metadata} defines
	 */
	public NavigableMap<String, Reach> find(Map<String, String> seeds) {
		return find(seeds, Map.of());
	}

	/**
	 * Walks the server, then on from more entities, for the types the walk didn't find.
	 * What the first walk found stays as it was: an entity to start from doesn't change
	 * the path to a type it also leads to.
	 * @param seeds entities to start from, by qualified type name, such as a cellset the
	 * fixtures made (TM1 lists none)
	 * @param later entities to walk on from once the walk from {@code seeds} and the
	 * entity sets is done, by qualified type name: a subtype's entity (an entity of a
	 * subtype is checked against its own type), or one TM1 doesn't list (a debug context)
	 * @return what was found, by the type's simple name, for every entity type
	 * {@code $metadata} defines
	 */
	public NavigableMap<String, Reach> find(Map<String, String> seeds, Map<String, String> later) {
		Deque<Step> queue = new ArrayDeque<>();
		new TreeMap<>(seeds).forEach((type, path) -> queue.add(new Step(path, metadata.qualify(type), false)));
		CsdlEntityContainer container = metadata.entityContainer()
			.orElseThrow(() -> new IllegalArgumentException("$metadata has no entity container"));
		container.entitySets()
			.stream()
			.sorted(Comparator.comparing(CsdlEntityContainer.EntitySet::name))
			.forEach(s -> queue.add(new Step(s.name(), metadata.qualify(s.entityType()), true)));
		container.singletons()
			.stream()
			.sorted(Comparator.comparing(CsdlEntityContainer.Singleton::name))
			.forEach(s -> queue.add(new Step(s.name(), metadata.qualify(s.type()), false)));

		Map<String, String> checked = new TreeMap<>();
		Map<String, String> entities = new TreeMap<>();
		// Per type, where it's held in a $expand, in the order the walk found them
		Map<String, Set<String>> expands = new TreeMap<>();
		Set<String> tried = new HashSet<>();
		walk(queue, checked, entities, expands, tried);
		new TreeMap<>(later).forEach((type, path) -> queue.add(new Step(path, metadata.qualify(type), false)));
		walk(queue, checked, entities, expands, tried);
		return reach(checked, entities, expands);
	}

	/** Walks from what's queued, breadth first, until nothing is. */
	private void walk(Deque<Step> queue, Map<String, String> checked, Map<String, String> entities,
			Map<String, Set<String>> expands, Set<String> tried) {
		while (!queue.isEmpty()) {
			Step step = queue.poll();
			String type = step.type();
			String probe = step.collection() ? step.path() + "?$top=1" : step.path();
			if (!checked.containsKey(type) && tried.add(probe)) {
				known(type).filter(k -> oracle.checks(probe, k)).ifPresent(k -> checked.put(type, probe));
			}
			if (entities.containsKey(type)) {
				continue;
			}
			String entity = step.collection() ? pick(step.path(), type) : exists(step.path()) ? step.path() : null;
			if (step.collection()) {
				for (CsdlNavigationProperty navigation : navigations(type)) {
					expands.computeIfAbsent(metadata.qualify(navigation.type().name()), k -> new LinkedHashSet<>())
						.add(expand(step.path(), type, navigation.name()));
				}
			}
			if (entity == null) {
				continue;
			}
			entities.put(type, entity);
			if (entity.split("/").length >= MAX_DEPTH) {
				continue;
			}
			for (CsdlNavigationProperty navigation : navigations(type)) {
				String target = metadata.qualify(navigation.type().name());
				if (!entities.containsKey(target) || !checked.containsKey(target)) {
					queue.add(new Step(entity + "/" + navigation.name(), target, navigation.type().collection()));
				}
			}
		}
	}

	/**
	 * What the walks found, and a {@code $expand} path for what they found no checked
	 * path to: only for those, so what they found stays as it was.
	 */
	private NavigableMap<String, Reach> reach(Map<String, String> checked, Map<String, String> entities,
			Map<String, Set<String>> expands) {
		Set<String> answered = new HashSet<>();
		expands.forEach((type, paths) -> {
			if (checked.containsKey(type)) {
				return;
			}
			for (String path : paths) {
				Optional<String> known = known(type);
				if (known.isEmpty()) {
					return;
				}
				if (client.get(PropertyNameOracle.select(path, known.get())).ok()) {
					if (!client.get(PropertyNameOracle.select(path, PropertyNameOracle.NO_SUCH_PROPERTY)).ok()) {
						checked.put(type, path);
						return;
					}
					answered.add(type);
				}
			}
		});

		NavigableMap<String, Reach> reach = new TreeMap<>();
		metadata.schemas().forEach(schema -> schema.entityTypes().forEach(t -> {
			String qualified = schema.namespace() + "." + t.name();
			String path = checked.get(qualified);
			reach.put(t.name(), new Reach(path, entities.get(qualified), path == null && answered.contains(qualified)));
		}));
		return Collections.unmodifiableNavigableMap(reach);
	}

	/**
	 * A path where TM1 reads a navigation's names in a {@code $expand} of the first
	 * member of a collection: {@code Coll?$top=1&$select=Key&$expand=Nav($select=…)}, the
	 * place of the name {@link PropertyNameOracle#NAME}.
	 */
	private String expand(String collection, String type, String navigation) {
		List<String> keys = keys(type);
		return collection + "?$top=1" + (keys.isEmpty() ? "" : "&$select=" + keys.get(0)) + "&$expand=" + navigation
				+ "($select=" + PropertyNameOracle.NAME + ")";
	}

	/** A property the type declares, to check TM1 accepts a real name at a path. */
	private Optional<String> known(String type) {
		for (CsdlStructuredType t : metadata.typeHierarchy(type)) {
			if (t instanceof CsdlEntityType entity && !entity.key().isEmpty()) {
				return Optional.of(entity.key().get(0));
			}
		}
		return metadata.typeHierarchy(type)
			.stream()
			.flatMap(t -> t.properties().stream())
			.map(CsdlProperty::name)
			.findFirst();
	}

	private List<CsdlNavigationProperty> navigations(String type) {
		List<CsdlNavigationProperty> all = new ArrayList<>();
		metadata.typeHierarchy(type).forEach(t -> all.addAll(t.navigationProperties()));
		all.sort(Comparator.comparing(CsdlNavigationProperty::name));
		return all;
	}

	private boolean exists(String path) {
		ProbeClient.Answer answer = client.get(path);
		return answer.status() == 200;
	}

	/** One entity of a collection, as a path, or null if it has none. */
	private @Nullable String pick(String collection, String type) {
		ProbeClient.Answer answer = client.get(collection + "?$top=100");
		JsonNode body = answer.body();
		if (!answer.ok() || body == null || !body.path("value").isArray()) {
			return null;
		}
		List<String> keys = keys(type);
		String best = null;
		int bestRank = Integer.MAX_VALUE;
		for (JsonNode item : body.path("value")) {
			String path = pathOf(collection, item, keys);
			if (path == null) {
				continue;
			}
			String name = item.path(keys.isEmpty() ? "Name" : keys.get(0)).asString("");
			int rank = name.startsWith(prefix) ? 0 : name.startsWith("}") ? 2 : 1;
			if (rank < bestRank) {
				best = path;
				bestRank = rank;
			}
		}
		return best;
	}

	private @Nullable String pathOf(String collection, JsonNode item, List<String> keys) {
		JsonNode id = item.get("@odata.id");
		if (id != null && id.isString() && !id.asString().contains("://")) {
			return id.asString();
		}
		if (keys.isEmpty()) {
			return null;
		}
		List<String> parts = new ArrayList<>();
		for (String key : keys) {
			JsonNode value = item.get(key);
			if (value == null || value.isNull()) {
				return null;
			}
			String literal = value.isString() ? "'" + value.asString().replace("'", "''") + "'" : value.asString();
			parts.add(keys.size() == 1 ? literal : key + "=" + literal);
		}
		return collection + "(" + String.join(",", parts) + ")";
	}

	private List<String> keys(String type) {
		for (CsdlStructuredType t : metadata.typeHierarchy(type)) {
			if (t instanceof CsdlEntityType entity && !entity.key().isEmpty()) {
				return entity.key();
			}
		}
		return List.of();
	}

}
