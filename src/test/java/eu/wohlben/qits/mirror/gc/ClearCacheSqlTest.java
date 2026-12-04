package eu.wohlben.qits.mirror.gc;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.Test;

/**
 * The README's "Clearing the cache" statement, run against this service's own migrated schema
 * (qits-2788).
 *
 * <p>On 2026-11-28 a cache truncate also took {@code blob_segment}, and the store refused every
 * write until a person put the row back. Since qits-2791 there is no such table: the open segment
 * is the highest {@code blob_chunk} partition, and a truncate empties partitions without detaching
 * any. This suite proves the README's statement runs as written, leaves the configuration alone and
 * leaves the store able to store and roll.
 */
@QuarkusTest
class ClearCacheSqlTest extends EvictionFixture {

  /** Verbatim from README.md, "Clearing the cache". Keep the two in step. */
  static final String CLEAR_THE_CACHE =
      "truncate blob, blob_content, blob_chunk,"
          + " npm_version, npm_dist_tag, npm_proxy_packument, npm_version_tombstone,"
          + " maven_artifact, maven_proxy_metadata,"
          + " go_module_file, go_module_version, go_proxy_document,"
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
    assertEquals(open, openSegment(), "a truncate keeps every partition, so the open one stays");
    assertEquals(0, count("select count(*) from pg_class where relname = 'blob_segment'"));

    String blob = store(filled(4096, (byte) 7));
    assertTrue(blobStore.exists(blob));
    assertEquals(open, count("select min(segment) from blob_chunk"), "stored into the open segment");
  }

  private int openSegment() {
    return (int) count("select blob_open_segment()");
  }
}
