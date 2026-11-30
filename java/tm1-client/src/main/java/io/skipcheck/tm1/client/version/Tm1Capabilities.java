// SPDX-License-Identifier: Apache-2.0

package io.skipcheck.tm1.client.version;

import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.stream.Stream;

import org.jspecify.annotations.Nullable;

import io.skipcheck.tm1.client.error.Tm1UnsupportedOperationException;
import io.skipcheck.tm1.csdl.CsdlDocument;
import io.skipcheck.tm1.csdl.CsdlEntityContainer;
import io.skipcheck.tm1.csdl.CsdlNavigationProperty;
import io.skipcheck.tm1.csdl.CsdlOperation;
import io.skipcheck.tm1.csdl.CsdlProperty;
import io.skipcheck.tm1.csdl.CsdlStructuredType;

/**
 * What a connected TM1 server supports, read from its own {@code $metadata}: the way
 * OData intends clients to detect features, with no version tables. It works for any TM1,
 * including versions the client has never seen.
 *
 * {@snippet class = examples.Tm1CapabilitiesExamples region = supports}
 */
public final class Tm1Capabilities {

	private final CsdlDocument metadata;

	private final @Nullable Tm1Version productVersion;

	private final List<Tm1SupportFact> facts;

	private Tm1Capabilities(CsdlDocument metadata, @Nullable Tm1Version productVersion, List<Tm1SupportFact> facts) {
		this.metadata = metadata;
		this.productVersion = productVersion;
		this.facts = List.copyOf(facts);
	}

	/**
	 * The capabilities a {@code $metadata} document describes.
	 * @param metadata the server's {@code $metadata}, parsed
	 * @param productVersion the server's version ({@code Server.ProductVersion}), or
	 * {@code null} if not known
	 * @return the capabilities
	 */
	public static Tm1Capabilities of(CsdlDocument metadata, @Nullable Tm1Version productVersion) {
		return of(metadata, productVersion, List.of());
	}

	/**
	 * The capabilities a {@code $metadata} document describes, and what the facts say the
	 * server's version does beyond it, for {@link #status(String)}. The session gives
	 * {@code Tm1SupportFacts.ALL}.
	 * @param metadata the server's {@code $metadata}, parsed
	 * @param productVersion the server's version ({@code Server.ProductVersion}), or
	 * {@code null} if not known
	 * @param facts what TM1 versions do beyond their {@code $metadata}
	 * @return the capabilities
	 */
	public static Tm1Capabilities of(CsdlDocument metadata, @Nullable Tm1Version productVersion,
			List<Tm1SupportFact> facts) {
		return new Tm1Capabilities(Objects.requireNonNull(metadata, "metadata"), productVersion,
				Objects.requireNonNull(facts, "facts"));
	}

	/**
	 * The REST API schema version the server reports in {@code Core.SchemaVersion}, such
	 * as {@code 11.8.35}. Not the product version: a different number.
	 * @return the schema version, or empty if the server doesn't report one
	 */
	public Optional<String> schemaVersion() {
		return metadata.schemaVersion();
	}

	/**
	 * The server's product version, such as {@code 11.8.03500.6}.
	 * @return the version, or empty if not known
	 */
	public Optional<Tm1Version> productVersion() {
		return Optional.ofNullable(productVersion);
	}

	/**
	 * The server's {@code $metadata}, for anything the checks here don't cover.
	 * @return the parsed document
	 */
	public CsdlDocument metadata() {
		return metadata;
	}

	/**
	 * Whether the server defines {@code capability}.
	 * @param capability what's needed
	 * @return {@code true} if the server's {@code $metadata} defines it
	 */
	public boolean supports(Tm1Capability capability) {
		Objects.requireNonNull(capability, "capability");
		String name = capability.name();
		return switch (capability.kind()) {
			case ENTITY_SET ->
				container().map(c -> c.entitySets().stream().anyMatch(s -> s.name().equals(name))).orElse(false);
			case SINGLETON ->
				container().map(c -> c.singletons().stream().anyMatch(s -> s.name().equals(name))).orElse(false);
			case UNBOUND_OPERATION ->
				container().map(c -> c.actionImports().stream().anyMatch(a -> a.name().equals(name))
						|| c.functionImports().stream().anyMatch(f -> f.name().equals(name)))
					.orElse(false);
			case BOUND_OPERATION -> hierarchy(capability).stream()
				.anyMatch(type -> metadata.qualifiedName(type)
					.map(t -> metadata.boundTo(t)
						.stream()
						.anyMatch(op -> op.name().equals(simple(name))
								&& metadata.qualify(name).endsWith("." + op.name())))
					.orElse(false));
			case PROPERTY -> hierarchy(capability).stream()
				.anyMatch(type -> type.properties().stream().map(CsdlProperty::name).anyMatch(name::equals)
						|| type.navigationProperties()
							.stream()
							.map(CsdlNavigationProperty::name)
							.anyMatch(name::equals));
			case REFERENCE -> metadata.references()
				.stream()
				.flatMap(r -> r.includes().stream())
				.anyMatch(i -> i.namespace().equals(name))
					|| metadata.schemas().stream().anyMatch(s -> s.namespace().equals(name));
		};
	}

	/**
	 * What the server does with a feature. Its {@code $metadata} comes first: an endpoint
	 * it doesn't define is {@link Tm1SupportStatus#UNSUPPORTED}, and certified. Otherwise
	 * the facts for its product version say, as {@link Tm1Support#of}: a write is checked
	 * against the facts only. Nothing is sent: a {@link Tm1SupportStatus#CONDITIONAL}
	 * feature is answered as that, whatever the server's setting.
	 * @param feature an endpoint ID such as {@code EntitySet Threads}, or a write such as
	 * {@code Patch User/Enabled}
	 * @return the answer
	 * @throws IllegalArgumentException if the feature isn't an endpoint ID or a write
	 */
	public Tm1Support status(String feature) {
		Optional<Tm1Capability> needed = Tm1Support.capability(feature);
		if (needed.isPresent() && !supports(needed.get())) {
			return new Tm1Support(feature, Tm1SupportStatus.UNSUPPORTED, null, true);
		}
		return Tm1Support.of(feature, productVersion, facts);
	}

	/**
	 * What TM1 versions do beyond their {@code $metadata}, as given to
	 * {@link #of(CsdlDocument, Tm1Version, List)}.
	 * @return the facts, possibly empty
	 */
	public List<Tm1SupportFact> facts() {
		return facts;
	}

	/**
	 * Checks the server defines {@code capability}.
	 * @param capability what's needed
	 * @param server the server, for the message, such as its service root
	 * @return empty if it's defined, otherwise the exception to fail with, saying what's
	 * missing and comparing schema versions when the version that added it is known
	 */
	public Optional<Tm1UnsupportedOperationException> check(Tm1Capability capability, String server) {
		if (supports(capability)) {
			return Optional.empty();
		}
		String missing = capability.describe();
		StringBuilder message = new StringBuilder(missing).append(" isn't defined by the TM1 server at ")
			.append(server);
		capability.addedInVersion().ifPresent(added -> message.append(": it was added in schema ").append(added));
		message.append(capability.addedInVersion().isPresent() ? ", and " : " (");
		message.append(schemaVersion().map(v -> "the server reports schema " + v)
			.orElse("the server reports no schema version"));
		productVersion().ifPresent(v -> message.append(", product version ").append(v));
		message.append(capability.addedInVersion().isPresent() ? "" : ")");
		return Optional.of(new Tm1UnsupportedOperationException(message.toString(), missing));
	}

	/**
	 * Whether the server's definition of an operation has {@code parameter}. For a bound
	 * operation, any operation of that name bound to the type or one of its base types
	 * counts; for an operation import, the operation it imports.
	 * @param operation the operation, as {@link Tm1Capability#boundOperation} or
	 * {@link Tm1Capability#unboundOperation}
	 * @param parameter the parameter's name, such as {@code Selection}
	 * @return {@code true} if the server defines the operation with that parameter
	 * @throws IllegalArgumentException if {@code operation} isn't an operation
	 */
	public boolean supportsParameter(Tm1Capability operation, String parameter) {
		Objects.requireNonNull(operation, "operation");
		Objects.requireNonNull(parameter, "parameter");
		List<CsdlOperation> defined = switch (operation.kind()) {
			case BOUND_OPERATION -> hierarchy(operation).stream()
				.flatMap(type -> metadata.qualifiedName(type)
					.map(t -> metadata.boundTo(t).stream().filter(op -> op.name().equals(simple(operation.name()))))
					.orElseGet(Stream::empty))
				.toList();
			// Only unbound overloads: an import's name can also be bound ones'
			// (tm1.Update)
			case UNBOUND_OPERATION -> container().map(c -> Stream
				.concat(c.actionImports()
					.stream()
					.filter(a -> a.name().equals(operation.name()))
					.map(CsdlEntityContainer.ActionImport::action),
						c.functionImports()
							.stream()
							.filter(f -> f.name().equals(operation.name()))
							.map(CsdlEntityContainer.FunctionImport::function))
				.flatMap(name -> metadata.operations(name).stream().filter(op -> !op.bound()))
				.toList()).orElse(List.of());
			default -> throw new IllegalArgumentException(operation.describe() + " isn't an operation");
		};
		// The parameters a caller passes, not the binding parameter
		return defined.stream()
			.anyMatch(op -> op.callerParameters().stream().anyMatch(p -> p.name().equals(parameter)));
	}

	/**
	 * Checks the server's definition of an operation has {@code parameter}.
	 * @param operation the operation
	 * @param parameter the parameter's name
	 * @param server the server, for the message, such as its service root
	 * @return empty if it has, otherwise the exception to fail with, saying what's
	 * missing and which schema version the server reports
	 */
	public Optional<Tm1UnsupportedOperationException> checkParameter(Tm1Capability operation, String parameter,
			String server) {
		if (supportsParameter(operation, parameter)) {
			return Optional.empty();
		}
		String missing = "parameter " + parameter + " of " + operation.describe();
		StringBuilder message = new StringBuilder(missing).append(" isn't defined by the TM1 server at ")
			.append(server)
			.append(" (")
			.append(schemaVersion().map(v -> "the server reports schema " + v)
				.orElse("the server reports no schema version"));
		productVersion().ifPresent(v -> message.append(", product version ").append(v));
		message.append(')');
		return Optional.of(new Tm1UnsupportedOperationException(message.toString(), missing));
	}

	private Optional<CsdlEntityContainer> container() {
		return metadata.entityContainer();
	}

	private List<CsdlStructuredType> hierarchy(Tm1Capability capability) {
		return metadata.typeHierarchy(Objects.requireNonNull(capability.type()));
	}

	private static String simple(String qualified) {
		return qualified.substring(qualified.lastIndexOf('.') + 1);
	}

	@Override
	public String toString() {
		return "Tm1Capabilities[schema " + schemaVersion().orElse("unknown") + ", product "
				+ (productVersion == null ? "unknown" : productVersion) + "]";
	}

}
