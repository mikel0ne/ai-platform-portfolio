package io.github.mikel0ne.autoops.tools;

import io.github.mikel0ne.autoops.error.PublicError;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.ai.chat.model.ToolContext;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.ai.tool.definition.ToolDefinition;
import org.springframework.ai.tool.metadata.ToolMetadata;

import java.util.function.Supplier;

// The MCP server sends the message of any exception to the client: this leaves only the public one.
@Slf4j
@RequiredArgsConstructor
class SafeToolCallback implements ToolCallback {

    private final ToolCallback delegate;

    @Override
    public ToolDefinition getToolDefinition() {
        return delegate.getToolDefinition();
    }

    @Override
    public ToolMetadata getToolMetadata() {
        return delegate.getToolMetadata();
    }

    @Override
    public String call(String input) {
        return safely(() -> delegate.call(input));
    }

    @Override
    public String call(String input, ToolContext context) {
        return safely(() -> delegate.call(input, context));
    }

    private String safely(Supplier<String> call) {
        try {
            return call.get();
        } catch (RuntimeException e) {
            PublicError error = PublicError.of(e);
            log.warn("Tool {} failed: {}", getToolDefinition().name(), error.message(), e);
            throw new IllegalStateException(error.message());
        }
    }
}
