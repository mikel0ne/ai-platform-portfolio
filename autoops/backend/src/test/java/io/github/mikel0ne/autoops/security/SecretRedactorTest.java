package io.github.mikel0ne.autoops.security;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.time.Duration;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;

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
            using ghp_\
            Zq7aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa now
            key AIza\
            Zq7aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa
            sk-lf-\
            Zq7aaaa-bbbb-cccc-dddd-eeee
            Set-Cookie: session=Zq7cookie; Path=/
            Cookie: theme=dark; JSESSIONID=Zq7session
            {"headers":{"cookie":"theme=dark; SESSION=Zq7session"}}
            cookie=[theme=dark; SESSION=Zq7session]
            Authorization: Token Zq7token
            Authorization: ApiKey Zq7key
            Proxy-Authorization: Digest username="ana", realm="x", response="Zq7digest"
            authorization=[Bearer Zq7bearer]
            password=[Zq7hunter2]
            password=[Zq7hunter2, Zq7other] ok
            password="Zq7 with \\"quotes\\" Zq7inside" ok
            password="Zq7 never closed because the line was cut
            session-eyJZq7hbGciOi.eyJZq7zdWIi
            """)
    void nothing_of_a_seeded_secret_survives(String line) {
        assertThat(SecretRedactor.redact(line)).contains(SecretRedactor.MASK).doesNotContain("Zq7");
    }

    @Test
    void only_the_line_with_the_header_is_lost() {
        assertThat(SecretRedactor.redact("GET /a\nCookie: a=1; b=2\nHost: x")).isEqualTo("GET /a\nCookie: " + SecretRedactor.MASK + "\nHost: x");
    }

    @Test
    void a_private_key_is_removed_whole_or_line_by_line() {
        String body = "MIIEvQIBADANBgkqhkiG9w0BAQEFAASCBKcwggSjAgEAAoIBAQC7Zq7aaaaaaaaa";
        String pem = "-----BEGIN RSA " + "PRIVATE KEY-----\n" + body + "\n-----END RSA " + "PRIVATE KEY-----";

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
            "cookies accepted, authorization failed for user ana",
            "passwords=[] tokens=[812, 44]",
            "image registry.local/autoops-backend:0.6.5 pulled"})
    void what_debugging_needs_is_left_alone(String line) {
        assertThat(SecretRedactor.redact(line)).isEqualTo(line);
    }

    static Stream<String> hostileUnits() {
        return Stream.of("password-", "password", "password=", "password=\"", "\"password\":\\\"", "password ", "password\\", "token.", "password=[", "cookie=[", "cookie: a; ",
                "authorization: bearer ", "a", "a://a:", "://", "eyJ-", "eyJa.", "sk-", "-----BEGIN PRIVATE KEY", "-----END ", "PRIVATE KEY ",
                "\n", " ", "\u001B[0", "A+/");
    }

    // Anyone able to make a workload log a line chooses this input.
    @ParameterizedTest
    @MethodSource("hostileUnits")
    void a_hostile_log_costs_no_more_than_an_ordinary_one(String unit) {
        for (int length : new int[] {4_096, 8_000, 1_000_000}) {
            String log = unit.repeat(length / unit.length());
            assertTimeoutPreemptively(Duration.ofSeconds(2), () -> SecretRedactor.redact(log), "one line of " + length);
            assertTimeoutPreemptively(Duration.ofSeconds(2),
                    () -> SecretRedactor.redact("password=\"" + log + "x"), "quoted value of " + length);
        }
    }

    @Test
    void many_long_hostile_lines_stay_cheap() {
        String log = ("password-".repeat(900) + "\n").repeat(500);

        assertTimeoutPreemptively(Duration.ofSeconds(5), () -> SecretRedactor.redact(log));
    }

    @Test
    void an_endless_line_is_cut_and_says_so() {
        String redacted = SecretRedactor.redact("first\n" + "x".repeat(SecretRedactor.MAX_LINE + 10) + "\nlast");

        assertThat(redacted).startsWith("first\n").endsWith("x[10 characters cut]\nlast");
    }

    @Test
    void hidden_characters_are_removed_and_line_breaks_kept() {
        assertThat(SecretRedactor.redact("\u001B[31mfail\u001B[0m\u200B\n\tat\u202E x")).isEqualTo("fail\n\tat x");
    }
}
