package io.github.mikel0ne.autoops.wikijs;

import com.sun.net.httpserver.HttpServer;
import io.github.mikel0ne.autoops.config.HttpClientProperties;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Duration;

import static org.assertj.core.api.Assertions.assertThat;

class WikiJsClientTest {

    private static final String PAGES = """
            {"data":{"pages":{"list":[{"id":7,"path":"runbooks/rotate","locale":"es","title":"Rotar credenciales",
            "contentType":"markdown","isPublished":true,"isPrivate":false}]}}}""";

    private HttpServer wiki;

    @BeforeEach
    void startWikiThatRejectsProtocolUpgrades() throws IOException {
        wiki = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        wiki.createContext("/graphql", exchange -> {
            exchange.getRequestBody().readAllBytes();
            boolean upgrade = exchange.getRequestHeaders().containsKey("Upgrade");
            byte[] body = (upgrade ? "Bad Request" : PAGES).getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", upgrade ? "text/plain" : "application/json");
            exchange.sendResponseHeaders(upgrade ? 400 : 200, body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        });
        wiki.start();
    }

    @AfterEach
    void stopWiki() {
        wiki.stop(0);
    }

    @Test
    void lists_pages_from_a_server_that_rejects_protocol_upgrades() {
        String url = "http://" + wiki.getAddress().getHostString() + ":" + wiki.getAddress().getPort();
        WikiJsProperties props = new WikiJsProperties(url, null, null, null);
        HttpClientProperties http = new HttpClientProperties(Duration.ofSeconds(5), Duration.ofSeconds(5));

        WikiJsGateway gateway = new WikiJsGateway(new WikiJsConfig().wikiJsClient(props, http));

        assertThat(gateway.listPages()).extracting(WikiJsGateway.PageSummary::path).containsExactly("runbooks/rotate");
    }
}
