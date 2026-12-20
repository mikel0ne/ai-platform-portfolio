package io.github.mikel0ne.l1copilot.config;

import io.github.mikel0ne.l1copilot.agent.llm.VerifierProperties;
import io.github.mikel0ne.l1copilot.agent.safety.SafetyJudgeProperties;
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

    private final GeminiFallbackModels models = new GeminiFallbackModels("test-key");

    @Test
    @DisplayName("The judge and the verifier fallbacks naming the same model share one client; another model gets its own")
    void sameModelSameClient() {
        assertThat(models.get("gemini-3.1-flash-lite")).isSameAs(models.get("gemini-3.1-flash-lite"));
        assertThat(models.get("gemini-3.1-flash-lite")).isNotSameAs(models.get("gemini-flash-lite-latest"));
    }

    @Test
    @DisplayName("The verifier fallback model is configurable and defaults to the judge's fallback model")
    void verifierFallbackModelBinds() {
        VerifierProperties defaults = new Binder(new MapConfigurationPropertySource(Map.of()))
                .bindOrCreate("copilot.verifier", VerifierProperties.class);
        VerifierProperties custom = new Binder(new MapConfigurationPropertySource(
                Map.of("copilot.verifier.fallback.model", "gemini-flash-lite-latest")))
                .bindOrCreate("copilot.verifier", VerifierProperties.class);

        assertThat(defaults.fallback().model()).isEqualTo("gemini-3.1-flash-lite")
                .isEqualTo(SafetyJudgeProperties.Fallback.DEFAULT_MODEL);
        assertThat(custom.fallback().model()).isEqualTo("gemini-flash-lite-latest");
        assertThatThrownBy(() -> new VerifierProperties.Fallback(true, " ")).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    @DisplayName("application.yml ships both fallbacks on a Gemini model other than the router's default shared name")
    void shippedYmlNamesBothFallbackModels() {
        YamlPropertiesFactoryBean yaml = new YamlPropertiesFactoryBean();
        yaml.setResources(new ClassPathResource("application.yml"));
        Binder binder = new Binder(new MapConfigurationPropertySource(yaml.getObject()));

        VerifierProperties verifier = binder.bindOrCreate("copilot.verifier", VerifierProperties.class);
        SafetyJudgeProperties judge = binder.bindOrCreate("copilot.safety-judge", SafetyJudgeProperties.class);

        assertThat(verifier.fallback().model()).isEqualTo("gemini-3.1-flash-lite");
        assertThat(judge.fallback().model()).isEqualTo(verifier.fallback().model());
    }
}
