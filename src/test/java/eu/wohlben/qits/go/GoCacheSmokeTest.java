package eu.wohlben.qits.go;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import eu.wohlben.qits.mirror.MirrorRepositorySeeder;
import io.quarkus.test.common.http.TestHTTPResource;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.QuarkusTestProfile;
import io.quarkus.test.junit.TestProfile;
import jakarta.inject.Inject;
import java.io.File;
import java.net.URI;
import java.net.URL;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;

/**
 * The Go module cache, end to end through this service (qits-3107): the {@code golang} row the
 * seeder makes, the V5 tables on a real PostgreSQL, and both mounts.
 *
 * <p>The protocol's edge cases (TTL, revalidation, serve-stale, escaping rules, zip checks) are
 * proved in qits-registries-go and not repeated here. What is proved here is this service's own
 * wiring: the row, the mounts, the checksum database pass-through, the internal module prefix, and
 * that the real go command downloads a module through the mirror.
 */
@QuarkusTest
@TestProfile(GoCacheSmokeTest.AgainstTheStubUpstream.class)
class GoCacheSmokeTest {

  private static final AtomicInteger UNIQUE = new AtomicInteger();
  private static final String RUN = java.util.UUID.randomUUID().toString().substring(0, 8);

  /** What the test profile sets as the platform's module prefix. */
  static final String INTERNAL_PREFIX = "qits.example.test";

  private static final String INFO_TIME = "2026-01-01T00:00:00Z";

  public static class AgainstTheStubUpstream implements QuarkusTestProfile {
    @Override
    public Map<String, String> getConfigOverrides() {
      return Map.of(
          "qits.artifacts.go.proxy.upstream", StubGoProxy.INSTANCE.baseUrl(),
          "qits.artifacts.go.sumdb.upstream", StubGoProxy.INSTANCE.sumdbUrl(),
          "qits.artifacts.go.internal-module-prefix", INTERNAL_PREFIX);
    }
  }

  @TestHTTPResource("/")
  URL root;

  @Inject MirrorRepositorySeeder seeder;

  private final HttpClient http =
      HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).build();

  @BeforeEach
  void seedAndResetUpstream() {
    seeder.ensureDefaults();
    StubGoProxy.INSTANCE.reset();
  }

  @Test
  void theGoModDownloadRequestsAreFetchedOnceAndThenServedFromTheCache() throws Exception {
    String module = "example.com/dl-" + RUN + "-" + UNIQUE.incrementAndGet();
    byte[] zip = hostModule(module, "v1.0.0");

    for (String mount : List.of("artifacts/go", "mirror/go")) {
      String base = mount + "/" + MirrorRepositorySeeder.GO_CACHE + "/" + module;
      assertEquals("v1.0.0\n", text(base + "/@v/list").body());
      assertTrue(text(base + "/@v/v1.0.0.info").body().contains("\"Version\":\"v1.0.0\""));
      assertEquals(
          new String(TinyModule.goMod(module), StandardCharsets.UTF_8),
          text(base + "/@v/v1.0.0.mod").body());
      HttpResponse<byte[]> served = get(base + "/@v/v1.0.0.zip");
      assertEquals(200, served.statusCode());
      assertArrayEquals(zip, served.body());
    }

    // The two mounts serve the same rows: each immutable file was fetched once, for both.
    for (String kind : List.of("info", "mod", "zip")) {
      assertEquals(
          1,
          StubGoProxy.INSTANCE.requests(module + "/@v/v1.0.0." + kind),
          "a cached ." + kind + " must never be refetched");
    }
    // @v/list is cached on a TTL (30 minutes by default), so the second read asked nobody either.
    assertEquals(1, StubGoProxy.INSTANCE.requests(module + "/@v/list"));
  }

  @Test
  void aModulePathWithUpperCaseIsEscapedOnTheWayUpstream() throws Exception {
    String module = "example.com/Upper" + RUN + UNIQUE.incrementAndGet();
    String escaped = "example.com/!upper" + RUN + UNIQUE.get();
    StubGoProxy.INSTANCE.host(escaped + "/@v/v1.0.0.mod", TinyModule.goMod(module));

    HttpResponse<String> mod =
        text("mirror/go/" + MirrorRepositorySeeder.GO_CACHE + "/" + escaped + "/@v/v1.0.0.mod");

    assertEquals(200, mod.statusCode(), mod.body());
    assertEquals(1, StubGoProxy.INSTANCE.requests(escaped + "/@v/v1.0.0.mod"));
  }

  @Test
  void theChecksumDatabaseIsPassedThroughToItsUpstream() throws Exception {
    String lookup = "lookup/example.com/sum-" + RUN + "@v1.0.0";
    String answer = "1234\nexample.com/sum v1.0.0 h1:abc=\n";
    StubGoProxy.INSTANCE.host("sumdb-upstream/" + lookup, answer);
    String sumdb = "mirror/go/" + MirrorRepositorySeeder.GO_CACHE + "/sumdb/sum.golang.org/";

    assertEquals(200, text(sumdb + "supported").statusCode());
    HttpResponse<String> passed = text(sumdb + lookup);
    assertEquals(200, passed.statusCode());
    assertEquals(answer, passed.body());
    assertEquals(1, StubGoProxy.INSTANCE.requests("sumdb-upstream/" + lookup));
  }

  @Test
  void aPlatformModuleIsNeverAskedOfTheUpstream() throws Exception {
    // The prefix is qits.<QITS_DOMAIN>; such modules live only in qits-artifacts. A 404 makes the go
    // command fall through to the next GOPROXY entry, and the module path never leaves the platform.
    String module = INTERNAL_PREFIX + "/secret-" + RUN;
    StubGoProxy.INSTANCE.host(module + "/@v/list", "v1.0.0\n");

    String base = "mirror/go/" + MirrorRepositorySeeder.GO_CACHE + "/" + module;
    assertEquals(404, text(base + "/@v/list").statusCode());
    assertEquals(404, text(base + "/@v/v1.0.0.info").statusCode());
    assertEquals(0, StubGoProxy.INSTANCE.totalRequests());
  }

  @Test
  void aPublishToTheCacheIsRefusedByType() throws Exception {
    String module = "example.com/put-" + RUN;
    HttpResponse<String> put =
        http.send(
            HttpRequest.newBuilder(
                    url("artifacts/go/" + MirrorRepositorySeeder.GO_CACHE + "/" + module
                        + "/@v/v1.0.0.mod"))
                .PUT(HttpRequest.BodyPublishers.ofByteArray(TinyModule.goMod(module)))
                .build(),
            HttpResponse.BodyHandlers.ofString());
    assertEquals(405, put.statusCode(), put.body());
  }

  /** The real go command, when this machine has one. Without it the case is skipped. */
  @Test
  @EnabledIf("goPresent")
  void theGoCommandDownloadsAModuleThroughTheMirror() throws Exception {
    String module = "example.com/gocmd-" + RUN + "-" + UNIQUE.incrementAndGet();
    hostModule(module, "v1.0.0");
    Path work = Files.createTempDirectory("qits-mirror-go-");
    try {
      List<String> command =
          List.of("go", "mod", "download", "-json", module + "@v1.0.0");
      ProcessBuilder builder = new ProcessBuilder(command).directory(work.toFile());
      Map<String, String> env = builder.environment();
      env.put("GOPROXY", url("mirror/go/" + MirrorRepositorySeeder.GO_CACHE) + ",off");
      // The stub serves made-up modules that the real checksum database has never seen. The
      // pass-through itself is covered on the wire above.
      env.put("GOSUMDB", "off");
      env.put("GONOPROXY", "");
      env.put("GOPRIVATE", "");
      env.put("GOFLAGS", "-modcacherw");
      env.put("GOTOOLCHAIN", "local");
      env.put("GOENV", "off");
      env.put("HOME", work.toString());
      env.put("GOPATH", work.resolve("gopath").toString());
      env.put("GOMODCACHE", work.resolve("modcache").toString());
      env.put("GOCACHE", work.resolve("gocache").toString());
      builder.redirectErrorStream(true);
      Process process = builder.start();
      String output = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
      assertTrue(process.waitFor(120, TimeUnit.SECONDS), "go mod download did not finish");
      assertEquals(0, process.exitValue(), output);

      Path extracted = work.resolve("modcache").resolve(module + "@v1.0.0");
      assertTrue(Files.isRegularFile(extracted.resolve("hello.go")), output);
      assertTrue(StubGoProxy.INSTANCE.requests(module + "/@v/v1.0.0.zip") == 1, output);
    } finally {
      deleteTree(work);
    }
  }

  static boolean goPresent() {
    String path = System.getenv("PATH");
    if (path == null) {
      return false;
    }
    for (String dir : path.split(File.pathSeparator)) {
      if (Files.isExecutable(Path.of(dir, "go"))) {
        return true;
      }
    }
    return false;
  }

  /** Hosts one version of a module upstream: list, info, mod and zip. Returns the zip. */
  private static byte[] hostModule(String module, String version) {
    byte[] zip = TinyModule.zip(module, version);
    StubGoProxy.INSTANCE.host(module + "/@v/list", version + "\n");
    StubGoProxy.INSTANCE.host(
        module + "/@v/" + version + ".info",
        "{\"Version\":\"" + version + "\",\"Time\":\"" + INFO_TIME + "\"}");
    StubGoProxy.INSTANCE.host(module + "/@v/" + version + ".mod", TinyModule.goMod(module));
    StubGoProxy.INSTANCE.host(module + "/@v/" + version + ".zip", zip);
    return zip;
  }

  private URI url(String path) {
    return URI.create(root.toString() + path);
  }

  private HttpResponse<String> text(String path) throws Exception {
    return http.send(
        HttpRequest.newBuilder(url(path)).GET().build(), HttpResponse.BodyHandlers.ofString());
  }

  private HttpResponse<byte[]> get(String path) throws Exception {
    return http.send(
        HttpRequest.newBuilder(url(path)).GET().build(), HttpResponse.BodyHandlers.ofByteArray());
  }

  private static void deleteTree(Path root) throws Exception {
    if (!Files.exists(root)) {
      return;
    }
    List<Path> paths = new ArrayList<>();
    try (var walk = Files.walk(root)) {
      walk.forEach(paths::add);
    }
    for (int i = paths.size() - 1; i >= 0; i--) {
      Files.deleteIfExists(paths.get(i));
    }
  }
}
