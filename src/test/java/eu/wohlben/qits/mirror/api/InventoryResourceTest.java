package eu.wohlben.qits.mirror.api;

import static io.restassured.RestAssured.given;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import eu.wohlben.qits.mirror.contracts.ContractProfile;
import eu.wohlben.qits.mirror.contracts.ProviderStates;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import io.quarkus.test.security.TestSecurity;
import io.restassured.path.json.JsonPath;
import jakarta.inject.Inject;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * The node mirrors' digest inventory (qits-3020): who may read it, what it names, and that a paged
 * read gives the same list as one page. In the contract application, whose store the provider states
 * own, so emptying the image cache touches no other test's rows.
 */
@QuarkusTest
@TestProfile(ContractProfile.class)
class InventoryResourceTest {

  private static final String DOOR = "/mirror/api/inventory/digests";

  @Inject ProviderStates states;

  @Test
  void anAnonymousCallerIsRefused() {
    given().when().get(DOOR).then().statusCode(401);
  }

  @Test
  @TestSecurity(user = "reader", roles = "qits:user")
  void anIdentityWithoutAReadRoleIsRefused() {
    given().when().get(DOOR).then().statusCode(403);
  }

  @Test
  @TestSecurity(user = "node-mirror", roles = "qits:agent")
  void theNodeMirrorsCredentialReadsTheWholeListPageByPage() {
    // Two images: two manifests, two configs, two layers, all distinct.
    states.setUp(ProviderStates.A_MIRROR_HOLDING_A_PINNED_AND_AN_UNPINNED_TAG);

    JsonPath whole = given().when().get(DOOR).then().statusCode(200).extract().jsonPath();
    List<String> all = whole.getList("digests", String.class);
    assertEquals(6, all.size(), all.toString());
    assertNull(whole.get("next"));
    assertEquals(all.stream().sorted().toList(), all, "ascending");
    all.forEach(digest -> assertTrue(digest.matches("sha256:[0-9a-f]{64}"), digest));

    List<String> paged = new ArrayList<>();
    String after = null;
    int pages = 0;
    do {
      var request = given().queryParam("limit", 4);
      if (after != null) {
        request = request.queryParam("after", after);
      }
      JsonPath page = request.when().get(DOOR).then().statusCode(200).extract().jsonPath();
      paged.addAll(page.getList("digests", String.class));
      after = page.get("next");
      pages++;
    } while (after != null && pages < 10);
    assertEquals(2, pages);
    assertEquals(all, paged);
  }

  @Test
  @TestSecurity(user = "node-mirror", roles = "qits:agent")
  void anEmptyMirrorListsNothing() {
    states.setUp(ProviderStates.THE_DEFAULT_CACHES);
    given()
        .when()
        .get(DOOR)
        .then()
        .statusCode(200)
        .body(org.hamcrest.Matchers.equalTo("{\"digests\":[],\"next\":null}"));
  }

  @Test
  @TestSecurity(user = "operator", roles = "qits:admin")
  void aLimitBelowOneIsRefusedAndOneAboveTheCapIsCapped() {
    given().queryParam("limit", 0).when().get(DOOR).then().statusCode(400);
    given().queryParam("limit", "x").when().get(DOOR).then().statusCode(400);
    given().queryParam("limit", 100000).when().get(DOOR).then().statusCode(200);
  }
}
