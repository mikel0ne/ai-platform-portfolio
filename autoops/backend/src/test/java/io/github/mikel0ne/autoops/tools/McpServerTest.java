package io.github.mikel0ne.autoops.tools;

import dev.langchain4j.exception.RateLimitException;
import io.github.mikel0ne.autoops.error.NotFoundException;
import io.github.mikel0ne.autoops.k8s.K8sInspectionService;
import io.github.mikel0ne.autoops.security.AdminSecurityConfig;
import io.modelcontextprotocol.client.McpClient;
import io.modelcontextprotocol.client.McpSyncClient;
import io.modelcontextprotocol.client.transport.HttpClientStreamableHttpTransport;
import io.modelcontextprotocol.spec.McpSchema;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.test.context.bean.override.mockito.MockitoBean;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.when;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = "autoops.mcp.token=test-token")
class McpServerTest {

    @MockitoBean
    private K8sInspectionService k8s;

    @LocalServerPort
    private int port;

    private McpSyncClient client;

    @BeforeEach
    void connect() {
        client = McpClient.sync(HttpClientStreamableHttpTransport.builder("http://localhost:" + port)
                        .endpoint("/mcp")
                        .httpRequestCustomizer((request, method, uri, body, context) ->
                                request.header(AdminSecurityConfig.MCP_HEADER, "test-token"))
                        .build())
                .build();
        client.initialize();
    }

    @AfterEach
    void close() {
        client.closeGracefully();
    }

    @Test
    void every_tool_is_listed_as_read_only() {
        List<McpSchema.Tool> tools = client.listTools().tools();

        assertThat(tools).extracting(McpSchema.Tool::name).containsExactlyInAnyOrder("ping", "search_docs",
                "diagnose_pod", "list_pods", "list_workloads", "describe_pod", "list_events", "pod_logs", "query_logs");
        assertThat(tools).allSatisfy(tool -> {
            assertThat(tool.annotations().readOnlyHint()).isTrue();
            assertThat(tool.annotations().destructiveHint()).isFalse();
        });
    }

    @Test
    void a_tool_call_reaches_the_service_and_returns_its_result_as_text() {
        when(k8s.logs("autoops", "api-0", null, 200, false)).thenReturn("started");

        McpSchema.CallToolResult result = client.callTool(
                new McpSchema.CallToolRequest("pod_logs", Map.of("namespace", "autoops", "name", "api-0")));

        assertThat(result.isError()).isNotEqualTo(Boolean.TRUE);
        assertThat(((McpSchema.TextContent) result.content().get(0)).text())
                .contains("\"data\":\"started\"", "Untrusted data");
    }

    @Test
    void a_failure_reaches_the_client_without_the_answer_of_the_provider() {
        when(k8s.logs("autoops", "api-0", null, 200, false))
                .thenThrow(new IllegalStateException("graph failed", new RateLimitException("{\"error\":{\"code\":429,\"quotaId\":\"PerMinute\"}}")));

        assertThat(errorOf("api-0")).isEqualTo("The assistant is unavailable, try again in a few minutes");
    }

    @Test
    void a_mistake_of_the_caller_is_explained() {
        when(k8s.logs("autoops", "gone", null, 200, false)).thenThrow(new NotFoundException("Pod not found: autoops/gone"));

        assertThat(errorOf("gone")).isEqualTo("Pod not found: autoops/gone");
    }

    private String errorOf(String pod) {
        McpSchema.CallToolResult result = client.callTool(
                new McpSchema.CallToolRequest("pod_logs", Map.of("namespace", "autoops", "name", pod)));
        assertThat(result.isError()).isTrue();
        return ((McpSchema.TextContent) result.content().get(0)).text();
    }
}
