package eu.wohlben.qits.mirror.ingress;

import io.quarkus.test.junit.QuarkusTestProfile;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

/**
 * A deployment with {@code tls: wildcard} on the domain {@code example.test}: the two variables the
 * deployer sets, pointing at files {@link DirectIngressResource} writes.
 *
 * <p>The variables are profile overrides, not test-resource values: {@link DirectIngress} reads
 * them while the configuration is built, and only the profile's values exist by then.
 */
public class DirectIngressProfile implements QuarkusTestProfile {

  static final String DOMAIN = "example.test";

  static final String HOST = "mirror.qits." + DOMAIN;

  @Override
  public Map<String, String> getConfigOverrides() {
    TlsFiles files = files();
    return Map.of(
        "QITS_TLS_CERT_FILE", files.cert.toString(),
        "QITS_TLS_KEY_FILE", files.key.toString(),
        "QITS_DOMAIN", DOMAIN,
        // The service's own idp client, which the deployer injects for `resources: idp:client`.
        "QITS_RESOURCE_IDP_CLIENT_ID", "dev-qits-mirror",
        "QITS_RESOURCE_IDP_CLIENT_SECRET", "mirror-secret",
        "qits.ingress.tls.reload-period", "1s",
        "qits.ingress.idp.retry-window", "1s");
  }

  /** One fixed place per build, so both the profile and the resource name the same files. */
  static TlsFiles files() {
    try {
      return new TlsFiles(Files.createDirectories(Path.of("target", "direct-ingress-tls")));
    } catch (java.io.IOException e) {
      throw new java.io.UncheckedIOException(e);
    }
  }

  @Override
  public List<TestResourceEntry> testResources() {
    return List.of(new TestResourceEntry(DirectIngressResource.class));
  }
}
