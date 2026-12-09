package eu.wohlben.qits.mirror.contracts;

import eu.wohlben.qits.artifacts.control.NpmPackageName;
import eu.wohlben.qits.artifacts.control.OciMirrorUpstreams;
import eu.wohlben.qits.artifacts.dto.MirrorUpstreamSummary;
import eu.wohlben.qits.artifacts.entity.MavenArtifact;
import eu.wohlben.qits.artifacts.entity.NpmDistTag;
import eu.wohlben.qits.artifacts.entity.NpmVersion;
import eu.wohlben.qits.artifacts.entity.OciManifest;
import eu.wohlben.qits.artifacts.entity.OciTag;
import eu.wohlben.qits.blobstore.control.BlobStore;
import eu.wohlben.qits.maven.ContractMavenUpstream;
import eu.wohlben.qits.maven.MavenUpstream;
import eu.wohlben.qits.mirror.MirrorRepositorySeeder;
import eu.wohlben.qits.npm.ContractNpmUpstream;
import eu.wohlben.qits.npm.NpmUpstream;
import io.quarkus.arc.Arc;
import io.quarkus.arc.ManagedContext;
import io.agroal.api.AgroalDataSource;
import io.quarkus.agroal.DataSource;
import io.quarkus.narayana.jta.QuarkusTransaction;
import io.quarkus.test.common.http.TestHTTPResourceManager;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.time.Instant;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.function.Supplier;

/**
 * <b>qits-mirror's provider states</b> (ticket qits-1149): each sets up the store one consumer
 * situation needs and hands back its parameters.
 *
 * <p>Two callers. {@link GoldenMasterRecordingTest} runs a state before it records each operation
 * that names it, and {@link ConsumerPactVerificationTest}'s {@code @State} methods delegate here.
 *
 * <p><b>A state can run twice.</b> Each one ensures the default cache roots (idempotent) and
 * replaces the rows it owns before writing them, so applying it again gives the same answer.
 *
 * <p><b>The cache states have an upstream, and it is a stub.</b> The four states qits-maintenance
 * reads through the caches ({@code LatestResolver}, for an EXTERNAL pin) point the running proxies
 * at {@code StubMavenRepository} / {@code StubNpmRegistry} — see {@link ContractMavenUpstream} for
 * why the bean is re-pointed rather than the profile — and publish there what the state names. A
 * "cached" state then reads it through the proxy once, so the row really is in the cache before the
 * consumer asks; a "no ... upstream" state publishes nothing, and the 404 is the proxy's answer to
 * an upstream that was asked and has no such name.
 */
@ApplicationScoped
public class ProviderStates {

  /**
   * The five cache roots this service registers, and nothing cached in them. Its {@code repository}
   * param names {@code hub}, so {@code listRepositoryPackages} records a root holding nothing
   * (qits-2358).
   */
  public static final String THE_DEFAULT_CACHES = "the default caches";

  /**
   * The default caches, and a {@code repository} param naming no cache root: {@code
   * listRepositoryPackages} answers 404 (qits-2358).
   */
  public static final String NO_CACHE_ROOT_OF_THAT_NAME = "no cache root of that name";

  /**
   * The {@code central} cache holding {@code org.example:contract-library:1.0.0} — one jar and one
   * pom, real {@code maven_artifact} rows, so {@code listRepositoryPackages} shows a maven
   * version's {@code files} (qits-2358).
   */
  public static final String A_MAVEN_CACHE_HOLDING_A_CACHED_ARTIFACT =
      "a maven cache holding a cached artifact";

  /**
   * The default caches with every OCI upstream removed: {@code listUpstreams} answers an empty list,
   * the answer a consumer gets from a mirror that fronts no registry at all (qits-2357).
   */
  public static final String A_MIRROR_FRONTING_NO_REGISTRIES = "a mirror fronting no registries";

  /**
   * A mirror with no cache root at all: {@code listRepositories} answers an empty list (qits-2471).
   * A running service re-seeds its two package caches at boot, so this is the answer only a
   * consumer that reads a mirror mid-reset gets; the landing app still draws it.
   */
  public static final String A_MIRROR_HOLDING_NO_CACHE_ROOTS = "a mirror holding no cache roots";

  /** The npm cache holding one package version with one dist tag. */
  public static final String AN_NPM_CACHE_HOLDING_A_PACKAGE = "an npm cache holding a package";

  /**
   * qits-maintenance's external maven pin: Central lists three versions of it, and the mirror has
   * read its {@code maven-metadata.xml} once.
   */
  public static final String A_CACHED_MAVEN_ARTIFACT =
      "a cached maven artifact with published versions";

  /**
   * qits-maintenance's external npm pin: npmjs lists two versions, the newer tagged {@code latest},
   * and the mirror has read the packument once.
   */
  public static final String A_CACHED_NPM_PACKAGE = "a cached npm package with published versions";

  /**
   * The invalidate door's operator: the {@code central} cache holds one {@code maven-metadata.xml}
   * row, fetched through the wire, which {@code evictCacheEntry} can drop.
   */
  public static final String A_MAVEN_CACHE_HOLDING_METADATA =
      "a maven cache holding cached metadata";

  /** A maven artifact Central does not have, and so neither does the cache: metadata answers 404. */
  public static final String NO_MAVEN_ARTIFACT_UPSTREAM = "no maven artifact of that name upstream";

  /** An npm package npmjs does not have, and so neither does the cache: the packument answers 404. */
  public static final String NO_NPM_PACKAGE_UPSTREAM = "no npm package of that name upstream";

  /**
   * qits-orchestrator's sweep (qits-2253): the {@code hub} namespace holds {@code library/node} at
   * {@code 24-alpine}, which the orchestrator's pins name, and at {@code 22-alpine}, which they do
   * not — both cached long ago, over bytes past the grace window. Nothing else is cached anywhere.
   */
  public static final String A_MIRROR_HOLDING_A_PINNED_AND_AN_UNPINNED_TAG =
      "a mirror holding a pinned and an unpinned tag";

  /**
   * The node mirrors' inventory (qits-3020): every cache emptied, then {@code hub/library/node} at
   * {@code 24-alpine} — one manifest over one config and one layer — so {@code
   * listInventoryDigests} names exactly those three digests.
   */
  public static final String A_MIRROR_HOLDING_ONE_CACHED_IMAGE =
      "a mirror holding one cached image";

  static final String MIRROR_REPOSITORY = "hub";
  static final String MIRROR_IMAGE = "library/node";
  static final String MIRROR_PINNED_TAG = "24-alpine";
  static final String MIRROR_UNPINNED_TAG = "22-alpine";

  static final String ABSENT_REPOSITORY = "contract-absent-root";

  static final String MAVEN_GROUP = "org.example";
  static final String MAVEN_ARTIFACT = "contract-library";
  static final String MAVEN_ABSENT_ARTIFACT = "contract-absent";
  static final String MAVEN_EVICTED_ARTIFACT = "contract-evicted";
  static final String[] MAVEN_VERSIONS = {"1.0.0", "1.1.0", "2.0.0"};
  static final String NPM_CACHED_PACKAGE = "contract-package";
  static final String NPM_ABSENT_PACKAGE = "contract-absent-package";
  static final String[] NPM_VERSIONS = {"1.0.0", "1.1.0"};

  static final String NPM_PACKAGE = "left-pad";
  static final String NPM_VERSION = "1.3.0";
  static final int NPM_TARBALL_BYTES = 70;
  static final int MAVEN_JAR_BYTES = 120;
  static final int MAVEN_POM_BYTES = 40;
  static final Instant CACHED_AT = Instant.parse("2026-01-01T00:00:00Z");

  /** What a state hands back: its parameters, keys sorted. */
  public record Setup(Map<String, String> params) {}

  @Inject MirrorRepositorySeeder seeder;
  @Inject BlobStore blobStore;
  @Inject MavenUpstream mavenUpstream;
  @Inject NpmUpstream npmUpstream;
  @Inject OciMirrorUpstreams mirrorUpstreams;

  @Inject
  @DataSource("mirror")
  AgroalDataSource database;

  private final Map<String, Supplier<Setup>> states = new LinkedHashMap<>();

  public ProviderStates() {
    states.put(THE_DEFAULT_CACHES, this::theDefaultCaches);
    states.put(NO_CACHE_ROOT_OF_THAT_NAME, this::noCacheRootOfThatName);
    states.put(A_MAVEN_CACHE_HOLDING_A_CACHED_ARTIFACT, this::aMavenCacheHoldingACachedArtifact);
    states.put(A_MIRROR_FRONTING_NO_REGISTRIES, this::aMirrorFrontingNoRegistries);
    states.put(A_MIRROR_HOLDING_NO_CACHE_ROOTS, this::aMirrorHoldingNoCacheRoots);
    states.put(AN_NPM_CACHE_HOLDING_A_PACKAGE, this::anNpmCacheHoldingAPackage);
    states.put(A_CACHED_MAVEN_ARTIFACT, this::aCachedMavenArtifact);
    states.put(A_CACHED_NPM_PACKAGE, this::aCachedNpmPackage);
    states.put(NO_MAVEN_ARTIFACT_UPSTREAM, this::noMavenArtifactUpstream);
    states.put(A_MAVEN_CACHE_HOLDING_METADATA, this::aMavenCacheHoldingMetadata);
    states.put(NO_NPM_PACKAGE_UPSTREAM, this::noNpmPackageUpstream);
    states.put(
        A_MIRROR_HOLDING_A_PINNED_AND_AN_UNPINNED_TAG, this::aMirrorHoldingAPinnedAndAnUnpinnedTag);
    states.put(A_MIRROR_HOLDING_ONE_CACHED_IMAGE, this::aMirrorHoldingOneCachedImage);
  }

  /** Every state name this provider answers for. */
  public Set<String> names() {
    return Collections.unmodifiableSet(states.keySet());
  }

  /** Runs the named state; an unknown name is a programming error, not an empty state. */
  public Setup setUp(String state) {
    Supplier<Setup> setup = states.get(state);
    if (setup == null) {
      throw new IllegalArgumentException(
          "No provider state '" + state + "' — this provider answers for " + states.keySet());
    }
    return setup.get();
  }

  /** {@link #setUp} for a pact {@code @State} method, which returns only the params. */
  public Map<String, String> params(String state) {
    return setUp(state).params();
  }

  /** The state's slug: lower-cased, every run of non-alphanumerics replaced by {@code -}. */
  public static String slug(String state) {
    return state.toLowerCase(Locale.ROOT).replaceAll("[^a-z0-9]+", "-");
  }

  // --- the states ------------------------------------------------------------------------------

  /**
   * The two package caches ({@code npmjs}, {@code central}) and the three OCI namespaces ({@code
   * hub}, {@code quay}, {@code redhat}, from the V1 prefill), with nothing cached in any of them.
   * The {@code repository} param is {@code hub}, an empty root to list.
   */
  private Setup theDefaultCaches() {
    seeder.ensureDefaults();
    clearNpmCache();
    clearMavenCache();
    clearOciCache();
    return new Setup(Map.of("repository", MIRROR_REPOSITORY));
  }

  /** The default caches; the {@code repository} param names a root this service does not have. */
  private Setup noCacheRootOfThatName() {
    seeder.ensureDefaults();
    clearNpmCache();
    clearMavenCache();
    clearOciCache();
    return new Setup(Map.of("repository", ABSENT_REPOSITORY));
  }

  /**
   * The default caches, and in {@code central} the jar ({@value #MAVEN_JAR_BYTES} bytes) and pom
   * ({@value #MAVEN_POM_BYTES} bytes) of {@code org.example:contract-library:1.0.0}, both cached
   * and last read at {@link #CACHED_AT}.
   */
  private Setup aMavenCacheHoldingACachedArtifact() {
    seeder.ensureDefaults();
    clearNpmCache();
    clearMavenCache();
    clearOciCache();
    String directory =
        MAVEN_GROUP.replace('.', '/') + "/" + MAVEN_ARTIFACT + "/" + MAVEN_VERSIONS[0] + "/";
    String file = MAVEN_ARTIFACT + "-" + MAVEN_VERSIONS[0];
    String jar = stored(filled(MAVEN_JAR_BYTES, (byte) 21));
    String pom = stored(filled(MAVEN_POM_BYTES, (byte) 22));
    QuarkusTransaction.requiringNew()
        .run(
            () -> {
              cachedMavenFile(directory + file + ".jar", jar, MAVEN_JAR_BYTES).persist();
              cachedMavenFile(directory + file + ".pom", pom, MAVEN_POM_BYTES).persist();
            });
    return new Setup(Map.of("repository", MirrorRepositorySeeder.MAVEN_CACHE));
  }

  private static MavenArtifact cachedMavenFile(String path, String blobId, long size) {
    MavenArtifact row = new MavenArtifact();
    row.repository = MirrorRepositorySeeder.MAVEN_CACHE;
    row.path = path;
    row.blobId = blobId;
    row.sizeBytes = size;
    row.createdAt = CACHED_AT;
    row.accessedAt = CACHED_AT;
    return row;
  }

  /**
   * The default caches, then every {@code oci_mirror_upstream} row deleted through {@link
   * OciMirrorUpstreams#delete}, so no namespace fronts a registry. The paired repository rows stay,
   * as a delete leaves them; the next state's {@code ensureDefaults()} re-creates the three upstream
   * rows against them, so this state strands nothing for the others.
   */
  private Setup aMirrorFrontingNoRegistries() {
    seeder.ensureDefaults();
    clearNpmCache();
    clearMavenCache();
    clearOciCache();
    for (MirrorUpstreamSummary upstream : mirrorUpstreams.list()) {
      mirrorUpstreams.delete(upstream.domain());
    }
    return new Setup(Map.of());
  }

  /**
   * No cache root: every cached row, every OCI upstream and every root row deleted. Each other
   * state starts with {@code ensureDefaults()}, which registers the five roots again.
   */
  private Setup aMirrorHoldingNoCacheRoots() {
    aMirrorFrontingNoRegistries();
    for (String table :
        new String[] {
          "artifact_metadata",
          "artifact_record",
          "npm_dist_tag",
          "npm_version",
          "npm_proxy_packument",
          "npm_version_tombstone",
          "maven_artifact",
          "maven_proxy_metadata",
          "go_module_file",
          "go_module_version",
          "go_proxy_document",
          "oci_mirror_tag_check",
          "oci_tag",
          "oci_manifest",
          "oci_mirror_upstream",
          "artifact_repository"
        }) {
      sql("delete from " + table);
    }
    return new Setup(Map.of());
  }

  /**
   * The default caches, and in {@code npmjs} the package {@code left-pad} at {@code 1.3.0}: a
   * 70-byte tarball, tagged {@code latest}.
   */
  private Setup anNpmCacheHoldingAPackage() {
    seeder.ensureDefaults();
    clearNpmCache();
    clearMavenCache();
    clearOciCache();
    byte[] tarball = new byte[NPM_TARBALL_BYTES];
    Arrays.fill(tarball, (byte) 11);
    BlobStore.StagedBlob staged =
        blobStore.stage(new ByteArrayInputStream(tarball), Long.MAX_VALUE);
    blobStore.promote(staged);
    QuarkusTransaction.requiringNew()
        .run(
            () -> {
              NpmVersion version = new NpmVersion();
              version.repository = MirrorRepositorySeeder.NPM_CACHE;
              version.packageName = NPM_PACKAGE;
              version.version = NPM_VERSION;
              version.tarballBlobId = staged.sha256();
              version.manifestJson = "{}";
              version.createdAt = CACHED_AT;
              version.accessedAt = CACHED_AT;
              version.persist();
              NpmDistTag tag = new NpmDistTag();
              tag.repository = MirrorRepositorySeeder.NPM_CACHE;
              tag.packageName = NPM_PACKAGE;
              tag.tag = "latest";
              tag.version = NPM_VERSION;
              tag.updatedAt = CACHED_AT;
              tag.persist();
            });
    Map<String, String> params = new TreeMap<>();
    params.put("repository", MirrorRepositorySeeder.NPM_CACHE);
    return new Setup(Collections.unmodifiableMap(params));
  }

  /**
   * Central publishes {@code org.example:contract-library} at {@code 1.0.0}, {@code 1.1.0} and
   * {@code 2.0.0}, and the {@code central} cache has read its {@code maven-metadata.xml}.
   */
  private Setup aCachedMavenArtifact() {
    seeder.ensureDefaults();
    clearNpmCache();
    clearMavenCache();
    clearOciCache();
    ContractMavenUpstream.pointAtTheStub(mavenUpstream);
    ContractMavenUpstream.hostMetadata(MAVEN_GROUP, MAVEN_ARTIFACT, MAVEN_VERSIONS);
    inRequestContext(
        () ->
            mavenUpstream.metadata(
                MirrorRepositorySeeder.MAVEN_CACHE, mavenMetadataPath(MAVEN_ARTIFACT)));
    return mavenParams(MAVEN_ARTIFACT);
  }

  /**
   * Central publishes {@code org.example:contract-evicted} at {@code 1.0.0}, and a client has read
   * its {@code maven-metadata.xml} through the wire, so the {@code central} cache holds exactly one
   * {@code maven_proxy_metadata} row for it — one row for the door to remove.
   *
   * <p>The read goes through {@code /artifacts/maven/central/...} rather than straight into {@link
   * MavenUpstream}, so the row is the one a real pull leaves behind.
   */
  private Setup aMavenCacheHoldingMetadata() {
    seeder.ensureDefaults();
    clearNpmCache();
    clearMavenCache();
    clearOciCache();
    ContractMavenUpstream.pointAtTheStub(mavenUpstream);
    ContractMavenUpstream.hostMetadata(MAVEN_GROUP, MAVEN_EVICTED_ARTIFACT, "1.0.0");
    String path = mavenMetadataPath(MAVEN_EVICTED_ARTIFACT);
    fetchThroughTheWire("/artifacts/maven/" + MirrorRepositorySeeder.MAVEN_CACHE + "/" + path);
    Map<String, String> params = new TreeMap<>(mavenParams(MAVEN_EVICTED_ARTIFACT).params());
    params.put("repository", MirrorRepositorySeeder.MAVEN_CACHE);
    params.put("path", path);
    return new Setup(Collections.unmodifiableMap(params));
  }

  /** Central has no {@code org.example:contract-absent}, and the cache holds nothing of it. */
  private Setup noMavenArtifactUpstream() {
    seeder.ensureDefaults();
    clearNpmCache();
    clearMavenCache();
    clearOciCache();
    ContractMavenUpstream.pointAtTheStub(mavenUpstream);
    return mavenParams(MAVEN_ABSENT_ARTIFACT);
  }

  /**
   * npmjs publishes {@code contract-package} at {@code 1.0.0} and {@code 1.1.0}, {@code latest} on
   * the newer, and the {@code npmjs} cache has read the packument.
   */
  private Setup aCachedNpmPackage() {
    seeder.ensureDefaults();
    clearNpmCache();
    clearMavenCache();
    clearOciCache();
    ContractNpmUpstream.pointAtTheStub(npmUpstream);
    ContractNpmUpstream.hostVersions(NPM_CACHED_PACKAGE, NPM_VERSIONS);
    inRequestContext(
        () ->
            // Any read through the proxy caches the document; dist-tags is the cheapest (qits-3513).
            npmUpstream.distTags(
                MirrorRepositorySeeder.NPM_CACHE, NpmPackageName.parse(NPM_CACHED_PACKAGE)));
    return npmParams(NPM_CACHED_PACKAGE);
  }

  /** npmjs has no {@code contract-absent-package}, and the cache holds nothing of it. */
  private Setup noNpmPackageUpstream() {
    seeder.ensureDefaults();
    clearNpmCache();
    clearMavenCache();
    clearOciCache();
    ContractNpmUpstream.pointAtTheStub(npmUpstream);
    return npmParams(NPM_ABSENT_PACKAGE);
  }

  /**
   * Every cache emptied — rows and blobs, so the sweep's blob figures count only what this state
   * stores — then two tags of {@code hub/library/node}, each over its own config, layer and
   * manifest, cached at {@link #CACHED_AT} and stored past the grace window.
   */
  private Setup aMirrorHoldingAPinnedAndAnUnpinnedTag() {
    seeder.ensureDefaults();
    clearNpmCache();
    clearMavenCache();
    clearOciCache();
    for (String table :
        new String[] {
          "oci_mirror_tag_check",
          "oci_tag",
          "oci_manifest",
          "npm_version_tombstone",
          "maven_artifact",
          "artifact_record",
          "blob",
          "blob_content"
        }) {
      sql("delete from " + table);
    }
    cachedImage(MIRROR_PINNED_TAG, (byte) 41);
    cachedImage(MIRROR_UNPINNED_TAG, (byte) 42);
    sql("update blob set stored_at = timestamptz '2026-01-01 00:00:00+00'");
    return new Setup(Map.of("repository", MIRROR_REPOSITORY));
  }

  /**
   * Every cache emptied, rows and blobs, then one {@code hub/library/node} image under {@code
   * 24-alpine}: its manifest, config and layer are the only digests held.
   */
  private Setup aMirrorHoldingOneCachedImage() {
    seeder.ensureDefaults();
    clearNpmCache();
    clearMavenCache();
    clearOciCache();
    for (String table :
        new String[] {
          "oci_mirror_tag_check",
          "oci_tag",
          "oci_manifest",
          "npm_version_tombstone",
          "maven_artifact",
          "artifact_record",
          "blob",
          "blob_content"
        }) {
      sql("delete from " + table);
    }
    cachedImage(MIRROR_PINNED_TAG, (byte) 41);
    return new Setup(Map.of("repository", MIRROR_REPOSITORY));
  }

  /** One single-arch {@code hub/library/node} image under {@code tag}, its bytes filled with {@code fill}. */
  private void cachedImage(String tag, byte fill) {
    String config = stored(filled(16, fill));
    String layer = stored(filled(64 + fill, fill));
    byte[] manifestBytes =
        ("{\"schemaVersion\":2,\"mediaType\":\"application/vnd.oci.image.manifest.v1+json\","
                + "\"config\":{\"mediaType\":\"application/vnd.oci.image.config.v1+json\","
                + "\"digest\":\"sha256:"
                + config
                + "\",\"size\":16},\"layers\":[{\"mediaType\":"
                + "\"application/vnd.oci.image.layer.v1.tar+gzip\",\"digest\":\"sha256:"
                + layer
                + "\",\"size\":"
                + (64 + fill)
                + "}]}")
            .getBytes(java.nio.charset.StandardCharsets.UTF_8);
    String manifest = stored(manifestBytes);
    QuarkusTransaction.requiringNew()
        .run(
            () -> {
              OciManifest row = new OciManifest();
              row.repository = MIRROR_REPOSITORY;
              row.imageName = MIRROR_IMAGE;
              row.digest = manifest;
              row.mediaType = "application/vnd.oci.image.manifest.v1+json";
              row.size = manifestBytes.length;
              row.createdAt = CACHED_AT;
              row.accessedAt = CACHED_AT;
              row.persist();
              OciTag named = new OciTag();
              named.repository = MIRROR_REPOSITORY;
              named.imageName = MIRROR_IMAGE;
              named.tag = tag;
              named.manifestDigest = manifest;
              named.updatedAt = CACHED_AT;
              named.accessedAt = CACHED_AT;
              named.persist();
            });
  }

  private String stored(byte[] bytes) {
    BlobStore.StagedBlob staged = blobStore.stage(new ByteArrayInputStream(bytes), Long.MAX_VALUE);
    blobStore.promote(staged);
    return staged.sha256();
  }

  private static byte[] filled(int length, byte value) {
    byte[] bytes = new byte[length];
    Arrays.fill(bytes, value);
    return bytes;
  }

  private void sql(String statement) {
    try (Connection connection = database.getConnection();
        PreparedStatement prepared = connection.prepareStatement(statement)) {
      prepared.executeUpdate();
    } catch (SQLException e) {
      throw new IllegalStateException(statement, e);
    }
  }

  /**
   * A maven state's params: the coordinate as qits-maintenance names it ({@code name}, {@code
   * groupId:artifactId}) and as the path spells it ({@code groupPath}, {@code artifact}) — the keys
   * qits-artifacts' own maven states use, so a consumer reads both providers the same way.
   */
  private static Setup mavenParams(String artifact) {
    Map<String, String> params = new TreeMap<>();
    params.put("artifact", artifact);
    params.put("groupPath", MAVEN_GROUP.replace('.', '/'));
    params.put("name", MAVEN_GROUP + ":" + artifact);
    return new Setup(Collections.unmodifiableMap(params));
  }

  /** An npm state's params: the package as qits-maintenance names it, and as the path does. */
  private static Setup npmParams(String pkg) {
    Map<String, String> params = new TreeMap<>();
    params.put("name", pkg);
    params.put("package", pkg);
    return new Setup(Collections.unmodifiableMap(params));
  }

  private static String mavenMetadataPath(String artifact) {
    return MAVEN_GROUP.replace('.', '/') + "/" + artifact + "/maven-metadata.xml";
  }

  /** GETs one wire path on the running application; anything but a 200 fails the state. */
  private static void fetchThroughTheWire(String path) {
    URI uri = URI.create(TestHTTPResourceManager.getUri()).resolve(path);
    try (HttpClient client = HttpClient.newHttpClient()) {
      HttpResponse<Void> response =
          client.send(
              HttpRequest.newBuilder(uri).GET().build(), HttpResponse.BodyHandlers.discarding());
      if (response.statusCode() != 200) {
        throw new IllegalStateException("GET " + uri + " answered " + response.statusCode());
      }
    } catch (IOException e) {
      throw new IllegalStateException("GET " + uri, e);
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      throw new IllegalStateException("GET " + uri, e);
    }
  }

  /** Runs a proxy read off the test thread's request, the way a route would run it. */
  private static void inRequestContext(Runnable read) {
    ManagedContext context = Arc.container().requestContext();
    boolean active = context.isActive();
    if (!active) {
      context.activate();
    }
    try {
      read.run();
    } finally {
      if (!active) {
        context.terminate();
      }
    }
  }

  /**
   * Empties the npm cache's version and tag rows and its cached upstream packuments, so a state
   * owns what it lists.
   */
  private void clearNpmCache() {
    delete(MirrorRepositorySeeder.NPM_CACHE, "npm_dist_tag", "npm_version", "npm_proxy_packument");
  }

  /**
   * Empties every OCI namespace's tags and manifests, so a state that lists images ({@code
   * listUpstreams}' {@code cachedImages}) never counts what an earlier state cached — the sweep
   * state's kept {@code node} tag leaked into {@code the default caches} whenever it ran first
   * (qits-2253). Blobs stay: no state that lists counts them.
   */
  private void clearOciCache() {
    for (String table : new String[] {"oci_mirror_tag_check", "oci_tag", "oci_manifest"}) {
      sql("delete from " + table);
    }
  }

  /**
   * Empties the maven cache's cached files and upstream metadata, so a state owns what it serves
   * and lists.
   */
  private void clearMavenCache() {
    delete(MirrorRepositorySeeder.MAVEN_CACHE, "maven_artifact", "maven_proxy_metadata");
    // The Go cache rides along with every state that clears maven: no state serves Go content.
    delete(MirrorRepositorySeeder.GO_CACHE, "go_module_file", "go_proxy_document");
  }

  private void delete(String repository, String... tables) {
    for (String table : tables) {
      String sql = "delete from " + table + " where repository = ?";
      try (Connection connection = database.getConnection();
          PreparedStatement statement = connection.prepareStatement(sql)) {
        statement.setString(1, repository);
        statement.executeUpdate();
      } catch (SQLException e) {
        throw new IllegalStateException(sql, e);
      }
    }
  }
}
