package io.github.mikel0ne.autoops.security;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import static org.assertj.core.api.Assertions.assertThat;

// Every credential here is made up for the test; "Zq7" marks the part that must never come out.
class SecretRedactorTest {

    @ParameterizedTest
    @CsvSource(delimiter = '|', quoteCharacter = '`', textBlock = """
            password=Zq7hunter2
            SPRING_DATASOURCE_PASSWORD: Zq7hunter2,with;symbols&more
            {"user":"ana","password":"Zq7 with spaces","ok":true}
            {\\"apiKey\\":\\"Zq7escaped\\"}
            client_secret='Zq7single'
            X-MCP-Token: Zq7abcdef0123456789
            Authorization: Bearer Zq7.abc-def_ghi
            authorization=Basic Zq7dXNlcjpwYXNz
            GET /search?q=1&access_token=Zq7query HTTP/1.1
            connecting to jdbc:postgresql://appuser:Zq7pass@postgres:5432/db
            jwt eyJZq7hbGciOi.eyJZq7zdWIi.Zq7signature
            using ghp_Zq7aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa now
            key AIzaZq7aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa
            sk-lf-Zq7aaaa-bbbb-cccc-dddd-eeee
            Set-Cookie: session=Zq7cookie; Path=/
            """)
    void nothing_of_a_seeded_secret_survives(String line) {
        assertThat(SecretRedactor.redact(line)).contains(SecretRedactor.MASK).doesNotContain("Zq7");
    }

    @Test
    void a_private_key_is_removed_whole_or_line_by_line() {
        String body = "MIIEvQIBADANBgkqhkiG9w0BAQEFAASCBKcwggSjAgEAAoIBAQC7Zq7aaaaaaaaa";
        String pem = "-----BEGIN RSA PRIVATE KEY-----\n" + body + "\n-----END RSA PRIVATE KEY-----";

        assertThat(SecretRedactor.redact("before\n" + pem + "\nafter"))
                .isEqualTo("before\n" + SecretRedactor.MASK + "\nafter");
        assertThat(SecretRedactor.redact(body)).isEqualTo(SecretRedactor.MASK);
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "2026-12-24T10:00:00Z ERROR Connection refused: postgres:5432",
            "promptTokens=812 completion_tokens=44 token_count: 856",
            "GET http://weaviate:8080/v1/objects?limit=1 200 in 12 ms",
            "Caused by: java.lang.NullPointerException at io.github.mikel0ne.Foo.bar(Foo.java:12)",
            "image registry.local/autoops-backend:0.6.5 pulled"})
    void what_debugging_needs_is_left_alone(String line) {
        assertThat(SecretRedactor.redact(line)).isEqualTo(line);
    }

    @Test
    void hidden_characters_are_removed_and_line_breaks_kept() {
        assertThat(SecretRedactor.redact("\u001B[31mfail\u001B[0m\u200B\n\tat\u202E x")).isEqualTo("fail\n\tat x");
    }
}
