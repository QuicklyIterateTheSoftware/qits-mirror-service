package eu.wohlben.qits.mirror.ingress;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.notNullValue;
import static org.junit.jupiter.api.Assertions.assertEquals;

import eu.wohlben.qits.servicemock.idp.MockIdp;
import io.quarkus.test.common.http.TestHTTPResource;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import io.vertx.core.Vertx;
import io.vertx.core.http.HttpClient;
import io.vertx.core.http.HttpClientOptions;
import io.vertx.core.http.HttpMethod;
import io.vertx.core.http.RequestOptions;
import io.vertx.core.net.SocketAddress;
import jakarta.inject.Inject;
import java.math.BigInteger;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.security.cert.X509Certificate;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * qits-mirror with {@code tls: wildcard} (qits-3259): it serves TLS on 443 from the mounted
 * certificate, follows a renewal without a restart, and does what the edge did in front of it. Every
 * request needs a platform credential except health, on the TLS port and on the plain port alike,
 * because once the gateway routes the overlay to peers, anyone on the tunnel can reach both.
 */
@QuarkusTest
@TestProfile(DirectIngressProfile.class)
class DirectIngressTest {

  private static final String HOST = DirectIngressProfile.HOST;

  MockIdp idp;

  TlsFiles files;

  @Inject Vertx vertx;

  @TestHTTPResource(value = "/", tls = true)
  URL tls;

  @TestHTTPResource("/")
  URL plain;

  record Answer(int status, List<String> challenges, BigInteger serial) {}

  @BeforeEach
  void freshIdp() {
    idp.reset();
  }

  @Test
  void anAnonymousReadIsRefusedWithTheDockerRealmChallengeOnBothPorts() throws Exception {
    for (boolean ssl : new boolean[] {true, false}) {
      Answer answer = get(ssl ? tls : plain, ssl, "/v2/", null);
      assertEquals(401, answer.status(), ssl ? "TLS" : "plain");
      // The test names its port in Host; docker on 443 names none.
      String authority = HOST + ":" + (ssl ? tls : plain).getPort();
      assertEquals(
          List.of(
              "Bearer realm=\"https://" + authority + "/token\",service=\"" + authority + "\"",
              "Basic realm=\"" + authority + "\""),
          answer.challenges(),
          ssl ? "TLS" : "plain");
    }
    given().get("/mirror/api/repositories").then().statusCode(401);
    given().get("/npm/npmjs/left-pad").then().statusCode(401);
    given().get("/mirror/maven/central/org/example/x/1/x-1.pom").then().statusCode(401);
  }

  @Test
  void healthStaysOpenForTheDeployersProbe() {
    // The deployer probes http://localhost:8080/mirror/q/health/ready with no credential.
    given().get("/mirror/q/health/live").then().statusCode(200);
    given().get("/mirror/q/metrics").then().statusCode(401);
  }

  @Test
  void aPlatformBearerReadsTheAdminApi() {
    given()
        .header("Authorization", "Bearer " + idp.token().audience("qits-platform").mint())
        .get("/mirror/api/repositories")
        .then()
        .statusCode(200);
    given()
        .header("Authorization", "Bearer " + idp.token().audience("dev-qits-ci").mint())
        .get("/mirror/api/repositories")
        .then()
        .statusCode(401);
  }

  @Test
  void dockersLoginGoesThroughTheTokenRealm() {
    String minted = idp.token().audience("qits-platform").mint();
    idp.service().stub("POST", "/idp/token", Map.of("access_token", minted, "expires_in", 300));
    String issued =
        given()
            .header("Authorization", basic("dev-qits-ci-client:secret"))
            .queryParam("service", HOST)
            .queryParam("scope", "repository:hub/library/alpine:pull")
            .get("/token")
            .then()
            .statusCode(200)
            .body("token", notNullValue())
            .body("access_token", equalTo(minted))
            .extract()
            .path("token");
    given().header("Authorization", "Bearer " + issued).get("/v2/").then().statusCode(200);
  }

  @Test
  void aCommissionedTokenAsBasicPasswordIsIntrospected() {
    String jwt = idp.token().audience("qits-platform").groups("qits:agent").mint();
    idp.service()
        .stub("POST", "/idp/api/tokens/introspect", Map.of("accessToken", jwt, "expiresIn", 300));
    given()
        .header("Authorization", basic("token:qits_tok_from-a-ci-lease"))
        .get("/mirror/api/repositories")
        .then()
        .statusCode(200);
  }

  @Test
  void theLandingPagesPreflightIsAnswered() {
    given()
        .header("Origin", "https://qits." + DirectIngressProfile.DOMAIN)
        .header("Access-Control-Request-Method", "GET")
        .header("Access-Control-Request-Headers", "authorization")
        .options("/mirror/api/repositories")
        .then()
        .statusCode(204)
        .header(
            "Access-Control-Allow-Origin", equalTo("https://qits." + DirectIngressProfile.DOMAIN))
        .header("Access-Control-Allow-Headers", containsString("authorization"));
  }

  @Test
  void aTlsRequestForAnotherNameIs421() throws Exception {
    String bearer = "Bearer " + idp.token().audience("qits-platform").mint();
    assertEquals(200, get(tls, true, "/mirror/q/health/live", null).status());
    assertEquals(421, get(tls, true, "/mirror/q/health/live", "registry.qits.example.test").status());
    assertEquals(
        200, get(plain, false, "/mirror/q/health/live", "registry.qits.example.test").status());
    assertEquals(200, getWithBearer(tls, bearer).status());
  }

  @Test
  void aRenewedCertificateIsServedWithoutARestart() throws Exception {
    BigInteger before = get(tls, true, "/mirror/q/health/live", null).serial();
    BigInteger next = files.write(before.longValue() + 100);
    long deadline = System.currentTimeMillis() + 15_000;
    BigInteger served = before;
    while (System.currentTimeMillis() < deadline && !next.equals(served)) {
      Thread.sleep(250);
      served = get(tls, true, "/mirror/q/health/live", null).serial();
    }
    assertEquals(next, served);
  }

  private Answer getWithBearer(URL base, String bearer) throws Exception {
    return send(base, true, "/mirror/api/repositories", HOST, bearer);
  }

  private Answer get(URL base, boolean ssl, String path, String host) throws Exception {
    return send(base, ssl, path, host == null ? HOST : host, null);
  }

  private Answer send(URL base, boolean ssl, String path, String host, String authorization)
      throws Exception {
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
              .setMethod(HttpMethod.GET)
              .setServer(SocketAddress.inetSocketAddress(base.getPort(), base.getHost()))
              .setHost(host)
              .setPort(base.getPort())
              .setURI(path);
      if (authorization != null) {
        options.putHeader("Authorization", authorization);
      }
      return client
          .request(options)
          .compose(
              request ->
                  request
                      .send()
                      .map(
                          response -> {
                            BigInteger serial = null;
                            if (ssl) {
                              try {
                                serial =
                                    ((X509Certificate)
                                            request.connection().peerCertificates().get(0))
                                        .getSerialNumber();
                              } catch (Exception e) {
                                throw new IllegalStateException(e);
                              }
                            }
                            return new Answer(
                                response.statusCode(),
                                response.headers().getAll("WWW-Authenticate"),
                                serial);
                          }))
          .toCompletionStage()
          .toCompletableFuture()
          .get(10, TimeUnit.SECONDS);
    } finally {
      client.close();
    }
  }

  private static String basic(String pair) {
    return "Basic " + Base64.getEncoder().encodeToString(pair.getBytes(StandardCharsets.UTF_8));
  }
}
