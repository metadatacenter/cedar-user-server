package org.metadatacenter.cedar.user.resources;

import com.fasterxml.jackson.databind.JsonNode;
import io.dropwizard.testing.DropwizardTestSupport;
import io.dropwizard.testing.ResourceHelpers;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.metadatacenter.cedar.user.UserServerApplication;
import org.metadatacenter.cedar.user.UserServerConfiguration;
import org.metadatacenter.bridge.CedarDataServices;
import org.metadatacenter.config.CedarConfig;
import org.metadatacenter.config.environment.CedarEnvironmentVariableProvider;
import org.metadatacenter.id.CedarUserId;
import org.metadatacenter.model.SystemComponent;
import org.metadatacenter.server.security.model.user.CedarUser;
import org.metadatacenter.server.security.model.user.CedarUserApiKey;
import org.metadatacenter.server.security.model.user.CedarUserRole;
import org.metadatacenter.server.security.model.user.CedarUserUIPreferences;
import org.metadatacenter.server.service.UserService;
import org.metadatacenter.util.json.JsonMapper;
import org.metadatacenter.util.test.EmbeddedCedarNeo4j;
import org.metadatacenter.util.test.TestAuthUtil;

import java.net.URI;
import java.time.OffsetDateTime;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

/**
 * The real-storage variant of the user profile tests: nothing is mocked. Authentication resolves
 * the API key through the Neo4j-backed user service against the in-process graph, and the
 * uiPreferences patch round-trips through the real Cypher layer. The in-memory variant
 * (UsersResourceTest) covers the same rules faster; this class proves the storage path.
 */
@Tag("integration")
public class UsersResourceNeo4jTest {

  private static final KeycloakStub KEYCLOAK;

  static {
    // Must run before the test support boots the server, which reads the Neo4j env vars.
    // Redis is redirected to a dead port: queue writes are best-effort, and this enforces that
    // no endpoint under test ever depends on a live Redis. OS-assigned server ports, so the test
    // instance never collides with a running dev server.
    // Keycloak is a local stub, so the summary's answers run on every machine.
    try {
      KEYCLOAK = KeycloakStub.start();
    } catch (Exception e) {
      throw new ExceptionInInitializerError(e);
    }
    Map<String, String> environment = new HashMap<>(KEYCLOAK.environment());
    environment.put("CEDAR_USER_HTTP_PORT", "0");
    environment.put("CEDAR_USER_ADMIN_PORT", "0");
    environment.put("CEDAR_REDIS_PERSISTENT_PORT", "1");
    EmbeddedCedarNeo4j.startAndRedirectEnvironment(environment);
  }

  public static final DropwizardTestSupport<UserServerConfiguration> SERVER =
      new DropwizardTestSupport<>(UserServerApplication.class, ResourceHelpers.resourceFilePath("test-config.yml"));

  private static final HttpClient CLIENT = HttpClient.newHttpClient();

  private static String authHeaderUser1;
  private static String authHeaderUser2;
  private static String authHeaderAdmin;
  private static String user1Uuid;
  private static String user2Uuid;

  @BeforeAll
  public static void oneTimeSetUp() throws Exception {
    SERVER.before();
    Map<String, String> environment = CedarEnvironmentVariableProvider.getFor(SystemComponent.SERVER_USER);
    CedarConfig cedarConfig = CedarConfig.getInstance(environment);

    // No in-memory user service here: the application's own Neo4j-backed service resolves the
    // seeded users from the embedded graph
    EmbeddedCedarNeo4j.seed(cedarConfig);

    authHeaderUser1 = TestAuthUtil.getTestUser1AuthHeader(cedarConfig);
    authHeaderUser2 = TestAuthUtil.getTestUser2AuthHeader(cedarConfig);
    authHeaderAdmin = TestAuthUtil.getAdminUserAuthHeader(cedarConfig);
    String user1Id = TestAuthUtil.getTestUser1(cedarConfig).getId();
    user1Uuid = user1Id.substring(user1Id.lastIndexOf('/') + 1);
    String user2Id = TestAuthUtil.getTestUser2(cedarConfig).getId();
    user2Uuid = user2Id.substring(user2Id.lastIndexOf('/') + 1);
    KEYCLOAK.holdUser(user1Uuid, 1_600_000_000_000L, "orcid", "0000-0002-1825-0097");
  }

  @AfterAll
  public static void oneTimeTearDown() {
    SERVER.after();
    KEYCLOAK.close();
  }

  private HttpResponse<String> get(String path, String authHeader) throws Exception {
    return CLIENT.send(HttpRequest.newBuilder()
        .uri(URI.create("http://localhost:" + SERVER.getLocalPort() + path))
        .header("Authorization", authHeader).GET().build(), HttpResponse.BodyHandlers.ofString());
  }

  /**
   * The summary joins the profile CEDAR stores with the account Keycloak holds: the display name from
   * the graph, and the creation time and each linked identity provider from Keycloak.
   */
  @Test
  public void theSummaryJoinsTheStoredProfileWithTheKeycloakAccount() throws Exception {
    HttpResponse<String> response = get("/users/" + user1Uuid + "/summary", authHeaderUser1);
    Assertions.assertEquals(200, response.statusCode(), response.body());
    JsonNode summary = JsonMapper.STRICT_MAPPER.readTree(response.body());
    Assertions.assertTrue(summary.path("userId").asText().endsWith("/" + user1Uuid), response.body());
    Assertions.assertEquals("Test1 User", summary.path("screenName").asText(), response.body());
    Assertions.assertEquals("2020-09-13T12:26:40Z", summary.path("createdAt").asText(), response.body());
    Assertions.assertEquals(1, summary.path("authenticationProviders").size(), response.body());
    Assertions.assertEquals("orcid", summary.at("/authenticationProviders/0/name").asText(), response.body());
    Assertions.assertEquals("0000-0002-1825-0097", summary.at("/authenticationProviders/0/id").asText(),
        response.body());
  }

  /** A user CEDAR stores and Keycloak does not hold is not found, with CEDAR's error body. */
  @Test
  public void aUserKeycloakDoesNotHoldIsNotFound() throws Exception {
    HttpResponse<String> response = get("/users/" + user2Uuid + "/summary", authHeaderAdmin);
    Assertions.assertEquals(404, response.statusCode(), response.body());
    Assertions.assertEquals("userNotFound", JsonMapper.STRICT_MAPPER.readTree(response.body()).path("errorKey").asText(),
        response.body());
    Assertions.assertTrue(KEYCLOAK.wasAskedFor(user2Uuid), "the lookup must have reached Keycloak");
  }

  private HttpResponse<String> request(String method, String body) throws Exception {
    HttpRequest.Builder builder = HttpRequest.newBuilder()
        .uri(URI.create("http://localhost:" + SERVER.getLocalPort() + "/users/" + user1Uuid))
        .header("Authorization", authHeaderUser1)
        .header("Content-Type", "application/json");
    if (body == null) {
      builder.GET();
    } else {
      builder.method(method, HttpRequest.BodyPublishers.ofString(body));
    }
    return CLIENT.send(builder.build(), HttpResponse.BodyHandlers.ofString());
  }

  @Test
  public void ownProfileIsServedFromTheGraph() throws Exception {
    HttpResponse<String> response = request("GET", null);
    Assertions.assertEquals(200, response.statusCode());
    Assertions.assertEquals("Test1", JsonMapper.STRICT_MAPPER.readTree(response.body()).get("firstName").asText());
  }

  @Test
  public void uiPreferencesPatchRoundTripsThroughTheGraph() throws Exception {
    HttpResponse<String> updated = request("PATCH", "{\"uiPreferences.stylesheet\": \"graph-test\"}");
    Assertions.assertEquals(200, updated.statusCode());

    HttpResponse<String> readBack = request("GET", null);
    Assertions.assertEquals("graph-test",
        JsonMapper.STRICT_MAPPER.readTree(readBack.body()).at("/uiPreferences/stylesheet").asText());
  }

  @Test
  public void theWorkspaceListingRoundTripsThroughTheGraph() throws Exception {
    String listing = "{\"resourceTypes\":[\"template\"],\"modified\":\"custom\",\"modifiedAfter\":\"2026-10-01\","
        + "\"modifiedBefore\":\"2026-10-23\",\"version\":\"latest\",\"sortBy\":\"lastUpdatedOnTS\","
        + "\"sortDirection\":\"desc\",\"foldersFirst\":true,\"viewMode\":\"list\","
        + "\"filters\":{\"publication_status\":\"draft\",\"owned_by\":\"me\"}}";
    HttpResponse<String> updated = request("PATCH", "{\"uiPreferences.workspace\": " + listing + "}");
    Assertions.assertEquals(200, updated.statusCode(), updated.body());

    HttpResponse<String> readBack = request("GET", null);
    Assertions.assertEquals(JsonMapper.STRICT_MAPPER.readTree(listing),
        JsonMapper.STRICT_MAPPER.readTree(readBack.body()).at("/uiPreferences/workspace"));
    Assertions.assertTrue(readBack.body().indexOf("\"publication_status\"") < readBack.body().indexOf("\"owned_by\""),
        "the filters must come back in the order they were set");

    HttpResponse<String> refused = request("PATCH", "{\"uiPreferences.workspace\": {\"viewMode\": \"tiles\"}}");
    Assertions.assertEquals(400, refused.statusCode());
  }

  @Test
  public void modificationsOutsideUiPreferencesAreRejected() throws Exception {
    String before = request("GET", null).body();
    HttpResponse<String> response = request("PATCH", "{\"firstName\": \"Changed\"}");
    Assertions.assertEquals(400, response.statusCode(), response.body());
    Assertions.assertEquals(before, request("GET", null).body(),
        "the refused change must have left the profile as it was");
  }

  private HttpResponse<String> send(String method, String path, String body) throws Exception {
    return send(method, path, body, authHeaderUser1);
  }

  private HttpResponse<String> send(String method, String path, String body, String authHeader) throws Exception {
    HttpRequest.Builder builder = HttpRequest.newBuilder()
        .uri(URI.create("http://localhost:" + SERVER.getLocalPort() + path))
        .header("Authorization", authHeader)
        .header("Content-Type", "application/json");
    builder.method(method, body == null
        ? HttpRequest.BodyPublishers.noBody()
        : HttpRequest.BodyPublishers.ofString(body));
    return CLIENT.send(builder.build(), HttpResponse.BodyHandlers.ofString());
  }

  private void assertForbiddenForUser2(String method, String path, String body) throws Exception {
    HttpResponse<String> response = send(method, path, body, authHeaderUser2);
    Assertions.assertEquals(403, response.statusCode(), method + " " + path + ": " + response.body());
  }

  @Test
  public void ordinaryUserCanNotAccessAnotherUsersIdScopedEndpoints() {
    String user1Path = "/users/" + user1Uuid;
    Assertions.assertAll(
        () -> assertForbiddenForUser2("GET", user1Path, null),
        () -> assertForbiddenForUser2("PATCH", user1Path, "{}"),
        () -> assertForbiddenForUser2("GET", user1Path + "/summary", null),
        () -> assertForbiddenForUser2("POST", user1Path + "/api-keys", "{}"),
        () -> assertForbiddenForUser2("POST", user1Path + "/api-keys/not-the-users-key/regenerate", null),
        () -> assertForbiddenForUser2("DELETE", user1Path + "/api-keys/not-the-users-key", null));
  }

  private static List<String> keyValues(String responseBody) throws Exception {
    List<String> values = new ArrayList<>();
    for (JsonNode key : JsonMapper.STRICT_MAPPER.readTree(responseBody).get("apiKeys")) {
      values.add(key.get("key").asText());
    }
    return values;
  }

  private static String keyIdForValue(String responseBody, String keyValue) throws Exception {
    for (JsonNode key : JsonMapper.STRICT_MAPPER.readTree(responseBody).get("apiKeys")) {
      if (keyValue.equals(key.get("key").asText())) {
        return key.get("id").asText();
      }
    }
    throw new AssertionError("No API key with the requested value was returned");
  }

  private static String keyValueForId(String responseBody, String keyId) throws Exception {
    for (JsonNode key : JsonMapper.STRICT_MAPPER.readTree(responseBody).get("apiKeys")) {
      if (keyId.equals(key.get("id").asText())) {
        return key.get("key").asText();
      }
    }
    throw new AssertionError("No API key with the requested id was returned");
  }

  private String keysPath() {
    return "/users/" + user1Uuid + "/api-keys";
  }

  /**
   * The key this class authenticates with. It is seeded as the user's only key and the auth header
   * was built from it once, so no test may delete or regenerate it.
   */
  private static String authApiKey() {
    return authHeaderUser1.substring(authHeaderUser1.lastIndexOf(' ') + 1);
  }

  /**
   * The key operations against the real Cypher layer. The in-memory variant proves the endpoint
   * rules; this proves that the transaction which reads the stored keys and writes them back in one
   * step does what the rules expect.
   */
  @Test
  public void apiKeysAreCreatedRotatedAndRemovedThroughTheGraph() throws Exception {
    // Identified by difference rather than by position. This method used to take the last key in
    // the response as the one it had just created, while its own later step notes that other tests
    // in this class add keys and the order between them is not fixed. When the graph returned the
    // credential last, the test acted on the key it authenticates with and its guard failed.
    List<String> beforeCreate = keyValues(send("GET", "/users/" + user1Uuid, null).body());
    HttpResponse<String> created = send("POST", keysPath(), "{\"description\": \"graph lifecycle\"}");
    Assertions.assertEquals(201, created.statusCode(), created.body());
    List<String> afterCreate = keyValues(created.body());
    List<String> addedByThisRequest = afterCreate.stream().filter(key -> !beforeCreate.contains(key)).toList();
    Assertions.assertEquals(1, addedByThisRequest.size(),
        "one POST must add exactly one key: " + created.body());
    String target = addedByThisRequest.get(0);
    Assertions.assertNotEquals(authApiKey(), target, "the test must not act on its own credential");
    String targetId = keyIdForValue(created.body(), target);
    Assertions.assertNotEquals(target, targetId, "the management id must not be the secret");

    HttpResponse<String> rotated = send("POST", keysPath() + "/" + targetId + "/regenerate", null);
    Assertions.assertEquals(200, rotated.statusCode(), rotated.body());
    List<String> afterRotate = keyValues(rotated.body());
    Assertions.assertEquals(afterCreate.size(), afterRotate.size(), rotated.body());
    Assertions.assertFalse(afterRotate.contains(target), "the rotated value must be gone: " + rotated.body());

    String rotatedValue = keyValueForId(rotated.body(), targetId);
    Assertions.assertEquals(targetId, keyIdForValue(rotated.body(), rotatedValue),
        "rotation must preserve the management id");
    HttpResponse<String> deleted = send("DELETE", keysPath() + "/" + targetId, null);
    Assertions.assertEquals(204, deleted.statusCode(), deleted.body());
    String afterDelete = send("GET", "/users/" + user1Uuid, null).body();
    Assertions.assertFalse(keyValues(afterDelete).contains(rotatedValue), afterDelete);

    // Every remaining key but the credential goes, so the refusal below is asked of a user who holds
    // exactly one. Other tests in this class add keys and the order between them is not fixed, so the
    // state has to be established here rather than assumed.
    String profile = send("GET", "/users/" + user1Uuid, null).body();
    for (String key : keyValues(profile)) {
      if (!key.equals(authApiKey())) {
        Assertions.assertEquals(204,
            send("DELETE", keysPath() + "/" + keyIdForValue(profile, key), null).statusCode());
      }
    }

    // Down to the credential itself, which must be refused rather than leaving no working key — and
    // the refusal is what lets this class keep authenticating afterwards.
    String authKeyId = keyIdForValue(send("GET", "/users/" + user1Uuid, null).body(), authApiKey());
    HttpResponse<String> last = send("DELETE", keysPath() + "/" + authKeyId, null);
    Assertions.assertEquals(400, last.statusCode(), last.body());
    Assertions.assertEquals(List.of(authApiKey()), keyValues(send("GET", "/users/" + user1Uuid, null).body()),
        "the refused delete must have left the credential in place");
  }

  /**
   * Every concurrently created key survives.
   *
   * <p>This is the property the transaction buys. Each request used to read the user at
   * authentication time, append to that copy, and write the whole user back, so two creations that
   * overlapped both wrote a list built from the same starting point and the later write dropped the
   * earlier key — while its caller had already been handed it in a 200 and would find it
   * authenticated nothing. The keys are now read and written inside one transaction per request, and
   * the writes serialize on the user node.
   */
  @Test
  public void concurrentlyCreatedKeysAllSurvive() throws Exception {
    int concurrent = 6;
    List<String> beforeKeys = keyValues(send("GET", "/users/" + user1Uuid, null).body());

    ExecutorService pool = Executors.newFixedThreadPool(concurrent);
    CountDownLatch releaseTogether = new CountDownLatch(1);
    List<Future<HttpResponse<String>>> responses = new ArrayList<>();
    try {
      for (int i = 0; i < concurrent; i++) {
        int n = i;
        responses.add(pool.submit(() -> {
          releaseTogether.await();
          return send("POST", keysPath(), "{\"description\": \"concurrent " + n + "\"}");
        }));
      }
      releaseTogether.countDown();
      for (Future<HttpResponse<String>> response : responses) {
        Assertions.assertEquals(201, response.get(30, TimeUnit.SECONDS).statusCode());
      }
    } finally {
      pool.shutdownNow();
    }

    List<String> afterKeys = keyValues(send("GET", "/users/" + user1Uuid, null).body());
    Assertions.assertEquals(beforeKeys.size() + concurrent, afterKeys.size(),
        "every concurrently created key should be stored, none overwritten: " + afterKeys);
    Assertions.assertTrue(afterKeys.containsAll(beforeKeys), "the keys held beforehand must survive");
  }

  /**
   * Disabling a key withdraws access. Authentication matches the secret against the stored key list,
   * which holds the disabled keys too, so the flag has to be read where the match is made. It was not,
   * and a key marked disabled still read its owner's profile — every one of that owner's live secrets
   * included — and still created enabled keys of its own.
   */
  @Test
  public void aDisabledApiKeyAuthenticatesNothing() throws Exception {
    UserService users = CedarDataServices.getInstance().getNeoUserService();
    CedarUserId userId = CedarUserId.build(TestAuthUtil.getTestUser1(
        CedarConfig.getInstance(CedarEnvironmentVariableProvider.getFor(SystemComponent.SERVER_USER))).getId());
    CedarUserApiKey disabledKey = new CedarUserApiKey();
    String keyId = UUID.randomUUID().toString();
    disabledKey.setId(keyId);
    disabledKey.setKey("disabled-" + UUID.randomUUID());
    disabledKey.setServiceName("CEDAR");
    disabledKey.setDescription("Withdrawn credential");
    disabledKey.setCreationDate(OffsetDateTime.now());
    disabledKey.setEnabled(false);
    Assertions.assertFalse(users.addApiKey(userId, disabledKey, 20).isError());

    try {
      String disabledHeader = "apiKey " + disabledKey.getKey();
      String userPath = "/users/" + user1Uuid;

      Assertions.assertAll(
          () -> Assertions.assertEquals(401, send("GET", userPath, null, disabledHeader).statusCode(),
              "a disabled key read the profile it belongs to"),
          () -> Assertions.assertEquals(401, send("GET", userPath + "/summary", null, disabledHeader).statusCode()),
          () -> Assertions.assertEquals(401,
              send("POST", keysPath(), "{\"description\": \"issued by a disabled key\"}", disabledHeader)
                  .statusCode(),
              "a disabled key issued a new key"),
          () -> Assertions.assertEquals(200, send("GET", userPath, null, authHeaderUser1).statusCode(),
              "the enabled credential must keep working"));

      Assertions.assertTrue(keyValues(send("GET", userPath, null).body()).contains(disabledKey.getKey()),
          "the disabled key is still the user's to see and to re-enable");
    } finally {
      users.deleteApiKey(userId, keyId);
    }
  }

  @Test
  public void internalUserWritesTouchOnlyTheirOwnedProperties() throws Exception {
    UserService users = CedarDataServices.getInstance().getNeoUserService();
    CedarUserId userId = CedarUserId.build(TestAuthUtil.getTestUser1(
        CedarConfig.getInstance(CedarEnvironmentVariableProvider.getFor(SystemComponent.SERVER_USER))).getId());
    CedarUser before = users.findUser(userId);

    String originalHomeFolder = before.getHomeFolderId();
    List<CedarUserRole> originalRoles = new ArrayList<>(before.getRoles());
    List<String> originalPermissions = new ArrayList<>(before.getPermissions());
    String originalKeys = JsonMapper.STRICT_MAPPER.writeValueAsString(before.getApiKeys());
    CedarUserUIPreferences originalPreferences = JsonMapper.STRICT_MAPPER.readValue(
        JsonMapper.STRICT_MAPPER.writeValueAsString(before.getUiPreferences()), CedarUserUIPreferences.class);
    String originalPreferencesJson = JsonMapper.STRICT_MAPPER.writeValueAsString(originalPreferences);

    try {
      Assertions.assertFalse(users.setHomeFolderId(userId, "https://repo.metadatacenter.org/folders/atomic-test")
          .isError());
      CedarUser afterHomeFolder = users.findUser(userId);
      Assertions.assertEquals(originalKeys, JsonMapper.STRICT_MAPPER.writeValueAsString(afterHomeFolder.getApiKeys()));
      Assertions.assertEquals(originalRoles, afterHomeFolder.getRoles());
      Assertions.assertEquals(originalPermissions, afterHomeFolder.getPermissions());
      Assertions.assertEquals(originalPreferencesJson,
          JsonMapper.STRICT_MAPPER.writeValueAsString(afterHomeFolder.getUiPreferences()));

      Assertions.assertFalse(users.replaceRolesAndPermissions(userId, List.of(), List.of()).isError());
      CedarUser afterAuthorization = users.findUser(userId);
      Assertions.assertTrue(afterAuthorization.getRoles().isEmpty());
      Assertions.assertTrue(afterAuthorization.getPermissions().isEmpty());
      Assertions.assertEquals(originalKeys, JsonMapper.STRICT_MAPPER.writeValueAsString(afterAuthorization.getApiKeys()));
      Assertions.assertEquals(originalPreferencesJson,
          JsonMapper.STRICT_MAPPER.writeValueAsString(afterAuthorization.getUiPreferences()));

      CedarUserUIPreferences replacementPreferences = JsonMapper.STRICT_MAPPER.readValue(originalPreferencesJson,
          CedarUserUIPreferences.class);
      replacementPreferences.setStylesheet("atomic-test");
      Assertions.assertFalse(users.replaceUiPreferences(userId, replacementPreferences).isError());
      CedarUser afterPreferences = users.findUser(userId);
      Assertions.assertEquals("atomic-test", afterPreferences.getUiPreferences().getStylesheet());
      Assertions.assertEquals(originalKeys, JsonMapper.STRICT_MAPPER.writeValueAsString(afterPreferences.getApiKeys()));
      Assertions.assertTrue(afterPreferences.getRoles().isEmpty());
      Assertions.assertTrue(afterPreferences.getPermissions().isEmpty());
    } finally {
      users.setHomeFolderId(userId, originalHomeFolder);
      users.replaceRolesAndPermissions(userId, originalRoles, originalPermissions);
      users.replaceUiPreferences(userId, originalPreferences);
    }
  }

}
