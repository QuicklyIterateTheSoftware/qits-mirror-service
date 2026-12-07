package eu.wohlben.qits.mirror.ingress;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import eu.wohlben.qits.mirror.MirrorRepositorySeeder;
import eu.wohlben.qits.servicemock.idp.MockIdp;
import io.quarkus.test.common.http.TestHTTPResource;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import io.vertx.core.Vertx;
import io.vertx.core.buffer.Buffer;
import io.vertx.core.http.HttpClient;
import io.vertx.core.http.HttpClientOptions;
import io.vertx.core.http.HttpMethod;
import io.vertx.core.http.RequestOptions;
import io.vertx.core.json.JsonObject;
import io.vertx.core.net.SocketAddress;
import jakarta.inject.Inject;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * Every real caller of qits-mirror, in the credential form it sends today, through the gate
 * (qits-3260), on the plain port (where the edge proxies) and on 443 (where a caller lands after
 * the cutover). Each read ends in the upstream's bytes from a wire route, so "the gate let it pass"
 * and "the route answered" are both proven. The forms are read from the callers' code:
 *
 * <ul>
 *   <li>A CI run (qits-ci's {@code CiSlotSpecs.runEnv}, {@code CiSlotSettings}): the run's {@code
 *       qits_tok_} as the password of Basic with the run's subject as user (each repository's
 *       {@code .qits-maven-settings.xml}), as {@code Authorization: Bearer} (the {@code -gs} Maven
 *       header, npm's {@code _authToken}, Go's {@code GOAUTH}), and as docker's login {@code
 *       token:qits_tok_…} at the {@code /token} realm (buildkit's {@code FROM mirror.qits…}).
 *   <li>An image build's {@code go mod download} and Maven stage on a workstation or a slot without
 *       a run: the commissioned client id and secret as Basic (netrc), spent at idp.
 *   <li>qits-maintenance's Maven and npm reads, and qits-orchestrator's {@code mirror.sweep}: the
 *       service's {@code qits:system} client-credentials JWT.
 *   <li>The landing app's mirror pages: a person's JWT from the landing origin, with CORS.
 *   <li>The edge, until the cutover: any of the above as {@code Authorization: Bearer <JWT>} on
 *       8080 (the JWT cases on the plain port).
 *   <li>The deployer's probe: no credential, on health only.
 * </ul>
 */
@QuarkusTest
@TestProfile(CallersProfile.class)
class IngressCallersTest {

  private static final String HOST = DirectIngressProfile.HOST;

  private static final String LANDING = "https://qits." + DirectIngressProfile.DOMAIN;

  private static final String RUN_TOKEN = "qits_tok_ci-run-0001";

  MockIdp idp;

  @Inject Vertx vertx;

  @Inject MirrorRepositorySeeder seeder;

  @TestHTTPResource("/")
  URL plain;

  @TestHTTPResource(value = "/", tls = true)
  URL tls;

  record Answer(int status, String body, io.vertx.core.MultiMap headers) {}

  @BeforeEach
  void freshIdpAndTheCacheRoots() {
    idp.reset();
    seeder.ensureDefaults();
  }

  @Test
  void aCiRunReadsMavenWithItsTokenAsBasicPassword() throws Exception {
    stubRunToken();
    for (boolean ssl : new boolean[] {false, true}) {
      Answer pom =
          get(
              ssl,
              "/mirror/maven/central/" + UpstreamResource.POM_PATH,
              basic("ci-run:" + RUN_TOKEN));
      assertEquals(200, pom.status(), port(ssl) + ": " + pom.body());
      assertEquals(UpstreamResource.POM, pom.body(), port(ssl));
    }
  }

  @Test
  void aCiRunReadsMavenNpmAndGoWithItsTokenAsBearer() throws Exception {
    stubRunToken();
    for (boolean ssl : new boolean[] {false, true}) {
      String bearer = "Bearer " + RUN_TOKEN;
      Answer pom = get(ssl, "/mirror/maven/central/" + UpstreamResource.POM_PATH, bearer);
      assertEquals(200, pom.status(), "maven " + port(ssl));
      Answer packument = get(ssl, "/npm/npmjs/" + UpstreamResource.NPM_PACKAGE, bearer);
      assertEquals(200, packument.status(), "npm " + port(ssl));
      assertEquals(
          UpstreamResource.NPM_PACKAGE, new JsonObject(packument.body()).getString("name"));
      Answer list =
          get(ssl, "/mirror/go/golang/" + UpstreamResource.GO_MODULE + "/@v/list", bearer);
      assertEquals(200, list.status(), "go " + port(ssl));
      assertEquals(UpstreamResource.GO_LIST, list.body(), "go " + port(ssl));
    }
  }

  @Test
  void aCiRunPullsAnImageThroughTheRealmWithItsToken() throws Exception {
    stubRunToken();
    for (boolean ssl : new boolean[] {false, true}) {
      Answer token =
          send(
              ssl,
              HttpMethod.GET,
              "/token?service=" + HOST + "&scope=repository:hub/library/alpine:pull",
              Map.of("Authorization", basic("token:" + RUN_TOKEN)),
              null);
      assertEquals(200, token.status(), port(ssl));
      String issued = new JsonObject(token.body()).getString("token");
      assertEquals(200, get(ssl, "/v2/", "Bearer " + issued).status(), port(ssl));
    }
  }

  @Test
  void anImageBuildReadsGoAndMavenWithTheClientPair() throws Exception {
    String minted = idp.token().audience("qits-platform").groups("qits:ci-run").mint();
    idp.service().stub("POST", "/idp/token", Map.of("access_token", minted, "expires_in", 300));
    for (boolean ssl : new boolean[] {false, true}) {
      String pair = basic("dev-qits-ci-build:build-secret");
      Answer list = get(ssl, "/mirror/go/golang/" + UpstreamResource.GO_MODULE + "/@v/list", pair);
      assertEquals(200, list.status(), "go " + port(ssl));
      Answer pom = get(ssl, "/mirror/maven/central/" + UpstreamResource.POM_PATH, pair);
      assertEquals(200, pom.status(), "maven " + port(ssl));
    }
  }

  @Test
  void maintenanceReadsMavenMetadataAndPackumentsWithItsSystemBearer() throws Exception {
    String bearer = "Bearer " + systemJwt();
    for (boolean ssl : new boolean[] {false, true}) {
      Answer metadata =
          get(ssl, "/artifacts/maven/central/" + UpstreamResource.METADATA_PATH, bearer);
      assertEquals(200, metadata.status(), "maven " + port(ssl));
      assertTrue(metadata.body().contains("<release>1.0</release>"), port(ssl));
      assertEquals(
          200, get(ssl, "/npm/npmjs/" + UpstreamResource.NPM_PACKAGE, bearer).status(), port(ssl));
    }
  }

  @Test
  void theOrchestratorsSweepPassesTheGateAndTheTenantJudgesItsRole() throws Exception {
    for (boolean ssl : new boolean[] {false, true}) {
      Answer sweep =
          send(
              ssl,
              HttpMethod.POST,
              "/mirror/api/gc/sweep",
              Map.of("Authorization", "Bearer " + systemJwt(), "Content-Type", "application/json"),
              "{\"dryRun\":true}");
      assertEquals(200, sweep.status(), port(ssl) + ": " + sweep.body());
      // A person's token passes the gate; the service's own @RolesAllowed refuses it, as before.
      Answer person =
          send(
              ssl,
              HttpMethod.POST,
              "/mirror/api/gc/sweep",
              Map.of("Authorization", "Bearer " + personJwt(), "Content-Type", "application/json"),
              "{\"dryRun\":true}");
      assertEquals(403, person.status(), port(ssl));
    }
  }

  @Test
  void theLandingPageReadsTheAdminApiWithAPersonsJwt() throws Exception {
    for (boolean ssl : new boolean[] {false, true}) {
      Map<String, String> headers = new LinkedHashMap<>();
      headers.put("Authorization", "Bearer " + personJwt());
      headers.put("Origin", LANDING);
      Answer repositories = send(ssl, HttpMethod.GET, "/mirror/api/repositories", headers, null);
      assertEquals(200, repositories.status(), port(ssl));
      assertEquals(LANDING, repositories.headers().get("Access-Control-Allow-Origin"), port(ssl));
      assertEquals("true", repositories.headers().get("Access-Control-Allow-Credentials"));
      Answer upstreams = send(ssl, HttpMethod.GET, "/mirror/api/upstreams", headers, null);
      assertEquals(200, upstreams.status(), port(ssl));
    }
  }

  @Test
  void onlyHealthIsAnonymous() throws Exception {
    for (boolean ssl : new boolean[] {false, true}) {
      assertEquals(200, get(ssl, "/mirror/q/health/ready", null).status(), port(ssl));
      assertEquals(
          401,
          get(ssl, "/mirror/maven/central/" + UpstreamResource.POM_PATH, null).status(),
          port(ssl));
      assertEquals(401, get(ssl, "/mirror/api/repositories", null).status(), port(ssl));
    }
  }

  private void stubRunToken() {
    String jwt = idp.token().audience("qits-platform").groups("qits:ci-run").mint();
    idp.service()
        .stub("POST", "/idp/api/tokens/introspect", Map.of("accessToken", jwt, "expiresIn", 300));
  }

  private String systemJwt() {
    return idp.token().audience("qits-platform").groups("qits:system").mint();
  }

  private String personJwt() {
    return idp.token().audience("qits-platform").groups("qits:admin").mint();
  }

  private static String port(boolean ssl) {
    return ssl ? "443" : "8080";
  }

  private Answer get(boolean ssl, String path, String authorization) throws Exception {
    return send(
        ssl,
        HttpMethod.GET,
        path,
        authorization == null ? Map.of() : Map.of("Authorization", authorization),
        null);
  }

  private Answer send(
      boolean ssl, HttpMethod method, String path, Map<String, String> headers, String body)
      throws Exception {
    URL base = ssl ? tls : plain;
    HttpClient client =
        vertx.createHttpClient(
            new HttpClientOptions()
                .setSsl(ssl)
                .setTrustAll(true)
                .setVerifyHost(false)
                .setKeepAlive(false));
    try {
      RequestOptions options =
          new RequestOptions()
              .setMethod(method)
              .setServer(SocketAddress.inetSocketAddress(base.getPort(), base.getHost()))
              .setHost(HOST)
              .setPort(base.getPort())
              .setURI(path);
      headers.forEach(options::putHeader);
      return client
          .request(options)
          .compose(
              request ->
                  (body == null ? request.send() : request.send(Buffer.buffer(body)))
                      .compose(
                          response ->
                              response
                                  .body()
                                  .map(
                                      bytes ->
                                          new Answer(
                                              response.statusCode(),
                                              bytes.toString(StandardCharsets.UTF_8),
                                              response.headers()))))
          .toCompletionStage()
          .toCompletableFuture()
          .get(20, TimeUnit.SECONDS);
    } finally {
      client.close();
    }
  }

  private static String basic(String pair) {
    return "Basic " + Base64.getEncoder().encodeToString(pair.getBytes(StandardCharsets.UTF_8));
  }
}
