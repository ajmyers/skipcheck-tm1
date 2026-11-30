// SPDX-License-Identifier: Apache-2.0

package io.skipcheck.tm1.codegen;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;

import org.jspecify.annotations.Nullable;

import io.skipcheck.tm1.csdl.CsdlAnnotation;
import io.skipcheck.tm1.csdl.CsdlDocument;
import io.skipcheck.tm1.csdl.CsdlEntityContainer;
import io.skipcheck.tm1.csdl.CsdlEntityType;
import io.skipcheck.tm1.csdl.CsdlEnumType;
import io.skipcheck.tm1.csdl.CsdlNavigationProperty;
import io.skipcheck.tm1.csdl.CsdlOperation;
import io.skipcheck.tm1.csdl.CsdlParameter;
import io.skipcheck.tm1.csdl.CsdlProperty;
import io.skipcheck.tm1.csdl.CsdlRevision;
import io.skipcheck.tm1.csdl.CsdlSchema;
import io.skipcheck.tm1.csdl.CsdlStructuredType;
import io.skipcheck.tm1.csdl.CsdlTypeRef;
import tools.jackson.core.util.DefaultIndenter;
import tools.jackson.core.util.DefaultPrettyPrinter;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.JsonNodeFactory;
import tools.jackson.databind.node.ObjectNode;

/**
 * Exports the API spec ({@code spec/tm1-api.json}): the {@code $metadata} snapshot as
 * plain JSON, with the {@linkplain Overlay overlay} merged in, for the generators of
 * clients in other languages. It's what every client is generated from, so they share one
 * reading of {@code $metadata}:
 *
 * <ul>
 * <li>{@code enums}, {@code types} and {@code operations}, with descriptions and
 * {@code Core.Revisions} (since, deprecated);</li>
 * <li>{@code container}: entity sets, singletons and imports;</li>
 * <li>{@code endpoints}: the coverage gate's inventory, the unit every client's coverage
 * is counted in, with the overlay's notes.</li>
 * </ul>
 *
 * <p>
 * Type references are fully qualified ({@code ibm.tm1.api.v1.Cube}) or {@code Edm.*};
 * operations carry the name they're called by in a path ({@code tm1.Reserve}). Lists are
 * sorted, so the file diffs cleanly when the snapshot changes. The format is versioned by
 * {@code specVersion}.
 */
public final class ApiSpecExporter {

	/** The version of the spec's format. */
	public static final int SPEC_VERSION = 2;

	private static final JsonNodeFactory JSON = JsonNodeFactory.instance;

	private final CsdlDocument metadata;

	private final Overlay overlay;

	private final Undeclared undeclared;

	private final Writes writes;

	private final Offers offers;

	private final List<String> probes;

	private final List<String> snapshots;

	private final Support support;

	/**
	 * An exporter.
	 * @param metadata the {@code $metadata} snapshot
	 * @param overlay what TM1 does differently from it
	 * @param snapshot the snapshot's file name, recorded in the spec
	 */
	public ApiSpecExporter(CsdlDocument metadata, Overlay overlay, String snapshot) {
		this(metadata, overlay, List.of(snapshot), Undeclared.NONE, Writes.NONE, Offers.NONE, List.of());
	}

	/**
	 * An exporter, with what a probe found, and the write types the clients generate.
	 * @param metadata the {@code $metadata} document, with the undeclared properties
	 * added
	 * @param overlay what TM1 does differently from it, with the undeclared properties'
	 * departures
	 * @param snapshot the snapshot's file name, recorded in the spec
	 * @param undeclared the undeclared properties, marked in the spec
	 * @param writes what writes do, exported as each type's write section
	 * @param offers the write types and their setters, exported as {@code offers}
	 * @param probe the probe file's name, recorded in the spec, or null if there's none
	 */
	public ApiSpecExporter(CsdlDocument metadata, Overlay overlay, String snapshot, Undeclared undeclared,
			Writes writes, Offers offers, @Nullable String probe) {
		this(metadata, overlay, List.of(snapshot), undeclared, writes, offers,
				probe == null ? List.of() : List.of(probe));
	}

	/**
	 * An exporter over one or more merged {@code $metadata} snapshots and probe files.
	 * @param metadata the merged {@code $metadata} document, with undeclared properties
	 * added
	 * @param overlay what TM1 does differently from it, with the undeclared properties'
	 * departures
	 * @param snapshots the snapshot file names, oldest-first (at least one)
	 * @param undeclared the undeclared properties, marked in the spec
	 * @param writes what writes do, exported as each type's write section
	 * @param offers the write types and their setters, exported as {@code offers}
	 * @param probes the probe file names, oldest-first
	 */
	public ApiSpecExporter(CsdlDocument metadata, Overlay overlay, List<String> snapshots, Undeclared undeclared,
			Writes writes, Offers offers, List<String> probes) {
		this(metadata, overlay, snapshots, undeclared, writes, offers, probes, Support.NONE);
	}

	/**
	 * An exporter over one or more merged {@code $metadata} snapshots and probe files,
	 * with what each TM1 version supports beyond them.
	 * @param metadata the merged {@code $metadata} document, with undeclared properties
	 * added
	 * @param overlay what TM1 does differently from it, with the undeclared properties'
	 * departures
	 * @param snapshots the snapshot file names, oldest-first (at least one)
	 * @param undeclared the undeclared properties, marked in the spec
	 * @param writes what writes do, exported as each type's write section
	 * @param offers the write types and their setters, exported as {@code offers}
	 * @param probes the probe file names, oldest-first
	 * @param support the facts about what each version supports, exported as
	 * {@code support}
	 */
	public ApiSpecExporter(CsdlDocument metadata, Overlay overlay, List<String> snapshots, Undeclared undeclared,
			Writes writes, Offers offers, List<String> probes, Support support) {
		this.support = Objects.requireNonNull(support, "support");
		this.offers = Objects.requireNonNull(offers, "offers");
		this.writes = Objects.requireNonNull(writes, "writes");
		this.metadata = Objects.requireNonNull(metadata, "metadata");
		this.overlay = Objects.requireNonNull(overlay, "overlay");
		if (snapshots.isEmpty()) {
			throw new IllegalArgumentException("At least one snapshot name is required");
		}
		this.snapshots = List.copyOf(snapshots);
		this.undeclared = Objects.requireNonNull(undeclared, "undeclared");
		this.probes = List.copyOf(probes);
	}

	/**
	 * The spec as JSON text: tab-indented, with a final newline.
	 * @return the text
	 * @throws IllegalArgumentException if the overlay names a property or endpoint the
	 * snapshot doesn't have
	 * @throws IllegalStateException if the write plan can't be made (see
	 * {@link Builders#of})
	 */
	public String export() {
		ObjectNode root = JSON.objectNode();
		root.put("$comment",
				"Generated by tm1-codegen from the $metadata snapshot and spec/tm1-overlay.json: don't edit. Regenerate with ./gradlew :tm1-codegen:exportSpec");
		root.put("specVersion", SPEC_VERSION);
		ObjectNode source = root.putObject("source");
		source.put("snapshot", snapshots.get(snapshots.size() - 1));
		if (snapshots.size() > 1) {
			ArrayNode list = source.putArray("snapshots");
			snapshots.forEach(list::add);
		}
		if (!probes.isEmpty()) {
			source.put("probe", probes.get(probes.size() - 1));
			if (probes.size() > 1) {
				ArrayNode list = source.putArray("probes");
				probes.forEach(list::add);
			}
		}
		source.put("schemaVersion", metadata.schemaVersion().orElse(null));
		source.put("odataVersion", metadata.version());
		ArrayNode schemas = root.putArray("schemas");
		for (CsdlSchema schema : metadata.schemas()) {
			schemas.addObject().put("namespace", schema.namespace()).put("alias", schema.alias());
		}
		root.set("enums", enums());
		root.set("types", types());
		root.set("operations", operations());
		metadata.entityContainer().ifPresent(c -> root.set("container", container(c)));
		ArrayNode endpoints = endpoints();
		root.set("endpoints", endpoints);
		if (!support.facts().isEmpty()) {
			Set<String> ids = new LinkedHashSet<>();
			endpoints.forEach(e -> ids.add(e.path("id").asString()));
			root.set("support", support(ids));
		}
		if (!offers.builders().isEmpty()) {
			ObjectNode out = root.putObject("offers");
			offers.builders().forEach((builder, setters) -> {
				ObjectNode b = out.putObject(builder);
				setters.forEach((setter, offer) -> b.putObject(setter).put(offer.kind(), offer.why()));
			});
		}
		root.set("builders", builders(Builders.of(metadata, overlay, writes, offers)));
		DefaultPrettyPrinter printer = new DefaultPrettyPrinter().withObjectIndenter(new DefaultIndenter("\t", "\n"))
			.withArrayIndenter(new DefaultIndenter("\t", "\n"));
		return JsonMapper.builder().build().writer().with(printer).writeValueAsString(root) + "\n";
	}

	/** The write plan: per write type, what each client's generator writes out. */
	private static ObjectNode builders(Builders plan) {
		ObjectNode out = JSON.objectNode();
		plan.builders().forEach((name, b) -> {
			ObjectNode node = out.putObject(name);
			node.put("type", b.type());
			node.put("write", b.write());
			node.put("base", b.base());
			node.put("odataType", b.odataType());
			node.put("open", b.open());
			b.required().forEach(node.putArray("required")::add);
			ArrayNode setters = node.putArray("setters");
			for (Builders.Setter s : b.setters()) {
				setters.addObject()
					.put("json", s.json())
					.put("declaredOn", s.declaredOn())
					.put("navigation", s.navigation())
					.put("collection", s.collection())
					.put("set", s.set())
					.put("bind", s.bind())
					.put("value", s.value());
			}
			Builders.FromRead from = b.fromRead();
			if (from == null) {
				node.putNull("fromRead");
			}
			else {
				ObjectNode f = node.putObject("fromRead");
				ArrayNode copy = f.putArray("copy");
				for (Builders.Copy c : from.copy()) {
					copy.addObject().put("json", c.json()).put("via", c.via()).put("value", c.value());
				}
				ArrayNode bindings = f.putArray("bindings");
				for (Builders.Binding x : from.bindings()) {
					bindings.addObject()
						.put("json", x.json())
						.put("collection", x.collection())
						.put("by", x.by())
						.put("set", x.set())
						.put("key", x.key());
				}
				if (from.undeclared() == null) {
					f.putNull("undeclared");
				}
				else {
					from.undeclared().forEach(f.putArray("undeclared")::add);
				}
			}
			if (b.dispatch() == null) {
				node.putNull("dispatch");
			}
			else {
				ArrayNode dispatch = node.putArray("dispatch");
				b.dispatch().forEach(c -> dispatch.addObject().put("type", c.type()).put("builder", c.builder()));
			}
		});
		return out;
	}

	/**
	 * The {@code support} section: every fact, by feature then range, each checked
	 * against the snapshot.
	 */
	private ArrayNode support(Set<String> endpoints) {
		ArrayNode out = JSON.arrayNode();
		for (Support.Fact f : support.facts()) {
			checkFeature(f.feature(), endpoints);
			if (f.replacement() != null) {
				checkFeature(Objects.requireNonNull(f.replacement()), endpoints);
			}
			if (f.condition() != null) {
				String settings = metadata.entityContainer()
					.flatMap(c -> c.singletons()
						.stream()
						.filter(s -> s.name().equals("ActiveConfiguration"))
						.findFirst())
					.map(s -> metadata.qualify(s.type()))
					.orElseThrow(() -> new IllegalArgumentException(
							f.feature() + ": a condition needs the ActiveConfiguration singleton"));
				if (!resolves(settings, Objects.requireNonNull(f.condition()))) {
					throw new IllegalArgumentException(f.feature() + ": its condition " + f.condition()
							+ " isn't a setting in ActiveConfiguration");
				}
			}
			ObjectNode node = out.addObject().put("feature", f.feature()).put("status", f.status());
			node.put("from", f.from()).put("before", f.before());
			f.observed().forEach(node.putArray("observed")::add);
			node.put("reason", f.reason());
			node.put("replacement", f.replacement()).put("condition", f.condition());
			f.evidence().forEach(node.putArray("evidence")::add);
			node.put("source", f.source());
		}
		return out;
	}

	/**
	 * Checks a fact's feature is an endpoint, or a write of a property path the snapshot
	 * declares ({@code Patch ServerSettings/Administration/StartupChores}).
	 */
	private void checkFeature(String feature, Set<String> endpoints) {
		int space = feature.indexOf(' ');
		String kind = space < 0 ? "" : feature.substring(0, space);
		if (kind.equals("Create") || kind.equals("Patch")) {
			String rest = feature.substring(space + 1);
			int slash = rest.indexOf('/');
			String type = slash < 0 ? rest : rest.substring(0, slash);
			Optional<String> qualified = metadata.structuredTypes()
				.filter(t -> t.name().equals(type))
				.map(this::qualified)
				.findFirst();
			if (slash < 0 || qualified.isEmpty() || !resolves(qualified.get(), rest.substring(slash + 1))) {
				throw new IllegalArgumentException(
						"A support fact names a write $metadata doesn't declare: " + feature);
			}
		}
		else if (!endpoints.contains(feature)) {
			throw new IllegalArgumentException("A support fact names an endpoint $metadata doesn't have: " + feature);
		}
	}

	/**
	 * Whether a property path resolves from a structured type, through complex values.
	 */
	private boolean resolves(String qualifiedType, String path) {
		String type = qualifiedType;
		for (String segment : path.split("/", -1)) {
			CsdlTypeRef found = null;
			for (CsdlStructuredType level : metadata.typeHierarchy(type)) {
				for (CsdlProperty p : level.properties()) {
					if (p.name().equals(segment)) {
						found = p.type();
					}
				}
				// A binding's write (Columns/Subset@odata.bind) names a navigation
				// property
				for (CsdlNavigationProperty n : level.navigationProperties()) {
					if (n.name().equals(segment)) {
						found = n.type();
					}
				}
			}
			if (found == null) {
				return false;
			}
			type = found.name().startsWith("Edm.") ? found.name() : metadata.qualify(found.name());
		}
		return true;
	}

	private ArrayNode enums() {
		ArrayNode out = JSON.arrayNode();
		record SchemaEnum(CsdlSchema schema, CsdlEnumType enumType) {
		}
		List<SchemaEnum> all = new ArrayList<>();
		for (CsdlSchema schema : metadata.schemas()) {
			schema.enumTypes().forEach(e -> all.add(new SchemaEnum(schema, e)));
		}
		all.sort(Comparator.comparing(se -> se.enumType().name()));
		for (SchemaEnum se : all) {
			CsdlSchema schema = se.schema();
			CsdlEnumType e = se.enumType();
			ObjectNode node = out.addObject();
			node.put("name", e.name());
			node.put("qualifiedName", schema.namespace() + "." + e.name());
			node.put("literalPrefix", prefix(schema) + e.name());
			node.put("underlyingType", e.underlyingType());
			node.put("flags", e.flags());
			docs(node, e.annotations());
			ArrayNode members = node.putArray("members");
			for (CsdlEnumType.Member m : e.members()) {
				ObjectNode member = members.addObject().put("name", m.name()).put("value", m.value());
				docs(member, m.annotations());
			}
		}
		return out;
	}

	private ArrayNode types() {
		ArrayNode out = JSON.arrayNode();
		Map<String, List<String>> derived = new TreeMap<>();
		metadata.structuredTypes().forEach(t -> {
			if (t.baseType() != null) {
				derived.computeIfAbsent(metadata.qualify(Objects.requireNonNull(t.baseType())), k -> new ArrayList<>())
					.add(qualified(t));
			}
		});
		Set<String> lenientUsed = new LinkedHashSet<>();
		Set<String> departuresUsed = new LinkedHashSet<>();
		metadata.structuredTypes().sorted(Comparator.comparing(CsdlStructuredType::name)).forEach(t -> {
			ObjectNode node = out.addObject();
			node.put("name", t.name());
			node.put("qualifiedName", qualified(t));
			node.put("kind", t instanceof CsdlEntityType ? "entity" : "complex");
			node.put("baseType", t.baseType() == null ? null : metadata.qualify(Objects.requireNonNull(t.baseType())));
			node.put("abstract", t.isAbstract());
			node.put("open", t.openType());
			if (t instanceof CsdlEntityType entity) {
				node.put("hasStream", entity.hasStream());
				ArrayNode key = node.putArray("key");
				// The key is declared on the root of a hierarchy
				for (CsdlStructuredType level : metadata.typeHierarchy(qualified(t))) {
					if (level instanceof CsdlEntityType e && !e.key().isEmpty()) {
						e.key().forEach(key::add);
						break;
					}
				}
			}
			ArrayNode subtypes = node.putArray("derivedTypes");
			derived.getOrDefault(qualified(t), List.of()).stream().sorted().forEach(subtypes::add);
			docs(node, t.annotations());
			ArrayNode properties = node.putArray("properties");
			for (CsdlProperty p : t.properties()) {
				String key = t.name() + "/" + p.name();
				ObjectNode property = properties.addObject().put("name", p.name());
				type(property, p.type());
				property.put("nullable", p.nullable());
				if (p.defaultValue() != null) {
					property.put("default", p.defaultValue());
				}
				docs(property, p.annotations());
				Undeclared.Property found = undeclared.get(t.name(), p.name());
				if (found != null) {
					ObjectNode mark = property.putObject("undeclared").put("source", "probe");
					ArrayNode observed = mark.putArray("observedIn");
					found.observedIn().forEach(observed::add);
				}
				String departure = overlay.departures().get(key);
				if (departure != null) {
					property.putObject("departure").put("read", "json").put("note", departure);
					departuresUsed.add(key);
				}
				String lenient = overlay.lenientDates().get(key);
				if (lenient != null) {
					property.putObject("lenientDate").put("note", lenient);
					lenientUsed.add(key);
				}
			}
			Writes.TypeWrites w = writes.get(t.name());
			if (w != null) {
				ObjectNode write = node.putObject("write");
				ArrayNode observed = write.putArray("observedIn");
				if (!w.observedIn().isEmpty()) {
					w.observedIn().forEach(observed::add);
				}
				else if (!writes.schemaVersion().isEmpty()) {
					observed.add(writes.schemaVersion());
				}
				ObjectNode create = write.putObject("create");
				w.required().forEach(create.putArray("required")::add);
				ObjectNode createProperties = create.putObject("properties");
				w.create().forEach(createProperties::put);
				ObjectNode patch = write.putObject("patch");
				ObjectNode patchProperties = patch.putObject("properties");
				w.patch().forEach(patchProperties::put);
				w.nullRefused().forEach(patch.putArray("nullRefused")::add);
				if (w.rename() != null) {
					patch.put("rename", w.rename());
				}
				ObjectNode collections = write.putObject("collections");
				w.collections().forEach(collections::put);
			}
			ArrayNode navigation = node.putArray("navigationProperties");
			for (CsdlNavigationProperty n : t.navigationProperties()) {
				ObjectNode nav = navigation.addObject().put("name", n.name());
				type(nav, n.type());
				nav.put("nullable", n.nullable()).put("containsTarget", n.containsTarget()).put("partner", n.partner());
				docs(nav, n.annotations());
			}
		});
		unused("departures", overlay.departures().keySet(), departuresUsed);
		unused("lenientDates", overlay.lenientDates().keySet(), lenientUsed);
		return out;
	}

	private ArrayNode operations() {
		ArrayNode out = JSON.arrayNode();
		for (CsdlSchema schema : metadata.schemas()) {
			schema.operations().stream().sorted(Comparator.comparing(ApiSpecExporter::operationId)).forEach(op -> {
				ObjectNode node = out.addObject();
				node.put("kind", op.kind() == CsdlOperation.Kind.ACTION ? "action" : "function");
				node.put("name", op.name());
				node.put("qualifiedName", schema.namespace() + "." + op.name());
				node.put("pathName", prefix(schema) + op.name());
				node.put("bound", op.bound());
				if (op.bound()) {
					type(node.putObject("binding"), op.bindingType().orElseThrow());
					node.put("endpoint", endpointId(op));
				}
				node.put("composable", op.composable());
				ArrayNode parameters = node.putArray("parameters");
				for (CsdlParameter p : op.callerParameters()) {
					ObjectNode parameter = parameters.addObject().put("name", p.name());
					type(parameter, p.type());
					parameter.put("nullable", p.nullable());
					docs(parameter, p.annotations());
				}
				if (op.returnType() != null) {
					ObjectNode returns = node.putObject("returns");
					type(returns, Objects.requireNonNull(op.returnType()));
					returns.put("nullable", op.returnNullable());
				}
				else {
					node.putNull("returns");
				}
				docs(node, op.annotations());
			});
		}
		return out;
	}

	private ObjectNode container(CsdlEntityContainer c) {
		ObjectNode node = JSON.objectNode();
		node.put("name", c.name());
		ArrayNode sets = node.putArray("entitySets");
		c.entitySets().stream().sorted(Comparator.comparing(CsdlEntityContainer.EntitySet::name)).forEach(s -> {
			ObjectNode set = sets.addObject().put("name", s.name()).put("entityType", metadata.qualify(s.entityType()));
			bindings(set, s.navigationBindings());
			docs(set, s.annotations());
		});
		ArrayNode singletons = node.putArray("singletons");
		c.singletons().stream().sorted(Comparator.comparing(CsdlEntityContainer.Singleton::name)).forEach(s -> {
			ObjectNode single = singletons.addObject().put("name", s.name()).put("type", metadata.qualify(s.type()));
			bindings(single, s.navigationBindings());
			docs(single, s.annotations());
		});
		ArrayNode actions = node.putArray("actionImports");
		c.actionImports().stream().sorted(Comparator.comparing(CsdlEntityContainer.ActionImport::name)).forEach(i -> {
			ObjectNode imp = actions.addObject().put("name", i.name()).put("operation", metadata.qualify(i.action()));
			imp.put("entitySet", i.entitySet());
			docs(imp, i.annotations());
		});
		ArrayNode functions = node.putArray("functionImports");
		c.functionImports()
			.stream()
			.sorted(Comparator.comparing(CsdlEntityContainer.FunctionImport::name))
			.forEach(i -> {
				ObjectNode imp = functions.addObject()
					.put("name", i.name())
					.put("operation", metadata.qualify(i.function()));
				imp.put("entitySet", i.entitySet());
				docs(imp, i.annotations());
			});
		return node;
	}

	private static void bindings(ObjectNode node, Map<String, String> bindings) {
		ObjectNode out = node.putObject("navigationBindings");
		new TreeMap<>(bindings).forEach(out::put);
	}

	/** The coverage gate's inventory, in the gate's order (by ID), with overlay notes. */
	private ArrayNode endpoints() {
		Map<String, ObjectNode> byId = new TreeMap<>();
		metadata.entityContainer().ifPresent(c -> {
			c.entitySets()
				.forEach(s -> byId.put("EntitySet " + s.name(),
						endpoint("EntitySet " + s.name(), "EntitySet").put("name", s.name())
							.put("type", metadata.qualify(s.entityType()))));
			c.singletons()
				.forEach(s -> byId.put("Singleton " + s.name(),
						endpoint("Singleton " + s.name(), "Singleton").put("name", s.name())
							.put("type", metadata.qualify(s.type()))));
			c.actionImports()
				.forEach(i -> byId.put("ActionImport " + i.name(),
						endpoint("ActionImport " + i.name(), "ActionImport").put("name", i.name())
							.put("operation", metadata.qualify(i.action()))));
			c.functionImports()
				.forEach(i -> byId.put("FunctionImport " + i.name(),
						endpoint("FunctionImport " + i.name(), "FunctionImport").put("name", i.name())
							.put("operation", metadata.qualify(i.function()))));
		});
		List<CsdlSchema> primary = metadata.schemas().stream().filter(s -> s.entityContainer() != null).toList();
		if (primary.isEmpty()) {
			primary = metadata.schemas();
		}
		for (CsdlSchema schema : primary) {
			for (CsdlOperation op : schema.operations()) {
				if (op.bound()) {
					CsdlTypeRef binding = op.bindingType().orElseThrow();
					ObjectNode node = endpoint(endpointId(op),
							op.kind() == CsdlOperation.Kind.ACTION ? "Action" : "Function")
						.put("name", op.name());
					type(node.putObject("binding"), binding);
					byId.put(endpointId(op), node);
				}
			}
			schema.entityTypes()
				.forEach(t -> t.navigationProperties()
					.forEach(n -> byId.put("Navigation " + t.name() + "/" + n.name(),
							endpoint("Navigation " + t.name() + "/" + n.name(), "Navigation").put("owner", qualified(t))
								.put("ownerKind", "entity")
								.put("name", n.name()))));
			schema.complexTypes()
				.forEach(t -> t.navigationProperties()
					.forEach(n -> byId.put("Navigation " + t.name() + "/" + n.name(),
							endpoint("Navigation " + t.name() + "/" + n.name(), "Navigation").put("owner", qualified(t))
								.put("ownerKind", "complex")
								.put("name", n.name()))));
		}
		Set<String> unknown = new LinkedHashSet<>(overlay.endpoints().keySet());
		unknown.removeAll(byId.keySet());
		if (!unknown.isEmpty()) {
			throw new IllegalArgumentException("The overlay notes endpoints $metadata doesn't have: " + unknown);
		}
		ArrayNode out = JSON.arrayNode();
		byId.forEach((id, node) -> {
			Overlay.EndpointNote note = overlay.endpoints().get(id);
			if (note != null) {
				if (note.note() != null) {
					node.put("note", note.note());
				}
				if (!note.forbid().isEmpty()) {
					ArrayNode forbid = node.putArray("forbid");
					note.forbid().forEach(forbid::add);
				}
			}
			out.add(node);
		});
		return out;
	}

	private static ObjectNode endpoint(String id, String kind) {
		return JSON.objectNode().put("id", id).put("kind", kind);
	}

	private static String endpointId(CsdlOperation op) {
		CsdlTypeRef binding = op.bindingType().orElseThrow();
		String type = simple(binding.name());
		return (op.kind() == CsdlOperation.Kind.ACTION ? "Action " : "Function ")
				+ (binding.collection() ? "Collection(" + type + ")" : type) + "/" + op.name();
	}

	private static String operationId(CsdlOperation op) {
		return op.bound() ? endpointId(op) : "~" + op.name();
	}

	private void type(ObjectNode node, CsdlTypeRef ref) {
		node.put("type", ref.name().startsWith("Edm.") ? ref.name() : metadata.qualify(ref.name()));
		node.put("collection", ref.collection());
	}

	/**
	 * {@code description}, {@code longDescription}, {@code since} and {@code deprecated}.
	 */
	private static void docs(ObjectNode node, List<CsdlAnnotation> annotations) {
		text(annotations, "Core.Description").ifPresent(d -> node.put("description", d));
		text(annotations, "Core.LongDescription").ifPresent(d -> node.put("longDescription", d));
		CsdlRevision.addedIn(annotations).ifPresent(v -> node.put("since", v));
		CsdlRevision.deprecatedIn(annotations).ifPresent(v -> {
			ObjectNode deprecated = node.putObject("deprecated").put("version", v);
			CsdlRevision.of(annotations)
				.stream()
				.filter(r -> r.kind() == CsdlRevision.Kind.DEPRECATED && r.description() != null)
				.findFirst()
				.ifPresent(r -> deprecated.put("reason", Objects.requireNonNull(r.description()).strip()));
		});
	}

	private static Optional<String> text(List<CsdlAnnotation> annotations, String term) {
		return CsdlAnnotation.find(annotations, term)
			.flatMap(a -> a.value().asText())
			.map(String::strip)
			.filter(s -> !s.isEmpty());
	}

	private static void unused(String section, Set<String> keys, Set<String> used) {
		Set<String> unknown = new LinkedHashSet<>(keys);
		unknown.removeAll(used);
		if (!unknown.isEmpty()) {
			throw new IllegalArgumentException(
					"The overlay's " + section + " name properties $metadata doesn't have: " + unknown);
		}
	}

	private String qualified(CsdlStructuredType type) {
		return metadata.qualifiedName(type).orElse(type.name());
	}

	private static String prefix(CsdlSchema schema) {
		return (schema.alias() != null ? schema.alias() : schema.namespace()) + ".";
	}

	private static String simple(String qualifiedName) {
		return qualifiedName.substring(qualifiedName.lastIndexOf('.') + 1);
	}

}
