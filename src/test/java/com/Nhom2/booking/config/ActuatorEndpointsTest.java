package com.Nhom2.booking.config;

import org.junit.jupiter.api.Test;
import org.springframework.boot.test.autoconfigure.actuate.observability.AutoConfigureObservability;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalManagementPort;
import org.springframework.boot.test.web.server.LocalServerPort;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Boots the whole app on random ports (with the test database, like {@code BackendcuoikyApplicationTests}) to check
 * what monitoring exposes where: health probes on the public port, metrics only on the internal management port.
 * Tests switch metrics export off by default, so {@code @AutoConfigureObservability} turns the Prometheus endpoint
 * back on, as in production.
 */
@AutoConfigureObservability(tracing = false)
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = "management.server.port=0")
class ActuatorEndpointsTest {

    private final HttpClient http = HttpClient.newHttpClient();

    @LocalServerPort
    private int serverPort;

    @LocalManagementPort
    private int managementPort;

    @Test
    void healthProbesAnswerOnThePublicPortWithoutAToken() throws Exception {
        for (String probe : List.of("/livez", "/readyz")) {
            HttpResponse<String> response = get(serverPort, probe);

            assertThat(response.statusCode()).as(probe).isEqualTo(200);
            assertThat(response.body()).as(probe).isEqualTo("{\"status\":\"UP\"}");
        }
    }

    @Test
    void prometheusMetricsAreServedOnTheManagementPortOnly() throws Exception {
        get(serverPort, "/livez"); // one request, so the HTTP timer has something to report

        HttpResponse<String> metrics = get(managementPort, "/actuator/prometheus");

        assertThat(metrics.statusCode()).isEqualTo(200);
        assertThat(metrics.body()).contains(
                "jvm_memory_used_bytes",
                "hikaricp_connections_active",
                "application=\"backendcuoiky\"",
                // Histogram buckets: the dashboard computes the 95th percentile response time from them
                "http_server_requests_seconds_bucket");

        HttpResponse<String> publicPort = get(serverPort, "/actuator/prometheus");
        assertThat(publicPort.statusCode()).isNotEqualTo(200);
        assertThat(publicPort.body()).doesNotContain("jvm_memory_used_bytes");
    }

    @Test
    void sensitiveActuatorEndpointsStayClosedEvenOnTheManagementPort() throws Exception {
        for (String endpoint : List.of("env", "beans", "configprops", "heapdump", "threaddump", "loggers", "mappings")) {
            // 404 when not exposed, 403 from Spring Security if someone exposes it later without opening it up.
            assertThat(get(managementPort, "/actuator/" + endpoint).statusCode()).as(endpoint).isIn(403, 404);
        }
    }

    private HttpResponse<String> get(int port, String path) throws IOException, InterruptedException {
        HttpRequest request = HttpRequest.newBuilder(URI.create("http://localhost:" + port + path)).GET().build();
        return http.send(request, HttpResponse.BodyHandlers.ofString());
    }
}
