package io.github.mikel0ne.autoops.llm.provider;

import io.github.mikel0ne.autoops.config.CacheProperties;
import io.github.mikel0ne.autoops.config.LlmFallbackProperties;
import io.github.mikel0ne.autoops.config.LlmProperties;
import io.github.mikel0ne.autoops.config.LlmRetryProperties;
import io.github.mikel0ne.autoops.observability.langfuse.LangfuseProperties;
import io.github.mikel0ne.platform.commons.resilience.FallbackChatModel;
import io.github.mikel0ne.platform.commons.resilience.RetryPolicy;
import io.github.mikel0ne.platform.commons.resilience.RetryingChatModel;
import io.opentelemetry.api.OpenTelemetry;
import dev.langchain4j.model.chat.ChatModel;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.config.YamlPropertiesFactoryBean;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.boot.context.properties.source.MapConfigurationPropertySource;
import org.springframework.core.io.ClassPathResource;

import java.time.Duration;
import java.util.Arrays;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;

class GeminiModelConfigTest {

    @Test
    void a_model_that_is_its_own_backup_only_retries() {
        assertThat(chatModel("gemini-backup")).isInstanceOf(RetryingChatModel.class);
    }

    @Test
    void any_other_model_has_the_backup_behind_it() {
        assertThat(chatModel("gemini-x")).isInstanceOf(FallbackChatModel.class);
    }

    private static ChatModel chatModel(String name) {
        return new GeminiModelConfig().chatModel(
                new LlmProperties("gemini", "test-key", name, "embedding-x", null, null, null, null),
                mock(CacheProperties.class), null, new LlmRetryProperties(4, Duration.ofSeconds(2),
                        Duration.ofSeconds(20), Duration.ofSeconds(70)),
                new LlmFallbackProperties(true, "gemini-backup", 3, Duration.ofMinutes(5)),
                OpenTelemetry.noop().getTracer("test"), mock(LangfuseProperties.class));
    }

    @Test
    void an_openai_compatible_endpoint_replaces_gemini_for_chat_only_when_it_has_a_url() {
        assertThat(GeminiModelConfig.usesOpenAiCompatible(withEndpoint("https://llm.example/v1"))).isTrue();
        assertThat(GeminiModelConfig.usesOpenAiCompatible(withEndpoint(""))).isFalse();
        assertThat(GeminiModelConfig.usesOpenAiCompatible(withEndpoint(null))).isFalse();
    }

    private static LlmProperties withEndpoint(String baseUrl) {
        return new LlmProperties("gemini", "test-key", "vendor/model", "embedding-x", null, null, null,
                new LlmProperties.OpenAiCompatible(baseUrl, "other-key"));
    }

    @Test
    void only_the_deployment_shortens_the_wait_for_a_per_minute_quota() {
        assertThat(retryPolicy("application.yml")).isEqualTo(new RetryPolicy(
                4, Duration.ofSeconds(2), Duration.ofSeconds(20), Duration.ofSeconds(70)));
        assertThat(retryPolicy("application.yml", "application-k8s.yml").rateLimitMaxWait())
                .isEqualTo(Duration.ofSeconds(15));
    }

    private static RetryPolicy retryPolicy(String... files) {
        YamlPropertiesFactoryBean yaml = new YamlPropertiesFactoryBean();
        yaml.setResources(Arrays.stream(files).map(ClassPathResource::new).toArray(ClassPathResource[]::new));
        return new Binder(new MapConfigurationPropertySource(yaml.getObject()))
                .bind("autoops.llm-retry", LlmRetryProperties.class).get().policy();
    }
}
