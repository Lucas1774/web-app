package com.lucas.server.common;

import com.lucas.server.common.exception.ClientException;
import jakarta.annotation.Nullable;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientResponseException;
import org.w3c.dom.Document;
import tools.jackson.databind.JsonNode;

import javax.xml.parsers.DocumentBuilderFactory;
import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Objects;

@Component
@RequiredArgsConstructor
public class HttpRequestClient {

    private final RestClient restClient;
    private final DocumentBuilderFactory documentBuilderFactory;

    public JsonNode get(String url, boolean mockUserAgent) throws ClientException {
        HttpHeaders headers = new HttpHeaders();
        headers.setAccept(List.of(MediaType.APPLICATION_JSON));
        if (mockUserAgent) {
            mockUserAgent(headers);
        }
        try {
            return restClient.get().uri(url).headers(h -> h.addAll(headers)).retrieve().body(JsonNode.class);
        } catch (Exception e) {
            throw new ClientException(e);
        }
    }

    public Document get(String url) throws ClientException {
        HttpHeaders headers = new HttpHeaders();
        headers.setAccept(List.of(MediaType.APPLICATION_XML, MediaType.TEXT_XML));
        mockUserAgent(headers);
        try {
            return documentBuilderFactory.newDocumentBuilder()
                    .parse(new ByteArrayInputStream(Objects.requireNonNull(restClient.get()
                            .uri(url)
                            .headers(h -> h.addAll(headers))
                            .retrieve()
                            .body(String.class)).getBytes(StandardCharsets.UTF_8)));
        } catch (Exception e) {
            throw new ClientException(e);
        }
    }

    public JsonNode post(String url, String body) throws ClientException {
        try {
            return restClient.post()
                    .uri(url)
                    .accept(MediaType.APPLICATION_JSON)
                    .contentType(MediaType.TEXT_PLAIN)
                    .body(body)
                    .retrieve()
                    .body(JsonNode.class);
        } catch (Exception e) {
            throw new ClientException(e);
        }
    }

    public JsonNode post(String url, @Nullable String apiKey, JsonNode body, boolean mockUserAgent)
            throws ClientException {
        HttpHeaders headers = new HttpHeaders();
        headers.setAccept(List.of(MediaType.APPLICATION_JSON));
        headers.setContentType(MediaType.APPLICATION_JSON);
        if (null != apiKey && !apiKey.isBlank()) {
            headers.setBearerAuth(apiKey);
        }
        if (mockUserAgent) {
            mockUserAgent(headers);
        }
        try {
            return restClient.post()
                    .uri(url)
                    .headers(h -> h.addAll(headers))
                    .body(body)
                    .retrieve()
                    .body(JsonNode.class);
        } catch (RestClientResponseException e) {
            String details = e.getResponseBodyAsString();
            throw new ClientException(details.isBlank() ? e.getMessage() : e.getMessage() + ": " + details, e);
        } catch (Exception e) {
            throw new ClientException(e);
        }
    }

    private static void mockUserAgent(HttpHeaders headers) {
        headers.set(HttpHeaders.USER_AGENT,
                "Mozilla/5.0 (Windows NT 10.0; Win64; x64) " + "AppleWebKit/537.36 (KHTML, like Gecko) "
                + "Chrome/115.0.0.0 Safari/537.36");
    }
}
