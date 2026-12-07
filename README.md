# qits-mirror-platform-service

The platform's pull-through caches, and nothing else, deployed as the `qits-platform-mirror`
application.

One deployable Quarkus application over one library repository, `qits-registries-javalib` —
`qits-blobstore` (the content-addressed store) and the `qits-registries-*` jars (the npm, maven
and OCI wire protocols). This repository holds what a library cannot: configuration, a schema,
a seeder, and the explorer — an admin API at `/mirror/api` (two listings, a
drill-down, and one guarded invalidate door) on this service's own host,
`mirror.<env>.<domain>`. That is the same authority dockerd, npm and maven already
dial. The page that draws it is in qits-landing-app; this service serves no UI.

## What it owns

Four repository types, all of them caches:

| Type | Row | Upstream | Served at |
|---|---|---|---|
| `NPM_PROXY` | `npmjs` | `registry.npmjs.org` | `/artifacts/npm/npmjs/…` and `/npm/npmjs/…` |
| `MAVEN_PROXY` | `central` | `repo1.maven.org/maven2` | `/artifacts/maven/central/…` and `/mirror/maven/central/…` |
| `GO_PROXY` | `golang` | `proxy.golang.org`, checksum database `sum.golang.org` | `/artifacts/go/golang/…` and `/mirror/go/golang/…` |
| `OCI_MIRROR` | `hub`, `quay`, `redhat` | one `oci_mirror_upstream` row each | `/v2/<slug>/…` |

**Why the npm and maven caches answer on two paths.** `/artifacts/*` is what the
`qits-registries` jars mount, and what a CI step on `qits-net` dials directly, in-network
(`http://dev-qits-platform-mirror:8080/artifacts/npm/npmjs/`). Through the public edge it
is reachable too, on this service's own hostname: since qits-528 ("hostnames alone pick
the application") the edge sends every path on `mirror.<env>.<domain>` to this
application, so `https://mirror.qits.<domain>/artifacts/npm/npmjs/left-pad` and
`/npm/npmjs/left-pad` both answer 200 (verified live, 2026-11-03). The older claim here —
that the edge routed `/artifacts` to `qits-artifacts` on every vhost, so the `/artifacts`
path 404'd through the edge — is history. The maven cache's second mount stays under
this application's own `/mirror` segment (`qits.registries.maven.mirror-mount`). The npm
cache's second mount sits at the **root** of this service's own hostname instead —
`qits.registries.npm.mirror-mount=/npm` in `application.properties` — and stays the
documented public path: every CI recipe dials it (qits-ci's `release-archetypes/*.yml`,
`QITS_NPM_PROXY_URL`). The library backing both mounts (`NpmRoutes.mirrorMount`) takes
only ONE extra mount, never a list, so `/npm` **replaces** rather than adds to whatever
else is configured there. Every path serves the same rows with the same handlers; the
two `/artifacts/*` roots are not going away.

npm has one wrinkle maven does not: a packument names its tarballs by **absolute** URL.
The `qits-registries-npm` jar builds `dist.tarball` from the request, never from
configuration — the scheme and host from `X-Forwarded-Proto` / `X-Forwarded-Host` (the
edge sets both, keeping the authority the client dialled), or the authority this process
was dialled on when there is no forwarding hop — plus the path the packument was asked
on. So a document fetched at `https://mirror.qits.wohlben.eu/npm/npmjs/<pkg>`
names `https://mirror.qits.wohlben.eu/npm/npmjs/<pkg>/-/<pkg>-<v>.tgz`, and one
fetched in-network at `/artifacts/npm/npmjs/` names exactly what it always did.

The registry a client outside the swarm sets is therefore

    https://mirror.<env>.<domain>/npm/npmjs/

and the vhost is gated, so npm needs a credential for it. npm sends `_authToken` as
`Authorization: Bearer <token>`, and the edge accepts as a bearer either a platform JWT
(audience `qits-platform`) or an opaque `qits_tok_…` token; `_auth` (base64 of
`<id>:<secret>`) goes as `Authorization: Basic`, which the edge validates as an idp
client id and secret. A remote CI runner uses the `qits_tok_` token it was issued. A
person has no long-lived token of their own: a platform JWT works as `_authToken` until
it expires, and an idp client id and secret is the long-lived choice.

    registry=https://mirror.qits.wohlben.eu/npm/npmjs/
    //mirror.qits.wohlben.eu/npm/npmjs/:_authToken=<qits_tok_… or a platform JWT>
    # or, with a client id and secret instead:
    # //mirror.qits.wohlben.eu/npm/npmjs/:_auth=<base64 of id:secret>

Hosted publishing is not its job. The `qits-registries` modules carry both sides of
each format because the two share a table and a set of routes, so the hosted
profiles arrive on the classpath whether this service wants them or not —
`quarkus.arc.exclude-types` removes them from bean discovery. The result is that
the registered types and the keys `ck_artifact_repository_type` allows are the
same four, and a request to create anything else is a 400 that names what does
exist.

## The Go module proxy

The `golang` row (qits-3107) is a pull-through cache of `proxy.golang.org`, built on
`qits-registries-go`. A Go client sets

    GOPROXY=<qits-artifacts>/artifacts/go/<hosted>,https://mirror.<env>.<domain>/mirror/go/golang,off

Internal modules come first from qits-artifacts; everything else falls through to this cache.
Upstream's `404`/`410` pass through, so `off` ends the list honestly. A version's `.info`, `.mod`
and `.zip` are cached for good; `@v/list` and `@latest` are cached for 30 minutes
(`qits.artifacts.go.proxy.document-ttl`) and served stale through an outage.

**The checksum database is passed through.** `/mirror/go/golang/sumdb/sum.golang.org/…` goes to
`https://sum.golang.org` unchanged and is not cached, so `GOSUMDB` keeps its default and the go
command still checks every module against the public database. It reaches it through this cache,
which is what lets a build without internet access verify modules.

**Platform modules are never asked of proxy.golang.org.** `qits.artifacts.go.internal-module-prefix`
is `qits.${QITS_DOMAIN}`, the platform's module prefix, derived from the domain the platform was
bootstrapped with and never written out. A request under it is a `404` here, without a call
upstream, so a private module path does not leak to a public proxy. Clients still need
`GONOSUMDB` (or `GOPRIVATE`) for that prefix, because the public checksum database cannot know
our modules.

The `go_module_version` table is the hosted side's publish lock. Nothing writes it here, but the
entity is mapped on this persistence unit, so V5 creates it.

## The explorer

What a cache holds is decided by what somebody pulled, and what it drops is decided by
a window and a clock. So the surface that shows it is **read-only but for one route**:
no create, no publish, and no "clear the cache" — a page that decided what to keep
would be a second eviction policy with no record of why it ran.

The exception is the **invalidate door**, and it is a repair rather than a policy.
On 2026-09-05 a cached `quarkus-proxy-registry-3.34.6.pom` answered `500` to every
request for four days — the bytes were fine and upstream was fine, the row had gone
bad — and nothing on this service could clear it: the `maven-proxy` window is `P90D`,
the entry was cached on 2026-09-01, and the sweep is a clock and not a hand. Meanwhile
it blocked release gates across the platform. **A cache with no way to drop one entry
is a cache whose faults are permanent.** The door takes one entry by its exact path,
refuses anything that is not a pull-through, touches no blob, and what it removes comes
back on the very next request — which is the whole difference from a collection.

| Path | Answers |
|---|---|
| `GET /mirror/api/repositories` | `{"repositories":[{name, type, upstream, createdAt, evictionWindow}]}` — every cache root, what it fronts, and how long an entry may sit unused before the next sweep evicts it |
| `GET /mirror/api/upstreams` | `{"upstreams":[{host, namespace, cachedImages, createdAt}]}` — every mirrored registry |
| `GET /mirror/api/repositories/{repository}/packages` | what one root holds, folded into coordinates |
| `DELETE /mirror/api/repositories/{repository}/entries?path=…` | evicts one cached entry; `{repository, path, kind, rowsRemoved}`. **The only guarded route here** — `qits:admin` or `qits:system` (`qits:admin-agent`, an ADMIN workspace's own agent, is admitted wherever `qits:admin` is — qits-628 follow-up; `qits:desk`, the delivery desk's token role, is admitted wherever `qits:admin-agent` is — qits-1596 follow-up; `qits:desk-admin`, the desk's admin grant, is likewise admitted wherever `qits:admin-agent` is — qits-1621). `404` if nothing was cached there, `409` if the root is not a maven pull-through |

`name` and `type` on a repository and `host` on an upstream are the fields the client
is **promised**; it draws everything else as a dynamic column typed by what the value
turns out to be. So a field added on this side appears in the UI with no client
release — and a field that would be a guess must not be added at all, because a
plausible wrong number in a table is worse than a missing one.

`evictionWindow` is the type's `qits.mirror.eviction.window.<wire name>` as ISO-8601
(`P30D`, `P90D` — whole days spelled as days), and `null` when the sweep is switched
off or the type has no window. It is the window rule only: a mirrored OCI tag is also
kept or condemned by the image pins the sweep is handed, which the listing cannot know.

**A failed read is a 5xx, never an empty answer.** This is the service where the cost
of the opposite is highest: a wrong "there is no such thing" is cached by every docker,
npm and maven client that asked. Nothing in `MirrorExplorer` or the two resources
catches a database error, so an unreadable store reaches the caller as a 500; `DbRetry`
wraps both reads, which is what covers a connection that dies mid-flight after the pool
has already handed it over. `MirrorApiTest` asserts both halves.

## Schema

`V1__mirror_baseline.sql` is a fresh baseline on this service's own PostgreSQL
database, not a replay of `qits-artifacts`' thirteen migrations. It creates every
table the library entities map — the blob core plus the three formats — with
`qits-artifacts`' column names and constraints verbatim, and prefills the three
OCI mirror namespaces with the upstream each fronts. The two npm/maven cache roots
come from `MirrorRepositorySeeder` at boot instead: a migration prefills static
platform knowledge, and a seeded repository name is not that. `V5__go_proxy.sql` adds the
`GO_PROXY` type and the Go tables; the `golang` root comes from the seeder too.

`V2__blob_tables.sql` adds the blob store's three tables — `blob`, `blob_content`
and `blob_chunk` — on the same database. It is a **verbatim copy** of
`qits-blobstore`'s `src/main/resources/db/blobstore-tables.sql`, because a library
owns no schema and ships no Flyway migrations: the canonical text lives there and
each consumer copies it into its own lineage, which keeps a later drift readable as
a diff. `qits.artifacts.blobs-datasource=mirror` is what points the store at them.

**Blob bytes are rows now, and the service is stateless.** There is no blob
directory and no volume: a tarball and the row that names it commit or fail
together, so neither can outlive the other. A restart loses only fetches in flight.

## Clearing the cache

Every byte of cache can be fetched again, so emptying the cache tables is safe, even
while the service runs. A fetch in flight may fail once. Not everything in this
database is cache, though. On 2026-11-28 a truncate that also took `blob_segment`
stopped every store for ninety minutes (qits-2788). That table is gone since V4
(qits-2791): the blob store's open segment is the highest `blob_chunk_N` partition,
and a truncate empties partitions without removing any, so nothing in the blob store
is configuration any more.

**Safe to truncate (cache):**
- the blob store: `blob`, `blob_content` and `blob_chunk` (which empties every `blob_chunk_N` partition);
- npm: `npm_version`, `npm_dist_tag`, `npm_proxy_packument` and `npm_version_tombstone`;
- maven: `maven_artifact` and `maven_proxy_metadata`;
- go: `go_module_file`, `go_module_version` and `go_proxy_document`;
- OCI: `oci_manifest`, `oci_tag` and `oci_mirror_tag_check`;
- `artifact_record` and `artifact_metadata`, which this service never writes.

**Never truncate (configuration):**
- `artifact_repository`: the cache roots, which every cache row references;
- `oci_mirror_upstream`: the registry each OCI namespace fronts;
- `flyway_schema_history`.

The whole cache, in one statement, as the owner role on `qits_mirror`:

```sql
truncate blob, blob_content, blob_chunk,
         npm_version, npm_dist_tag, npm_proxy_packument, npm_version_tombstone,
         maven_artifact, maven_proxy_metadata,
         go_module_file, go_module_version, go_proxy_document,
         oci_manifest, oci_tag, oci_mirror_tag_check,
         artifact_record, artifact_metadata;
```

It has **no `cascade`**, on purpose. Every table that references one of these is in
the list, so the statement succeeds. A table added later that references a cache
table makes it fail loudly, instead of quietly taking configuration with it. The
partitions stay, empty, and compaction drops the closed ones on its next run. Never drop
a `blob_chunk_N` partition by hand: the highest one is the open segment.
`ClearCacheSqlTest` runs exactly this statement against the migrated schema and
then stores a blob. Keep the two in step.

To drop one cached maven entry, use the explorer's eviction door above
(`DELETE /mirror/api/repositories/{repository}/entries?path=…`), not SQL.

## Eviction

What keeps a cache from growing forever. Every byte here came from upstream and can
be fetched again, so the only question worth asking of an entry is whether anything
still uses it: **an identity unaccessed for longer than its type's window is
evicted**, and its blobs are reclaimed once no surviving row of any type names them.
Creation counts as the first access, so nothing is eligible before the window has
passed since it was cached.

There is no button and no schedule. The policy is configuration, and the only trigger
is qits-orchestrator calling `POST /mirror/api/gc/sweep` (`qits:system`) with the image
pins it read from qits-maintenance in the body — `{"pins":{"images":[{"name":"node",
"version":"24-alpine"},…]},"dryRun":false}`. The answer is the run's counts. Pins absent
(the orchestrator's read failed) keep the window rule for tags; an empty `images` list,
or a malformed body, is a 400 and nothing runs; a second call while a run is in flight
is a 409.

| Key | Ships as |
|---|---|
| `qits.mirror.eviction.enabled` | `true` |
| `qits.mirror.eviction.dry-run` | `false` — plan and report, delete nothing |
| `qits.mirror.eviction.window.npm-proxy` | `P30D` |
| `qits.mirror.eviction.window.maven-proxy` | `P90D` |
| `qits.mirror.eviction.window.go-proxy` | `P90D` |
| `qits.mirror.eviction.window.oci-mirror` | `P30D` |
| `qits.mirror.eviction.oci-mirror.config-pins` | `hub/nicolargo/glances:4.5.6-full,moby/buildkit:v0.33.0` — images pinned in service config that no maintenance scan sees |

maven's window is longer because a library is resolved when something builds
*against* it, and that cadence is not a month. A type with no window here does not
fall back to a number: it fails its own line in the run, because guessing a window is
guessing what may be deleted.

What each type counts as an identity, and how it goes:

- **npm** — a cached version (`<package>@<version>`) and a cached packument
  (`<package> (packument)`). A packument's age is `max(fetched_at, the newest access
  among that package's versions)`, so the document of a package something is still
  installing is never evicted out from under it. Eviction writes **no tombstone**:
  the version is upstream's, and re-fetching it is the point.
- **maven** — a cached file, by path, and a cached `maven-metadata.xml`
  (`<path> (metadata)`), whose age folds in the files under its directory. The unit
  is a file rather than a coordinate: a cache repairs itself on the next request, so
  there is no half-version to prevent.
- **Go** — a cached file (`<module>@<version>.<kind>`, kind `info`, `mod` or `zip`) and a cached
  document (`<module> (list)`, `<module> (latest)`). A document's age folds in the newest access
  among that module's files, maven's rule. A file is the unit, not a version: the go command reads
  the `.mod` of every version in the graph but the `.zip` only of what it builds.
- **OCI** — a cached tag, and a manifest no tag names. Both, because upstream drift
  leaves both behind: a tag moves, and the manifest it used to name becomes a row
  nobody can reach. **Such a superseded manifest — one outside the closure of every
  manifest a tag names now — is condemned on the next run whatever its age**, and a
  superseded index takes its unreachable children with it; waiting out the window
  parked a gigabyte per move of a tag like `jdk-25` for a month. It is the one
  verdict that outranks the window, and the grace window and the blob sweep below
  still apply to it, so layers it shares with the new manifest stay. A child of a
  still-tagged index is reachable and keeps the window: it may age out on its own,
  and its bytes survive as long as the index needs them, because the index's
  closure still names them.
  **When the sweep carries image pins, the mirror keeps only what is pinned**
  (qits-2253): a tag some pin names is kept whatever its age, and a tag no pin names
  is condemned whatever its age (`unpinned: no image pin names this tag`). A pin
  names a tag the way a pull resolves it — a first segment naming a mirror namespace
  (`hub/library/postgres`, `quay/quarkus/x`) is that namespace, anything else is a Hub
  image (`moby/buildkit`), and a single segment is Hub's `library/` (`node`). Without
  pins, tags keep the window.

Two mechanisms sit under all four. **The grace window** (`qits.artifacts.gc.blob-grace-period`,
seven days, read off `blob.stored_at`) gates identity rows and not only blob
deletions: deleting a row while its blob is inside the window would leave the blob
row-less, and row-less is untouchable by construction, so such an identity is
withheld whole and re-planned next run. **The blob sweep** is the one thing that
frees storage, and it carries no policy: a blob dies only when no type reaches it
any more, checked again against a census taken after the row deletions and once
more inside the store's per-blob advisory lock.

Every run leaves one log line with the counts per type and for the blob loop; a type
whose condemned include superseded or unpinned identities says how many, and whose
kept include pinned ones says that too, as in
`OCI_MIRROR=3 condemned (1 superseded, 2 unpinned)/3 deleted/12 kept (7 pinned)`.

## Build

    ./mvnw -B -o clean verify -Dquarkus.http.test-port=0

The build needs no node and no submodule.

The suite runs against a real PostgreSQL — zonky binaries spawned as a child
process, never a container — so the baseline is exercised against the database it
ships on. All three upstreams are in-process stubs; the suite has no network, and
its default for every upstream key is a closed port so a test that has not opted
into a stub cannot reach the internet by accident.

**The suite does not use forward-auth (epic qits-543, qits-1366).** The one guarded route,
the invalidate door (`DELETE /mirror/api/repositories/{repository}/entries`), is tested with
`@TestSecurity` naming the caller and the role it means (`MirrorEvictionGuardTest`,
`MavenCacheEvictionTest`), or with a real bearer (`MachinePlatformAudienceTest`). The test
config blanks qits-auth-core's `%test` dev user and renames the forward headers
(`%test.qits.auth.forward.*` in `src/test/resources/application.properties`, which go with
qits-1338), so a header-less request is anonymous and a stray `X-Qits-User` authenticates
nothing. **In dev mode the door needs a bearer**: the `%dev` dev user goes with qits-1338,
and the gate keeps the OIDC tenant off in `quarkus:dev`, so the DELETE answers 401 there
until the tenant is pointed at an idp (`qits.auth.machine.required=true`); call it with a
token, e.g. `curl -X DELETE -H "Authorization: Bearer $(qits-token qits-platform)" ...`. The
wire protocols and the listings stay anonymous either way.

Needs `eu.wohlben.qits:qits-blobstore` and `qits-registries-{common,npm,maven,oci,go}`
installed locally (`./mvnw install` in `components/qits-registries/qits-registries-javalib`,
which builds them all) or released to the platform's Maven repository, which the
`qits-maven` repository in `pom.xml` names.
Both are pinned to `1.0.0-pgblobs-SNAPSHOT` while the PostgreSQL blob store is on
its branch, so a build here needs those branches installed until they release.
`qits-db-core` and `qits-arch-rules` come from that repository too, at released
versions — the datasource resilience baseline and the test that enforces it.
`qits-userflows` joins them in **test scope** for the catalogue below.

### The userflow catalogue

`src/test/java/eu/wohlben/qits/mirror/stories/` is **thirteen user stories over seven
classes**, all against one launched artifact (one `StoryProfile`, so one mirror and one
cache) with a recording stand-in where each of the three registries this service caches
really is. Each story emits its steps, its notes and an **observed** network diagram
under `target/userstories/`.

Everything here is arranged around **one negative**. A cache's central claim is not
about a response, it is about a request that was never made — so the warm story on each
plane ends in `assertNoEdgesTo(<the registry>)`, taken against a stand-in that is up and
recording throughout. A hit that quietly dialled upstream would pass every other test in
this repository and cost money on every CI run.

| category     | stories | what it settles |
| ------------ | ------- | ---------------- |
| `caching`    | 2 | the npm cold miss (counted on the *upstream's* end) and then the warm read that reaches nobody |
| `npm`        | 2 | the same pair driven by the **real npm CLI** — which follows the rewritten `dist.tarball` and verifies upstream's `integrity` end to end |
| `maven`      | 2 | the JVM plane: cached vs derived checksums, five reads for four fetches, then a resolve that never leaves the process |
| `oci`        | 2 | the container plane: manifest byte-for-byte with its digest, blobs verified as they stream, then a pull that reaches no registry |
| `outage`     | 2 | the registry goes **dark** mid-story: what is cached keeps installing, what was never cached is a 502, and past the TTL the stale document is served |
| `refusals`   | 2 | a no is passed through and **remembered nowhere**, and an upstream that cannot answer is a 502 and never a 404 |
| `operations` | 1 | the explorer's read-only inventory — and that reading it dials **none** of the three registries |

Five things they prove that no `@QuarkusTest` here can: that the cache roots exist
because the process *booted* (`MirrorStartupSeed` runs in `NORMAL` and never under
`TEST`), that the shipped `${QITS_RESOURCE_DB_*}` datasource expression really resolves
the platform's generic resource contract, that the absolute `dist.tarball` url built
from the request is right (npm follows it), that a real gzipped archive survives the
round trip, and that `/mirror/api`, `/artifacts/npm|maven`, `/v2` and health coexist on
one port.

Two mechanisms are worth knowing before editing a story:

- **`stories/support/RecordingUpstream`** is the far side, and it replaced
  `qits-service-mock`. A `MockService` serializes every body as JSON, can only be armed
  from the instance that started it, cannot decline to answer, and does not record the
  status it gave — which rules out a real tarball, a jar, an OCI layer, and the outage
  story's mid-story blackout. `qits-service-mock` is no longer a dependency here; it
  remains the right tool for standing in for another JSON API.
- **`stories/support/AccessLogTap`** is the incoming tap for the npm CLI stories, and it
  is **armed**. npm talks to the launched process over a socket this JVM never touches,
  so its traffic exists only in the server's access log — but every RestAssured story's
  traffic is in that log too, so an always-on source would draw each of those edges
  twice. Exactly one class arms it.

Three classes pin `@TestMethodOrder`, and in each it is load-bearing rather than tidy:
"warm" is a state the cold story creates, and a cumulative upstream recording is
attributed by a cursor, so the cold story's fetches belong on the cold story's diagram
and the warm story's empty slice is what the negative reads.

**`skipITs` is true and stays true.** The second step of the release-request phase of
`.config/qits/release.yml` names every story class — `-DskipITs=false "-Dit.test=…"`,
and publishes `target/userstories/` as the docs bundle
`@userflows/qits-platform-mirror`. It gates like every other step — a run carries one
verdict, not one per step — and it runs once per release-request fold rather than per
commit. Default-on would make a plain `verify` spawn a second postgres for what CI
runs anyway. `-Dnative` flips the property, so a native build runs the catalogue
against the binary.

`qits-db-core` carries both halves of the platform's datasource resilience, and this
repository now uses both. `PatientPgDriver` is configuration rather than code — the
datasource block names it as a string — and covers a connection that was dead before a
request began. `DbRetry` covers one that dies mid-flight, and it has exactly one call
site here: the explorer's two reads, which a caller is waiting on. Nothing else needs
it. A pull writes through `qits-registries`, so a write seam a cutover can reach is in
those libraries; what is written here is the boot seeder (a failed boot is a restart)
and the eviction sweep (a housekeeping run qits-orchestrator calls and retries on its
next tick), and neither has a person waiting.

This module compiles to a GraalVM native image, which is what a deployment runs:

```
sdk env && ./mvnw -B verify -Dnative
```

`.sdkmanrc` names `25.0.2-graalce`, so this needs no container. `-Dnative` is a
profile trigger and nothing else — without the `native` profile in `pom.xml` it
would build a jar and report success — and without a GraalVM on the path Quarkus
falls back to a 1.8 GB Mandrel image over docker, green either way. Recognise the
fallback by the image pull.

## Deployment

**How it ships.** A release builds `docker/Dockerfile` — a Mandrel builder stage that
native-compiles this module, a `ubi-minimal` runtime stage that carries only the binary — and pushes
it as `qits/qits-platform-mirror:<version>` (`.config/qits/ci-event-release.yml`). **Nothing builds
a push any more**: per-push CI is retired platform-wide, and the other pipeline, the
release-request phase of `.config/qits/release.yml` (composed from its archetype), runs
the same build — minus the push — against a release request's fold, `release/<id>`, as
the build half of the QA run, whose every step gates. Both builds run through the
PLATFORM BUILDER (`build: true` + buildctl — the wrapper's qits-buildkit-plan.md) with
`--opt build-arg:QITS_MAVEN_REPOSITORY_URL=https://registry.qits.$QITS_DOMAIN/artifacts/maven/maven`,
because `qits-blobstore` and the three `qits-registries` jars exist only in the platform's own Maven
repository; the registry is a public host, reachable from a RUN step like any other address, but it
answers 401 without the commissioned client the recipe also passes. The old `--network host`
doctrine retired with the host-daemon build.

`.config/qits/deployments.yml` is the
deploy answer:
**a platform service** (one cache warmed by every environment, not a copy per tier) with
`resources: postgresql:db:qits_platform_mirror, idp:client` and the health gate at
`/mirror/q/health/ready`. The one thing that
grammar cannot say — the loopback host port `127.0.0.1:8082:8080` its non-qits-net clients need — is
a run-arg, written by the bootstrap CLI. **There is no blobs volume any more**: the container is
stateless except for its database, so a deployment still mounting one is carrying dead bytes. Every
registry address the build reads is `qits-artifacts`', never this deployment's: a mirror must not
build through itself.

The database arrives through the platform's generic resource contract —
`QITS_RESOURCE_DB_URL` / `_USERNAME` / `_PASSWORD`. None of them has a default:
an unset variable kills the process at Flyway's `migrate-at-start` naming the
missing variable, rather than opening some fallback store nobody meant.

`idp:client` is this application's own qits-idp service client, injected as
`QITS_RESOURCE_IDP_URL` / `_CLIENT_ID` / `_CLIENT_SECRET`. The named oidc client
`quarkus.oidc-client.qits` mints a bearer from it, which qits-telemetry-core attaches to every OTLP
export: telemetry reaches qits-observability at its edge host, and the edge refuses an anonymous
POST (epic qits-428). The client is independent of `qits.auth.machine.required` — that gate is about
the tokens others present here — and is off under `%dev` and `%test`.

Readiness is at `/mirror/q/health/ready`.

**The protocol routes do not follow that segment, and cannot.** Their prefixes are
literals in the `qits-registries` jars, so this service answers npm and maven on
the same `/artifacts/*` paths `qits-artifacts` does, and OCI at the host root like
every registry. maven is *also* mounted under `/mirror`, and npm at the root, `/npm`
(see "Why the npm and maven caches answer on two paths" above) — not to dodge a
collision on this service's own host, since qits-528 ("hostnames alone pick the
application") means `/artifacts/*` already reaches this service there too, but because
`/npm/npmjs/` is the path every CI recipe and client config names. Splitting the client
configuration (npm scoped registries, dockerd `registry-mirrors`, the maven repositories
list) is still the cutover phase's job.

**A redeploy lets the old task finish what it is sending (qits-1170).** The update is start-first:
the successor passes its readiness probe, and only then does swarm send the predecessor SIGTERM and
take it out of the load balancer, so nothing new reaches it. What it is already streaming — a 201 MB
jar, an OCI layer — is allowed up to `quarkus.shutdown.timeout=570s` to finish, inside the
`stop_grace_period: 10m` that `.config/qits/deployments.yml` hands the deployer for
`--stop-grace-period`. Keep the two in step: a timeout at or over the grace is SIGKILL
mid-transfer, which is what 25s inside a fixed 30s used to be for every download longer than that.
After the drain the process lingers `qits.mirror.shutdown.linger=10s` before exiting, because a
response Quarkus calls complete may still sit in the kernel's send buffer, and exiting at once lets
swarm tear down the network namespace under it — a 201 MB jar lost its last 639 KB that way — so
the budget is 570s + 10s, still under the 10m grace.

## Direct ingress (qits-3259 pilot)

qits-mirror is the first service that peers reach without the private edge: the WireGuard gateway
routes `10.231.0.0/20`, and qits-dns answers `mirror.qits.<domain>` with this service's VIP. So the
service does itself what the edge did for it, with `qits-ingress-core` (qits-3260).

**Two switches, one per release.**

| `deployments.yml` | What happens |
| --- | --- |
| no `tls` key | As behind the edge: plain HTTP on 8080, no gate. The edge does TLS, credentials, the docker realm and CORS. |
| `tls: wildcard` | The deployer hands over the platform certificate and sets `QITS_TLS_CERT_FILE`, `QITS_TLS_KEY_FILE` and `QITS_SERVED_HOSTS`. qits-ingress-core's `DirectIngress` then turns on, at run time: TLS on 443 (a renewal redeploys the service: `certificate_reload: restart`, since a swarm secret never changes in a running task), the gate on 443 and 8080, the docker `/token` realm, CORS for pages under the domain, 421 for a TLS request to a name not in `QITS_SERVED_HOSTS`, and a 5 s shutdown delay. The edge still owns the name and still proxies to 8080 with a bearer, which the gate accepts. |
| `tls: wildcard` and `ingress: direct` | The cutover: qits-dns points the name at the service. Nothing changes inside the service. |

**What the gate accepts** (the same as the edge): `Bearer <JWT>` with audience `qits-platform`,
`Bearer qits_tok_…` or `Basic <any>:qits_tok_…` (introspected at idp with this service's own idp
client), `Basic oauth2:<JWT>`, and `Basic <client id>:<secret>` (spent at idp as a
`client_credentials` grant). Without a credential only `/mirror/q/health/*` answers, which is what
the deployer's probe on `localhost:8080` needs. A refusal is 401 with
`WWW-Authenticate: Bearer realm="https://mirror.qits.<domain>/token",service="mirror.qits.<domain>"`
and then `Basic`. If idp cannot be reached, the answer is 503, not 401.

**Settings that turn parts off without a release** (`qits deployments settings set`, applied on the
next deploy): `QITS_INGRESS_TLS_ENABLED=false` turns off everything above even with the certificate
handed over; `QITS_INGRESS_AUTH_ENABLED=false` turns off the gate and the realm with it;
`QITS_INGRESS_CORS_ENABLED=false` and `QITS_INGRESS_DOCKER_REALM=false` turn off one part each.

**This service declares one part itself:** `qits.ingress.docker-realm=true` in
`application.properties`. The realm acts only while the gate is on, so behind the edge it does
nothing. All other switches come from the library at run time; one image, the native one included,
serves both modes.

**What the native image resolves.** A native image reads `application.properties` at ordinal 0
("Runtime Values"), the JVM build at 250. So a line here for one of the library's keys
(`quarkus.http.ssl-port`, `quarkus.http.tls-configuration-name`, `qits.ingress.auth.enabled`,
`cors.enabled`, `hosts`, `shutdown.delay`) can hold in every test and still not ship.
`NativeConfigResolutionTest` resolves this service's configuration the way the native image does,
with the deployer's variables, and fails on such a line.

**Every caller is proven through the gate**, on 8080 and on 443 (`IngressCallersTest`), each in the
credential form its code sends, and each read ends in real bytes from a wire route:

| Caller | Credential | What the test reads |
| --- | --- | --- |
| A CI run (Maven, npm, Go) | `Basic <subject>:qits_tok_…` and `Bearer qits_tok_…` (introspected) | a pom, a packument, a Go version list |
| A CI run (buildkit `FROM mirror.qits…`) | docker login `token:qits_tok_…` at `/token`, then the issued bearer | `/v2/` |
| An image build (`go mod download`, Maven stage) | `Basic <client id>:<secret>` (spent at idp) | a Go version list, a pom |
| qits-maintenance | `qits:system` JWT | `/artifacts/maven/central/…/maven-metadata.xml`, a packument |
| qits-orchestrator (`mirror.sweep`) | `qits:system` JWT | `POST /mirror/api/gc/sweep`; a person's JWT gets 403 from the service |
| The landing app | a person's JWT from the landing origin | `/mirror/api/repositories`, `/mirror/api/upstreams`, with CORS |
| The deployer's probe | none | `/mirror/q/health/ready`; every other path is 401 |

The platform host's dockerd (`registry-mirrors`) sends no credential, gets 401 and falls back to
Docker Hub, as it has since `tls: wildcard` went live (2026.1207.110029).

**Port 443 as uid 1001.** Docker sets `net.ipv4.ip_unprivileged_port_start=0` in every container
with its own network namespace (Docker 20.10 and later; swarm tasks included), so the image needs no
capability. Measured on docker 29.7.2: uid 1001 binds 443 in a plain container.

## Not here yet

The admin API was the open phase-2 work package in `byte-plane-split-plan.md`; it is
above. The explorer UI is in qits-landing-app.

**The invalidate door evicts maven-proxy entries only, and that is deliberate rather
than half-done.** npm and OCI are caches too and will want the same repair, but an npm
entry is a package *and* a version and an OCI entry is an image *and* either a tag or a
digest — neither is a `path`, so each needs a parameter of its own and a test that
proves the eviction reached the right one of two tables. Guessing those spellings before
anything needs them would be worse than the `409` the door answers today, which names
the type instead of pretending the entry is missing.

**The read path does not yet heal itself**, and that half does not live here: the
maven wire is `qits-registries-javalib`'s (`MavenRoutes`, `MavenUpstream`,
`MavenRegistryService`), consumed as a pinned jar. A cached entry whose serving fails on
a storage-side fault should evict itself and refetch inside the request rather than
waiting for a hand on this door — together with an upsert in `recordProxiedArtifact`,
whose check-then-insert is the race that produced the 2026-09-05 fault in the first
place. Both are that repository's to make, and arrive here as a
`qits.registries.version` bump.

What is still ahead is not this service's to do alone: the **cutover**, which splits
the client configuration (npm scoped registries, dockerd `registry-mirrors`, the maven
repositories list) so third-party traffic arrives here rather than at `qits-artifacts`.
