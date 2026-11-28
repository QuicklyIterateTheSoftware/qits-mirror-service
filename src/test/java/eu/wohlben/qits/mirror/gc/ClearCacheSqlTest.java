package eu.wohlben.qits.mirror.gc;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import io.quarkus.test.junit.QuarkusTest;
import java.util.Arrays;
import org.junit.jupiter.api.Test;

/**
 * The README's "Clearing the cache" statement, run against this service's own migrated schema
 * (qits-2788).
 *
 * <p>On 2026-11-28 a cache truncate also took {@code blob_segment}, and the store refused every
 * write until a person put the row back. The README now names the cache tables and gives one
 * statement that empties exactly those. This suite proves that statement runs as written, leaves
 * the configuration alone and leaves the store able to store. It also proves that the mistake it
 * replaces, emptying {@code blob_segment} as well, now heals at the next store.
 */
@QuarkusTest
class ClearCacheSqlTest extends EvictionFixture {

  /** Verbatim from README.md, "Clearing the cache". Keep the two in step. */
  static final String CLEAR_THE_CACHE =
      "truncate blob, blob_content, blob_chunk,"
          + " npm_version, npm_dist_tag, npm_proxy_packument, npm_version_tombstone,"
          + " maven_artifact, maven_proxy_metadata,"
          + " oci_manifest, oci_tag, oci_mirror_tag_check,"
          + " artifact_record, artifact_metadata";

  @Test
  void theReadmeStatementEmptiesTheCacheAndTheStoreStillStores() {
    seedNpmCache();
    seedMavenCache();
    long roots = count("select count(*) from artifact_repository");
    long upstreams = count("select count(*) from oci_mirror_upstream");
    int open = openSegment();

    execute(CLEAR_THE_CACHE);

    assertEquals(0, count("select count(*) from blob"));
    assertEquals(0, count("select count(*) from maven_artifact"));
    assertEquals(0, count("select count(*) from npm_version"));
    assertEquals(roots, count("select count(*) from artifact_repository"), "configuration stays");
    assertEquals(upstreams, count("select count(*) from oci_mirror_upstream"));
    assertEquals(open, openSegment(), "the open segment is configuration, not cache");

    String blob = store(filled(4096, (byte) 7));
    assertTrue(blobStore.exists(blob));
  }

  @Test
  void aClearThatAlsoTookBlobSegmentHealsAtTheNextStore() {
    // The heal ships in the blob store library from 2026.1128.181044. Against an older pin this
    // case would only restate the outage, so it waits for the bump, which every release request's
    // fold brings, instead of failing a branch build that still runs the old pin.
    assumeTrue(libraryHeals(), "the pinned blob store predates the qits-2788 heal");
    String before = store(filled(4096, (byte) 8));
    int open = openSegment();

    execute(CLEAR_THE_CACHE + ", blob_segment");
    assertEquals(0, count("select count(*) from blob_segment"));

    String after = store(filled(4096, (byte) 9));

    assertTrue(blobStore.exists(after));
    assertTrue(!blobStore.exists(before), "the clear took the earlier blob");
    assertEquals(1, count("select count(*) from blob_segment"));
    assertEquals(open, openSegment(), "reopened on the highest partition, the one that was open");
  }

  private int openSegment() {
    return (int) count("select segment from blob_segment");
  }

  private static boolean libraryHeals() {
    try {
      return Arrays.stream(
              Class.forName("eu.wohlben.qits.blobstore.control.BlobSegments").getDeclaredMethods())
          .anyMatch(m -> m.getName().equals("healOpenSegment"));
    } catch (ClassNotFoundException e) {
      return false;
    }
  }
}
