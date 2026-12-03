package com.lucas.server.common;

import com.lucas.server.common.exception.ClientException;
import com.lucas.server.components.tradingbot.config.HttpClientConfig;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.web.client.RestClient;
import org.w3c.dom.Document;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import javax.xml.parsers.DocumentBuilderFactory;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.http.HttpClient;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class HttpRequestClientTest {

    private final ObjectMapper objectMapper = new ObjectMapper();
    private HttpServer server;
    private HttpRequestClient client;
    private String baseUrl;

    @BeforeEach
    void setUp() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.start();
        baseUrl = "http://127.0.0.1:" + server.getAddress().getPort();
        client = new HttpRequestClient(new HttpClientConfig().restClient(), DocumentBuilderFactory.newInstance());
    }

    @AfterEach
    void tearDown() {
        server.stop(0);
    }

    @Test
    void getJsonSendsHeadersAndParsesResponse() throws Exception {
        AtomicReference<String> userAgent = new AtomicReference<>();
        server.createContext("/json", exchange -> {
            userAgent.set(exchange.getRequestHeaders().getFirst("User-Agent"));
            respond(exchange, 200, "application/json", "{\"status\":\"ok\"}");
        });

        JsonNode response = client.get(baseUrl + "/json", true);

        assertEquals("ok", response.get("status").asString());
        assertTrue(userAgent.get().contains("Mozilla/5.0"));
    }

    @Test
    void getXmlParsesDocument() throws Exception {
        server.createContext("/xml",
                exchange -> respond(exchange, 200, "application/xml", "<rss><item>hi</item></rss>"));

        Document document = client.get(baseUrl + "/xml");

        assertEquals("hi", document.getElementsByTagName("item").item(0).getTextContent());
    }

    @Test
    void postPlainTextAndJsonWorkAndIncludeErrorDetails() throws Exception {
        AtomicReference<String> auth = new AtomicReference<>();
        server.createContext("/text", exchange -> {
            String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            respond(exchange, 200, "application/json", "{\"echo\":\"" + body + "\"}");
        });
        server.createContext("/post-json", exchange -> {
            auth.set(exchange.getRequestHeaders().getFirst("Authorization"));
            String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            respond(exchange, 200, "application/json", body);
        });
        server.createContext("/error", exchange -> respond(exchange, 400, "application/json", "{\"err\":\"bad\"}"));

        JsonNode textResp = client.post(baseUrl + "/text", "hello");
        assertEquals("hello", textResp.get("echo").asString());

        JsonNode payload = objectMapper.readTree("{\"key\":42}");
        JsonNode jsonResp = client.post(baseUrl + "/post-json", "secret", payload, true);
        assertEquals(42, jsonResp.get("key").asInt());
        assertEquals("Bearer secret", auth.get());

        ClientException ex =
                assertThrows(ClientException.class, () -> client.post(baseUrl + "/error", null, payload, false));
        assertTrue(ex.getMessage().contains("{\"err\":\"bad\"}"));
    }

    @Test
    void hardReadTimeoutAbortsStalledHeadersAndStalledBody() {
        JdkClientHttpRequestFactory requestFactory =
                new JdkClientHttpRequestFactory(HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(2)).build());
        requestFactory.setReadTimeout(Duration.ofMillis(200));
        HttpRequestClient shortTimeoutClient =
                new HttpRequestClient(RestClient.builder().requestFactory(requestFactory).build(),
                        DocumentBuilderFactory.newInstance());

        CountDownLatch releaseHandlers = new CountDownLatch(1);
        server.createContext("/slow-headers", exchange -> {
            try {
                boolean released = releaseHandlers.await(5, TimeUnit.SECONDS);
                if (!released) {
                    Thread.currentThread().interrupt();
                }
            } catch (InterruptedException _) {
                Thread.currentThread().interrupt();
            }
            exchange.close();
        });
        server.createContext("/slow-body", exchange -> {
            exchange.getResponseHeaders().set("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, 0);
            try (OutputStream os = exchange.getResponseBody()) {
                for (int i = 0; i < 20 && 0 < releaseHandlers.getCount(); i++) {
                    os.write(' ');
                    os.flush();
                    boolean released = releaseHandlers.await(60, TimeUnit.MILLISECONDS);
                    if (released) {
                        break;
                    }
                }
                os.write("{\"ok\":true}".getBytes(StandardCharsets.UTF_8));
            } catch (InterruptedException _) {
                Thread.currentThread().interrupt();
            } catch (IOException _) {
                // Expected once the client closes the connection on timeout
            }
        });

        try {
            long startHeaders = System.nanoTime();
            assertThrows(ClientException.class, () -> shortTimeoutClient.get(baseUrl + "/slow-headers", false));
            long elapsedHeadersMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startHeaders);
            assertTrue(elapsedHeadersMs < 800, "Expected header timeout under 800ms, was " + elapsedHeadersMs);

            long startBody = System.nanoTime();
            assertThrows(ClientException.class, () -> shortTimeoutClient.get(baseUrl + "/slow-body", false));
            long elapsedBodyMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startBody);
            assertTrue(elapsedBodyMs < 800, "Expected body timeout under 800ms, was " + elapsedBodyMs);
        } finally {
            releaseHandlers.countDown();
        }
    }

    private static void respond(HttpExchange exchange, int status, String contentType, String body) throws IOException {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().set("Content-Type", contentType);
        exchange.sendResponseHeaders(status, bytes.length);
        try (OutputStream os = exchange.getResponseBody()) {
            os.write(bytes);
        }
    }
}
