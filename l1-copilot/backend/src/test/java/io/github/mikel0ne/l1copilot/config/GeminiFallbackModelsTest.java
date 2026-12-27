package io.github.mikel0ne.l1copilot.config;

import dev.langchain4j.model.chat.ChatModel;
import io.github.mikel0ne.l1copilot.agent.llm.VerifierProperties;
import io.github.mikel0ne.l1copilot.agent.safety.SafetyJudgeProperties;
import io.github.mikel0ne.l1copilot.observability.LangfuseModelTracing;
import io.github.mikel0ne.l1copilot.observability.LangfuseProperties;
import io.github.mikel0ne.platform.commons.langfuse.LangfuseChatModelListener;
import io.opentelemetry.api.OpenTelemetry;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.config.YamlPropertiesFactoryBean;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.boot.context.properties.source.MapConfigurationPropertySource;
import org.springframework.core.io.ClassPathResource;

import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class GeminiFallbackModelsTest {

    private final GeminiFallbackModels models = new GeminiFallbackModels("test-key", new LangfuseModelTracing(
            OpenTelemetry.noop().getTracer("test"), new LangfuseProperties(false, null, null, null, null, null, null, null)));

    @Test
    @DisplayName("Each model and role has one client, traced: the judge's calls never show up as the verifier's")
    void oneTracedClientPerModelAndRole() {
        ChatModel judge = models.get("gemini-3.1-flash-lite", LangfuseModelTracing.JUDGE);

        assertThat(judge).isSameAs(models.get("gemini-3.1-flash-lite", LangfuseModelTracing.JUDGE))
                .isNotSameAs(models.get("gemini-3.1-flash-lite", LangfuseModelTracing.VERIFIER))
                .isNotSameAs(models.get("gemini-3.5-flash-lite", LangfuseModelTracing.JUDGE));
        assertThat(judge.listeners()).singleElement().isInstanceOf(LangfuseChatModelListener.class);
    }

    @Test
    @DisplayName("The verifier fallback model is configurable and defaults to the judge's fallback model")
    void verifierFallbackModelBinds() {
        VerifierProperties defaults = new Binder(new MapConfigurationPropertySource(Map.of()))
                .bindOrCreate("copilot.verifier", VerifierProperties.class);
        VerifierProperties custom = new Binder(new MapConfigurationPropertySource(
                Map.of("copilot.verifier.fallback.model", "gemini-3.5-flash-lite")))
                .bindOrCreate("copilot.verifier", VerifierProperties.class);

        assertThat(defaults.fallback().model()).isEqualTo("gemini-3.1-flash-lite")
                .isEqualTo(SafetyJudgeProperties.Fallback.DEFAULT_MODEL);
        assertThat(custom.fallback().model()).isEqualTo("gemini-3.5-flash-lite");
        assertThatThrownBy(() -> new VerifierProperties.Fallback(true, " ")).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    @DisplayName("application.yml ships the judge falling back on a decision model and the verifier's last resort on a chat one")
    void shippedYmlNamesBothFallbackModels() {
        YamlPropertiesFactoryBean yaml = new YamlPropertiesFactoryBean();
        yaml.setResources(new ClassPathResource("application.yml"));
        Binder binder = new Binder(new MapConfigurationPropertySource(yaml.getObject()));

        VerifierProperties verifier = binder.bindOrCreate("copilot.verifier", VerifierProperties.class);
        SafetyJudgeProperties judge = binder.bindOrCreate("copilot.safety-judge", SafetyJudgeProperties.class);

        assertThat(verifier.fallback().model()).isEqualTo("gemini-3.1-flash-lite");
        assertThat(judge.fallback().model()).isEqualTo("gemini-decision-2");
    }
}
