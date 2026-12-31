package com.example.gateway;

import java.io.IOException;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.time.Duration;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.reactive.server.WebTestClient;
import reactor.core.publisher.Mono;
import reactor.netty.DisposableServer;
import reactor.netty.http.server.HttpServer;

/**
 * A stopped upstream (here the notification service) is an unavailable dependency: the gateway
 * answers with the contract's 503 DEPENDENCY_UNAVAILABLE problem, never a generic 500.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = "management.server.port=0")
class UnavailableUpstreamTest {

    static final TestTokens TOKENS = new TestTokens();
    /** Serves only the JWKS, so tokens validate while the routed upstreams are down. */
    static final DisposableServer SUPABASE = HttpServer.create().host("127.0.0.1").port(0)
            .route(routes -> routes.get("/jwks", (req, res) -> res.header("Content-Type", "application/json")
                    .sendString(Mono.just(TOKENS.jwks()))))
            .bindNow();
    static final int CLOSED_PORT = closedPort();

    @LocalServerPort
    int port;

    WebTestClient client;

    @DynamicPropertySource
    static void upstreams(DynamicPropertyRegistry registry) {
        registry.add("TASK_API_URL", () -> "http://127.0.0.1:" + CLOSED_PORT);
        registry.add("NOTIFICATIONS_URL", () -> "http://127.0.0.1:" + CLOSED_PORT);
        registry.add("SUPABASE_GATEWAY_URL", () -> "http://127.0.0.1:" + SUPABASE.port());
        registry.add("auth.jwks-uri", () -> "http://127.0.0.1:" + SUPABASE.port() + "/jwks");
        registry.add("auth.issuer", () -> TestTokens.ISSUER);
        registry.add("gateway.allowed-origin", () -> GatewayIntegrationTest.ORIGIN);
    }

    @AfterAll
    static void stopStubs() {
        SUPABASE.disposeNow();
    }

    @BeforeEach
    void client() {
        client = WebTestClient.bindToServer().baseUrl("http://127.0.0.1:" + port).responseTimeout(Duration.ofSeconds(10)).build();
    }

    @Test
    void aStoppedNotificationServiceIsADependencyUnavailableProblem() {
        expectDependencyUnavailable("/api/v1/notifications/unread-count");
    }

    @Test
    void aStoppedTaskApiIsADependencyUnavailableProblem() {
        expectDependencyUnavailable("/api/v1/tasks");
    }

    private void expectDependencyUnavailable(String uri) {
        client.get().uri(uri).header(HttpHeaders.AUTHORIZATION, "Bearer " + TOKENS.valid()).exchange()
                .expectStatus().isEqualTo(HttpStatus.SERVICE_UNAVAILABLE)
                .expectHeader().contentType(MediaType.APPLICATION_PROBLEM_JSON)
                .expectHeader().valueEquals(HttpHeaders.CACHE_CONTROL, "no-store")
                .expectBody()
                .jsonPath("$.status").isEqualTo(503)
                .jsonPath("$.code").isEqualTo("DEPENDENCY_UNAVAILABLE")
                .jsonPath("$.detail").value(detail -> org.assertj.core.api.Assertions.assertThat(String.valueOf(detail))
                        .doesNotContain("127.0.0.1").doesNotContain("Connection refused"));
    }

    private static int closedPort() {
        try (ServerSocket socket = new ServerSocket(0, 1, InetAddress.getLoopbackAddress())) {
            return socket.getLocalPort();
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
    }
}
