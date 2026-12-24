package io.github.mikel0ne.autoops.security;

import io.github.mikel0ne.autoops.error.InvalidRequestException;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

import java.util.Set;
import java.util.TreeSet;

// The cluster role reads every namespace and Loki has no permissions of its own: what the tools may reach is decided here.
@Component
@RequiredArgsConstructor
public class NamespacePolicy {

    private final ToolProperties properties;

    public String require(String namespace) {
        if (namespace == null || !properties.allowedNamespaces().contains(namespace)) {
            throw new InvalidRequestException("Namespace not available to the tools. Available: " + allowed());
        }
        return namespace;
    }

    public Set<String> allowed() {
        return new TreeSet<>(properties.allowedNamespaces());
    }
}
