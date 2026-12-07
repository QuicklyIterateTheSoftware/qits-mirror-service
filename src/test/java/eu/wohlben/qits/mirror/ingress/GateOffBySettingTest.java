package eu.wohlben.qits.mirror.ingress;

import static io.restassured.RestAssured.given;

import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import java.util.HashMap;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * The certificate is mounted, and the setting {@code QITS_INGRESS_AUTH_ENABLED=false} turns the gate
 * off: the service starts (the declared realm acts only with the gate), and reads answer as behind
 * the edge.
 */
@QuarkusTest
@TestProfile(GateOffBySettingTest.GateOff.class)
class GateOffBySettingTest {

  public static class GateOff extends DirectIngressProfile {
    @Override
    public Map<String, String> getConfigOverrides() {
      Map<String, String> overrides = new HashMap<>(super.getConfigOverrides());
      overrides.put("qits.ingress.auth.enabled", "false");
      return overrides;
    }
  }

  @Test
  void anAnonymousReadAnswersAndThereIsNoRealm() {
    given().get("/mirror/api/repositories").then().statusCode(200);
    given().get("/token").then().statusCode(404);
  }
}
