package eu.wohlben.qits.mirror.ingress;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * {@link DirectIngressProfile} with what production adds behind the gate: the service's own oidc
 * tenant on (the shipped {@code qits.auth.machine.required=true}, which {@code %test} turns off), and
 * an upstream for the Maven, npm and Go caches.
 */
public class CallersProfile extends DirectIngressProfile {

  @Override
  public Map<String, String> getConfigOverrides() {
    Map<String, String> overrides = new HashMap<>(super.getConfigOverrides());
    overrides.put("qits.auth.machine.required", "true");
    return overrides;
  }

  @Override
  public List<TestResourceEntry> testResources() {
    return List.of(
        new TestResourceEntry(DirectIngressResource.class),
        new TestResourceEntry(UpstreamResource.class));
  }
}
