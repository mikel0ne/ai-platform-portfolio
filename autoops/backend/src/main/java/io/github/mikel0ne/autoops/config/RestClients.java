package io.github.mikel0ne.autoops.config;

import org.springframework.http.client.ClientHttpRequestFactory;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.web.client.RestClient;

import java.net.http.HttpClient;

public final class RestClients {

    private RestClients() {
    }

    public static RestClient.Builder builder(HttpClientProperties props) {
        return RestClient.builder().requestFactory(requestFactory(props, HttpClient.Version.HTTP_2));
    }

    /** For servers that reject or warn on every attempt to upgrade to HTTP/2. */
    public static RestClient.Builder http1Builder(HttpClientProperties props) {
        return RestClient.builder().requestFactory(requestFactory(props, HttpClient.Version.HTTP_1_1));
    }

    private static ClientHttpRequestFactory requestFactory(HttpClientProperties props, HttpClient.Version version) {
        HttpClient httpClient = HttpClient.newBuilder().connectTimeout(props.connectTimeout()).version(version).build();
        JdkClientHttpRequestFactory factory = new JdkClientHttpRequestFactory(httpClient);
        factory.setReadTimeout(props.readTimeout());
        return factory;
    }
}
