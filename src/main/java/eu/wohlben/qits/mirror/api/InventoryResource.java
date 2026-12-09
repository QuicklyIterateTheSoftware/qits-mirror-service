package eu.wohlben.qits.mirror.api;

import jakarta.annotation.security.RolesAllowed;
import jakarta.inject.Inject;
import jakarta.ws.rs.GET;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.QueryParam;
import jakarta.ws.rs.WebApplicationException;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;
import java.util.List;
import org.eclipse.microprofile.openapi.annotations.Operation;
import org.eclipse.microprofile.openapi.annotations.media.Schema;
import org.eclipse.microprofile.openapi.annotations.parameters.Parameter;

/**
 * {@code GET /mirror/api/inventory/digests?after=<cursor>&limit=<n>}: every OCI digest this mirror
 * still holds, paged, for the node mirrors (qits-3020). See {@link MirrorDigestInventory} for what it
 * names and why.
 *
 * <p>The answer is {@code {"digests": ["sha256:..."], "next": "<cursor>" | null}}, the shape
 * qits-artifacts' {@code /artifacts/api/inventory/digests} answers too, so a node reads both the same
 * way. Paging is keyset: {@code next} is the last digest of the page, passed back as {@code after},
 * and {@code null} on the last page. Only a list read to its end is the whole store, and a node
 * deletes nothing on anything less.
 *
 * <p><b>Guarded by roles, unlike the explorer listings</b>: the node mirror's own credential is
 * {@code qits:agent}, an operator reads it as {@code qits:admin}, and a platform job as {@code
 * qits:system}. A read, so it is no operator door and admits no desk role.
 */
@Path("/inventory/digests")
@Produces(MediaType.APPLICATION_JSON)
public class InventoryResource {

  /** The largest page, and the page when no limit is asked for. */
  public static final int MAX_LIMIT = 5000;

  @Inject MirrorDigestInventory inventory;

  /** One page of the inventory. */
  public record DigestsPage(
      @Schema(description = "sha256:<hex>, ascending") List<String> digests,
      @Schema(description = "The after of the next page; null on the last page", nullable = true)
          String next) {}

  @GET
  @Operation(
      operationId = "listInventoryDigests",
      summary = "Inventory of held OCI digests",
      description =
          "Every OCI digest this mirror still holds: each cached manifest and every config, layer and"
              + " child manifest it reaches. What a node mirror reads to drop the images this"
              + " service's GC removed. Paged by keyset: pass the page's next as after until next is"
              + " null; only a list read to its end is the whole store.")
  @RolesAllowed({"qits:admin", "qits:agent", "qits:system"})
  public DigestsPage list(
      @Parameter(description = "The next of the page before; absent for the first page")
          @QueryParam("after")
          String after,
      @Parameter(description = "Entries per page, 1 to 5000; more is read as 5000")
          @QueryParam("limit")
          String limit) {
    MirrorDigestInventory.Page page = inventory.page(after, limitOf(limit));
    List<String> digests = page.digests();
    return new DigestsPage(digests, page.more() ? digests.get(digests.size() - 1) : null);
  }

  private static int limitOf(String raw) {
    if (raw == null || raw.isBlank()) {
      return MAX_LIMIT;
    }
    int limit;
    try {
      limit = Integer.parseInt(raw.trim());
    } catch (NumberFormatException e) {
      limit = 0;
    }
    if (limit < 1) {
      throw new WebApplicationException(
          Response.status(Response.Status.BAD_REQUEST)
              .type(MediaType.TEXT_PLAIN)
              .entity("limit must be a whole number from 1 to " + MAX_LIMIT)
              .build());
    }
    return Math.min(limit, MAX_LIMIT);
  }
}
