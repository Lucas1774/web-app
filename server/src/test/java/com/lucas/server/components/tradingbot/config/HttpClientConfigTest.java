package com.lucas.server.components.tradingbot.config;

import com.lucas.server.common.HttpRequestClient;
import com.lucas.server.components.tradingbot.common.AiClient;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.ObjectMapper;

import java.util.Map;
import java.util.Set;

import static com.lucas.server.common.Constants.AiProvider.GOOGLE;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;

class HttpClientConfigTest {

    @Test
    void googleClientsHaveNullApiKeyRateLimiterAndSeparateQuotaLimiters() {
        AiProperties aiProperties = new AiProperties();
        aiProperties.setDeployments(Set.of(googleDeployment("gemini-model", "gemini-model", false),
                googleDeployment("gemini-model-specialist", "gemini-model", true),
                googleDeployment("gemini-other-model", "gemini-other-model", false)));

        Map<String, AiClient> clients =
                new HttpClientConfig().clients(new HttpRequestClient(null, null), aiProperties, new ObjectMapper());

        AiClient baseClient = clients.get("gemini-model");
        AiClient specialistClient = clients.get("gemini-model-specialist");
        AiClient otherModelClient = clients.get("gemini-other-model");

        assertNull(baseClient.getApiKeyRateLimiter());
        assertSame(baseClient.getQuotaRateLimiter(), specialistClient.getQuotaRateLimiter());
        assertNotSame(baseClient.getQuotaRateLimiter(), otherModelClient.getQuotaRateLimiter());
    }

    private static AiProperties.DeploymentProperties googleDeployment(String name, String model,
                                                                      boolean specialist) {
        return new AiProperties.DeploymentProperties(name, "project-key",
                null,
                model,
                null,
                null,
                null,
                5,
                null,
                specialist ? 1 : null,
                null,
                GOOGLE,
                null);
    }
}
