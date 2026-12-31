package com.example.notifications.delivery;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.anyCollection;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.example.notifications.persistence.DeliveryOutcome;
import com.example.notifications.security.ActiveUserDirectory;
import com.example.notifications.taskapi.AccessCheck;
import com.example.notifications.taskapi.TaskApiClient;
import com.example.notifications.taskapi.TaskApiUnavailableException;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/** T097: generic private Broadcast through the gateway route, rechecks, outcomes and key handling. */
class RealtimePublisherTest {

    static final String KEY = "sb_secret_test_only_0123456789";
    static final UUID USER = UUID.fromString("7d3c1f1e-2f53-4bb6-9a0e-1b0a6a4f2c11");
    static final long TASK = 42;
    /** Above JavaScript's safe-integer limit: must stay an exact decimal string. */
    static final long SIGNAL = 9_007_199_254_740_993L;
    static final Instant OCCURRED = Instant.parse("2026-12-31T10:15:30.123456Z");
    static final Instant NOW = Instant.parse("2026-12-31T12:00:00Z");

    record Received(String method, String path, String query, String apikey, String authorization, String body) {
    }

    HttpServer server;
    final List<Received> received = new CopyOnWriteArrayList<>();
    final AtomicInteger status = new AtomicInteger(202);
    ActiveUserDirectory directory;
    TaskApiClient taskApi;

    @BeforeEach
    void start() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", exchange -> {
            received.add(new Received(exchange.getRequestMethod(), exchange.getRequestURI().getPath(),
                    exchange.getRequestURI().getRawQuery(), exchange.getRequestHeaders().getFirst("apikey"),
                    exchange.getRequestHeaders().getFirst("Authorization"),
                    new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8)));
            exchange.sendResponseHeaders(status.get(), -1);
            exchange.close();
        });
        server.start();
        directory = mock(ActiveUserDirectory.class);
        when(directory.status(USER)).thenReturn(ActiveUserDirectory.Status.ACTIVE);
        taskApi = mock(TaskApiClient.class);
        when(taskApi.checkAccess(anyCollection())).thenReturn(Set.of(new AccessCheck(TASK, USER)));
    }

    @AfterEach
    void stop() {
        server.stop(0);
    }

    URI url() {
        return URI.create("http://127.0.0.1:" + server.getAddress().getPort() + RealtimePublisher.GATEWAY_BROADCAST_PATH);
    }

    RealtimePublisher publisher(String key) {
        return new RealtimePublisher(url(), key, directory, taskApi, RealtimePublisher.defaultHttpClient(),
                Clock.fixed(NOW, ZoneOffset.UTC));
    }

    DeliveryOutcome publish() {
        return publisher(KEY).publish(SIGNAL, USER, TASK, OCCURRED, 1);
    }

    @Test
    void sendsOneGenericPrivateMessageToTheOwnUserTopicThroughTheGatewayRoute() {
        assertThat(publish()).isEqualTo(new DeliveryOutcome.Sent("broadcast_accepted"));

        assertThat(received).hasSize(1);
        Received request = received.getFirst();
        assertThat(request.method()).isEqualTo("POST");
        assertThat(request.path()).isEqualTo("/realtime/v1/api/broadcast");
        assertThat(request.query()).isNull();
        assertThat(request.apikey()).isEqualTo(KEY);
        assertThat(request.authorization()).as("no browser or bearer Authorization mixed in").isNull();

        JsonNode body = JsonMapper.builder().build().readTree(request.body());
        assertThat(body.propertyNames()).containsExactly("messages");
        assertThat(body.get("messages")).hasSize(1);
        JsonNode message = body.get("messages").get(0);
        assertThat(message.propertyNames()).containsExactlyInAnyOrder("topic", "event", "private", "payload");
        assertThat(message.get("topic").asString()).isEqualTo("user:" + USER);
        assertThat(message.get("event").asString()).isEqualTo("inbox.changed");
        assertThat(message.get("private").isBoolean()).isTrue();
        assertThat(message.get("private").asBoolean()).isTrue();
        JsonNode payload = message.get("payload");
        assertThat(payload.propertyNames()).containsExactlyInAnyOrder("signalId", "occurredAt");
        assertThat(payload.get("signalId").isString()).isTrue();
        assertThat(payload.get("signalId").asString()).isEqualTo("9007199254740993");
        assertThat(Instant.parse(payload.get("occurredAt").asString())).isEqualTo(OCCURRED);
        assertThat(request.body()).doesNotContain(Long.toString(TASK) + "\"", "title", "count");
    }

    @Test
    void retriesUseTheSameSignalId() {
        status.set(503);
        assertThat(publish()).isInstanceOf(DeliveryOutcome.Retry.class);
        status.set(202);
        assertThat(publish()).isInstanceOf(DeliveryOutcome.Sent.class);
        assertThat(received).extracting(Received::body).hasSize(2).allMatch(b -> b.equals(received.getFirst().body()));
    }

    @Test
    void inactiveRecipientIsSuppressedWithoutPublishing() {
        when(directory.status(USER)).thenReturn(ActiveUserDirectory.Status.INACTIVE);
        assertThat(publish()).isEqualTo(new DeliveryOutcome.Suppressed("recipient_inactive"));
        assertThat(received).isEmpty();
    }

    @Test
    void unavailableDirectoryIsRetriedWithoutPublishing() {
        when(directory.status(USER)).thenReturn(ActiveUserDirectory.Status.UNAVAILABLE);
        assertThat(publish()).isEqualTo(new DeliveryOutcome.Retry(NOW.plusSeconds(1), "dependency_unavailable"));
        assertThat(received).isEmpty();
    }

    @Test
    void revokedTaskAccessIsSuppressedWithoutPublishing() {
        when(taskApi.checkAccess(anyCollection())).thenReturn(Set.of());
        assertThat(publish()).isEqualTo(new DeliveryOutcome.Suppressed("access_revoked"));
        assertThat(received).isEmpty();
    }

    @Test
    void unavailableTaskApiIsRetriedWithoutPublishing() {
        when(taskApi.checkAccess(anyCollection())).thenThrow(new TaskApiUnavailableException("down", null));
        assertThat(publish()).isInstanceOf(DeliveryOutcome.Retry.class);
        assertThat(received).isEmpty();
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "  "})
    void missingKeyIsRetriedWithoutPublishing(String key) {
        assertThat(publisher(key).publish(SIGNAL, USER, TASK, OCCURRED, 3))
                .isEqualTo(new DeliveryOutcome.Retry(NOW.plusSeconds(4), "publisher_not_configured"));
        assertThat(received).isEmpty();
    }

    @ParameterizedTest
    @CsvSource({
        "401, realtime_unauthorized", "403, realtime_unauthorized", "429, realtime_unavailable",
        "500, realtime_unavailable", "503, realtime_unavailable"})
    void transientOrCredentialFailuresAreRetried(int code, String expected) {
        status.set(code);
        assertThat(publish()).isEqualTo(new DeliveryOutcome.Retry(NOW.plusSeconds(1), expected));
    }

    @Test
    void otherClientErrorsFailVisibly() {
        status.set(400);
        assertThat(publish()).isEqualTo(new DeliveryOutcome.Failed("realtime_rejected"));
    }

    @Test
    void unreachableGatewayIsRetried() {
        server.stop(0);
        assertThat(publish()).isEqualTo(new DeliveryOutcome.Retry(NOW.plusSeconds(1), "realtime_unreachable"));
    }

    @ParameterizedTest
    @ValueSource(strings = {
        "http://realtime:4000/api/broadcast", "http://api-gw:8000/realtime/v1/api/broadcast?apikey=x",
        "http://user:pw@api-gw:8000/realtime/v1/api/broadcast", "ws://api-gw:8000/realtime/v1/api/broadcast",
        "http://api-gw:8000/realtime/v1/websocket"})
    void refusesAnyUrlButTheGatewayBroadcastRoute(String url) {
        assertThatThrownBy(() -> new RealtimePublisher(URI.create(url), KEY, directory, taskApi,
                RealtimePublisher.defaultHttpClient(), Clock.systemUTC()))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageNotContaining(KEY);
    }

    @Test
    void neverShowsTheKey() {
        assertThat(publisher(KEY).toString()).doesNotContain(KEY).contains("<redacted>");
    }
}
