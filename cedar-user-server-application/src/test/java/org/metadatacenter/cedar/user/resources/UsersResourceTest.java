package org.metadatacenter.cedar.user.resources;

import com.fasterxml.jackson.databind.JsonNode;
import io.dropwizard.testing.DropwizardTestSupport;
import io.dropwizard.testing.ResourceHelpers;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DynamicTest;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestFactory;
import org.metadatacenter.bridge.CedarDataServices;
import org.metadatacenter.cedar.user.UserServerApplication;
import org.metadatacenter.cedar.user.UserServerConfiguration;
import org.metadatacenter.config.CedarConfig;
import org.metadatacenter.config.environment.CedarEnvironmentSource;
import org.metadatacenter.config.environment.CedarEnvironmentVariableProvider;
import org.metadatacenter.model.SystemComponent;
import org.metadatacenter.util.json.JsonMapper;
import org.metadatacenter.util.test.TestAuthUtil;
import org.metadatacenter.util.test.RouteSurface;
import org.metadatacenter.util.test.ResourceRegistration;
import org.metadatacenter.util.test.TestHttpClient;

import java.net.URI;
import java.io.IOException;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;

/**
 * Endpoint tests for the user profile resource, running with no live backend: authentication and
 * the user store are served by the in-memory user service. The profile-ownership rules and the
 * uiPreferences patch semantics (shared with the Neo4j-backed service through UserServiceUtil)
 * are exercised through real HTTP requests against the booted application. The summary endpoint's
 * success response needs a Keycloak responder (covered with {@link KeycloakStub} in
 * {@link UsersResourceNeo4jTest}); this fixture covers its authorization, not-found and
 * unavailable-Keycloak responses.
 */
@Tag("integration")
public class UsersResourceTest {

  static {
    // Must run before the test support boots the server, which reads the port env vars.
    // OS-assigned server ports, so the test instance never collides with a running dev server.
    Map<String, String> environment = new HashMap<>(CedarEnvironmentSource.getAll());
    environment.put("CEDAR_USER_HTTP_PORT", "0");
    environment.put("CEDAR_USER_ADMIN_PORT", "0");
    environment.put("CEDAR_NEO4J_HOST", "127.0.0.1");
    environment.put("CEDAR_NEO4J_BOLT_PORT", "1");
    environment.put("CEDAR_HOST", "localhost:1");
    CedarEnvironmentSource.setOverride(environment);
  }

  public static final DropwizardTestSupport<UserServerConfiguration> SERVER =
      new DropwizardTestSupport<>(UserServerApplication.class, ResourceHelpers.resourceFilePath("test-config.yml"));

  private static final HttpClient CLIENT = HttpClient.newHttpClient();

  private static CedarConfig cedarConfig;
  private static String authHeaderUser1;
  private static String authHeaderUser2;
  private static String authHeaderAdmin;
  private static String user1Uuid;
  private static String user2Uuid;

  @BeforeAll
  public static void oneTimeSetUp() throws Exception {
    SERVER.before();
    Map<String, String> environment = CedarEnvironmentVariableProvider.getFor(SystemComponent.SERVER_USER);
    cedarConfig = CedarConfig.getInstance(environment);

    // Replace the Neo4j-backed user service for authentication and for the resource's own store
    TestAuthUtil.installInMemoryUserService(cedarConfig);
    UsersResource.injectUserService(TestAuthUtil.getInMemoryUserService(cedarConfig));

    authHeaderUser1 = TestAuthUtil.getTestUser1AuthHeader(cedarConfig);
    authHeaderUser2 = TestAuthUtil.getTestUser2AuthHeader(cedarConfig);
    authHeaderAdmin = TestAuthUtil.getAdminUserAuthHeader(cedarConfig);
    user1Uuid = lastSegment(TestAuthUtil.getTestUser1(cedarConfig).getId());
    user2Uuid = lastSegment(TestAuthUtil.getTestUser2(cedarConfig).getId());
  }

  @AfterAll
  public static void oneTimeTearDown() {
    SERVER.after();
  }

  private static String lastSegment(String id) {
    return id.substring(id.lastIndexOf('/') + 1);
  }

  @TestFactory
  Stream<DynamicTest> everyBusinessRouteRequiresUserCredentials() throws IOException {
    var config = SERVER.getEnvironment().jersey().getResourceConfig();
    List<Object> components = new ArrayList<>();
    components.addAll(config.getInstances());
    components.addAll(config.getSingletons());
    components.addAll(config.getClasses());
    components.addAll(config.getResources());
    // Shared index, health and diagnostic resources are outside this package. No business route
    // is public; new registered resource classes and methods join the probes automatically.
    List<Class<?>> resources = ResourceRegistration.assertComplete(UserServerApplication.class,
        "org.metadatacenter.cedar.user.resources", components);
    List<RouteSurface.Endpoint> endpoints = RouteSurface.endpoints(resources);
    Assertions.assertFalse(endpoints.isEmpty(), "The authentication inventory must not be empty");
    Assertions.assertEquals(endpoints.size(), endpoints.stream().map(RouteSurface.Endpoint::key).distinct().count(),
        "Business endpoints must have unique method/path identities");
    return endpoints.stream().flatMap(endpoint -> Stream.of(false, true).map(invalidCredential ->
        DynamicTest.dynamicTest(endpoint.key() + (invalidCredential ? " / invalid user" : " / missing user"), () -> {
          // Use actual UUID-shaped path parameters so a binding error cannot stand in for auth.
          String path = endpoint.fullPath.contains("{user_id}")
              ? endpoint.fullPath.replace("{user_id}", user1Uuid).replace("{id}", "00000000-0000-0000-0000-000000000000")
              : endpoint.fullPath.replace("{id}", user1Uuid);
          HttpRequest.Builder builder = HttpRequest.newBuilder()
              .uri(URI.create("http://127.0.0.1:" + SERVER.getLocalPort() + path))
              .timeout(Duration.ofSeconds(5))
              .header("Content-Type", RouteSurface.contentTypeFor(endpoint));
          if (invalidCredential) {
            builder.header("Authorization", "apiKey 00000000-0000-0000-0000-000000000000");
          }
          boolean hasBody = List.of("POST", "PUT", "PATCH").contains(endpoint.verb);
          builder.method(endpoint.verb, hasBody ? HttpRequest.BodyPublishers.ofString("{}")
              : HttpRequest.BodyPublishers.noBody());
          Assertions.assertEquals(401, TestHttpClient.send(builder.build()).statusCode(), endpoint.key());
        })));
  }

  private HttpResponse<String> request(String method, String uuid, String body) throws Exception {
    HttpRequest.Builder builder = HttpRequest.newBuilder()
        .uri(URI.create("http://localhost:" + SERVER.getLocalPort() + "/users/" + uuid))
        .timeout(Duration.ofSeconds(5))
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
  public void ownProfileIsServed() throws Exception {
    HttpResponse<String> response = request("GET", user1Uuid, null);
    Assertions.assertEquals(200, response.statusCode());
    JsonNode user = JsonMapper.STRICT_MAPPER.readTree(response.body());
    Assertions.assertEquals("Test1", user.get("firstName").asText());
    Assertions.assertFalse(user.has("_id"), "The Mongo _id field must not be exposed");
  }

  @Test
  public void graphOutageReturnsSanitizedServiceUnavailable() throws Exception {
    // Authentication stays in memory, while the resource is briefly restored to the application's
    // real Neo4j service. This separates a dependency failure in the operation from a failure to
    // authenticate the test request.
    UsersResource.injectUserService(CedarDataServices.getInstance().getNeoUserService());
    try {
      HttpResponse<String> response = request(
          "PATCH", user1Uuid, "{\"uiPreferences.stylesheet\": \"unavailable\"}");

      Assertions.assertEquals(503, response.statusCode(), response.body());
      JsonNode error = JsonMapper.STRICT_MAPPER.readTree(response.body());
      Assertions.assertEquals("SERVICE_UNAVAILABLE", error.path("status").asText(), response.body());
      Assertions.assertEquals("Neo4j is unavailable", error.path("message").asText(), response.body());
      Assertions.assertTrue(error.path("originalException").isMissingNode()
          || error.path("originalException").isNull(), response.body());
      Assertions.assertTrue(error.path("sourceException").isMissingNode()
          || error.path("sourceException").isNull(), response.body());
      Assertions.assertFalse(response.body().contains("127.0.0.1"), response.body());
    } finally {
      UsersResource.injectUserService(TestAuthUtil.getInMemoryUserService(cedarConfig));
    }
  }

  @Test
  public void otherProfileReadIsForbidden() throws Exception {
    HttpResponse<String> response = request("GET", user2Uuid, null);
    Assertions.assertEquals(403, response.statusCode());
    Assertions.assertTrue(response.body().contains("readOtherProfileForbidden"));
  }

  @Test
  public void otherProfileUpdateIsForbidden() throws Exception {
    HttpResponse<String> response = request("PATCH", user2Uuid, "{}");
    Assertions.assertEquals(403, response.statusCode());
  }

  private HttpResponse<String> get(String path, String authHeader) throws Exception {
    HttpRequest request = HttpRequest.newBuilder()
        .uri(URI.create("http://localhost:" + SERVER.getLocalPort() + path))
        .header("Authorization", authHeader)
        .GET()
        .build();
    return CLIENT.send(request, HttpResponse.BodyHandlers.ofString());
  }

  /**
   * The summary is not public among logged-in users. It carries each federated identity provider and
   * the account id held there — the user's identifier at Google or ORCID — and this endpoint alone in
   * the resource asked nothing about who was calling.
   *
   * <p>Refused before Keycloak is consulted, which is why this runs without one.
   */
  @Test
  public void otherUserSummaryIsForbidden() throws Exception {
    HttpResponse<String> response = get("/users/" + user2Uuid + "/summary", authHeaderUser1);
    Assertions.assertEquals(403, response.statusCode(), response.body());
    Assertions.assertTrue(response.body().contains("readOtherProfileForbidden"), response.body());
  }

  /**
   * A user administrator still reads any summary, which is what keeps provenance display names
   * working: UserSummaryCache resolves them for arbitrary users as the built-in admin. Asserted
   * through an unknown id, so the answer proves the caller passed the authorization gate and was
   * stopped by the lookup rather than by permission — and so the assertion needs no Keycloak.
   *
   * <p>USER_READ belongs to the userAdministrator role, which cedar-main.yml grants to builtInAdmin
   * and not to a normal user.
   */
  @Test
  public void aUserAdministratorReachesTheLookupAndAnUnknownUserIsNotFound() throws Exception {
    HttpResponse<String> response =
        get("/users/00000000-0000-0000-0000-000000000000/summary", authHeaderAdmin);
    Assertions.assertEquals(404, response.statusCode(), response.body());
    Assertions.assertTrue(response.body().contains("userNotFound"), response.body());
  }

  @Test
  public void keycloakOutageReturnsSanitizedServiceUnavailable() throws Exception {
    HttpResponse<String> response = get("/users/" + user1Uuid + "/summary", authHeaderUser1);

    Assertions.assertEquals(503, response.statusCode(), response.body());
    JsonNode error = JsonMapper.STRICT_MAPPER.readTree(response.body());
    Assertions.assertEquals("SERVICE_UNAVAILABLE", error.path("status").asText(), response.body());
    Assertions.assertEquals("Keycloak is unavailable", error.path("message").asText(), response.body());
    Assertions.assertTrue(error.path("originalException").isMissingNode()
        || error.path("originalException").isNull(), response.body());
    Assertions.assertTrue(error.path("sourceException").isMissingNode()
        || error.path("sourceException").isNull(), response.body());
    Assertions.assertFalse(response.body().contains("localhost"), response.body());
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

  private String ownKeysPath() {
    return "/users/" + user1Uuid + "/api-keys";
  }

  /**
   * The key these tests authenticate with. It is the user's only seeded key and the auth header was
   * built from it once, so no test may delete or regenerate it: doing so revokes the credential the
   * rest of the class depends on. Every test below either adds a key or acts on one it added.
   */
  private static String authApiKey() {
    return authHeaderUser1.substring(authHeaderUser1.lastIndexOf(' ') + 1);
  }

  @Test
  public void malformedKeyDescriptionsCannotCreateCredentials() throws Exception {
    List<String> before = keyValues(send("GET", "/users/" + user1Uuid, null).body());
    for (String body : List.of("[]", "42", "true", "\"text\"", "null",
        "{\"description\":42}", "{\"description\":false}",
        "{\"description\":[]}", "{\"description\":{}}", "{\"unexpected\":true}")) {
      HttpResponse<String> rejected = send("POST", ownKeysPath(), body);
      Assertions.assertEquals(400, rejected.statusCode(), body + ": " + rejected.body());
    }
    Assertions.assertEquals(before, keyValues(send("GET", "/users/" + user1Uuid, null).body()));
  }

  @Test
  public void anApiKeyIsCreatedAndListedAgainstTheUser() throws Exception {
    List<String> before = keyValues(send("GET", "/users/" + user1Uuid, null).body());

    HttpResponse<String> created = send("POST", ownKeysPath(), "{\"description\": \"a test key\"}");
    Assertions.assertEquals(201, created.statusCode(), created.body());
    String location = created.headers().firstValue("Location").orElse(null);
    Assertions.assertNotNull(location, "creating a sub-resource must say where it is: " + created.body());
    Assertions.assertTrue(location.contains(ownKeysPath() + "/"),
        "Location should name the new key under the keys path, was: " + location);

    List<String> after = keyValues(created.body());
    Assertions.assertEquals(before.size() + 1, after.size(), created.body());
    Assertions.assertTrue(after.containsAll(before), "the existing keys must survive: " + created.body());
    for (JsonNode key : JsonMapper.STRICT_MAPPER.readTree(created.body()).get("apiKeys")) {
      Assertions.assertTrue(key.hasNonNull("id"), "every API key must expose a management id: " + created.body());
      Assertions.assertNotEquals(key.get("key").asText(), key.get("id").asText(),
          "the management id must not be the secret: " + created.body());
    }

    // The key the caller was handed is the key the store holds. The change is applied to the stored
    // list now, rather than to the copy the request arrived with and wrote back whole.
    List<String> readBack = keyValues(send("GET", "/users/" + user1Uuid, null).body());
    Assertions.assertEquals(after, readBack, "the created key must be present on a fresh read");
  }

  @Test
  public void regeneratingAKeyReplacesItsValueAndKeepsTheCount() throws Exception {
    String createdBody = send("POST", ownKeysPath(), "{\"description\": \"to be rotated\"}").body();
    List<String> before = keyValues(createdBody);
    String target = before.get(before.size() - 1);
    Assertions.assertNotEquals(authApiKey(), target, "the test must not rotate its own credential");
    String targetId = keyIdForValue(createdBody, target);

    HttpResponse<String> secretInPath = send("POST", ownKeysPath() + "/" + target + "/regenerate", null);
    Assertions.assertEquals(404, secretInPath.statusCode(),
        "management lookup must not accept the credential as an identifier: " + secretInPath.body());

    HttpResponse<String> rotated = send("POST", ownKeysPath() + "/" + targetId + "/regenerate", null);
    Assertions.assertEquals(200, rotated.statusCode(), rotated.body());

    List<String> after = keyValues(rotated.body());
    Assertions.assertEquals(before.size(), after.size(), rotated.body());
    Assertions.assertFalse(after.contains(target), "the old value must be revoked: " + rotated.body());
    Assertions.assertTrue(JsonMapper.STRICT_MAPPER.readTree(rotated.body()).get("apiKeys").findValuesAsText("id")
        .contains(targetId), "rotation must preserve the management id: " + rotated.body());
  }

  @Test
  public void anUnknownKeyIdIsNotFound() throws Exception {
    HttpResponse<String> response = send("DELETE", ownKeysPath() + "/nosuchkeyid", null);
    Assertions.assertEquals(404, response.statusCode(), response.body());
    Assertions.assertFalse(response.body().contains("nosuchkeyid"), response.body());
  }

  @Test
  public void mePathsIdentifyTheCaller() throws Exception {
    HttpResponse<String> profile = send("GET", "/users/me", null);
    Assertions.assertEquals(200, profile.statusCode(), profile.body());
    String ownId = JsonMapper.STRICT_MAPPER.readTree(send("GET", "/users/" + user1Uuid, null).body()).path("@id").asText();
    Assertions.assertTrue(ownId.endsWith("/" + user1Uuid), ownId);
    Assertions.assertEquals(ownId, JsonMapper.STRICT_MAPPER.readTree(profile.body()).path("@id").asText(), profile.body());

    HttpResponse<String> created = send("POST", "/users/me/api-keys", "{\"description\": \"through me\"}");
    Assertions.assertEquals(201, created.statusCode(), created.body());
    List<String> values = keyValues(created.body());
    String keyId = keyIdForValue(created.body(), values.get(values.size() - 1));
    Assertions.assertEquals(200, send("POST", "/users/me/api-keys/" + keyId + "/regenerate", null).statusCode());
    Assertions.assertEquals(204, send("DELETE", "/users/me/api-keys/" + keyId, null).statusCode());
    Assertions.assertEquals(values.size() - 1, keyValues(send("GET", "/users/me", null).body()).size());
  }

  @Test
  public void anAnonymousMeIsRefusedWith401() throws Exception {
    HttpResponse<String> response = CLIENT.send(HttpRequest.newBuilder()
        .uri(URI.create("http://localhost:" + SERVER.getLocalPort() + "/users/me")).GET().build(),
        HttpResponse.BodyHandlers.ofString());
    Assertions.assertEquals(401, response.statusCode(), response.body());
  }

  /**
   * Reduced to a single enabled key, the delete is refused — which is also why this test can run at
   * all: the key it finally aims at is the one it authenticates with, and the refusal leaves it
   * intact.
   */
  @Test
  public void theLastEnabledKeyCanNotBeDeleted() throws Exception {
    String authKey = authApiKey();
    String profile = send("GET", "/users/" + user1Uuid, null).body();
    for (String key : keyValues(profile)) {
      if (!key.equals(authKey)) {
        String keyId = keyIdForValue(profile, key);
        Assertions.assertEquals(204, send("DELETE", ownKeysPath() + "/" + keyId, null).statusCode());
      }
    }

    String authKeyId = keyIdForValue(send("GET", "/users/" + user1Uuid, null).body(), authKey);
    HttpResponse<String> last = send("DELETE", ownKeysPath() + "/" + authKeyId, null);
    Assertions.assertEquals(400, last.statusCode(), last.body());
    Assertions.assertEquals(List.of(authKey), keyValues(send("GET", "/users/" + user1Uuid, null).body()),
        "the refused delete must have left the key in place");
  }

  @Test
  public void uiPreferencesCanBePatched() throws Exception {
    HttpResponse<String> response = request("PATCH", user1Uuid, "{\"uiPreferences.stylesheet\": \"smoke-test\"}");
    Assertions.assertEquals(200, response.statusCode());
    JsonNode user = JsonMapper.STRICT_MAPPER.readTree(response.body());
    Assertions.assertEquals("smoke-test", user.at("/uiPreferences/stylesheet").asText());
  }

  /**
   * A preference change used to be a PUT. The route now takes PATCH alone, and a PUT is refused as
   * a method the route does not allow, leaving the profile unchanged.
   */
  @Test
  public void aPutToTheProfileIsNotAllowed() throws Exception {
    String before = send("GET", "/users/" + user1Uuid, null).body();
    HttpResponse<String> response = request("PUT", user1Uuid, "{\"uiPreferences.stylesheet\": \"put-test\"}");
    Assertions.assertEquals(405, response.statusCode(), response.body());
    Assertions.assertEquals(before, send("GET", "/users/" + user1Uuid, null).body(),
        "the refused PUT must have left the profile as it was");
  }

  @Test
  public void modificationsOutsideUiPreferencesAreRejected() throws Exception {
    String before = send("GET", "/users/" + user1Uuid, null).body();
    HttpResponse<String> response = request("PATCH", user1Uuid, "{\"firstName\": \"Changed\"}");
    Assertions.assertEquals(400, response.statusCode(), response.body());
    Assertions.assertEquals(before, send("GET", "/users/" + user1Uuid, null).body(),
        "the refused change must have left the profile as it was");
  }

}
