package io.github.mikel0ne.autoops.wikijs;

import io.github.mikel0ne.autoops.config.HttpClientProperties;
import io.github.mikel0ne.autoops.config.RestClients;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.web.client.RestClient;

@Configuration
public class WikiJsConfig {

    @Bean
    public RestClient wikiJsClient(WikiJsProperties props, HttpClientProperties http) {
        RestClient.Builder builder = RestClients.http1Builder(http)
                .defaultHeader("Content-Type", "application/json");
        if (props.url() != null && !props.url().isBlank()) {
            builder.baseUrl(props.url());
        }
        if (props.apiKey() != null && !props.apiKey().isBlank()) {
            builder.defaultHeader("Authorization", "Bearer " + props.apiKey());
        }
        return builder.build();
    }
}
