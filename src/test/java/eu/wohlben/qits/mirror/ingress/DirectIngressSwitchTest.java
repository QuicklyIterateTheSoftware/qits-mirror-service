package eu.wohlben.qits.mirror.ingress;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.smallrye.config.ConfigSourceContext;
import io.smallrye.config.ConfigValue;
import java.util.HashMap;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/** What {@link DirectIngress} adds for each combination of deployer variables and settings. */
class DirectIngressSwitchTest {

  private static Map<String, String> switched(Map<String, String> values) {
    return DirectIngress.properties(new Context(values));
  }

  private static Map<String, String> mounted() {
    Map<String, String> values = new HashMap<>();
    values.put("QITS_TLS_CERT_FILE", "/run/qits/tls/current/lets-encrypt.crt");
    values.put("QITS_TLS_KEY_FILE", "/run/qits/tls/current/lets-encrypt.key");
    values.put("QITS_DOMAIN", "example.test");
    return values;
  }

  @Test
  void withoutTheCertificateNothingIsAdded() {
    assertTrue(switched(Map.of()).isEmpty());
    assertTrue(switched(Map.of("QITS_TLS_CERT_FILE", "/a.crt")).isEmpty(), "the key is missing");
    assertTrue(switched(Map.of("QITS_TLS_CERT_FILE", " ", "QITS_TLS_KEY_FILE", " ")).isEmpty());
  }

  @Test
  void theMountedCertificateTurnsOnTlsAndTheEdgesChecks() {
    Map<String, String> added = switched(mounted());
    assertEquals("true", added.get("qits.mirror.tls.enabled"));
    assertEquals("qits-wildcard", added.get("quarkus.http.tls-configuration-name"));
    assertEquals("443", added.get("quarkus.http.ssl-port"));
    assertEquals("true", added.get("qits.ingress.auth.enabled"));
    assertEquals("${qits.ingress.auth.enabled}", added.get("qits.ingress.docker-realm"));
    assertEquals("true", added.get("qits.ingress.cors.enabled"));
    assertEquals("5s", added.get("qits.ingress.shutdown.delay"));
    assertEquals("mirror.qits.example.test", added.get("qits.ingress.hosts"));
  }

  @Test
  void theSettingKeepsEverythingOff() {
    Map<String, String> values = mounted();
    values.put("QITS_INGRESS_TLS_ENABLED", "false");
    assertTrue(switched(values).isEmpty());
    values.remove("QITS_INGRESS_TLS_ENABLED");
    values.put("qits.ingress.tls.enabled", "FALSE");
    assertTrue(switched(values).isEmpty());
  }

  @Test
  void withoutADomainNoHostIsChecked() {
    Map<String, String> values = mounted();
    values.remove("QITS_DOMAIN");
    assertTrue(!switched(values).containsKey("qits.ingress.hosts"));
  }

  private record Context(Map<String, String> values) implements ConfigSourceContext {

    @Override
    public ConfigValue getValue(String name) {
      String value = values.get(name);
      return value == null ? null : ConfigValue.builder().withName(name).withValue(value).build();
    }

    @Override
    public List<String> getProfiles() {
      return List.of();
    }

    @Override
    public Iterator<String> iterateNames() {
      return values.keySet().iterator();
    }
  }
}
