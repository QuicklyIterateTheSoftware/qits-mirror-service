package eu.wohlben.qits.mirror.ingress;

import eu.wohlben.qits.ingress.tls.CertificateSource;
import eu.wohlben.qits.ingress.tls.PemPair;
import eu.wohlben.qits.ingress.tls.WildcardTls;
import io.quarkus.runtime.StartupEvent;
import io.quarkus.tls.CertificateUpdatedEvent;
import io.quarkus.tls.KeyStoreAndKeyCertOptions;
import io.quarkus.tls.KeyStoreProvider;
import io.quarkus.tls.TlsConfiguration;
import io.quarkus.tls.TlsConfigurationRegistry;
import io.smallrye.common.annotation.Identifier;
import io.vertx.core.Vertx;
import io.vertx.core.buffer.Buffer;
import io.vertx.core.net.PemKeyCertOptions;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.event.Event;
import jakarta.enterprise.event.Observes;
import jakarta.enterprise.inject.Instance;
import jakarta.inject.Inject;
import java.security.KeyStore;
import org.eclipse.microprofile.config.inject.ConfigProperty;
import org.jboss.logging.Logger;

/**
 * The key store of the TLS configuration {@value #NAME}, switched at run time.
 *
 * <p>qits-ingress-core's own {@link WildcardTls} exists only when {@code qits.ingress.tls.enabled}
 * is true at build time, and then demands the certificate at every start. This service builds one
 * image for both modes, so it keeps that build switch off and registers this bean instead:
 *
 * <ul>
 *   <li>TLS off ({@link DirectIngress} added nothing): no key store. The configuration {@value
 *       #NAME} exists but holds nothing, and no listener uses it.
 *   <li>TLS on: the pair from qits-ingress-core's {@link CertificateSource} (the mounted files by
 *       default, or the qits-3258 source when that library is added). A change in the source
 *       reloads the configuration, and the HTTP server swaps the certificate without a restart.
 * </ul>
 *
 * <p>Remove this class when qits-ingress-core decides TLS at run time itself.
 */
@ApplicationScoped
@Identifier(DirectTls.NAME)
public class DirectTls implements KeyStoreProvider {

  private static final Logger LOG = Logger.getLogger(DirectTls.class);

  /** The configuration name qits-ingress-core uses. */
  public static final String NAME = WildcardTls.NAME;

  /** Set by {@link DirectIngress} when the certificate is mounted. */
  @ConfigProperty(name = DirectIngress.TLS_ON, defaultValue = "false")
  boolean enabled;

  /** Looked up only with TLS on: the file source fails without its files. */
  @Inject Instance<CertificateSource> source;

  /** Looked up late: the registry is built from the key stores, this one included. */
  @Inject Instance<TlsConfigurationRegistry> registry;

  @Inject Event<CertificateUpdatedEvent> updated;

  @Override
  public KeyStoreAndKeyCertOptions getKeyStore(Vertx vertx) {
    if (!enabled) {
      return null;
    }
    PemPair pair = source.get().current();
    PemKeyCertOptions options =
        new PemKeyCertOptions()
            .addCertValue(Buffer.buffer(pair.certificateChain()))
            .addKeyValue(Buffer.buffer(pair.privateKey()));
    try {
      KeyStore keyStore = options.loadKeyStore(vertx);
      return new KeyStoreAndKeyCertOptions(keyStore, options);
    } catch (Exception unusable) {
      throw new IllegalStateException("the TLS certificate and key are not a usable pair", unusable);
    }
  }

  void follow(@Observes StartupEvent ignored) {
    if (!enabled) {
      return;
    }
    CertificateSource active = source.get();
    active.onChange(this::reload);
    LOG.infof("TLS on 443: configuration %s follows %s", NAME, active.getClass().getSimpleName());
  }

  /** Reload {@value #NAME} from the source and hand it to the HTTP server. Call off the event loop. */
  void reload() {
    TlsConfiguration configuration = registry.get().get(NAME).orElse(null);
    if (configuration == null) {
      LOG.warnf("no TLS configuration %s is registered; nothing to reload", NAME);
      return;
    }
    if (configuration.reload()) {
      updated.fire(new CertificateUpdatedEvent(NAME, configuration));
      LOG.infof("TLS configuration %s reloaded", NAME);
    } else {
      LOG.warnf("TLS configuration %s could not be reloaded; the served certificate stays", NAME);
    }
  }
}
