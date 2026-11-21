package com.lucas.server.components.tradingbot.recommendation.service;

import com.lucas.server.common.exception.ClientException;
import com.lucas.server.common.exception.ConfigurationException;
import com.lucas.server.components.tradingbot.common.AiClient;
import com.lucas.server.components.tradingbot.common.dto.SymbolDomain;
import com.lucas.server.components.tradingbot.common.jpa.DataManager;
import com.lucas.server.components.tradingbot.news.dto.NewsDomain;
import com.lucas.server.components.tradingbot.news.mapper.SentimentResponseMapper;
import com.lucas.server.components.tradingbot.recommendation.dto.RecommendationDomain;
import com.lucas.server.components.tradingbot.recommendation.mapper.AssetReportToMustacheMapper;
import com.lucas.server.components.tradingbot.recommendation.mapper.AssetReportToMustacheMapper.AssetReportRaw;
import com.lucas.server.components.tradingbot.recommendation.mapper.RecommendationChatCompletionResponseMapper;
import com.lucas.utils.Interrupts;
import com.lucas.utils.exception.MappingException;
import com.lucas.utils.orderedindexedset.OrderedIndexedSet;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import java.io.IOException;
import java.io.InputStreamReader;
import java.io.Reader;
import java.nio.charset.StandardCharsets;
import java.text.MessageFormat;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.util.HashSet;
import java.util.Locale;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.Callable;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.Collectors;
import java.util.stream.IntStream;

import static com.lucas.server.common.Constants.CONTENT;
import static com.lucas.server.common.Constants.NY_ZONE;
import static com.lucas.server.common.Constants.RECOMMENDATION;
import static com.lucas.server.common.Constants.RETRIEVING_DATA_INFO;
import static com.lucas.server.common.Constants.SENTIMENT;
import static com.lucas.server.common.Constants.sanitizeHtml;

@SuppressWarnings("LoggingSimilarMessage")
@Component
@Slf4j
public class RecommendationChatCompletionClient {

    private static final int CLIENT_ROTATION_DEBOUNCE_MS = 200;
    private static final String PROMPTING_MODEL_INFO = "Prompting model {}";
    private static final String COMPLETION_ERROR = "Failed to generate {0}. Completion: {1}";
    private static final String CLIENT_FAILED_ROTATING_WARN = "Client {} failed: {}. Rotating to next client in tier";
    private static final String ENTRY_PRICE_WITH_PREMARKET =
            "assess whether the sentiment is already priced in and adjust the entry accordingly.";
    private static final String ENTRY_PRICE_WITHOUT_PREMARKET = "derive a fair entry from the provided data.";
    private final ObjectNode systemMessage;
    private final ObjectNode systemLongTermMessage;
    private final ObjectNode context;
    private final ObjectNode fewShotMessage;
    private final ObjectNode fixMeMessage;
    private final ObjectNode sentimentSystemMessage;
    private final ObjectNode sentimentNewsMessage;
    private final AssetReportDataProvider assertReportDataProvider;
    private final AssetReportToMustacheMapper assetReportToMustacheMapper;
    private final ObjectMapper objectMapper;
    private final RecommendationChatCompletionResponseMapper mapper;
    private final SentimentResponseMapper sentimentMapper;

    public RecommendationChatCompletionClient(AssetReportDataProvider assertReportDataProvider,
                                              AssetReportToMustacheMapper assetReportToMustacheMapper,
                                              ObjectMapper objectMapper,
                                              RecommendationChatCompletionResponseMapper mapper,
                                              SentimentResponseMapper sentimentMapper) {
        try (Reader contextReader = new InputStreamReader(Objects.requireNonNull(getClass().getResourceAsStream(
                "/prompt/context.json")), StandardCharsets.UTF_8);
             Reader systemReader = new InputStreamReader(Objects.requireNonNull(getClass().getResourceAsStream(
                     "/prompt/system.json")), StandardCharsets.UTF_8);
             Reader systemLongTermReader = new InputStreamReader(Objects.requireNonNull(getClass().getResourceAsStream(
                     "/prompt/system-long-term.json")), StandardCharsets.UTF_8);
             Reader fewShotReader = new InputStreamReader(Objects.requireNonNull(getClass().getResourceAsStream(
                     "/prompt/few-shot.json")), StandardCharsets.UTF_8);
             Reader fixMeReader = new InputStreamReader(Objects.requireNonNull(getClass().getResourceAsStream(
                     "/prompt/fix-me.json")), StandardCharsets.UTF_8);
             Reader sentimentSystemReader = new InputStreamReader(Objects.requireNonNull(getClass().getResourceAsStream(
                     "/prompt/sentiment-system.json")), StandardCharsets.UTF_8);
             Reader sentimentNewsReader = new InputStreamReader(Objects.requireNonNull(getClass().getResourceAsStream(
                     "/prompt/sentiment-news.json")), StandardCharsets.UTF_8)) {
            context = objectMapper.readValue(contextReader, ObjectNode.class);
            systemMessage = objectMapper.readValue(systemReader, ObjectNode.class);
            systemLongTermMessage = objectMapper.readValue(systemLongTermReader, ObjectNode.class);
            fewShotMessage = objectMapper.readValue(fewShotReader, ObjectNode.class);
            fixMeMessage = objectMapper.readValue(fixMeReader, ObjectNode.class);
            sentimentSystemMessage = objectMapper.readValue(sentimentSystemReader, ObjectNode.class);
            sentimentNewsMessage = objectMapper.readValue(sentimentNewsReader, ObjectNode.class);
        } catch (IOException e) {
            throw new ConfigurationException(e);
        }
        this.assertReportDataProvider = assertReportDataProvider;
        this.assetReportToMustacheMapper = assetReportToMustacheMapper;
        this.objectMapper = objectMapper;
        this.mapper = mapper;
        this.sentimentMapper = sentimentMapper;
    }

    /**
     * Retrieves recommendations for the given symbol payloads using the provided AI clients.
     * Cycles through all clients indefinitely until one successfully acquires rate limit permits.
     *
     * @param payload    the symbol payloads to generate recommendations for
     * @param clients    the AI clients to use (must share the same chunk size)
     * @param useOldNews whether to use old news or filter by recent dates
     * @return set of recommendations
     * @throws ClientException  if the AI client request fails
     * @throws MappingException if mapping the response fails
     */
    public Set<RecommendationDomain> getRecommendations(Set<DataManager.SymbolPayload> payload,
                                                        OrderedIndexedSet<AiClient> clients,
                                                        boolean useOldNews) throws ClientException, MappingException {
        Set<AssetReportRaw> reports =
                payload.stream().map(assertReportDataProvider::provide).collect(Collectors.toUnmodifiableSet());
        ObjectNode rawReportMessage =
                objectMapper.readValue(assetReportToMustacheMapper.map(reports), ObjectNode.class);
        Set<SymbolDomain> symbols =
                payload.stream().map(DataManager.SymbolPayload::getSymbol).collect(Collectors.toUnmodifiableSet());
        ObjectNode contextMessage = context.deepCopy()
                .put(CONTENT,
                        context.get(CONTENT)
                                .asString()
                                .replace("{date}",
                                        ZonedDateTime.now(NY_ZONE)
                                                .format(DateTimeFormatter.ofPattern("EEEE, yyyy-MM-dd HH:mm:ss z",
                                                        Locale.ENGLISH))));
        ObjectNode usedSystemMessage = useOldNews ? systemLongTermMessage.deepCopy() : systemMessage.deepCopy();
        usedSystemMessage.put(CONTENT,
                usedSystemMessage.get(CONTENT)
                        .asString()
                        .replace("{entryPriceInstruction}",
                                payload.stream().anyMatch(p -> null != p.getPremarket())
                                        ? ENTRY_PRICE_WITH_PREMARKET
                                        : ENTRY_PRICE_WITHOUT_PREMARKET));

        log.info(RETRIEVING_DATA_INFO, RECOMMENDATION, symbols);
        AtomicReference<String> completion = new AtomicReference<>();
        Set<AiClient> failedClientsInTier = new HashSet<>();
        while (true) {
            for (AiClient client : clients) {
                if (failedClientsInTier.contains(client)) {
                    continue;
                }
                try {
                    ObjectNode reportMessage;
                    if (Boolean.FALSE.equals(client.getConfig().fixMe())) {
                        reportMessage = rawReportMessage;
                    } else {
                        reportMessage = fixMeMessage.deepCopy()
                                .put(CONTENT,
                                        fixMeMessage.get(CONTENT)
                                                .asString()
                                                .replace("{placeholder}", rawReportMessage.get(CONTENT).asString()));
                    }
                    OrderedIndexedSet<JsonNode> prompt =
                            OrderedIndexedSet.of(usedSystemMessage, contextMessage, fewShotMessage, reportMessage);
                    Optional<Optional<Optional<Set<RecommendationDomain>>>> attempt =
                            client.getQuotaRateLimiter().tryCall(() -> client.getThroughputRateLimiter().tryCall(() -> {
                                Callable<String> request = () -> {
                                    log.info(PROMPTING_MODEL_INFO, client.getConfig().name());
                                    return client.complete(prompt);
                                };
                                Optional<String> apiResponse = null == client.getApiKeyRateLimiter()
                                        ? Optional.of(request.call())
                                        : client.getApiKeyRateLimiter().tryCall(request);
                                if (apiResponse.isEmpty()) {
                                    client.getThroughputRateLimiter().refundPermission();
                                    return Optional.empty();
                                }
                                completion.set(apiResponse.get());
                                return Optional.of(mapper.mapAll(payload,
                                        objectMapper.readTree(completion.get()),
                                        prompt.stream()
                                                .map(p -> sanitizeHtml(p.get(CONTENT).asString()))
                                                .collect(Collectors.joining("\n\n\n")),
                                        client.getConfig().name()));
                            }));
                    Optional<Optional<Set<RecommendationDomain>>> throughputAttempt = attempt.flatMap(inner -> inner);
                    Optional<Set<RecommendationDomain>> res = throughputAttempt.flatMap(inner -> inner);
                    if (attempt.isPresent() && res.isEmpty()) {
                        client.getQuotaRateLimiter().refundPermission();
                    }
                    if (res.isPresent()) {
                        return res.get();
                    }
                } catch (ClientException e) {
                    log.warn(CLIENT_FAILED_ROTATING_WARN, client.getConfig().name(), e.getMessage());
                    failedClientsInTier.add(client);
                    if (failedClientsInTier.size() >= clients.size()) {
                        throw e;
                    }
                } catch (Exception e) {
                    throw new ClientException(MessageFormat.format(COMPLETION_ERROR, RECOMMENDATION, completion.get()),
                            e);
                }
            }

            Interrupts.runOrSwallow(() -> Thread.sleep(CLIENT_ROTATION_DEBOUNCE_MS), e -> log.error(e.getMessage(), e));
        }
    }

    public void generateSentiment(Set<NewsDomain> news, SymbolDomain symbol, OrderedIndexedSet<AiClient> clients)
            throws ClientException {
        OrderedIndexedSet<NewsDomain> candidates = news.stream()
                .filter(n -> null == n.getSentiment() && null == n.getSentimentConfidence())
                .collect(OrderedIndexedSet.toUnmodifiableOrderedIndexedSet());
        if (candidates.isEmpty()) {
            return;
        }
        OrderedIndexedSet<JsonNode> prompt = OrderedIndexedSet.of(sentimentSystemMessage,
                sentimentNewsMessage.deepCopy()
                        .put(CONTENT,
                                sentimentNewsMessage.get(CONTENT)
                                        .asString()
                                        .replace("{company}", symbol.getName())
                                        .replace("{articles}",
                                                IntStream.range(0, candidates.size())
                                                        .mapToObj(i -> (i + 1) + " | " + candidates.get(i).getHeadline()
                                                                       + " | " + candidates.get(i).getSummary())
                                                        .collect(Collectors.joining("\n")))));
        AtomicReference<String> completion = new AtomicReference<>();
        Set<AiClient> failedClientsInTier = new HashSet<>();
        while (true) {
            for (AiClient client : clients) {
                if (failedClientsInTier.contains(client)) {
                    continue;
                }
                try {
                    Optional<Optional<Optional<Boolean>>> attempt =
                            client.getQuotaRateLimiter().tryCall(() -> client.getThroughputRateLimiter().tryCall(() -> {
                                Callable<String> request = () -> {
                                    log.info(PROMPTING_MODEL_INFO, client.getConfig().name());
                                    return client.complete(prompt);
                                };
                                Optional<String> apiResponse = null == client.getApiKeyRateLimiter()
                                        ? Optional.of(request.call())
                                        : client.getApiKeyRateLimiter().tryCall(request);
                                if (apiResponse.isEmpty()) {
                                    client.getThroughputRateLimiter().refundPermission();
                                    return Optional.empty();
                                }
                                completion.set(apiResponse.get());
                                sentimentMapper.mapAll(candidates, objectMapper.readTree(completion.get()));
                                return Optional.of(Boolean.TRUE);
                            }));
                    Optional<Optional<Boolean>> throughputAttempt = attempt.flatMap(inner -> inner);
                    Optional<Boolean> res = throughputAttempt.flatMap(inner -> inner);
                    if (attempt.isPresent() && res.isEmpty()) {
                        client.getQuotaRateLimiter().refundPermission();
                    }
                    if (res.isPresent()) {
                        return;
                    }
                } catch (ClientException e) {
                    log.warn(CLIENT_FAILED_ROTATING_WARN, client.getConfig().name(), e.getMessage());
                    failedClientsInTier.add(client);
                    if (failedClientsInTier.size() >= clients.size()) {
                        throw e;
                    }
                } catch (Exception e) {
                    throw new ClientException(MessageFormat.format(COMPLETION_ERROR, SENTIMENT, completion.get()), e);
                }
            }

            Interrupts.runOrSwallow(() -> Thread.sleep(CLIENT_ROTATION_DEBOUNCE_MS), e -> log.error(e.getMessage(), e));
        }
    }
}
