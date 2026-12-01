// SPDX-License-Identifier: Apache-2.0

using System;
using System.Collections.Generic;
using System.IO;
using System.Linq;
using System.Xml;
using System.Xml.Linq;
using Skipcheck.Tm1.Client.Errors;

namespace Skipcheck.Tm1.Client.Version;

/// <summary>What a server's <c>$metadata</c> defines, and its versions: what requests check before
/// they're sent, as the Java client's <c>Tm1Capabilities</c>. <see cref="Endpoints"/> are made the
/// way the spec's inventory is.</summary>
public sealed class Tm1Capabilities
{
    private static readonly XNamespace Edm = "http://docs.oasis-open.org/odata/ns/edm";
    private static readonly XNamespace Edmx = "http://docs.oasis-open.org/odata/ns/edmx";

    private readonly Dictionary<string, (string? Base, HashSet<string> Members)> _types;
    private readonly Dictionary<string, HashSet<string>> _bound;
    private readonly HashSet<string> _entitySets;
    private readonly HashSet<string> _singletons;

    /// <summary>Each entity set's and singleton's type, unqualified, by kind and name: what a write to it
    /// sets the properties of (#506).</summary>
    internal IReadOnlyDictionary<(string Kind, string Name), string> ContainerTypes { get; init; } = new Dictionary<(string, string), string>();
    private readonly HashSet<string> _imports;
    private readonly HashSet<string> _references;
    private readonly Dictionary<string, string> _aliases;

    // Each operation's parameters, by "binding type/name" or by import name, one set per overload,
    // without the binding parameter
    private readonly Dictionary<string, List<HashSet<string>>> _parameters;

    private Tm1Capabilities(
        string? schemaVersion,
        Tm1Version? productVersion,
        IReadOnlySet<string> endpoints,
        Dictionary<string, (string?, HashSet<string>)> types,
        Dictionary<string, HashSet<string>> bound,
        HashSet<string> entitySets,
        HashSet<string> singletons,
        HashSet<string> imports,
        HashSet<string> references,
        Dictionary<string, string> aliases,
        Dictionary<string, List<HashSet<string>>> parameters,
        IReadOnlyList<Tm1SupportFact> facts
    )
    {
        Facts = facts;
        _parameters = parameters;
        SchemaVersion = schemaVersion;
        ProductVersion = productVersion;
        Endpoints = endpoints;
        _types = types;
        _bound = bound;
        _entitySets = entitySets;
        _singletons = singletons;
        _imports = imports;
        _references = references;
        _aliases = aliases;
    }

    /// <summary>The REST API schema version the server reports in <c>Core.SchemaVersion</c>, such
    /// as <c>11.8.35</c>, or null if it reports none. Not the product version: a different
    /// number.</summary>
    public string? SchemaVersion { get; }

    /// <summary>The server's product version, such as <c>11.8.03500.6</c>, or null if not
    /// known.</summary>
    public Tm1Version? ProductVersion { get; }

    /// <summary>The endpoints, as coverage-gate IDs.</summary>
    public IReadOnlySet<string> Endpoints { get; }

    /// <summary>What TM1 versions do beyond their <c>$metadata</c>, for <see cref="Status"/>; possibly
    /// empty.</summary>
    public IReadOnlyList<Tm1SupportFact> Facts { get; }

    /// <summary>Reads a <c>$metadata</c> document. One with a DOCTYPE is refused, which rules out
    /// external entities and entity expansion entirely.</summary>
    /// <exception cref="Tm1ProtocolException">The document isn't XML, isn't CSDL, or is CSDL this
    /// client can't make a model of, such as a bound operation with no parameter to bind. Every
    /// failure to read it is this exception, never one of .NET's own.</exception>
    /// <param name="metadata">The document.</param>
    /// <param name="productVersion">The server's product version, or null if not known.</param>
    /// <param name="facts">What TM1 versions do beyond their <c>$metadata</c>, for
    /// <see cref="Status"/>: the session gives <c>Tm1SupportFacts.All</c>.</param>
    public static Tm1Capabilities Parse(string metadata, Tm1Version? productVersion = null, IEnumerable<Tm1SupportFact>? facts = null)
    {
        ArgumentNullException.ThrowIfNull(metadata);
        XDocument doc;
        try
        {
            using var reader = XmlReader.Create(
                new StringReader(metadata),
                new XmlReaderSettings { DtdProcessing = DtdProcessing.Prohibit, XmlResolver = null }
            );
            doc = XDocument.Load(reader);
        }
        catch (XmlException e)
        {
            throw new Tm1ProtocolException("TM1's $metadata isn't XML: " + e.Message, e);
        }
        try
        {
            return Read(doc, productVersion).WithFacts(facts ?? []);
        }
        catch (Exception e) when (e is ArgumentException or InvalidOperationException or FormatException)
        {
            // What building the model refuses, such as two schemas with one alias
            throw new Tm1ProtocolException("TM1's $metadata isn't valid CSDL: " + e.Message, e);
        }
    }

    private static Tm1Capabilities Read(XDocument doc, Tm1Version? productVersion)
    {
        if (doc.Root?.Name.LocalName != "Edmx")
        {
            throw new Tm1ProtocolException("TM1's $metadata isn't CSDL: its root is " + doc.Root?.Name.LocalName);
        }
        var schemas = doc.Descendants(Edm + "Schema").ToList();
        var aliases = schemas.Where(s => s.Attribute("Alias") is not null).ToDictionary(s => Required(s, "Alias"), s => Required(s, "Namespace"));
        string Qualify(string name)
        {
            var dot = name.LastIndexOf('.');
            if (dot < 0)
            {
                return name;
            }
            var prefix = name[..dot];
            return (aliases.TryGetValue(prefix, out var ns) ? ns : prefix) + name[dot..];
        }
        var endpoints = new HashSet<string>();
        var types = new Dictionary<string, (string?, HashSet<string>)>();
        var bound = new Dictionary<string, HashSet<string>>();
        var parameters = new Dictionary<string, List<HashSet<string>>>();
        var unbound = new Dictionary<string, List<HashSet<string>>>();
        var importsOf = new Dictionary<string, string>();
        var containerTypes = new Dictionary<(string, string), string>();
        var sets = new HashSet<string>();
        var singletons = new HashSet<string>();
        var imports = new HashSet<string>();
        var references = new HashSet<string>();
        foreach (var include in doc.Descendants(Edmx + "Include"))
        {
            if ((string?)include.Attribute("Namespace") is { Length: > 0 } includeNs)
            {
                references.Add(includeNs);
            }
        }
        string? version = null;
        foreach (var schema in schemas)
        {
            var ns = Required(schema, "Namespace");
            references.Add(ns);
            foreach (
                var a in schema
                    .Elements(Edm + "Annotation")
                    .Where(a => ((string?)a.Attribute("Term") ?? "").EndsWith("SchemaVersion", StringComparison.Ordinal))
            )
            {
                version = (string?)a.Attribute("String") ?? a.Value.Trim();
            }
            foreach (var kind in new[] { "Action", "Function" })
            {
                foreach (var op in schema.Elements(Edm + kind).Where(o => (string?)o.Attribute("IsBound") != "true"))
                {
                    // An unbound operation's parameters, by its qualified name, for its import
                    Add(unbound, $"{ns}.{Required(op, "Name")}", op.Elements(Edm + "Parameter").Select(p => Required(p, "Name")));
                }
                foreach (var op in schema.Elements(Edm + kind).Where(o => (string?)o.Attribute("IsBound") == "true"))
                {
                    var first = op.Elements(Edm + "Parameter").FirstOrDefault();
                    if (first is null)
                    {
                        throw new Tm1ProtocolException($"TM1's $metadata isn't CSDL: the bound {kind} {Required(op, "Name")} has no parameter to bind");
                    }
                    var binding = Required(first, "Type");
                    var collection = binding.StartsWith("Collection(", StringComparison.Ordinal);
                    var inner = collection ? binding["Collection(".Length..^1] : binding;
                    var simple = inner[(inner.LastIndexOf('.') + 1)..];
                    endpoints.Add($"{kind} {(collection ? $"Collection({simple})" : simple)}/{Required(op, "Name")}");
                    var key = Qualify(inner);
                    if (!bound.TryGetValue(key, out var names))
                    {
                        bound[key] = names = new HashSet<string>();
                    }
                    names.Add(Required(op, "Name"));
                    if (!collection)
                    {
                        Add(parameters, key + "/" + Required(op, "Name"), op.Elements(Edm + "Parameter").Skip(1).Select(p => Required(p, "Name")));
                    }
                }
            }
            foreach (var t in schema.Elements(Edm + "EntityType").Concat(schema.Elements(Edm + "ComplexType")))
            {
                var name = Required(t, "Name");
                var members = new HashSet<string>();
                foreach (var p in t.Elements(Edm + "Property"))
                {
                    members.Add(Required(p, "Name"));
                }
                foreach (var n in t.Elements(Edm + "NavigationProperty"))
                {
                    members.Add(Required(n, "Name"));
                    endpoints.Add($"Navigation {name}/{Required(n, "Name")}");
                }
                var baseType = (string?)t.Attribute("BaseType");
                types[$"{ns}.{name}"] = (baseType is null ? null : Qualify(baseType), members);
            }
            foreach (var c in schema.Elements(Edm + "EntityContainer"))
            {
                foreach (var (tag, set) in new[] { ("EntitySet", sets), ("Singleton", singletons), ("ActionImport", imports), ("FunctionImport", imports) })
                {
                    foreach (var item in c.Elements(Edm + tag))
                    {
                        endpoints.Add($"{tag} {Required(item, "Name")}");
                        set.Add(Required(item, "Name"));
                        if (
                            ((string?)item.Attribute("EntityType") ?? (string?)item.Attribute("Type")) is { } typed
                            && !tag.EndsWith("Import", StringComparison.Ordinal)
                        )
                        {
                            containerTypes[(tag, Required(item, "Name"))] = typed[(typed.LastIndexOf('.') + 1)..];
                        }
                        if (((string?)item.Attribute("Action") ?? (string?)item.Attribute("Function")) is { } imported)
                        {
                            importsOf[Required(item, "Name")] = Qualify(imported);
                        }
                    }
                }
            }
        }
        // An import's parameters, under its own name, once every schema is read
        foreach (var (name, imported) in importsOf)
        {
            parameters[name] = unbound.TryGetValue(imported, out var overloads) ? overloads : [];
        }
        return new Tm1Capabilities(version, productVersion, endpoints, types, bound, sets, singletons, imports, references, aliases, parameters, [])
        {
            ContainerTypes = containerTypes,
        };
    }

    private static void Add(Dictionary<string, List<HashSet<string>>> parameters, string key, IEnumerable<string> names)
    {
        if (!parameters.TryGetValue(key, out var overloads))
        {
            parameters[key] = overloads = [];
        }
        overloads.Add([.. names]);
    }

    /// <summary>A copy that knows the server's product version, for messages and for which facts
    /// hold.</summary>
    public Tm1Capabilities WithProductVersion(Tm1Version? productVersion) =>
        new(SchemaVersion, productVersion, Endpoints, _types, _bound, _entitySets, _singletons, _imports, _references, _aliases, _parameters, Facts)
        {
            ContainerTypes = ContainerTypes,
        };

    /// <summary>A copy that knows what TM1 versions do beyond their <c>$metadata</c>, for
    /// <see cref="Status"/>.</summary>
    public Tm1Capabilities WithFacts(IEnumerable<Tm1SupportFact> facts)
    {
        ArgumentNullException.ThrowIfNull(facts);
        return new(
            SchemaVersion,
            ProductVersion,
            Endpoints,
            _types,
            _bound,
            _entitySets,
            _singletons,
            _imports,
            _references,
            _aliases,
            _parameters,
            facts.ToList().AsReadOnly()
        )
        {
            ContainerTypes = ContainerTypes,
        };
    }

    /// <summary>The type a write sets the properties of: <c>Create</c> into an entity set, <c>Patch</c> of
    /// one of its entities (<paramref name="keyed"/>) or of a singleton; null for anything else.</summary>
    internal string? TargetType(string target, string verb, bool keyed)
    {
        if ((verb == "Create") != keyed && ContainerTypes.TryGetValue(("EntitySet", target), out var set))
        {
            return set;
        }
        return verb == "Patch" && !keyed && ContainerTypes.TryGetValue(("Singleton", target), out var singleton) ? singleton : null;
    }

    /// <summary>What the server does with a feature. Its <c>$metadata</c> comes first: an endpoint it
    /// doesn't define is <see cref="Tm1SupportStatus.Unsupported"/>, and certified. Otherwise the facts
    /// for its product version say, as <see cref="Tm1Support.Of"/>: a write is checked against the facts
    /// only. Nothing is sent: a <see cref="Tm1SupportStatus.Conditional"/> feature is answered as that,
    /// whatever the server's setting.</summary>
    /// <exception cref="ArgumentException">The feature isn't an endpoint ID or a write.</exception>
    public Tm1Support Status(string feature)
    {
        var needed = Tm1Support.CapabilityOf(feature);
        if (needed is not null && !Supports(needed))
        {
            return new Tm1Support(feature, Tm1SupportStatus.Unsupported, null, true);
        }
        return Tm1Support.Of(feature, ProductVersion, Facts);
    }

    /// <summary>Whether the server's <c>$metadata</c> defines
    /// <paramref name="capability"/>.</summary>
    public bool Supports(Tm1Capability capability)
    {
        ArgumentNullException.ThrowIfNull(capability);
        return capability.Kind switch
        {
            Tm1Capability.CapabilityKind.EntitySet => _entitySets.Contains(capability.Name),
            Tm1Capability.CapabilityKind.Singleton => _singletons.Contains(capability.Name),
            Tm1Capability.CapabilityKind.UnboundOperation => _imports.Contains(capability.Name),
            Tm1Capability.CapabilityKind.Reference => _references.Contains(capability.Name),
            Tm1Capability.CapabilityKind.BoundOperation => Hierarchy(capability.Type!) // not null for a bound operation or a property: Tm1Capability's constructor checks
                .Any(t => _bound.TryGetValue(t, out var ops) && ops.Contains(Simple(capability.Name))),
            _ => Hierarchy(capability.Type!).Any(t => _types[t].Members.Contains(capability.Name)),
        };
    }

    /// <summary>Null if the server has it; otherwise the error saying what's missing, as Java's.</summary>
    public Tm1UnsupportedOperationException? Check(Tm1Capability capability, string server)
    {
        if (Supports(capability))
        {
            return null;
        }
        var missing = capability.Describe();
        var added = capability.AddedInVersion();
        var message = $"{missing} isn't defined by the TM1 server at {server}" + (added is not null ? $": it was added in schema {added}, and " : " (");
        message += SchemaVersion is not null ? "the server reports schema " + SchemaVersion : "the server reports no schema version";
        if (ProductVersion is not null)
        {
            message += ", product version " + ProductVersion;
        }
        message += added is not null ? "" : ")";
        return new Tm1UnsupportedOperationException(message, missing);
    }

    /// <summary>Whether the server's definition of an operation has <paramref name="parameter"/>. For a
    /// bound operation, any operation of that name bound to the type or one of its base types counts;
    /// for an operation import, the operation it imports.</summary>
    /// <exception cref="ArgumentException"><paramref name="operation"/> isn't an operation.</exception>
    public bool SupportsParameter(Tm1Capability operation, string parameter)
    {
        ArgumentNullException.ThrowIfNull(operation);
        ArgumentNullException.ThrowIfNull(parameter);
        IEnumerable<HashSet<string>> defined = operation.Kind switch
        {
            Tm1Capability.CapabilityKind.BoundOperation => Hierarchy(operation.Type!)
                .SelectMany(t => _parameters.TryGetValue(t + "/" + Simple(operation.Name), out var overloads) ? overloads : []),
            Tm1Capability.CapabilityKind.UnboundOperation => _parameters.TryGetValue(operation.Name, out var overloads) ? overloads : [],
            _ => throw new ArgumentException(operation.Describe() + " isn't an operation", nameof(operation)),
        };
        return defined.Any(names => names.Contains(parameter));
    }

    /// <summary>Null if the server's definition of the operation has the parameter; otherwise the
    /// error saying what's missing and which schema version the server reports, as Java's.</summary>
    public Tm1UnsupportedOperationException? CheckParameter(Tm1Capability operation, string parameter, string server)
    {
        if (SupportsParameter(operation, parameter))
        {
            return null;
        }
        var missing = $"parameter {parameter} of {operation.Describe()}";
        var message = $"{missing} isn't defined by the TM1 server at {server} (";
        message += SchemaVersion is not null ? "the server reports schema " + SchemaVersion : "the server reports no schema version";
        if (ProductVersion is not null)
        {
            message += ", product version " + ProductVersion;
        }
        return new Tm1UnsupportedOperationException(message + ")", missing);
    }

    /// <inheritdoc/>
    public override string ToString() => $"Tm1Capabilities[schema {SchemaVersion ?? "unknown"}, product {ProductVersion?.ToString() ?? "unknown"}]";

    private List<string> Hierarchy(string type)
    {
        var result = new List<string>();
        var current = Qualify(type);
        while (current is not null && _types.TryGetValue(current, out var t))
        {
            result.Add(current);
            current = t.Base;
        }
        return result;
    }

    private string Qualify(string name)
    {
        var dot = name.LastIndexOf('.');
        if (dot < 0)
        {
            return name;
        }
        var prefix = name[..dot];
        return (_aliases.TryGetValue(prefix, out var ns) ? ns : prefix) + name[dot..];
    }

    /// <summary>An attribute CSDL requires: without it, the document isn't one the client can read.</summary>
    private static string Required(XElement element, string attribute) =>
        (string?)element.Attribute(attribute) ?? throw new Tm1ProtocolException($"TM1's $metadata isn't CSDL: a {element.Name.LocalName} has no {attribute}");

    private static string Simple(string qualified) => qualified[(qualified.LastIndexOf('.') + 1)..];
}
