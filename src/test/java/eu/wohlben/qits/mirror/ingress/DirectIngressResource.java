package eu.wohlben.qits.mirror.ingress;

import eu.wohlben.qits.servicemock.idp.MockIdp;
import io.quarkus.test.common.QuarkusTestResourceLifecycleManager;
import java.util.Map;

/**
 * Writes the certificate files before the service starts, as the deployer's mount would, and starts
 * the mock idp the gate checks against. There is no bypass.
 */
public class DirectIngressResource implements QuarkusTestResourceLifecycleManager {

  private MockIdp idp;

  private TlsFiles files;

  @Override
  public Map<String, String> start() {
    idp = MockIdp.start();
    try {
      files = DirectIngressProfile.files();
      files.write(1);
    } catch (Exception e) {
      throw new IllegalStateException(e);
    }
    return Map.of(
        "qits.ingress.idp.url", idp.baseUrl(),
        "qits.ingress.idp.issuer", idp.issuer());
  }

  @Override
  public void inject(TestInjector testInjector) {
    testInjector.injectIntoFields(idp, new TestInjector.MatchesType(MockIdp.class));
    testInjector.injectIntoFields(files, new TestInjector.MatchesType(TlsFiles.class));
  }

  @Override
  public void stop() {
    if (idp != null) {
      idp.close();
    }
  }
}
