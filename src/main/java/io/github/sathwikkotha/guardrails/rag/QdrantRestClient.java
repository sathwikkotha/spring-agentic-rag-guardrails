package io.github.sathwikkotha.guardrails.rag;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.client.reactive.ReactorClientHttpConnector;
import org.springframework.stereotype.Service;
import org.springframework.web.reactive.function.client.ExchangeStrategies;
import org.springframework.web.reactive.function.client.WebClient;
import org.springframework.web.reactive.function.client.WebClientResponseException;
import reactor.netty.http.client.HttpClient;
import reactor.netty.resources.ConnectionProvider;

import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Pure WebClient REST wrapper over Qdrant configured for production resilience:
 * - Evicts idle pooled TCP connections before NAT/firewall resets hit the next request.
 * - Raises WebClient codec memory limit to 16 MB (avoids 256 KB DataBufferLimitException
 *   surfacing as a misleading 200 OK error on large multi-chunk vector batches).
 */
@Service
public class QdrantRestClient {

    public record SearchHit(double score, JsonNode payload) {
    }

    private static final ConnectionProvider CONNECTION_POOL = ConnectionProvider.builder("qdrant-pool")
            .maxIdleTime(Duration.ofSeconds(20))
            .maxLifeTime(Duration.ofMinutes(5))
            .evictInBackground(Duration.ofSeconds(30))
            .build();

    private static final ExchangeStrategies LARGE_BODY_STRATEGIES = ExchangeStrategies.builder()
            .codecs(cfg -> cfg.defaultCodecs().maxInMemorySize(16 * 1024 * 1024))
            .build();

    private final WebClient webClient;
    private final ObjectMapper objectMapper = new ObjectMapper();

    public QdrantRestClient(@Value("${guardrails.qdrant.base-url:http://localhost:6333}") String baseUrl) {
        this.webClient = WebClient.builder()
                .baseUrl(baseUrl)
                .clientConnector(new ReactorClientHttpConnector(
                        HttpClient.create(CONNECTION_POOL).responseTimeout(Duration.ofSeconds(30))))
                .exchangeStrategies(LARGE_BODY_STRATEGIES)
                .build();
    }

    public List<SearchHit> vectorSearch(String collectionName, List<Float> vector, int limit, Map<String, Object> filter) {
        Map<String, Object> body = new HashMap<>();
        body.put("vector", vector);
        body.put("limit", limit);
        body.put("with_payload", true);
        if (filter != null) {
            body.put("filter", filter);
        }
        try {
            String json = webClient.post()
                    .uri("/collections/{name}/points/search", collectionName)
                    .header("content-type", "application/json")
                    .bodyValue(body)
                    .retrieve()
                    .bodyToMono(String.class)
                    .block();
            return parseSearchHits(json);
        } catch (WebClientResponseException.NotFound missing) {
            return List.of();
        }
    }

    public List<SearchHit> keywordScroll(String collectionName, String queryText, int limit, Map<String, Object> baseFilter) {
        if (queryText == null || queryText.isBlank()) {
            return List.of();
        }
        List<Object> must = new ArrayList<>();
        if (baseFilter != null && baseFilter.get("must") instanceof List<?> existing) {
            must.addAll(existing);
        }
        must.add(Map.of("key", "text", "match", Map.of("text", queryText)));

        Map<String, Object> body = Map.of(
                "filter", Map.of("must", must),
                "limit", limit,
                "with_payload", true
        );
        try {
            String json = webClient.post()
                    .uri("/collections/{name}/points/scroll", collectionName)
                    .header("content-type", "application/json")
                    .bodyValue(body)
                    .retrieve()
                    .bodyToMono(String.class)
                    .block();
            return parseScrollHits(json);
        } catch (WebClientResponseException.NotFound missing) {
            return List.of();
        }
    }

    private List<SearchHit> parseSearchHits(String json) {
        List<SearchHit> hits = new ArrayList<>();
        if (json == null || json.isBlank()) {
            return hits;
        }
        try {
            JsonNode root = objectMapper.readTree(json);
            for (JsonNode item : root.path("result")) {
                hits.add(new SearchHit(item.path("score").asDouble(0.0), item.path("payload")));
            }
        } catch (Exception e) {
            throw new IllegalStateException("Failed to parse Qdrant search response", e);
        }
        return hits;
    }

    private List<SearchHit> parseScrollHits(String json) {
        List<SearchHit> hits = new ArrayList<>();
        if (json == null || json.isBlank()) {
            return hits;
        }
        try {
            JsonNode root = objectMapper.readTree(json);
            for (JsonNode item : root.path("result").path("points")) {
                hits.add(new SearchHit(0.0, item.path("payload")));
            }
        } catch (Exception e) {
            throw new IllegalStateException("Failed to parse Qdrant scroll response", e);
        }
        return hits;
    }
}
