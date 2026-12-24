package io.github.mikel0ne.l1copilot.config;

import dev.langchain4j.http.client.HttpClientBuilderLoader;
import dev.langchain4j.model.googleai.GoogleAiGeminiChatModel;
import io.github.mikel0ne.platform.commons.gemini.WholeTextHttpClientBuilder;

/** Where every native Gemini model of the backend starts, so none of them reads an answer cut into pieces. */
final class GeminiClient {

    private GeminiClient() {
    }

    static GoogleAiGeminiChatModel.GoogleAiGeminiChatModelBuilder builder(String apiKey, String modelName) {
        return GoogleAiGeminiChatModel.builder()
                .httpClientBuilder(new WholeTextHttpClientBuilder(HttpClientBuilderLoader.loadHttpClientBuilder()))
                .apiKey(apiKey)
                .modelName(modelName);
    }
}
