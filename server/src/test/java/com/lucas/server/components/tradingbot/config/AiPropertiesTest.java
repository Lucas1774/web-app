package com.lucas.server.components.tradingbot.config;

import org.junit.jupiter.api.Test;

import static com.lucas.server.common.Constants.AiProvider.GOOGLE;
import static com.lucas.server.common.Constants.AiProvider.OPENROUTER;
import static org.junit.jupiter.api.Assertions.assertEquals;

class AiPropertiesTest {

    @Test
    void setsGoogleConcurrentRequestsToRequestsPerMinute() {
        AiProperties.DeploymentProperties config = new AiProperties.DeploymentProperties("google",
                "key",
                null,
                "gemini-model",
                null,
                null,
                null,
                5,
                null,
                null,
                null,
                GOOGLE,
                null);

        assertEquals(5, config.requestsPerMinute());
        assertEquals(5, config.concurrentRequests());
    }

    @Test
    void setsOpenRouterConcurrentRequestsToRequestsPerMinute() {
        AiProperties.DeploymentProperties config = new AiProperties.DeploymentProperties("openrouter",
                "key",
                null,
                "openrouter-model",
                null,
                null,
                null,
                5,
                5,
                null,
                null,
                OPENROUTER,
                null);

        assertEquals(20, config.requestsPerMinute());
        assertEquals(20, config.concurrentRequests());
    }
}
