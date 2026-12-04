package eu.wohlben.qits.mirror.gc;

import eu.wohlben.qits.artifacts.control.GoProxyProfile;
import eu.wohlben.qits.artifacts.control.GoRegistryCollection;
import eu.wohlben.qits.artifacts.entity.GoModuleFile;
import eu.wohlben.qits.artifacts.entity.GoProxyDocument;
import eu.wohlben.qits.artifacts.persistence.GoModuleFileRepository;
import eu.wohlben.qits.artifacts.persistence.GoProxyDocumentRepository;
import jakarta.inject.Inject;
import jakarta.inject.Singleton;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * The Go cache's facts (qits-3107): two kinds of cached identity, when each was last wanted, and how
 * a row goes. {@link MavenProxyEvictor}'s shape, for the same reasons.
 *
 * <ul>
 *   <li>A <b>cached file</b> — one {@code go_module_file} row and its blob, spelled {@code
 *       <module>@<version>.<kind>} ({@code .info}, {@code .mod} or {@code .zip}). A file is the
 *       unit, not a version: the go command reads the {@code .mod} of every version in the module
 *       graph but the {@code .zip} only of the ones it builds, and a cache repairs itself on the next
 *       request, so there is no half-version to prevent.
 *   <li>A <b>cached document</b> — one {@code go_proxy_document} row, spelled {@code <module>
 *       (list)} or {@code <module> (latest)}. A module path cannot contain a space, so the two
 *       spellings cannot collide.
 * </ul>
 *
 * <p>A file's effective access is {@code max(created_at, accessed_at)}. A document's is {@code
 * max(fetched_at, the newest access among that module's cached files)}, so the version list of a
 * module something still builds against is never evicted out from under it.
 *
 * <p>Rows leave only through {@link GoRegistryCollection}'s proxy doors, which refuse any repository
 * that is not a {@code go-proxy}.
 */
@Singleton
public class GoProxyEvictor implements CacheEvictor {

  /** The suffix of a cached {@code @v/list}'s identity. */
  public static final String LIST = " (" + GoProxyDocument.LIST + ")";

  /** The suffix of a cached {@code @latest}'s identity. */
  public static final String LATEST = " (" + GoProxyDocument.LATEST + ")";

  @Inject CacheRoots roots;
  @Inject GoModuleFileRepository files;
  @Inject GoProxyDocumentRepository documents;
  @Inject GoRegistryCollection go;

  @Override
  public String typeKey() {
    return GoProxyProfile.KEY;
  }

  @Override
  public List<CachedIdentity> enumerate() {
    List<CachedIdentity> candidates = new ArrayList<>();
    for (String repository : roots.of(typeKey())) {
      collect(repository, candidates);
    }
    return List.copyOf(candidates);
  }

  @Override
  public String note() {
    return "cached @v/list and @latest documents are text columns, not files. Evicting one frees its"
        + " row and reclaims 0 bytes on disk until a VACUUM FULL, which nothing here runs. The"
        + " reclaimed bytes on this line count cached module files and nothing else.";
  }

  /** Files first, then documents; either order is correct, the next request re-fetches. */
  @Override
  public Applied delete(EvictionPlan plan, GraceWindow grace) {
    List<JudgedIdentity> deleted = new ArrayList<>();
    List<JudgedIdentity> withheld = new ArrayList<>();
    List<String> errors = new ArrayList<>();
    for (JudgedIdentity dead : plan.dead()) {
      if (documentName(dead.identity()) == null) {
        deleteFile(dead, grace, deleted, withheld, errors);
      }
    }
    for (JudgedIdentity dead : plan.dead()) {
      if (documentName(dead.identity()) != null) {
        deleteDocument(dead, deleted, errors);
      }
    }
    return new Applied(deleted, withheld, errors);
  }

  private void collect(String repository, List<CachedIdentity> candidates) {
    Map<String, Instant> newestByModule = new HashMap<>();
    for (GoModuleFile row : files.<GoModuleFile>list("repository = ?1", repository)) {
      Instant access = latest(row.createdAt, row.accessedAt);
      newestByModule.merge(row.modulePath, access, GoProxyEvictor::later);
      candidates.add(
          new CachedIdentity(
              repository, fileIdentity(row.modulePath, row.version, row.kind), access,
              Set.of(row.blobId)));
    }
    for (Object[] row : documents.listCached(repository)) {
      String module = (String) row[0];
      String name = (String) row[1];
      Instant fetchedAt = (Instant) row[2];
      candidates.add(
          new CachedIdentity(
              repository,
              module + " (" + name + ")",
              later(fetchedAt, newestByModule.get(module)),
              // No blob: a document is a database row, not a file.
              Set.of()));
    }
  }

  static String fileIdentity(String module, String version, String kind) {
    return module + "@" + version + "." + kind;
  }

  /** {@code list} or {@code latest} for a document's identity, null for a file's. */
  private static String documentName(String identity) {
    if (identity.endsWith(LIST)) {
      return GoProxyDocument.LIST;
    }
    if (identity.endsWith(LATEST)) {
      return GoProxyDocument.LATEST;
    }
    return null;
  }

  private void deleteFile(
      JudgedIdentity dead,
      GraceWindow grace,
      List<JudgedIdentity> deleted,
      List<JudgedIdentity> withheld,
      List<String> errors) {
    String identity = dead.identity();
    // A module path holds no '@' and a kind holds no '.', so the last of each splits the identity.
    int at = identity.lastIndexOf('@');
    int dot = identity.lastIndexOf('.');
    if (at <= 0 || dot <= at) {
      errors.add(identity + ": not a cached go file identity");
      return;
    }
    String module = identity.substring(0, at);
    String version = identity.substring(at + 1, dot);
    String kind = identity.substring(dot + 1);
    try {
      GoModuleFile row = files.findOne(dead.repository(), module, version, kind).orElse(null);
      if (row == null) {
        errors.add(identity + ": no such cached row — the store moved since planning");
        return;
      }
      if (grace.withinGrace(row.blobId)) {
        withheld.add(dead);
        return;
      }
      go.evictProxiedFile(dead.repository(), module, version, kind);
      deleted.add(dead);
    } catch (RuntimeException failed) {
      errors.add(identity + ": " + failed.getMessage());
    }
  }

  /** A document names no blob, so it is never withheld by the grace window. */
  private void deleteDocument(
      JudgedIdentity dead, List<JudgedIdentity> deleted, List<String> errors) {
    String identity = dead.identity();
    String name = documentName(identity);
    String module = identity.substring(0, identity.length() - name.length() - 3);
    try {
      go.evictProxiedDocument(dead.repository(), module, name);
      deleted.add(dead);
    } catch (RuntimeException failed) {
      errors.add(identity + ": " + failed.getMessage());
    }
  }

  /** Creation counts as the first access. */
  private static Instant latest(Instant created, Instant accessed) {
    return accessed == null || accessed.isBefore(created) ? created : accessed;
  }

  private static Instant later(Instant one, Instant other) {
    if (one == null) {
      return other;
    }
    return other == null || other.isBefore(one) ? one : other;
  }
}
