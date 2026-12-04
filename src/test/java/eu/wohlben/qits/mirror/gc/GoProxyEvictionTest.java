package eu.wohlben.qits.mirror.gc;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import eu.wohlben.qits.artifacts.control.GoProxyProfile;
import io.quarkus.test.junit.QuarkusTest;
import jakarta.inject.Inject;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;

/**
 * The Go cache's rule (qits-3107): cold files and cold documents go, one at a time, and a module's
 * {@code @v/list} stays while any file of that module is warm.
 */
@QuarkusTest
class GoProxyEvictionTest extends EvictionFixture {

  private static final Duration WINDOW = Duration.ofDays(90);

  private static final String MODULE_LIST = GO_MODULE + GoProxyEvictor.LIST;
  private static final String OTHER_LIST = GO_OTHER_MODULE + GoProxyEvictor.LIST;

  @Inject GoProxyEvictor evictor;

  private final CacheEviction engine = new CacheEviction();

  @Test
  void onlyTheGoCachesRowsAreEnumerated() throws Exception {
    seedNpmCache();
    seedMavenCache();
    seedGoCache();

    EvictionPlan plan = engine.plan(evictor, WINDOW, Instant.now());

    assertEquals(GoProxyProfile.KEY, evictor.typeKey());
    assertEquals(
        List.of(GO_COLD_ZIP, MODULE_LIST, GO_WARM_MOD, GO_OTHER_MOD, OTHER_LIST).stream()
            .sorted()
            .toList(),
        Stream.concat(plan.dead().stream(), plan.kept().stream())
            .map(JudgedIdentity::identity)
            .sorted()
            .toList());
    assertTrue(
        Stream.concat(plan.dead().stream(), plan.kept().stream())
            .allMatch(identity -> GO_CACHE.equals(identity.repository())));
  }

  @Test
  void aColdFileGoesAndAWarmFileKeepsItselfAndItsModulesList() throws Exception {
    seedGoCache();

    EvictionPlan plan = engine.plan(evictor, WINDOW, Instant.now());

    assertEquals(
        List.of(GO_COLD_ZIP, GO_OTHER_MOD, OTHER_LIST).stream().sorted().toList(),
        identities(plan.dead()).stream().sorted().toList());
    assertEquals(
        List.of(GO_WARM_MOD, MODULE_LIST).stream().sorted().toList(),
        identities(plan.kept()).stream().sorted().toList());
  }

  @Test
  void evictionDeletesTheRowsAndLeavesTheBlobsToTheSweep() throws Exception {
    GoCache cache = seedGoCache();

    EvictionPlan plan = engine.plan(evictor, WINDOW, Instant.now());
    CacheEvictor.Applied applied = evictor.delete(plan, blobId -> false);

    assertEquals(List.of(), applied.errors());
    assertEquals(3, applied.deleted().size());
    goFiles.getEntityManager().clear();
    assertTrue(goFiles.findOne(GO_CACHE, GO_MODULE, "v1.3.0", "zip").isEmpty());
    assertTrue(goFiles.findOne(GO_CACHE, GO_OTHER_MODULE, "v0.21.0", "mod").isEmpty());
    assertTrue(goDocuments.findOne(GO_CACHE, GO_OTHER_MODULE, "list").isEmpty());
    assertTrue(goFiles.findOne(GO_CACHE, GO_MODULE, "v1.6.0", "mod").isPresent());
    assertTrue(goDocuments.findOne(GO_CACHE, GO_MODULE, "list").isPresent());
    assertTrue(blobStore.exists(cache.coldZip()), "the blob is the sweep's question, not this one");
  }

  @Test
  void aFileInsideTheGraceWindowIsWithheldAndADocumentIsNot() throws Exception {
    seedGoCache();

    EvictionPlan plan = engine.plan(evictor, WINDOW, Instant.now());
    CacheEvictor.Applied applied = evictor.delete(plan, blobId -> true);

    assertEquals(
        List.of(GO_COLD_ZIP, GO_OTHER_MOD).stream().sorted().toList(),
        identities(applied.withheldByGraceWindow()).stream().sorted().toList());
    assertEquals(List.of(OTHER_LIST), identities(applied.deleted()));
  }

  @Test
  void theCensusCountsTheGoFilesSoTheSweepKeepsTheirBlobs() throws Exception {
    GoCache cache = seedGoCache();

    assertEquals(
        java.util.Set.of(cache.coldZip(), cache.warmMod(), cache.otherMod()),
        census.take().live(GoProxyProfile.KEY).keySet());
    EvictionPlan plan = engine.plan(evictor, Duration.ofDays(3650), Instant.now());
    assertEquals(List.of(), identities(plan.dead()));
    assertEquals(census.take().live(GoProxyProfile.KEY).keySet(), plan.blobsRetained());
  }
}
