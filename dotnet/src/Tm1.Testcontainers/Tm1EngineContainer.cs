// SPDX-License-Identifier: Apache-2.0

using System;
using System.Collections.Generic;
using System.Diagnostics;
using System.IO;
using System.Linq;
using System.Net;
using System.Net.Http;
using System.Text.Json;
using System.Text.RegularExpressions;
using System.Threading;
using System.Threading.Tasks;
using System.Xml;
using Docker.DotNet;
using Microsoft.Extensions.Logging;
using Skipcheck.Tm1.Client.Version;

namespace Skipcheck.Tm1.Testcontainers;

/// <summary>A TM1 v12 engine (Planning Analytics 3.x) in Docker, for tests, as the Java
/// <c>Tm1EngineContainer</c>: the <c>tm1-engine</c> image with TM1 from a <see cref="Tm1EngineSource"/>,
/// and the MongoDB it keeps its metadata in (<see cref="Datastore"/>), on a network of their own. For
/// TM1 11, use <see cref="Tm1ServerContainer"/>.
/// <para>One engine holds instances, each holding databases. Most tests use the one instance,
/// <c>tm1</c>, and a database of their own: <see cref="Xunit.Tm1DatabaseFixture{TTestClass}"/> gives
/// each test class one. A container you make yourself has the databases you name with
/// <see cref="WithDatabase(string)"/>, or one called <c>tm1</c>.</para>
/// <para>TM1 v12 has no passwords of its own. A test logs in through the instance's application
/// (<see cref="Tm1Login"/>), which this container creates and keeps the credentials of.</para>
/// <para>Starting takes about 40 seconds, and a database about 10 more to create
/// (<see cref="CreateDatabaseAsync(string, CancellationToken)"/>). The image exists for x86-64 only,
/// as TM1 does; on Apple Silicon it runs under Rosetta.</para></summary>
/// <example><code>
/// await using var engine = new Tm1EngineContainer(source).WithDatabase("planning").WithUser("analyst", "Analysts");
/// await engine.StartAsync();
/// var planning = engine.Database("planning");
/// var url = planning.RestUrl; // http://localhost:54321/tm1/api/v1/Databases('planning')/
/// var analyst = planning.Login("analyst");
/// </code></example>
public partial class Tm1EngineContainer : GenericContainer<Tm1EngineContainer>
{
    /// <summary>The <c>tm1-engine</c> image, without its tag (the library's version, or <c>edge</c>).</summary>
    public const string DefaultImage = "ghcr.io/ajmyers/tm1-engine";

    /// <summary>The setting that replaces <see cref="DefaultImage"/> (not used with
    /// <see cref="Tm1EngineSource.PrivateImage"/>), e.g. <c>tm1-engine:local</c> for a local build.</summary>
    public const string EngineImage = "TM1_ENGINE_IMAGE";

    /// <summary>The MongoDB image the engine's datastore runs.</summary>
    public const string DatastoreImage = "mongo:8.0";

    /// <summary>The port of TM1's gateway inside the container: the REST API, logins and management.</summary>
    public const int Port = 4444;

    /// <summary>The instance databases are in unless one is named.</summary>
    public const string DefaultInstance = "tm1";

    /// <summary>The database a container has when none is named.</summary>
    public const string DefaultDatabase = "tm1";

    /// <summary>The datastore's name on the engine's network.</summary>
    public const string DatastoreAlias = "tm1-datastore";

    /// <summary>The volume package installs are cached in, shared by every engine container on this
    /// Docker host (and with the Java, Python and TypeScript tests). Only the first container to see
    /// a package installs it. Remove the volume to clear it.</summary>
    public const string CacheVolume = "tm1-engine-testcontainers-cache";

    /// <summary>The Keycloak realm an engine with <see cref="WithOAuth2"/> takes tokens from.</summary>
    public const string OAuth2Realm = "tm1";

    /// <summary>The client of that realm a test asks for tokens as, and the audience its tokens carry.</summary>
    public const string OAuth2Client = "tm1";

    /// <summary>The name a TM1 server has on the engine's network when logins are passed to it
    /// (<see cref="WithPassThrough(Tm1ServerContainer)"/>).</summary>
    public const string PassThroughAlias = "tm1-passthrough";

    internal const string InstallPath = "/opt/ibm/tm1-engine";

    private const string ServerOtherNetwork =
        "The engine passes logins to a TM1 server on another network, which TM1 couldn't reach from this one: set the network before WithPassThrough, or give the server the same";

    private const string OneWay =
        "TM1 takes tokens or passes logins on, not both: with both set it takes tokens and refuses a name and password. Use WithOAuth2 or WithPassThrough";

    private const string OtherNetwork =
        "The engine takes tokens from a Keycloak on another network, which TM1 couldn't reach from this one: set the network before WithOAuth2, or give the Keycloak the same";

    // The datastore is this engine's alone and goes with it: nothing else is given the password
    private const string DatastoreUser = "root";
    private const string DatastorePassword = "tm1datastore";

    private static readonly TimeSpan StartupTimeout = TimeSpan.FromMinutes(5);
    private static readonly TimeSpan CommandTimeout = TimeSpan.FromMinutes(3);

    // The image itself waits up to five minutes for a new database to be ready: longer than that, so
    // it's the image's own message that comes back
    private static readonly TimeSpan CreateTimeout = TimeSpan.FromSeconds(330);
    private static readonly TimeSpan RequestTimeout = TimeSpan.FromSeconds(30);
    private static readonly SemaphoreSlim SharedLock = new(1, 1);
    private static Tm1EngineContainer? shared;

    // instance/database, in the order they were added
    private readonly List<string> databases = [];
    private readonly List<(string Name, string[] Groups)> users = [];

    // The users who can log in through OAuth 2.0, and what with, in the order they were last given one
    private readonly List<(string User, string Password)> passwords = [];

    // One command at a time, with the reading of what it changed: test classes run side by side, and
    // each creates and drops its database in the one shared engine
    private readonly SemaphoreSlim commands = new(1, 1);
    private Credentials? credentials;
    private Tm1Version? version;

    // The network this made for itself, which it removes when it stops; not one it was given, which is the giver's
    private Network? ownNetwork;

    /// <summary>TM1 from <paramref name="source"/>, in the default image for it: a private image as it
    /// is; otherwise <c>TM1_ENGINE_IMAGE</c> if set; otherwise <see cref="DefaultImage"/> tagged with
    /// this library's version (<c>edge</c> for a development build).</summary>
    public Tm1EngineContainer(Tm1EngineSource source)
        : this(DefaultImageFor(source ?? throw new ArgumentNullException(nameof(source))), source) { }

    /// <summary>TM1 from <paramref name="source"/>, in an image of your own, such as a locally built one.</summary>
    public Tm1EngineContainer(string image, Tm1EngineSource source)
        : base(image)
    {
        ArgumentNullException.ThrowIfNull(source);
        Source = source;
        WithExposedPorts(Port);
        // The gateway refuses a request without a login (401) once it's up. That isn't ready yet:
        // ContainerIsStartedAsync then waits for the image to finish setting TM1 up. The wait stops
        // if the container exits, as it does when TM1 can't start.
        WaitingForHttp("/", Port, code => code is HttpStatusCode.Unauthorized or HttpStatusCode.OK, StartupTimeout);
        Datastore = new DatastoreContainer(DatastoreImage)
            .WithNetworkAliases(DatastoreAlias)
            .WithEnv("MONGO_INITDB_ROOT_USERNAME", DatastoreUser)
            .WithEnv("MONGO_INITDB_ROOT_PASSWORD", DatastorePassword)
            // Enough for TM1's metadata; MongoDB would otherwise take half the machine's memory
            .WithCommand("--wiredTigerCacheSizeGB", "0.5");
        WithEnv("TM1_DATASTORE_URL", $"mongodb://{DatastoreUser}:{DatastorePassword}@{DatastoreAlias}:27017");
        DependsOn(Datastore);
        // A network of their own unless one is given. It's made in Docker only when used.
        ownNetwork = Network.NewNetwork();
        WithNetwork(ownNetwork);
        MountSource();
    }

    /// <summary>The engine most tests share: one per test run, started on first use with the source
    /// <see cref="Tm1EngineSource.Discover()"/> finds, and removed when the run ends. It has one
    /// database, <c>tm1</c>; <see cref="Xunit.Tm1DatabaseFixture{TTestClass}"/> creates one more for
    /// each test class. It isn't marked reusable: an engine and its datastore belong together, and a
    /// kept engine would keep every database tests left in it.</summary>
    /// <exception cref="InvalidOperationException">No source is configured.</exception>
    public static async Task<Tm1EngineContainer> SharedAsync(CancellationToken cancellationToken = default)
    {
        await SharedLock.WaitAsync(cancellationToken).ConfigureAwait(false);
        try
        {
            if (shared is null)
            {
                var source = Tm1EngineSource.Discover() ?? throw new InvalidOperationException(Xunit.RequiresTm1EngineFactAttribute.NoSourceMessage);
                var container = new Tm1EngineContainer(source);
                await container.StartAsync(cancellationToken).ConfigureAwait(false);
                shared = container;
            }
            return shared;
        }
        finally
        {
            SharedLock.Release();
        }
    }

    /// <summary>Adds a database, in the instance <c>tm1</c>. Without any, the container has one called
    /// <c>tm1</c>.</summary>
    /// <param name="name">The database's name: at least three letters, digits, <c>_</c> or <c>-</c>.
    /// <c>Sales</c> and <c>sales</c> are two databases.</param>
    /// <exception cref="ArgumentException">The image can't take the name.</exception>
    public Tm1EngineContainer WithDatabase(string name) => WithDatabase(DefaultInstance, name);

    /// <summary>Adds a database in a named instance, which is created with an application of its own.
    /// An instance's users, sessions and applications are separate from another's.</summary>
    /// <exception cref="ArgumentException">The image can't take a name.</exception>
    public Tm1EngineContainer WithDatabase(string instance, string name)
    {
        var database = RequireInstance(instance) + "/" + RequireName(name, "database");
        if (!databases.Contains(database))
        {
            databases.Add(database);
        }
        return this;
    }

    /// <summary>Adds a user to every database, in exactly these groups (created if missing). A new
    /// database has one user already: <c>admin</c>, in the <c>ADMIN</c> group.</summary>
    /// <exception cref="ArgumentException">The image can't take a name, or the user is already added.</exception>
    public Tm1EngineContainer WithUser(string name, params string[] groups)
    {
        ArgumentNullException.ThrowIfNull(groups);
        if (name is null || !UserName().IsMatch(name))
        {
            throw new ArgumentException("A user's name is letters, digits, '.', '_' and '-': " + name, nameof(name));
        }
        foreach (var group in groups)
        {
            if (group is null || !UserName().IsMatch(group))
            {
                throw new ArgumentException("A group's name is letters, digits, '.', '_' and '-': " + group, nameof(groups));
            }
        }
        if (users.Any(u => u.Name == name))
        {
            throw new ArgumentException("The user " + name + " is already added", nameof(name));
        }
        users.Add((name, [.. groups]));
        return this;
    }

    /// <summary>Takes OAuth 2.0 logins: tokens from a Keycloak, which gets a realm (<c>tm1</c>) with the users given a
    /// password by <see cref="WithLogin"/>. A test then logs in with <see cref="Tm1Database.OAuth2Login"/>. Logins through
    /// the engine's application (<see cref="Tm1Database.Login()"/>) keep working beside it.
    /// <para>The Keycloak joins the engine's network, unless it has one already, which the engine then joins. It's yours
    /// to stop: the engine only starts it first. An engine has one Keycloak, and a Keycloak one engine: the same
    /// Keycloak again changes nothing.</para></summary>
    /// <exception cref="InvalidOperationException">The engine has another Keycloak, or passes logins on
    /// (<see cref="WithPassThrough(Tm1ServerContainer)"/>); or this Keycloak is already running, or is another engine's.</exception>
    public Tm1EngineContainer WithOAuth2(KeycloakContainer keycloak)
    {
        ArgumentNullException.ThrowIfNull(keycloak);
        if (ReferenceEquals(Keycloak, keycloak))
        {
            return this;
        }
        if (PassThrough is not null)
        {
            throw new InvalidOperationException(OneWay);
        }
        if (Keycloak is not null)
        {
            throw new InvalidOperationException(
                "The engine already takes tokens from another Keycloak, which would start beside this one under the same name: give it one"
            );
        }
        if (keycloak.IsRunning)
        {
            // It gets its realm, and its place on the network, when it starts
            throw new InvalidOperationException(
                "This Keycloak is already running, without the engine's realm: give WithOAuth2 one that isn't started, and the engine starts it"
            );
        }
        // Asked for when Keycloak starts, so users added after this call are in it. First: it refuses a Keycloak
        // that another engine uses
        keycloak.WithRealm(OAuth2Realm, this, Realm);
        if (keycloak.Network is not null)
        {
            WithNetwork(keycloak.Network);
        }
        else
        {
            // The engine's own, or a new one if it was taken off it
            JoinNetwork();
            keycloak.WithNetwork(Network);
        }
        Keycloak = keycloak;
        DependsOn(keycloak);
        // Keycloak's address on the network is what its tokens name, however they're fetched, and TM1 has to reach
        // the issuer a token names
        WithEnv("TM1_OAUTH2_ISSUER_URL", keycloak.NetworkUrl + "/realms/" + OAuth2Realm);
        WithEnv("TM1_OAUTH2_AUDIENCE", OAuth2Client);
        WithEnv("TM1_OAUTH2_ID_CLAIMS", "preferred_username");
        return this;
    }

    /// <summary>Passes logins on to a TM1 11 server ("pass-through"): TM1 v12 asks it who a login is, so that server's
    /// users log in here with what they have there. A test logs in with <see cref="Tm1Database.PassThroughLogin()"/>.
    /// Logins through the engine's application (<see cref="Tm1Database.Login()"/>) keep working beside it.</summary>
    /// <remarks>
    /// <list type="bullet">
    /// <item>A user has to be in the database too: add each with <see cref="WithUser"/>. <c>admin</c> always is.</item>
    /// <item><b>A server in Cognos (CAM) security</b>
    /// (<see cref="Tm1ServerContainer.WithCamSecurity(CognosContainer, string[])"/>) answers a login with the user's
    /// CAMID. The engine's users are then Cognos's test users, each made under its CAMID, and the server's
    /// administrators are administrators here too. TM1 v12 learns no groups from Cognos: a user has the groups
    /// <see cref="WithUser"/> gives.</item>
    /// <item>Not together with <see cref="WithOAuth2"/>: with both, TM1 takes tokens and refuses the rest.</item>
    /// </list>
    /// <para>The server joins the engine's network, unless it has one already, which the engine and its datastore then
    /// join. Starting the engine starts the server first. Give it one that isn't started: it gets the name the engine
    /// reaches it by, <see cref="PassThroughAlias"/>, so one network holds one such server. The server is yours to
    /// stop.</para>
    /// </remarks>
    /// <param name="server">The TM1 server that checks logins.</param>
    /// <returns>This container.</returns>
    /// <exception cref="InvalidOperationException">The engine passes logins to another server already, or takes OAuth 2.0
    /// tokens; or the server is already running, or checks logins for another engine.</exception>
    public Tm1EngineContainer WithPassThrough(Tm1ServerContainer server) => WithPassThrough(server, null);

    /// <summary>As <see cref="WithPassThrough(Tm1ServerContainer)"/>, to a server that has a name on the network already:
    /// an environment's.</summary>
    internal Tm1EngineContainer WithPassThrough(Tm1ServerContainer server, string? alias)
    {
        ArgumentNullException.ThrowIfNull(server);
        // The very server, not one configured like it
        if (ReferenceEquals(PassThrough, server))
        {
            return this;
        }
        if (PassThrough is not null)
        {
            throw new InvalidOperationException("The engine already passes logins to another TM1 server");
        }
        if (Keycloak is not null)
        {
            throw new InvalidOperationException(OneWay);
        }
        if (server.IsRunning)
        {
            // A name on the network is given when a container is created
            throw new InvalidOperationException(
                "This TM1 server is already running, without the name the engine reaches it by: give WithPassThrough one that isn't started, and the engine starts it"
            );
        }
        if (server.PassThroughFor is not null)
        {
            // They'd share a network, where each engine's datastore answers to one name
            throw new InvalidOperationException(
                "This TM1 server already checks logins for another engine: an engine and the server it passes logins to share a network, which holds one engine"
            );
        }
        if (server.Network is not null)
        {
            WithNetwork(server.Network);
        }
        else
        {
            // The engine's own, or a new one if it was taken off it
            JoinNetwork();
            server.WithNetwork(Network);
        }
        server.PassThroughFor = this;
        if (alias is null)
        {
            server.WithNetworkAliases(PassThroughAlias);
        }
        PassThrough = server;
        DependsOn(server);
        // The image's defaults are a TM1 11 server's: the address is all it takes
        WithEnv(
            "TM1_PASSTHROUGH_URL",
            "http://" + (alias ?? PassThroughAlias) + ":" + Tm1ServerContainer.RestPort.ToString(System.Globalization.CultureInfo.InvariantCulture) + "/api/v1/"
        );
        return this;
    }

    /// <summary>The TM1 server logins are passed to, or null without <see cref="WithPassThrough(Tm1ServerContainer)"/>.</summary>
    public Tm1ServerContainer? PassThrough { get; private set; }

    /// <summary>Gives a user a password to log in with through OAuth 2.0 (<see cref="WithOAuth2"/>). TM1 v12 keeps no
    /// passwords itself: it's the Keycloak's. The user is one added with <see cref="WithUser"/>, or <c>admin</c>.</summary>
    /// <exception cref="ArgumentException">The name isn't a user's, or the password is empty.</exception>
    public Tm1EngineContainer WithLogin(string user, string password)
    {
        if (user is null || !UserName().IsMatch(user))
        {
            throw new ArgumentException("A user's name is letters, digits, '.', '_' and '-': " + user, nameof(user));
        }
        if (string.IsNullOrEmpty(password))
        {
            throw new ArgumentException("The password of " + user + " must not be empty", nameof(password));
        }
        // A name is one whatever its case, to Keycloak and to TM1: a second password for it replaces the first
        passwords.RemoveAll(login => login.User.Equals(user, StringComparison.OrdinalIgnoreCase));
        passwords.Add((user, password));
        return this;
    }

    /// <summary>The Keycloak the engine takes OAuth 2.0 tokens from, or null without <see cref="WithOAuth2"/>.</summary>
    public KeycloakContainer? Keycloak { get; private set; }

    /// <summary>Where TM1 comes from.</summary>
    public Tm1EngineSource Source { get; }

    /// <summary>The MongoDB the engine keeps its metadata in, started and stopped with it.</summary>
    public DatastoreContainer Datastore { get; }

    /// <summary>The gateway as seen from the host, ending in <c>/</c>, e.g. <c>http://localhost:54321/</c>.</summary>
    public virtual string Url => $"http://{Host}:{GetMappedPort(Port)}/";

    /// <summary>The management API, which lists and creates instances, applications and databases,
    /// ending in <c>/</c>, e.g. <c>http://localhost:54321/manage/v1/</c>. It takes the root
    /// credentials as Basic authentication (<see cref="RootClientId"/>, <see cref="RootClientSecret"/>).</summary>
    public string ManagementUrl => Url + "manage/v1/";

    /// <summary>The client ID of the engine's root credentials, for the management API.</summary>
    /// <exception cref="InvalidOperationException">It isn't started.</exception>
    public string RootClientId => Current().RootClientId;

    /// <summary>The client secret of the engine's root credentials.</summary>
    /// <exception cref="InvalidOperationException">It isn't started.</exception>
    public string RootClientSecret => Current().RootClientSecret;

    /// <summary>The version of TM1 the engine runs. Only available once started.</summary>
    /// <exception cref="InvalidOperationException">It isn't started.</exception>
    public Tm1Version Tm1Version => version ?? throw new InvalidOperationException("The container isn't started yet");

    /// <summary>The databases the engine has now, in every instance, read from the engine again.</summary>
    /// <exception cref="InvalidOperationException">It isn't started.</exception>
    public async Task<IReadOnlyList<Tm1Database>> DatabasesAsync(CancellationToken cancellationToken = default)
    {
        // Read again: something else may have created or dropped one
        return Databases(await ChangeAsync(null, cancellationToken).ConfigureAwait(false));
    }

    /// <summary>A database of the instance <c>tm1</c>.</summary>
    /// <exception cref="ArgumentException">There's no such database.</exception>
    public Tm1Database Database(string name) => Database(DefaultInstance, name);

    /// <summary>A database of a named instance: of those the engine had when it started, or was last
    /// asked (<see cref="DatabasesAsync"/>, <see cref="CreateDatabaseAsync(string, string, CancellationToken)"/>,
    /// <see cref="DropDatabaseAsync"/>); before it starts, of those added with <see cref="WithDatabase(string, string)"/>.</summary>
    /// <exception cref="ArgumentException">There's no such database.</exception>
    public Tm1Database Database(string instance, string name)
    {
        var wanted = new Tm1Database(this, instance, name);
        if (IsRunning)
        {
            var found = Databases(Current());
            if (!found.Contains(wanted))
            {
                throw new ArgumentException($"No database {instance}/{name} in this engine. It has [{string.Join(", ", found)}]", nameof(name));
            }
        }
        else if (!Configured().Contains(instance + "/" + name))
        {
            throw new ArgumentException($"No database {instance}/{name} was added (WithDatabase). Added: [{string.Join(", ", Configured())}]", nameof(name));
        }
        return wanted;
    }

    /// <summary>Creates a database in the instance <c>tm1</c> of the running engine, with the users of
    /// <see cref="WithUser"/>. Takes about 10 seconds.</summary>
    /// <exception cref="InvalidOperationException">It isn't started, or TM1 refuses.</exception>
    public Task<Tm1Database> CreateDatabaseAsync(string name, CancellationToken cancellationToken = default) =>
        CreateDatabaseAsync(DefaultInstance, name, cancellationToken);

    /// <summary>Creates a database in a named instance of the running engine, which must exist. If
    /// that fails, what was made of the database is dropped again.</summary>
    /// <exception cref="InvalidOperationException">It isn't started, or TM1 refuses.</exception>
    public async Task<Tm1Database> CreateDatabaseAsync(string instance, string name, CancellationToken cancellationToken = default)
    {
        var database = RequireInstance(instance) + "/" + RequireName(name, "database");
        await ChangeAsync(["database", "create", database], cancellationToken, CreateTimeout, undo: ["database", "drop", database]).ConfigureAwait(false);
        return new Tm1Database(this, instance, name);
    }

    /// <summary>Deletes a database of the running engine, with everything in it. Takes about 7 seconds.</summary>
    /// <exception cref="InvalidOperationException">It isn't started, or TM1 refuses.</exception>
    public async Task DropDatabaseAsync(Tm1Database database, CancellationToken cancellationToken = default)
    {
        ArgumentNullException.ThrowIfNull(database);
        await ChangeAsync(["database", "drop", database.Instance + "/" + database.Name], cancellationToken).ConfigureAwait(false);
    }

    /// <summary>A login to an instance, through its first application whose secret the image holds.</summary>
    internal Tm1Login Login(string instance, string user)
    {
        if (PassesToCam && !user.Equals("admin", StringComparison.OrdinalIgnoreCase) && !user.StartsWith("CAMID(", StringComparison.Ordinal))
        {
            // TM1 would make a session for the name and refuse it everywhere (403)
            throw new ArgumentException(
                user
                    + " isn't a user of this engine by that name: it passes logins to a TM1 server in CAM security, so its users are Cognos's, each under its CAMID. Log in with PassThroughLogin(\""
                    + user
                    + "\"), or name the CAMID",
                nameof(user)
            );
        }
        var (clientId, clientSecret) = Current().Application(instance)
            ?? throw new InvalidOperationException("The instance " + instance + " has no application to log in through");
        return new Tm1Login(Url + instance + "/auth/v1/", instance, clientId, clientSecret, user);
    }

    /// <summary>A pass-through login: the header the TM1 server takes, for a user it knows.</summary>
    /// <param name="database">The database the login is for.</param>
    /// <param name="user">The user's name there, or null for the server's own login.</param>
    /// <param name="password">The password, or null for the one the containers know.</param>
    internal Tm1Login PassThroughLogin(Tm1Database database, string? user, string? password)
    {
        var server = PassThroughServer();
        var cam = server.InCamSecurity;
        // The server's own login: in CAM security its first administrator, which the server itself only takes for
        // its own once it's configured
        var name = user ?? (cam ? server.CamAdmins[0] : server.Username);
        var known = password;
        if (known is null && cam)
        {
            // Cognos has every test user's password
            var found = server.Cognos!.Users.FirstOrDefault(candidate => candidate.Name.Equals(name, StringComparison.OrdinalIgnoreCase))
                ?? throw new ArgumentException(
                    name
                        + " isn't one of Cognos's test users, whose passwords the containers know: add it with CognosContainer.WithUser, or give a password with PassThroughLogin(user, password)",
                    nameof(user)
                );
            name = found.Name;
            known = found.Password;
        }
        else if (known is null)
        {
            if (!name.Equals(server.Username, StringComparison.OrdinalIgnoreCase))
            {
                throw new ArgumentException(
                    "Only the TM1 server's own login ("
                        + server.Username
                        + ") has a password the containers know: give this user's with PassThroughLogin(user, password)",
                    nameof(user)
                );
            }
            // As the server spells it
            name = server.Username;
            known = server.Password;
        }
        var authorization = cam
            ? CognosContainer.CamAuthorization(name, known, server.CamNamespace!.Value.Id())
            : "Basic " + Convert.ToBase64String(System.Text.Encoding.UTF8.GetBytes(name + ":" + known));
        return new Tm1Login(database, name, known, authorization);
    }

    /// <summary>A pass-through login with a header of the caller's own, such as a CAM passport.</summary>
    internal Tm1Login PassThroughLoginWith(Tm1Database database, string authorization)
    {
        PassThroughServer();
        ArgumentNullException.ThrowIfNull(authorization);
        return new Tm1Login(database, "", "", authorization);
    }

    private Tm1ServerContainer PassThroughServer() =>
        PassThrough ?? throw new InvalidOperationException("This engine passes no logins on: give it a TM1 server with WithPassThrough");

    /// <summary>Whether logins are passed to a server in CAM security, whose users are Cognos's.</summary>
    internal bool PassesToCam => PassThrough is { InCamSecurity: true };

    /// <summary>A login through OAuth 2.0, as a user given a password with <see cref="WithLogin"/>.</summary>
    internal Tm1Login OAuth2Login(Tm1Database database, string user)
    {
        var from = Keycloak ?? throw new InvalidOperationException("This engine takes no OAuth 2.0 logins: give it a Keycloak with WithOAuth2");
        // A name is one whatever its case, to Keycloak and to TM1
        foreach (var (name, password) in passwords)
        {
            if (name.Equals(user, StringComparison.OrdinalIgnoreCase))
            {
                return new Tm1Login(from, database, name, password);
            }
        }
        throw new ArgumentException(
            $"{user} has no password to log in with: give one with WithLogin. Those who have: [{string.Join(", ", passwords.Select(login => login.User))}]",
            nameof(user)
        );
    }

    /// <summary>The realm the Keycloak imports, as JSON: a client whose tokens carry the audience TM1 expects, and the
    /// users who have a password.</summary>
    /// <exception cref="InvalidOperationException">Someone has a password who isn't a user of the engine.</exception>
    internal string Realm()
    {
        foreach (var (user, _) in passwords)
        {
            if (!user.Equals("admin", StringComparison.OrdinalIgnoreCase) && !users.Any(u => u.Name.Equals(user, StringComparison.OrdinalIgnoreCase)))
            {
                throw new InvalidOperationException(user + " has a password (WithLogin) but isn't a user of the engine: add them with WithUser");
            }
        }
        using var buffer = new MemoryStream();
        using (var json = new Utf8JsonWriter(buffer, new JsonWriterOptions { Indented = true }))
        {
            json.WriteStartObject();
            json.WriteString("realm", OAuth2Realm);
            json.WriteBoolean("enabled", true);
            json.WriteStartArray("clients");
            json.WriteStartObject();
            json.WriteString("clientId", OAuth2Client);
            json.WriteBoolean("publicClient", true);
            json.WriteBoolean("directAccessGrantsEnabled", true);
            json.WriteBoolean("standardFlowEnabled", false);
            json.WriteStartArray("protocolMappers");
            json.WriteStartObject();
            json.WriteString("name", "tm1-audience");
            json.WriteString("protocol", "openid-connect");
            json.WriteString("protocolMapper", "oidc-audience-mapper");
            json.WriteStartObject("config");
            json.WriteString("included.custom.audience", OAuth2Client);
            json.WriteString("access.token.claim", "true");
            json.WriteString("id.token.claim", "false");
            json.WriteEndObject();
            json.WriteEndObject();
            json.WriteEndArray();
            json.WriteEndObject();
            json.WriteEndArray();
            json.WriteStartArray("users");
            var number = 0;
            foreach (var (user, password) in passwords)
            {
                // Keycloak wants a profile that's complete before it gives a user a token. The address isn't made
                // from the name: Keycloak refuses some that a name may be
                json.WriteStartObject();
                json.WriteString("username", user);
                json.WriteBoolean("enabled", true);
                json.WriteBoolean("emailVerified", true);
                json.WriteString("email", "user" + (++number).ToString(System.Globalization.CultureInfo.InvariantCulture) + "@example.com");
                json.WriteString("firstName", user);
                json.WriteString("lastName", "Test");
                json.WriteStartArray("credentials");
                json.WriteStartObject();
                json.WriteString("type", "password");
                json.WriteString("value", password);
                json.WriteBoolean("temporary", false);
                json.WriteEndObject();
                json.WriteEndArray();
                json.WriteEndObject();
            }
            json.WriteEndArray();
            json.WriteEndObject();
        }
        return System.Text.Encoding.UTF8.GetString(buffer.ToArray());
    }

    /// <summary>What's passed to the image as TM1_DATABASES: what was added, or the default.</summary>
    internal IReadOnlyList<string> Configured() => databases.Count == 0 ? [DefaultInstance + "/" + DefaultDatabase] : databases;

    /// <summary>Before anything starts: the datastore, which this depends on, starts ahead of <see cref="Configure"/>.</summary>
    private protected override void BeforeDependenciesStart()
    {
        JoinNetwork();
        // And before the TM1 server, and the Cognos behind it, take minutes to start
        UsersForTheImage();
    }

    /// <summary>The datastore goes on the engine's network at once, not when the engine starts: whatever starts the
    /// engine may start what it depends on first, and the datastore must be there by then.</summary>
    /// <exception cref="InvalidOperationException">The engine's Keycloak, or the TM1 server it passes logins to, is on
    /// another network.</exception>
    private protected override void NetworkSet(Network? network)
    {
        if (Keycloak is { } joined && !ReferenceEquals(joined.Network, network))
        {
            // The Keycloak is the caller's, and may serve others: it isn't moved from here
            throw new InvalidOperationException(OtherNetwork);
        }
        if (PassThrough is { } asked && !ReferenceEquals(asked.Network, network))
        {
            // The server is the caller's, and may be in an environment: it isn't moved
            throw new InvalidOperationException(ServerOtherNetwork);
        }
        // Null while the base class is still being made
        Datastore?.WithNetwork(network);
        if (!ReferenceEquals(network, ownNetwork))
        {
            // A network it was given is the giver's to remove
            ownNetwork = null;
        }
    }

    /// <inheritdoc/>
    protected internal override void Configure()
    {
        JoinNetwork();
        WithEnv("TM1_DATABASES", string.Join(',', Configured()));
        var wanted = UsersForTheImage();
        if (PassThrough is { InCamSecurity: true } inCam)
        {
            var @namespace = inCam.CamNamespace!.Value;
            WithEnv("TM1_CAM_NAMESPACE", @namespace.Id());
            WithEnv("TM1_CAM_NAMESPACE_TYPE", @namespace.Type());
        }
        else
        {
            // Read on each start: a server taken out of CAM security since the last one answers plain names again
            RemoveEnv("TM1_CAM_NAMESPACE");
            RemoveEnv("TM1_CAM_NAMESPACE_TYPE");
        }
        if (wanted.Count == 0)
        {
            RemoveEnv("TM1_USERS");
        }
        else
        {
            WithEnv("TM1_USERS", string.Join(',', wanted.Select(u => u.Groups.Count == 0 ? u.Name : u.Name + ":" + string.Join(':', u.Groups))));
        }
    }

    /// <summary>The users as the image is given them, each with its groups, refusing what couldn't work: a server asked
    /// over plain HTTP that has TLS on, and a user Cognos doesn't have behind a server in CAM security.</summary>
    private List<(string Name, List<string> Groups)> UsersForTheImage()
    {
        // Made anew each time: this runs before the start, and again whenever the engine is configured
        var wanted = users.Select(u => (u.Name, Groups: u.Groups.ToList())).ToList();
        var server = PassThrough;
        if (server is { UsesSsl: true })
        {
            throw new InvalidOperationException(
                "The engine passes logins to a TM1 server with UseSSL on, and asks it over plain HTTP: take TM1_CFG_UseSSL off that server"
            );
        }
        if (server is { InCamSecurity: true })
        {
            // Read now, not in WithPassThrough: WithCamSecurity may have come after it. The server answers a login
            // with the user's CAMID, so the image makes the users under theirs
            var cognos = server.Cognos!;
            wanted = [];
            foreach (var (name, groups) in users)
            {
                // As Cognos spells it: the name goes into the CAMID. Two spellings of one name are one user, in
                // the first one's place with the last one's groups
                var spelled = CognosUser(cognos, name);
                var at = wanted.FindIndex(u => u.Name == spelled);
                if (at < 0)
                {
                    wanted.Add((spelled, [.. groups]));
                }
                else
                {
                    wanted[at] = (spelled, [.. groups]);
                }
            }
            // TM1 v12 learns no groups from Cognos: the server's administrators are made administrators here, after
            // the users listed
            foreach (var admin in server.CamAdmins)
            {
                var spelled = CognosUser(cognos, admin);
                var at = wanted.FindIndex(u => u.Name == spelled);
                if (at < 0)
                {
                    wanted.Add((spelled, []));
                    at = wanted.Count - 1;
                }
                if (!wanted[at].Groups.Any(group => group.Equals("ADMIN", StringComparison.OrdinalIgnoreCase)))
                {
                    wanted[at].Groups.Add("ADMIN");
                }
            }
        }
        return wanted;
    }

    /// <summary>A Cognos test user's name as Cognos has it, whatever its case here.</summary>
    private static string CognosUser(CognosContainer cognos, string name) =>
        cognos.Users.FirstOrDefault(user => user.Name.Equals(name, StringComparison.OrdinalIgnoreCase))?.Name
        ?? throw new InvalidOperationException(
            name
                + " isn't one of Cognos's test users. The engine passes logins to a TM1 server in CAM security, which logs in Cognos's users only: add the user with CognosContainer.WithUser, or take it off the engine"
        );

    /// <inheritdoc/>
    protected override async Task ContainerIsStartedAsync(CancellationToken cancellationToken)
    {
        await AwaitSetupAsync(cancellationToken).ConfigureAwait(false);
        var found = Databases(await ChangeAsync(null, cancellationToken).ConfigureAwait(false));
        version = await ReadVersionAsync(found, cancellationToken).ConfigureAwait(false);
        Logger.LogInformation("TM1 {Version} is up at {Url} ({Source}), with {Databases}", version, Url, Source.Describe(), string.Join(", ", found));
    }

    /// <summary>Stops the datastore, and removes the network if the engine made it. The datastore isn't a dependent:
    /// what this depends on is started with it, and stopping is left to it. A Keycloak or a TM1 server of yours that's
    /// still on the network keeps it until it's stopped, and removes it then.</summary>
    private protected override async Task StoppedAsync(CancellationToken cancellationToken)
    {
        try
        {
            await Datastore.StopAsync(cancellationToken).ConfigureAwait(false);
        }
        finally
        {
            credentials = null;
            version = null;
            await ReleaseNetworkAsync().ConfigureAwait(false);
        }
    }

    /// <summary>For a test: makes <paramref name="network"/> the one the engine made for itself, as if it had.</summary>
    internal Tm1EngineContainer WithOwnNetwork(Network network)
    {
        ownNetwork = network;
        return WithNetwork(network);
    }

    /// <summary>Removes the network the engine made, now that it's stopped. Only its own: a network it was given is
    /// whoever gave it's to remove. And not from under a Keycloak or a TM1 server that's still on it, which is the
    /// caller's to stop: Docker would refuse. Whichever of them stops last removes it then.</summary>
    private async Task ReleaseNetworkAsync()
    {
        if (ownNetwork is not { } own || !ReferenceEquals(Network, own))
        {
            return;
        }
        var left = StillOn(own);
        if (left.Count == 0)
        {
#pragma warning disable CA1031 // the engine is stopped whatever removing the network says
            try
            {
                await own.DisposeAsync().ConfigureAwait(false);
            }
            catch (Exception)
            {
                // Something else is still on it (a container of yours that joined it): left to Testcontainers, which
                // removes it when the run ends. It stays created, so a next start uses it as it is. Not logged: the
                // engine's logger is its container's, which is gone
            }
#pragma warning restore CA1031
        }
        foreach (var container in left)
        {
            // Once for a network, however often the engine is stopped
            container.AfterStop(own, () => RemoveLeftAsync(own));
        }
    }

    /// <summary>The containers the engine depends on, and theirs (a TM1 server's Cognos), that are the caller's to stop
    /// and still there on <paramref name="network"/>. Not the datastore, which the engine stops.</summary>
    private List<IGenericContainer> StillOn(Network network)
    {
        var found = new List<IGenericContainer>();
        var seen = new HashSet<object>(ReferenceEqualityComparer.Instance) { this, Datastore };
        var waiting = new Stack<IStartable>(Dependencies);
        while (waiting.TryPop(out var next))
        {
            if (!seen.Add(next) || next is not IGenericContainer container)
            {
                continue;
            }
            foreach (var dependency in container.Dependencies)
            {
                waiting.Push(dependency);
            }
            if (ReferenceEquals(container.Network, network) && container.IsCreated)
            {
                found.Add(container);
            }
        }
        return found;
    }

    /// <summary>Removes a network the engine made and left under a container of the caller's, now that one has stopped:
    /// unless another is still on it, whose stop comes here again, or the engine was started on it again, whose own stop
    /// removes it.</summary>
    private async Task RemoveLeftAsync(Network network)
    {
        if ((IsCreated || Datastore.IsCreated) && ReferenceEquals(Network, network))
        {
            return;
        }
        if (StillOn(network).Count == 0)
        {
            await network.DisposeAsync().ConfigureAwait(false);
        }
    }

    /// <summary>A start that failed leaves nothing behind: not the engine, were it up and never set up, nor its
    /// datastore, nor the network this made for them, which a TM1 server or a Keycloak it started takes with it when
    /// that's stopped. As Java's <c>start()</c>, which stops what it started.</summary>
    private protected override async Task StartFailedAsync()
    {
#pragma warning disable CA1031 // whatever goes wrong clearing up, it's the start's failure that's thrown
        try
        {
            await StopAsync(CancellationToken.None).ConfigureAwait(false);
        }
        catch (Exception)
        {
            // Testcontainers removes what's left when the run ends
        }
#pragma warning restore CA1031
    }

    /// <summary>The image for <paramref name="source"/>, as Java's <c>defaultImage</c>.</summary>
    internal static string DefaultImageFor(Tm1EngineSource source) =>
        source is Tm1EngineSource.PrivateImage p ? p.Image : Tm1ServerContainer.ImageFor(EngineImage, DefaultImage);

    /// <summary>Puts the engine and its datastore on one network: the one given, or a new one.</summary>
    private void JoinNetwork()
    {
        // Only if it was taken off its network (WithNetwork(null)): it has had one since it was made
        if (Network is null)
        {
            ownNetwork = Network.NewNetwork();
            WithNetwork(ownNetwork);
        }
        Datastore.WithNetwork(Network);
        if (Keycloak is { } joined && !ReferenceEquals(joined.Network, Network))
        {
            // Moved since WithOAuth2: TM1 couldn't reach its issuer
            throw new InvalidOperationException(OtherNetwork);
        }
        if (PassThrough is { } asked && !ReferenceEquals(asked.Network, Network))
        {
            throw new InvalidOperationException(ServerOtherNetwork);
        }
    }

    /// <summary>Waits until the image has created every instance, application, database and user, and
    /// every database is ready: what its health check reports.</summary>
    private async Task AwaitSetupAsync(CancellationToken cancellationToken)
    {
        var waited = Stopwatch.StartNew();
        while (true)
        {
            var state = (await InspectAsync(cancellationToken).ConfigureAwait(false)).State;
            if (state is not { Running: true })
            {
                // As the wait before it: the exit code and the end of the log, in one message
                throw new InvalidOperationException(await ExitedAsync(Container, cancellationToken).ConfigureAwait(false));
            }
            try
            {
                if ((await Container.ExecAsync(["tm1-engine", "health"], cancellationToken).ConfigureAwait(false)).ExitCode == 0)
                {
                    return;
                }
            }
            catch (DockerApiException e)
            {
                // The container stopped between the two calls: the next look at it says so
                Logger.LogDebug(e, "Couldn't ask the container whether TM1 is set up");
            }
            if (waited.Elapsed > StartupTimeout)
            {
                throw new InvalidOperationException(
                    $"Timed out after {XmlConvert.ToString(StartupTimeout)} waiting for TM1 to be set up. "
                        + await GetLogsAsync(cancellationToken).ConfigureAwait(false)
                );
            }
            await Task.Delay(TimeSpan.FromSeconds(1), cancellationToken).ConfigureAwait(false);
        }
    }

    /// <summary>Runs the image's tm1-engine command, and returns what it printed.</summary>
    private async Task<string> CommandAsync(string[] arguments, TimeSpan timeout, CancellationToken cancellationToken)
    {
        if (!IsRunning)
        {
            throw new InvalidOperationException("The container isn't started yet");
        }
        var seconds = ((int)timeout.TotalSeconds).ToString(System.Globalization.CultureInfo.InvariantCulture);
        var result = await Container.ExecAsync(["timeout", seconds, "tm1-engine", .. arguments], cancellationToken).ConfigureAwait(false);
        if (result.ExitCode != 0)
        {
            throw new InvalidOperationException(
                $"tm1-engine {string.Join(' ', arguments)} failed (exit {result.ExitCode}): {(result.Stderr + result.Stdout).Trim()}"
            );
        }
        return result.Stdout;
    }

    /// <summary>Runs a command that changes the databases, if one is given, then reads the engine's
    /// addresses and credentials again, as the image reports them, and keeps them. One at a time, so
    /// what's kept is never older than a change that has finished.</summary>
    /// <param name="command">The command, or null only to read.</param>
    /// <param name="cancellationToken">Stops waiting.</param>
    /// <param name="timeout">How long the command may take; <see cref="CommandTimeout"/> if null.</param>
    /// <param name="undo">A command to run if <paramref name="command"/> fails, before its failure is thrown on.</param>
    private async Task<Credentials> ChangeAsync(string[]? command, CancellationToken cancellationToken, TimeSpan? timeout = null, string[]? undo = null)
    {
        await commands.WaitAsync(cancellationToken).ConfigureAwait(false);
        try
        {
            if (command is not null)
            {
                try
                {
                    await CommandAsync(command, timeout ?? CommandTimeout, cancellationToken).ConfigureAwait(false);
                }
                catch (Exception) when (undo is not null)
                {
#pragma warning disable CA1031 // whatever goes wrong undoing it, it's the command's failure that's thrown
                    try
                    {
                        // Not the caller's token: a create that was cancelled is undone too
                        await CommandAsync(undo, CommandTimeout, CancellationToken.None).ConfigureAwait(false);
                    }
                    catch (Exception)
                    {
                        // Nothing was made, or it can't be dropped: either way the first failure says why
                    }
#pragma warning restore CA1031
                    throw;
                }
            }
            var read = Credentials.Parse(await CommandAsync(["credentials", "--json"], CommandTimeout, cancellationToken).ConfigureAwait(false));
            credentials = read;
            return read;
        }
        finally
        {
            commands.Release();
        }
    }

    /// <summary>The credentials last read: at the start, and whenever the databases were asked for or changed.</summary>
    private Credentials Current() => credentials ?? throw new InvalidOperationException("The container isn't started yet");

    private List<Tm1Database> Databases(Credentials from) =>
        [.. from.Instances.SelectMany(instance => instance.Databases.Select(name => new Tm1Database(this, instance.Name, name)))];

    /// <summary>Reads the version from the first database, logged in as its administrator. Plain HTTP
    /// rather than the client, so a client bug can't break the harness that tests the client.</summary>
    private static async Task<Tm1Version> ReadVersionAsync(List<Tm1Database> found, CancellationToken cancellationToken)
    {
        var first = found.FirstOrDefault() ?? throw new InvalidOperationException("The engine has no database to read its version from");
        using var http = new HttpClient(
            new SocketsHttpHandler
            {
                UseCookies = false,
                AllowAutoRedirect = false,
                ConnectTimeout = RequestTimeout,
            }
        )
        {
            Timeout = RequestTimeout,
        };
        using var request = new HttpRequestMessage(HttpMethod.Get, first.RestUrl + "Configuration/ProductVersion/$value");
        await first.Login().AuthorizeAsync(request, cancellationToken).ConfigureAwait(false);
        try
        {
            using var response = await http.SendAsync(request, cancellationToken).ConfigureAwait(false);
            var body = await response.Content.ReadAsStringAsync(cancellationToken).ConfigureAwait(false);
            if (response.StatusCode != HttpStatusCode.OK)
            {
                throw new InvalidOperationException($"TM1 didn't give its version (HTTP {(int)response.StatusCode}): {body}");
            }
            return Tm1Version.Parse(body);
        }
        catch (HttpRequestException e)
        {
            throw new IOException("Couldn't read the TM1 version from " + first.RestUrl, e);
        }
    }

    private void MountSource()
    {
        switch (Source)
        {
            case Tm1EngineSource.InstallDir dir:
                Binds.Add($"{dir.Dir}:{InstallPath}:ro");
                break;
            case Tm1EngineSource.InstallVolume volume:
                Binds.Add($"{volume.Name}:{InstallPath}");
                break;
            case Tm1EngineSource.Bundle bundle:
                Binds.Add($"{bundle.Dir}:/ibm:ro");
                if (bundle.File is not null)
                {
                    WithEnv("TM1_ENGINE_BUNDLE", bundle.File);
                }
                Binds.Add($"{CacheVolume}:/tm1/cache");
                break;
            case Tm1EngineSource.BundleUrl url:
                WithEnv("TM1_ENGINE_BUNDLE_URL", url.Url.OriginalString);
                if (url.Sha256 is not null)
                {
                    WithEnv("TM1_ENGINE_BUNDLE_SHA256", url.Sha256);
                }
                Binds.Add($"{CacheVolume}:/tm1/cache");
                break;
            // Tm1EngineSource.PrivateImage: TM1 is already in the image
        }
    }

    private static string RequireInstance(string name)
    {
        if (name is null || !InstanceName().IsMatch(name))
        {
            throw new ArgumentException($"A TM1 instance's name is letters, digits, '_' and '-', starting with a letter or digit: {name}", nameof(name));
        }
        return name;
    }

    private static string RequireName(string name, string what)
    {
        if (name is null || !DatabaseName().IsMatch(name))
        {
            throw new ArgumentException(
                $"A TM1 {what}'s name is at least three letters, digits, '_' and '-', starting with a letter or digit: {name}",
                nameof(name)
            );
        }
        return name;
    }

    // The image's own rule: at least three characters, and nothing the commands or a URL would need quoting for
    [GeneratedRegex(@"\A[A-Za-z0-9][A-Za-z0-9_-]{2,}\z")]
    private static partial Regex DatabaseName();

    // An instance's name has no least length: only a database's does
    [GeneratedRegex(@"\A[A-Za-z0-9][A-Za-z0-9_-]*\z")]
    private static partial Regex InstanceName();

    [GeneratedRegex(@"\A[A-Za-z0-9._-]+\z")]
    private static partial Regex UserName();

    /// <summary>The MongoDB a <see cref="Tm1EngineContainer"/> keeps its metadata in: Java's is a plain
    /// <c>GenericContainer</c>, which here is a class of its own.</summary>
    public sealed class DatastoreContainer : GenericContainer<DatastoreContainer>
    {
        internal DatastoreContainer(string image)
            : base(image) { }

        /// <summary>MongoDB's image is built for every platform, so it runs as the machine's own.</summary>
        private protected override string? Platform => null;
    }

    /// <summary>What <c>tm1-engine credentials --json</c> prints.</summary>
    internal sealed record Credentials(string RootClientId, string RootClientSecret, IReadOnlyList<Credentials.Instance> Instances)
    {
        public static Credentials Parse(string json)
        {
            using var document = JsonDocument.Parse(json);
            var root = document.RootElement;
            var rootCredentials = Property(root, "root");
            return new Credentials(
                Text(rootCredentials, "clientId"),
                Text(rootCredentials, "clientSecret"),
                [
                    .. Items(root, "instances")
                        .Select(instance => new Instance(
                            Text(instance, "name"),
                            [.. Items(instance, "applications").Select(application => (Text(application, "clientId"), Text(application, "clientSecret")))],
                            [.. Items(instance, "databases").Select(database => Text(database, "name"))]
                        )),
                ]
            );
        }

        /// <summary>The application to log in to <paramref name="instance"/> through: its first whose secret
        /// the image holds (it lists one whose secret it doesn't with <c>"clientSecret": null</c>), or null.</summary>
        public (string ClientId, string ClientSecret)? Application(string instance)
        {
            foreach (var found in Instances.Where(i => i.Name == instance))
            {
                foreach (var application in found.Applications.Where(a => a.ClientSecret.Length > 0))
                {
                    return application;
                }
            }
            return null;
        }

        private static JsonElement? Property(JsonElement? parent, string name) =>
            parent is { ValueKind: JsonValueKind.Object } p && p.TryGetProperty(name, out var value) ? value : null;

        // As Jackson's path(...).asString(): empty when it's missing
        private static string Text(JsonElement? parent, string name) =>
            Property(parent, name) is { ValueKind: JsonValueKind.String } value ? value.GetString() ?? "" : "";

        private static IEnumerable<JsonElement?> Items(JsonElement? parent, string name) =>
            Property(parent, name) is { ValueKind: JsonValueKind.Array } value ? [.. value.EnumerateArray().Select(item => (JsonElement?)item.Clone())] : [];

        public sealed record Instance(string Name, IReadOnlyList<(string ClientId, string ClientSecret)> Applications, IReadOnlyList<string> Databases);
    }
}
