package group.cyt.common;

import static group.cyt.common.core.util.JsonUtils.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import group.cyt.common.core.config.GatewaySettings;
import group.cyt.common.core.exception.GatewayException;
import group.cyt.common.core.http.UpstreamHttp;
import group.cyt.common.core.persistence.GatewayStore;
import group.cyt.common.module.adapter.docusign.*;
import group.cyt.common.module.adapter.support.TokenCache;
import group.cyt.common.module.callback.controller.CallbackController;
import group.cyt.common.module.credential.service.CredentialService;
import group.cyt.common.module.gateway.service.CallLogService;
import group.cyt.common.module.registry.service.OperationRegistry;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.security.KeyPairGenerator;
import java.util.*;
import org.junit.jupiter.api.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.*;
import org.springframework.mock.env.MockEnvironment;

class DocusignDeliveryTest {
  final CredentialService credentials = mock(CredentialService.class);
  final DocusignPublisher publisher = mock(DocusignPublisher.class);
  final Map<String, Object> params =
      obj("business_type", "kol_contract", "business_id", "42", "request_id", "req-1");
  final Map<String, Object> payload =
      obj(
          "event",
          "envelope-completed",
          "data",
          obj(
              "accountId",
              "account",
              "envelopeId",
              "env-1",
              "envelopeSummary",
              obj("emailSubject", "private")));
  GatewayStore db;
  DocusignDelivery delivery;

  @BeforeEach
  void prepare() throws Exception {
    var ds =
        new DriverManagerDataSource(
            "jdbc:h2:mem:" + UUID.randomUUID() + ";MODE=PostgreSQL;DB_CLOSE_DELAY=-1");
    db = new GatewayStore(new JdbcTemplate(ds), new DataSourceTransactionManager(ds));
    String schema =
        Files.readString(
            Path.of("src/main/resources/db/migration/V20261215_001__docusign_delivery.sql"));
    for (String sql : schema.split("INSERT INTO gateway_grant")[0].split(";"))
      if (sql.contains("CREATE")) db.update(sql);
    when(credentials.resolve("DOCUSIGN_ENV", "")).thenReturn("demo");
    when(credentials.required("DOCUSIGN_ACCOUNT_ID", "")).thenReturn("account");
    when(publisher.enabled()).thenReturn(true);
    delivery = new DocusignDelivery(db, credentials, publisher);
  }

  @Test
  void verifyBeforeInsertAndRecoverEarlyNotification() {
    var settings = new GatewaySettings(new MockEnvironment());
    var controller =
        new CallbackController(
            null, null, delivery, credentials, settings, mock(CallLogService.class));
    var bytes = write(payload).getBytes(StandardCharsets.UTF_8);
    String secret = UUID.randomUUID().toString();
    when(credentials.resolve("DOCUSIGN_HMAC_KEY", "")).thenReturn(secret);
    String signature =
        Base64.getEncoder().encodeToString(hmac(secret.getBytes(StandardCharsets.UTF_8), bytes));
    assertEquals(
        401,
        assertThrows(GatewayException.class, () -> controller.webhook(null, bytes, "bad")).status);
    assertEquals(0, db.count("SELECT COUNT(*) FROM docusign_events"));
    assertEquals("accepted", at(controller.webhook(null, bytes, signature), "result"));
    assertEquals("duplicate", at(controller.webhook(null, bytes, signature), "result"));
    delivery.dispatch();
    verify(publisher, never()).publish(any());
    long id = delivery.reserve("demo", "account", "marketing", params);
    delivery.bind(id, "env-1", "sent");
    when(publisher.publish(any())).thenThrow(new IllegalStateException()).thenReturn("msg-1");
    retry();
    assertEquals("pending", state());
    retry();
    assertEquals("published", state());
    delivery.dispatch();
    verify(publisher, times(2))
        .publish(
            argThat(
                event ->
                    "marketing".equals(event.get("system"))
                        && "42".equals(event.get("business_id"))
                        && "envelope.completed".equals(event.get("event_type"))
                        && !write(event).contains("private")));
    assertEquals("completed", db.one("SELECT status FROM docusign_envelopes").get("status"));
  }

  private void retry() {
    db.update("UPDATE docusign_events SET next_attempt=CURRENT_TIMESTAMP");
    delivery.dispatch();
  }

  private String state() {
    return str(db.one("SELECT state FROM docusign_events"), "state");
  }

  @Test
  void conflictingCustomFieldsCannotRedirectMessages() {
    delivery.bind(delivery.reserve("demo", "account", "marketing", params), "env-1", "sent");
    map(payload.get("data"))
        .put("customFields", obj("textCustomFields", DocusignDelivery.fields("sales", params)));
    delivery.receive(payload, "trace");
    delivery.dispatch();
    assertEquals("conflict", state());
    verify(publisher, never()).publish(any());
    map(payload.get("data")).put("accountId", "other");
    assertThrows(GatewayException.class, () -> delivery.receive(payload, "x"));
  }

  @Test
  void adapterBindsRealRequestBeforeAnyReadAndPreservesTabs() throws Exception {
    var http = mock(UpstreamHttp.class);
    when(credentials.required("DOCUSIGN_INTEGRATION_KEY", "")).thenReturn("app");
    when(credentials.required("DOCUSIGN_USER_ID", "")).thenReturn("user");
    when(credentials.required("DOCUSIGN_PRIVATE_KEY", ""))
        .thenReturn(
            "-----BEGIN PRIVATE KEY-----\n"
                + Base64.getEncoder()
                    .encodeToString(
                        KeyPairGenerator.getInstance("RSA")
                            .generateKeyPair()
                            .getPrivate()
                            .getEncoded())
                + "\n-----END PRIVATE KEY-----");
    when(credentials.resolve("DOCUSIGN_BASE_URI", "")).thenReturn("");
    when(http.form(anyString(), anyMap(), anyMap()))
        .thenReturn(obj("access_token", "token", "expires_in", 3600));
    when(http.object(eq("POST"), endsWith("/envelopes"), anyMap(), any()))
        .thenReturn(obj("envelopeId", "env-1", "status", "sent"));
    var registry = new OperationRegistry(mock(GatewayStore.class));
    var adapter = new DocusignAdapter(credentials, http, new TokenCache(), delivery);
    var create = registry.get("docusign.envelopes.create");
    assertThrows(
        GatewayException.class,
        () -> adapter.invoke(create, obj("expected_environment", "prod"), "marketing"));
    params.put("expected_environment", "demo");
    params.put(
        "documents", List.of(obj("name", "a.pdf", "document_base64", "YQ==", "document_id", "1")));
    params.put(
        "recipients",
        List.of(
            obj(
                "name",
                "Company",
                "email",
                "company@example.invalid",
                "recipient_id",
                "1",
                "role_name",
                "Company"),
            obj(
                "name",
                "A",
                "email",
                "a@example.invalid",
                "recipient_id",
                "2",
                "role_name",
                "Influencer",
                "tabs",
                obj("signHereTabs", List.of(obj("anchorString", "here"))))));
    params.put(
        "carbon_copies",
        List.of(obj("name", "B", "email", "b@example.invalid", "recipient_id", "3")));
    params.put("reply_to_email", "reply@example.invalid");
    adapter.invoke(create, registry.validate(create, params), "marketing");
    verify(http)
        .object(
            eq("POST"),
            endsWith("/envelopes"),
            anyMap(),
            argThat(
                body ->
                    "here".equals(at(body, "recipients.signers.1.tabs.signHereTabs.0.anchorString"))
                        && "3".equals(at(body, "recipients.carbonCopies.0.recipientId"))
                        && "marketing".equals(at(body, "customFields.textCustomFields.0.value"))
                        && "reply@example.invalid"
                            .equals(at(body, "emailSettings.replyEmailAddressOverride"))));
    assertTrue(delivery.owns("demo", "account", "marketing", "env-1"));
    var page = List.<Object>of(obj("envelopeId", "env-1"), obj("envelopeId", "env-2"));
    assertEquals(Set.of("env-1"), delivery.ownedIds("demo", "account", "marketing", page));
    assertTrue(delivery.ownedIds("demo", "account", "sales", page).isEmpty());
    assertEquals("2", delivery.viewRecipient("demo", "account", "marketing", "env-1"));
    when(credentials.resolve("DOCUSIGN_RETURN_URL_MARKETING", ""))
        .thenReturn("https://example.invalid/contracts");
    when(http.object(eq("GET"), endsWith("/recipients"), anyMap(), isNull()))
        .thenReturn(
            obj(
                "signers",
                List.of(
                    obj("recipientId", "1", "name", "Company"),
                    obj("recipientId", "2", "name", "A", "email", "a@example.invalid"))));
    when(http.object(eq("POST"), endsWith("/views/recipient"), anyMap(), any()))
        .thenReturn(obj("url", "https://example.invalid/sign"));
    adapter.invoke(
        registry.get("docusign.envelopes.recipient_view"),
        obj("envelope_id", "env-1", "return_url", "https://example.invalid/contracts"),
        "marketing");
    verify(http)
        .object(
            eq("POST"),
            endsWith("/views/recipient"),
            anyMap(),
            argThat(
                body -> "2".equals(at(body, "recipientId")) && "A".equals(at(body, "userName"))));
    for (String op : List.of("get", "void", "download", "recipient_view")) {
      assertEquals(
          404,
          assertThrows(
                  GatewayException.class,
                  () ->
                      adapter.invoke(
                          registry.get("docusign.envelopes." + op),
                          obj("envelope_id", "env-1"),
                          "sales"))
              .status);
    }
    assertThrows(
        GatewayException.class,
        () -> adapter.invoke(create, registry.validate(create, params), "marketing"));
    verify(http, times(1)).object(eq("POST"), endsWith("/envelopes"), anyMap(), any());
  }

  @Test
  void pubsubUsesRoutingAttributesAndRequiresConfirmation() {
    var settings =
        new GatewaySettings(
            new MockEnvironment()
                .withProperty("DOCUSIGN_PUBSUB_TOPIC", "projects/test/topics/esign"));
    var http = mock(UpstreamHttp.class);
    when(http.json(eq("GET"), anyString(), anyMap(), isNull(), anyDouble()))
        .thenReturn(obj("access_token", "token"));
    when(http.json(eq("POST"), endsWith("/esign:publish"), anyMap(), any(), anyDouble()))
        .thenReturn(obj())
        .thenReturn(obj("messageIds", List.of("msg")));
    var pub = new DocusignPublisher(settings, new TokenCache(), http);
    var event =
        obj(
            "system",
            "marketing",
            "environment",
            "demo",
            "event_id",
            "key",
            "event_type",
            "envelope.sent");
    assertThrows(IllegalStateException.class, () -> pub.publish(event));
    assertEquals("msg", pub.publish(event));
    verify(http, times(2))
        .json(
            eq("POST"),
            anyString(),
            anyMap(),
            argThat(
                body ->
                    "marketing".equals(at(body, "messages.0.attributes.system"))
                        && event.equals(
                            read(
                                new String(
                                    Base64.getDecoder()
                                        .decode(at(body, "messages.0.data").toString()),
                                    StandardCharsets.UTF_8)))),
            anyDouble());
  }
}
