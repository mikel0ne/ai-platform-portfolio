package io.github.mikel0ne.autoops.tools;

import io.modelcontextprotocol.server.McpServerFeatures.SyncToolSpecification;
import io.modelcontextprotocol.spec.McpSchema;
import org.springframework.ai.mcp.McpToolUtils;
import org.springframework.ai.tool.ToolCallbackProvider;
import org.springframework.ai.tool.method.MethodToolCallbackProvider;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import java.util.Arrays;
import java.util.List;

@Configuration
public class McpConfig {

    @Bean
    public ToolCallbackProvider autoopsTools(DiagnosticsTools diagnostics,
                                             DocsTools docs,
                                             KubernetesTools kubernetes,
                                             ObservabilityTools observability) {
        return MethodToolCallbackProvider.builder()
                .toolObjects(diagnostics, docs, kubernetes, observability)
                .build();
    }

    // @Tool cannot declare MCP hints, so the automatic conversion is off and every tool is published as read-only here.
    @Bean
    public List<SyncToolSpecification> readOnlyToolSpecifications(ToolCallbackProvider autoopsTools) {
        McpSchema.ToolAnnotations readOnly = McpSchema.ToolAnnotations.builder()
                .readOnlyHint(true)
                .destructiveHint(false)
                .build();
        return Arrays.stream(autoopsTools.getToolCallbacks())
                .map(callback -> McpToolUtils.toSyncToolSpecification(new SafeToolCallback(callback)))
                .map(spec -> {
                    McpSchema.Tool tool = spec.tool();
                    McpSchema.Tool annotated = McpSchema.Tool.builder(tool.name(), tool.inputSchema())
                            .description(tool.description())
                            .annotations(readOnly)
                            .build();
                    return new SyncToolSpecification(annotated, spec.callHandler());
                })
                .toList();
    }
}
