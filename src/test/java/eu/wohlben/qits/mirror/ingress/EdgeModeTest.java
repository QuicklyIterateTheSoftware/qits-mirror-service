package eu.wohlben.qits.mirror.ingress;

import static io.restassured.RestAssured.given;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.quarkus.test.junit.QuarkusTest;
import org.eclipse.microprofile.config.ConfigProvider;
import org.junit.jupiter.api.Test;

/**
 * Without {@code tls: wildcard} the service runs exactly as behind the edge: plain HTTP only, no
 * gate, no realm, no CORS of its own, and no TLS port. The edge still does all of that in front of it.
 */
@QuarkusTest
class EdgeModeTest {

  @Test
  void nothingOfDirectIngressIsOn() {
    var config = ConfigProvider.getConfig();
    assertFalse(config.getValue("qits.ingress.auth.enabled", Boolean.class));
    // Declared, but it acts only while the gate is on: see anAnonymousReadAnswersAsToday.
    assertTrue(config.getValue("qits.ingress.docker-realm", Boolean.class));
    assertFalse(config.getValue("qits.ingress.cors.enabled", Boolean.class));
    assertTrue(config.getOptionalValue("quarkus.http.tls-configuration-name", String.class).isEmpty());
    assertTrue(config.getOptionalValue("qits.ingress.hosts", String.class).isEmpty());
  }

  @Test
  void anAnonymousReadAnswersAsToday() {
    given().get("/mirror/api/repositories").then().statusCode(200);
    given().get("/token").then().statusCode(404);
  }
}
