package eu.wohlben.qits.mirror.ingress;

import com.sun.net.httpserver.HttpServer;
import io.quarkus.test.common.QuarkusTestResourceLifecycleManager;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * One small upstream for the Maven, npm and Go caches, so that a caller's read in {@link
 * IngressCallersTest} ends in real bytes from a wire route, not only in "the gate let it pass".
 */
public class UpstreamResource implements QuarkusTestResourceLifecycleManager {

  static final String POM_PATH = "org/example/callers/1.0/callers-1.0.pom";

  static final String METADATA_PATH = "org/example/callers/maven-metadata.xml";

  static final String NPM_PACKAGE = "callers-pad";

  static final String GO_MODULE = "example.com/callers";

  static final String POM =
      "<project><modelVersion>4.0.0</modelVersion><groupId>org.example</groupId>"
          + "<artifactId>callers</artifactId><version>1.0</version></project>";

  static final String METADATA =
      "<metadata><groupId>org.example</groupId><artifactId>callers</artifactId>"
          + "<versioning><latest>1.0</latest><release>1.0</release>"
          + "<versions><version>1.0</version></versions></versioning></metadata>";

  static final String GO_LIST = "v1.0.0\n";

  private HttpServer server;

  @Override
  public Map<String, String> start() {
    try {
      server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
    } catch (Exception e) {
      throw new IllegalStateException(e);
    }
    String base = "http://127.0.0.1:" + server.getAddress().getPort();
    Map<String, byte[]> files = new ConcurrentHashMap<>();
    files.put("/maven/" + POM_PATH, bytes(POM));
    files.put("/maven/" + POM_PATH + ".sha1", bytes(sha1(POM)));
    files.put("/maven/" + METADATA_PATH, bytes(METADATA));
    files.put("/maven/" + METADATA_PATH + ".sha1", bytes(sha1(METADATA)));
    files.put(
        "/npm/" + NPM_PACKAGE,
        bytes(
            "{\"name\":\""
                + NPM_PACKAGE
                + "\",\"dist-tags\":{\"latest\":\"1.0.0\"},\"versions\":{\"1.0.0\":{\"name\":\""
                + NPM_PACKAGE
                + "\",\"version\":\"1.0.0\",\"dist\":{\"tarball\":\""
                + base
                + "/npm/"
                + NPM_PACKAGE
                + "/-/"
                + NPM_PACKAGE
                + "-1.0.0.tgz\"}}}}"));
    files.put("/go/" + GO_MODULE + "/@v/list", bytes(GO_LIST));
    server.createContext(
        "/",
        exchange -> {
          byte[] body = files.get(exchange.getRequestURI().getPath());
          if (body == null) {
            exchange.sendResponseHeaders(404, -1);
          } else {
            exchange.sendResponseHeaders(200, body.length);
            try (OutputStream out = exchange.getResponseBody()) {
              out.write(body);
            }
          }
          exchange.close();
        });
    server.start();
    return Map.of(
        "qits.artifacts.maven.proxy.upstream", base + "/maven",
        "qits.artifacts.npm.proxy.upstream", base + "/npm",
        "qits.artifacts.go.proxy.upstream", base + "/go",
        "qits.artifacts.go.sumdb.upstream", "http://localhost:1");
  }

  @Override
  public void stop() {
    if (server != null) {
      server.stop(0);
    }
  }

  private static byte[] bytes(String text) {
    return text.getBytes(StandardCharsets.UTF_8);
  }

  private static String sha1(String text) {
    try {
      return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-1").digest(bytes(text)));
    } catch (Exception e) {
      throw new IllegalStateException(e);
    }
  }
}
