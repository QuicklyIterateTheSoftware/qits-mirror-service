package eu.wohlben.qits.mirror.ingress;

import io.smallrye.config.ConfigSourceContext;
import io.smallrye.config.ConfigSourceFactory;
import io.smallrye.config.ConfigValue;
import io.smallrye.config.PropertiesConfigSource;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import org.eclipse.microprofile.config.spi.ConfigSource;

/**
 * Turns on direct ingress (qits-3259) when the deployer mounts the platform certificate.
 *
 * <p>{@code tls: wildcard} in {@code .config/qits/deployments.yml} makes the deployer set {@code
 * QITS_TLS_CERT_FILE} and {@code QITS_TLS_KEY_FILE}. With both set, this source switches on what
 * the edge did for this service:
 *
 * <ul>
 *   <li>TLS on 443 from the {@code qits-wildcard} configuration ({@link DirectTls});
 *   <li>the gate on every port: every request needs a platform credential, except health;
 *   <li>the docker {@code /token} realm and its challenge;
 *   <li>CORS for pages under the platform domain (the landing app's mirror pages);
 *   <li>421 for a TLS request to a name other than {@code mirror.qits.<domain>};
 *   <li>a 5 s shutdown delay, so a client still holding this task's address is answered.
 * </ul>
 *
 * <p>Without the two variables it adds nothing, and the service runs exactly as behind the edge.
 *
 * <p>Ordinal {@value #ORDINAL}: above qits-ingress-core's defaults (100), below {@code
 * application.properties} (250) and the environment (300). So each switch can be turned back off by
 * an application setting, without a release. {@code QITS_INGRESS_TLS_ENABLED=false} turns off
 * everything this source adds.
 *
 * <p>Why not the library's own switch: {@code qits.ingress.tls.enabled} is read at build time
 * there, and its key store then demands the certificate files at every start. This service is one
 * native image for both modes, so the decision must be made at run time.
 */
public class DirectIngress implements ConfigSourceFactory {

  static final int ORDINAL = 150;

  static final String NAME = "qits-mirror direct ingress";

  /** The deployer's variables for {@code tls: wildcard}. */
  static final String CERT_FILE = "QITS_TLS_CERT_FILE";

  static final String KEY_FILE = "QITS_TLS_KEY_FILE";

  /** The setting that keeps TLS and everything with it off, even with the certificate mounted. */
  static final String TLS_SWITCH = "QITS_INGRESS_TLS_ENABLED";

  /** The run-time switch {@link DirectTls} reads. */
  static final String TLS_ON = "qits.mirror.tls.enabled";

  /** The host label this service serves under {@code qits.<domain>}. */
  static final String HOST_LABEL = "mirror";

  @Override
  public Iterable<ConfigSource> getConfigSources(ConfigSourceContext context) {
    Map<String, String> properties = properties(context);
    if (properties.isEmpty()) {
      return List.of();
    }
    return List.of(new PropertiesConfigSource(properties, NAME, ORDINAL));
  }

  /** What this source adds, given the values the context holds. Empty when TLS is off. */
  static Map<String, String> properties(ConfigSourceContext context) {
    if (blank(value(context, CERT_FILE)) || blank(value(context, KEY_FILE))) {
      return Map.of();
    }
    String tls = value(context, TLS_SWITCH);
    if (tls == null) {
      tls = value(context, "qits.ingress.tls.enabled");
    }
    if (tls != null && tls.strip().toLowerCase(Locale.ROOT).equals("false")) {
      return Map.of();
    }
    Map<String, String> properties = new LinkedHashMap<>();
    // Not qits.ingress.tls.enabled: where this source is seen at build time (a test profile), that
    // key would also keep the library's own key store bean, and two beans would claim the name.
    properties.put(TLS_ON, "true");
    properties.put("quarkus.http.tls-configuration-name", DirectTls.NAME);
    properties.put("quarkus.http.ssl-port", "443");
    properties.put("qits.ingress.auth.enabled", "true");
    // Follows the gate, so the setting QITS_INGRESS_AUTH_ENABLED=false alone turns both off: the
    // library refuses to start with the realm on and the gate off.
    properties.put("qits.ingress.docker-realm", "${qits.ingress.auth.enabled}");
    properties.put("qits.ingress.cors.enabled", "true");
    properties.put("qits.ingress.shutdown.delay", "5s");
    String domain = value(context, "QITS_DOMAIN");
    if (!blank(domain)) {
      properties.put("qits.ingress.hosts", HOST_LABEL + ".qits." + domain.strip());
    }
    return properties;
  }

  private static String value(ConfigSourceContext context, String name) {
    ConfigValue value = context.getValue(name);
    return value == null ? null : value.getValue();
  }

  private static boolean blank(String value) {
    return value == null || value.isBlank();
  }
}
