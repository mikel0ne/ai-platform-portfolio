package io.github.mikel0ne.autoops.rag;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.ConstructorBinding;
import org.springframework.validation.annotation.Validated;

@Validated
@ConfigurationProperties("autoops.weaviate")
public record WeaviateProperties(
        String scheme,
        String host,
        Integer port,
        String className,
        Boolean contextualEmbeddings
) {
    @ConstructorBinding
    public WeaviateProperties {
        if (scheme == null || scheme.isBlank()) scheme = "http";
        if (host == null || host.isBlank()) host = "localhost";
        if (port == null) port = 8088;
        if (className == null || className.isBlank()) className = "DocChunk";
        if (contextualEmbeddings == null) contextualEmbeddings = false;
    }

    public WeaviateProperties(String scheme, String host, Integer port, String className) {
        this(scheme, host, port, className, null);
    }
}
