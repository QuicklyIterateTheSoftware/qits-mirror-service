package eu.wohlben.qits.mirror.api;

import eu.wohlben.qits.artifacts.control.OciManifestFootprints;
import eu.wohlben.qits.artifacts.persistence.OciManifestRepository;
import eu.wohlben.qits.blobstore.entity.ArtifactRepository;
import eu.wohlben.qits.blobstore.persistence.ArtifactRepositoryRepository;
import eu.wohlben.qits.db.DbRetry;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import java.util.ArrayList;
import java.util.List;
import java.util.NavigableSet;
import java.util.TreeSet;

/**
 * Every OCI digest this mirror still holds, for the node mirrors (qits-3020).
 *
 * <p>A node mirror caches images pulled through {@code /v2/<slug>/} by digest alone. Sync is pull,
 * never push: a node may be offline when this service's GC runs, so it reads this list whole
 * afterwards and drops every digest it holds that the list (and qits-artifacts' list) no longer
 * names.
 *
 * <p><b>The list is the manifest closure, the same one the GC keeps by.</b> Every {@code
 * oci_manifest} row and everything it reaches — its config and layers, or an index's child
 * manifests and theirs — read through {@link OciManifestFootprints}, which is what {@code
 * MirrorBlobCensus} counts as live for {@code OCI_MIRROR} and so what {@code MirrorBlobSweep}
 * spares. A tag the GC drops takes its manifest with it on the next sweep, and the blobs only that
 * manifest reached on the sweep after; at every step this list names exactly what is still kept.
 *
 * <p><b>A failed read is a failure</b>, as in {@link MirrorExplorer}: an empty list here would tell
 * every node to delete its whole image cache.
 */
@ApplicationScoped
public class MirrorDigestInventory {

  @Inject ArtifactRepositoryRepository repositories;
  @Inject OciManifestRepository manifests;
  @Inject OciManifestFootprints footprints;

  /** One page: the digests ({@code sha256:<hex>}, ascending) after {@code after}, and whether more follow. */
  public record Page(List<String> digests, boolean more) {}

  /**
   * The digests after the cursor, at most {@code limit}.
   *
   * @param after the last digest of the page before, or null for the first page
   * @param limit the page size, at least 1
   */
  public Page page(String after, int limit) {
    NavigableSet<String> all = DbRetry.call("list the mirror's held OCI digests", this::all);
    NavigableSet<String> rest = after == null || after.isEmpty() ? all : all.tailSet(after, false);
    List<String> digests = new ArrayList<>(Math.min(limit, rest.size()));
    for (String digest : rest) {
      if (digests.size() == limit) {
        return new Page(digests, true);
      }
      digests.add(digest);
    }
    return new Page(digests, false);
  }

  private NavigableSet<String> all() {
    NavigableSet<String> all = new TreeSet<>();
    for (ArtifactRepository repository : repositories.<ArtifactRepository>listAll()) {
      footprints
          .union(manifests.listByRepository(repository.name))
          .keySet()
          .forEach(id -> all.add(id.startsWith("sha256:") ? id : "sha256:" + id));
    }
    return all;
  }
}
