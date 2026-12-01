# tm1-probe

Asks a running TM1 what its `$metadata` doesn't say, and writes the answers to a file beside
the `$metadata` snapshot, one file per schema version:

```
java/tm1-client/src/model/metadata/tm1-schema-<v>.xml   TM1's $metadata, as captured
java/tm1-client/src/model/metadata/tm1-probe-<v>.json   what the probe found (this tool)
```

A build tool: not published, and nothing at run time depends on it. It's still growing ([#312]).
It finds **undeclared properties**, and **what each type does with each property in a POST and a
PATCH**. `tm1-codegen` adds the undeclared properties to every client's model from it, each tagged as a departure from `$metadata` (`@Tm1Departure` in Java). From the writes, the clients' create and patch types offer only what the probe verified, and their `builder(read)` copies what TM1 applies from a read entity (#311, #338; see below).

[#312]: https://github.com/ajmyers/skipcheck-tm1/issues/312

## Run it

```sh
TM1_HOME_DIR=~/ibm/tm1_64 ./gradlew probeTm1
TM1_ENGINE_BUNDLE_DIR=~/ibm/pa-3.1.13 ./gradlew probeTm1
```

Any TM1 11 server source (`TM1_PRIVATE_IMAGE`, `TM1_HOME_DIR`, `TM1_INSTALL_VOLUME`,
`TM1_BUNDLE_DIR`, `TM1_BUNDLE_URL`) or TM1 v12 engine source (`TM1_ENGINE_PRIVATE_IMAGE`,
`TM1_ENGINE_HOME_DIR`, `TM1_ENGINE_INSTALL_VOLUME`, `TM1_ENGINE_BUNDLE_DIR`,
`TM1_ENGINE_BUNDLE_URL`: see [tm1-testcontainers]) works, but not `TM1_URL`. The probe reads
the server's binary out of the container it starts (`bin64/tm1s.exe` on TM1 11,
`/opt/ibm/tm1-engine/bin/tm1/bin64/tm1s.exe` on TM1 v12), so it needs a container.

| Setting | Default | What it does |
|---|---|---|
| `TM1_PROBE_SERVERS` | `4` | How many identical TM1 containers share the work. One TM1 11.8 answers about 35,000 names a second, however many requests it's sent at once, so more servers are the way to go faster. Each uses about 2.5 cores. On TM1 v12, `$batch` routes through `tm1-gateway.exe` and `batch-handler.exe` (~1,500 names/sec per container under emulation), so separate containers scale across cores. |
| `TM1_PROBE_ONLY` | unset | `writes` probes the writes alone, on one server, with the committed `tm1-probe-<schema>.json`'s undeclared properties, and keeps that file's other findings. `known` skips extracting the binary's ~1M tokens (still hashing the binary) and probes every declared name plus every earlier probe's undeclared names across all verifiable types, followed by all write and collection cases (~1–2 minutes on one server). Unset runs the full binary-token scan. |

It takes about 24 minutes with one server and about a quarter of that with four, plus a minute or
two to start the containers. Then review and commit the file it wrote.

## When to run it

- **For a new TM1 version**, with the `$metadata` snapshot (`MetadataSnapshotUpdateTest`). A new
  schema version writes a new file; diff it against the last version's file to see what changed.
- **When the probe changes.** Run it on the same version: the file shouldn't change unless the
  probe now finds more. A change in the probe's output format bumps `probeVersion`.

## Versions

One file per schema version, as the `$metadata` snapshots are. For a new TM1 version:

1. Capture its `$metadata` (`MetadataSnapshotUpdateTest`) and run `./gradlew probeTm1` against it:
   it writes `tm1-probe-<new schema>.json`.
2. Diff that against the last version's file: undeclared properties added or gone, write outcomes and
   collection behaviours that changed.
3. Commit both. The generators merge all committed `$metadata` snapshots and probe files into `spec/tm1-api.json` (`Offers` and `Undeclared` union across versions; see `#318`). A live drift test comparing a server with the committed probe file, as `MetadataDriftTm1Test` does for `$metadata`, is planned.

## What it does

1. **Candidates.** Every identifier-like name in the server's binary (`bin64/tm1s.exe`, copied out
   of the container): each run of ASCII letters and digits, as single bytes and as UTF-16LE, split
   into camel-case words, keeping every span of words that starts upper case and is 2 to 48
   characters long. The same binary gives the same names on any platform. About 813,000 for
   11.8.035. Add the names earlier probe files found, and every name `$metadata` declares.
2. **Fixtures.** On each server, objects named `SkipcheckProbe…`, so every type has an entity to
   walk through and read: a dimension with a consolidation, attributes, an alias, an alternate
   hierarchy and subsets; a cube with rules and both kinds of view; processes with an ASCII and a
   view data source; a chore with a task; a group, a user, attributes, a sandbox, an annotation, a
   cellset. They're deleted afterwards.

   Then what the walk can't reach through `$metadata`'s navigations: a process paused in a debug
   context, with a breakpoint of each kind (each with its own `ID`: two without one conflict), and
   a cube whose cells drill through to a cube view and to a relational source (never run: that
   needs an ODBC source). TM1 doesn't list a debug context, so the probe starts from it. The
   context holds its process locked until the probe deletes its breakpoints and continues it, once
   the names are probed: closing the session doesn't release it, and a later change of the process
   waits until TM1 restarts. The contexts start only once every server's fixtures are made. One
   that won't end is logged, the report is still written, and its process is left out of the
   cleanup rather than waited on. `TM1_PROBE_ONLY=writes` starts none. Where TM1 refuses one of these, it's logged and its types go unchecked.
3. **Paths.** From the entity sets and singletons, breadth first through the navigation properties
   `$metadata` declares, in name order, a path to each entity type. Through a collection it picks a
   fixture first, then any object but a control object.
4. **The check.** TM1 refuses a `$select` naming a property its type doesn't have (400, code 278,
   `"X" is not a valid property of type "ibm.tm1.api.v1.Process"`), and accepts one it has,
   declared or not. So every candidate goes in a `$select` of its own at each type's path, a
   thousand to a `$batch`. What TM1 accepts that the type doesn't declare is undeclared. A path
   counts only if TM1 accepts a declared name there and refuses one no type has.

   **Subtypes.** The walk follows declared navigation types, so it reaches `ProcessReference` only
   as an `Entry`. A cast (`…/ibm.tm1.api.v1.ProcessReference`) is answered 501, but an entity's
   own path is checked against the entity's type (`Contents('…')/Contents('x.process')` refuses
   `URL` as not a property of `ProcessReference`). So once the walk is done, it goes on from an
   entity of each subtype the fixtures hold (a content of each kind, a breakpoint of each kind, a
   drillthrough of each kind) and the debug context, for the types it didn't find: what it found
   first stays as it was. A subtype's undeclared names are those its base types don't have too.
   TM1 12 (12.6.0) accepts any name at a content's path, so its references aren't checked there,
   and its engine refuses a debug context ("TI debugging is disabled in tm1s.cfg"), so neither are
   its breakpoints' subtypes and variables.

   **In a `$expand`.** A type the walk found no checked path to is then tried in a `$expand` from a
   collection that holds it, where TM1 checks the names too:
   `AuditLogEntries?$top=1&$select=ID&$expand=AuditDetails($select=…)` checks `AuditDetail`, as a
   log entry can't be addressed (`AuditLogEntries(1)` is 501), even with the audit log off. TM1
   answers `Rowsets?$expand=Rows($select=…)` for any name: `RowsetRow`, an open type, is
   unverifiable.
5. **Values.** Each undeclared property is read from an entity, for the kind of JSON value it
   holds. One that's a navigation (TM1 sends its `@odata.navigationLink`), and one it sent
   nothing for, is followed from the entity: a `$select` of a name no type has at its path makes
   TM1 name the type it leads to (`"SkipcheckProbeNoSuchProperty" is not a valid property of type
   "ibm.tm1.api.v1.Dimension"`), even where the navigation holds nothing. If that's an entity
   type, it's a navigation: read once more, for whether it's a collection (`value`) or a single
   entity (or 204, nothing), and `$expand`ed, for whether TM1 sends its value that way. So
   `Hierarchy/ViewPrivateSubsets`, which TM1 accepts in a `$select` without sending a link, is
   found to be a collection of subsets.
6. **Writes**, on the first server, as [`write-cases.json`](src/main/resources/io/skipcheck/tm1/probe/write-cases.json)
   describes them: per case, where to create the type, the least a create needs (`base`), a
   fixture to read every property from (declared and undeclared, selected by name), and values for
   properties none can be made up for. For each case:
   - `postRead`: the fixture's read body POSTed back as a create;
   - `minimal` and `required`: the base alone, then without each of its properties;
   - `post` and `patch`: per property, the base plus that property in a create, and that
     property in a PATCH of a fresh object, each read back;
   - `patchNull`: per property, a PATCH setting it to `null`;
   - `rename`: a PATCH of `Name`.

   The value sent is the case's, else the fixture's where it differs from the default, else one
   made up from the property's type (another enum member, a flipped boolean, a number plus one).
   An undeclared navigation that was followed is written as a declared one is, to the type it
   leads to (see `navigations` below).
   Collection cases create an object with some members, PATCH the collection, and read it back. A
   collection case's `teardown` requests (with `{name}`) run before the create and after the
   delete, whatever happens between, for what the PATCH made beside the object (a group's nested
   user, named by the case, `{p}Member`, so a later run finds it whichever cases ran before). In
   a collection case, `{user}` is the user the probe signs in as (`Users('{user}')`), a member
   every server has, whoever runs it.

With several servers, each one creates the same fixtures and finds its own paths, then takes
every Nth type in name order. Identical servers give identical answers, so the file doesn't
depend on how many there were.

### Nested values

A structured value a type carries (a complex property, `Parameters` or `DataSource`, or a nested navigation in the case's base, an annotation's `ApplicationContext`) is probed field by field: from the base's value (else the fixture's, else the case's `values`), one field of the first member is changed, sent in a create and a PATCH, read back and compared, and recorded by path (`Parameters/Prompt`). A field that's a navigation is bound and nested, and read back expanded. A property whose value carries navigations (a view's axes) is compared by what they point at, as it reads back without them otherwise.

### Coverage

The clients' create and patch types offer only what the probe verifies, or what the overlay's `writes` keeps with why ([`spec/tm1-overlay.json`](../../../spec/tm1-overlay.json)): `tm1-codegen` works that out as the spec's `offers`, and `ProbeCoverageTest` checks the builder manifest against it, re-reading the probe file. For a new TM1 version, a write the cases don't reach yet isn't offered: add a case, or keep it in the overlay with a reason.

### Write cases

A case in [`write-cases.json`](src/main/resources/io/skipcheck/tm1/probe/write-cases.json) names its `type`, where it's made (`collection`), a fixture to read a full set of properties from (`source`, an entity, a list whose first member is read, or an array of fallback paths tried in order until one answers 200), the least a create needs (`base`), and `values` for properties no value can be made up for. The rest is for types that aren't made and found by a name:

| Field | For |
|---|---|
| `named` | `false` when the body carries no `Name` (an edge, a task, an annotation) |
| `key` | key properties, which aren't probed (`["ParentName", "ComponentName"]`) |
| `address` | where a try's object is found, with `{name}` (an edge: `Edges(ParentName='…',ComponentName='{name}')`); else `collection('name')` |
| `assigned` | the key TM1 assigns, read from the create's answer: a task's `Step`, an annotation's or a link's `ID` (a link's is its name and `.extr`) |
| `setup`, `teardown` | requests before each create and after each delete, with `{name}` (an edge's component element) |
| `names` | the names to use in turn, where TM1 takes only some (locales, for translations) |
| `targets` | the case's own binding targets, over the cases' `targets`, keyed by navigation name or target entity type. A target is a path, or `{"from", "key", "path"}` for a key TM1 assigns, found at run time (a session's `ID`; with no `key`, the first member's `@odata.id`, a level's) |
| `skipNavigations` | navigations to record `untested` with a `why` from a schema version onwards (`{"Attachments": {"from": "12.0.0", "why": "..."}}`), where probing the navigation crashes TM1 |
| `secrets` | properties TM1 never reads back, checked by signing in |
| `singleton`, `skip` | one object, patched setting by setting (nested ones by path, `Administration/Language`), read back and set back; `skip` leaves paths alone, such as what the probe's own connection depends on |
| `nest` | per navigation, the case's own nested entity, over the cases' `nest`: a `body`, where `{holder}` is the name of the object it's nested in (an element's edge, whose parent it is), and what goes `with` it in the same body (a new hierarchy's edge, with the elements it joins), and what a PATCH's object `start`s with (a hierarchy's own edge, so the PATCH shows whether it adds or replaces) |
| `patchWith` | what every PATCH of the case carries, under the try's own property, where TM1 refuses a PATCH without it (a chore task's `Parameters`) |
| (cases') `nest` | per entity type, how a nested entity of it is made: a case's id, or a body with `{name}` for a type without a case, or one not found by a name (a member, a task, an edge, a translation) |
| `values` by path | a nested value's field (`"DataSource/asciiDelimiterChar": ";"`), a target for a navigation in it (`"Rows/Subset@odata.bind"`), a nested entity for one (`"Titles/Subset"`), or `{"$member": {…}}` for a field that only changes with others, which replaces the whole member (a data source's `Type`) |
| `numbered` | a key the caller picks as a number (a breakpoint's `ID`): a fresh one each try, and the object found by it |
| `prepare`, `finish` | steps run once before the case and once after, whatever happens: what its objects live in, such as a debug session. A step can `capture` a field of its answer, or of a list's first member (`{"field": "ID", "as": "context"}`, used as `{context}`), and a finishing step can repeat `until` a field has a value (`Status` is `Complete`). A prepare step can be `optional` (clearing a leftover of the probe's own) and name its own `undo` steps, run after only if it succeeded, so nothing the probe didn't make is deleted. A refused prepare step, or a capture that finds nothing (`untested`), ends the case with a `prepare` outcome; a failed finish or undo step (other than a DELETE of something already gone) is logged and recorded as the case's `finish` |
| `freeSource` | the source is the case's own (made by `prepare`): it's deleted before the read is posted back, where TM1 takes one object in a place (a breakpoint per line, variable or lock) |
| `selectType` | the type whose properties are selected, where the one posted reads as another (a document reads as a `DocumentReference`); a property outside it is recorded `unread` |
| `notRequired` | what only the case's own fixture needs, left out of what a create requires (a native view's titles, on a cube with a third dimension) |

## The file

| Key | What it holds |
|---|---|
| `server` | `productVersion` and `schemaVersion` |
| `binary` | the binary's SHA-256, and how many candidates were tried |
| `undeclared` | per entity type, the properties TM1 accepts that `$metadata` doesn't declare, each with the kind of value read (`string`, `number`, `boolean`, `array`, `object`, `null`, `navigation`, or `unread`). `null` says only that the fixture's value was null. A navigation the probe followed also has the entity type it leads to (`type`, a simple name), whether that's a `collection`, and whether TM1 sends its value in a `$expand` (`expand`). Since `probeVersion` 3. |
| `declaredRefused` | per entity type, declared properties TM1 refused: `$metadata` declares more than the server has |
| `unverifiable` | types TM1 doesn't check names for, such as `View` (in any form, casts and `$expand` included), `Annotation` and `RowsetRow`: undeclared properties there are invisible to this probe. Not subtypes: they're under `subtypes` |
| `writes` | per case: `postRead`, `minimal`, `required`, and per property `post`, `patch` and `patchNull`, then `rename`. An outcome is `applied` (read back as sent), `ignored` (2xx, read back as the default), `transformed` (2xx, read back as neither: `UniqueName` follows the name, line ends are normalised), `rejected` (with `status` and TM1's error `code`), `accepted` (2xx, nothing to read back), or `untested` (no value to send). A case's `secrets` (`"Password": ["one", "two"]`) are properties TM1 never reads back: a create with the first and a PATCH to the second are `applied`, `verifiedBy` `signIn`, when the user then signs in with it and not with the other. A `transformed` write is logged with what was sent and what was read back, and a refused one with what was sent and TM1's message, for a person to judge: whether TM1 refused the write or the probe sent a value it shouldn't have. The file keeps outcomes, statuses and codes only |
| `writes` → `navigations` | per case, every navigation of its type (declared, and undeclared ones followed) in a create (`post`) and a PATCH (`patch`), each `bind` (to the fixture `write-cases.json`'s `targets` names for the navigation's type, added to what the case's base binds) and `nested` (an entity made from its type's case, under a fresh name, or the case `nest` names; deleted after). Read back with `GET …/Navigation`: `applied`, `appends`, `replaces`, `ignored`, `transformed`, `mixed`, `rejected`, `unread` (TM1 took it but won't list the navigation), or `untested` (no target or case to send). |
| `collections` | per collection case, what a PATCH of it does: `replaces`, `appends`, `reorders`, `ignored`, `rejected` or `mixed`; `untested` when it names `{user}` and `ActiveUser` gives no name |
| `unreached` | types the probe found no path to: nothing on the server holds them (`GitPlan` without Git). Not subtypes: they're under `subtypes` |
| `subtypes` | every entity type with a base type (`ProcessReference`: `{"base": "Entry", "checked": true}`), and whether its names were checked, at an entity of it. One that wasn't is a subtype TM1 doesn't check (`NativeView`, as `View`), or one nothing on the server holds (`GitPushPlan`). Since `probeVersion` 4 |

Everything is sorted and nothing depends on when or where it ran: probing the same server twice
writes the same file. The writes keep outcomes, statuses and error codes only, never TM1's
messages or the values read, which can hold the names of objects the run made.

## What it can't see

- **Writes of a debug context's breakpoints**, which need a running debug session, and of the encryption providers and Git, which need infrastructure the probe server lacks (a key store, a Git remote).
  or two-part keys): add a case to `write-cases.json`.
- **What depends on other properties**, beyond the fixture each case reads: a process's
  data source fields for another `Type`, say.

- **Properties inside complex values.** `$select=DataSource/x` isn't checked; TM1 answers 200
  for any name.
- **Types TM1 doesn't check** (`unverifiable`), and subtypes not `checked`.
- **Git plans.** `GitPlans` answers only once the server has a Git repository (`GitInit`). TM1
  takes a local bare repository (`file:///…`) as its remote, so no Git server is needed, but
  making one needs the server's file system, which the probe reaches only through REST, and a
  `GitPullPlan` needs a branch pushed first.
- **Names the binary doesn't hold** in a form the tokenizer reads, such as compressed or
  computed ones. Names an earlier probe found are tried again whatever the binary holds.

## Developing it

`./gradlew :tools:tm1-probe:build` runs its unit tests against a fake server (`FakeTm1`); CI runs
them. The run itself is `ProbeRunTm1Test`, which only the `probe` task runs (`TM1_PROBE=true`).
