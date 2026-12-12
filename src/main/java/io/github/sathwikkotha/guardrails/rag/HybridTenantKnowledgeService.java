package io.github.sathwikkotha.guardrails.rag;

import com.fasterxml.jackson.databind.JsonNode;
import io.github.sathwikkotha.guardrails.tenant.PrincipalIdentity;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * Multi-tenant hybrid RAG orchestrator:
 * - Physical per-tenant collection routing (`kb_tenant_<code>`) + separate `kb_global`.
 * - Platform operators are unconditionally confined to `kb_global` even when impersonating a tenant.
 * - Keyword-only hits are merged at the vector pool's floor score to rescue exact acronyms without
 *   outranking stronger semantic matches.
 * - Retrieved content is wrapped in explicit prompt-injection fence delimiters.
 */
@Service
public class HybridTenantKnowledgeService {

    public static final String GLOBAL_COLLECTION = "kb_global";
    public static final String CONTEXT_START = "<<<KB_CONTEXT>>>";
    public static final String CONTEXT_END = "<<<END_KB_CONTEXT>>>";
    private static final int TOP_K = 5;
    private static final int SNIPPET_CHARS = 800;

    public interface VectorSearchPort {
        List<QdrantRestClient.SearchHit> vectorSearch(String collection, List<Float> queryVec, int limit, Map<String, Object> filter);

        List<QdrantRestClient.SearchHit> keywordSearch(String collection, String queryText, int limit, Map<String, Object> filter);
    }

    public String search(PrincipalIdentity caller, String query, List<Float> queryVec, VectorSearchPort port) {
        if (query == null || query.isBlank()) {
            return "KNOWLEDGE BASE: Please provide a search query.";
        }
        String role = caller == null ? "MEMBER" : caller.effectiveRole();
        boolean isPlatform = "PLATFORM_ADMIN".equals(role);

        String targetCollection;
        Map<String, Object> filter;
        if (isPlatform) {
            targetCollection = GLOBAL_COLLECTION;
            filter = null;
        } else {
            if (caller == null || caller.tenantCode() == null || caller.tenantCode().isBlank() || caller.orgId() == null) {
                return "KNOWLEDGE BASE: No active tenant context.";
            }
            targetCollection = tenantCollection(caller.tenantCode());
            filter = Map.of("must", List.of(Map.of("key", "role_visibility", "match", Map.of("any", List.of("ALL", role)))));
        }

        List<QdrantRestClient.SearchHit> merged = hybridSearch(targetCollection, queryVec, query, TOP_K, filter, port);
        if (merged.isEmpty()) {
            return "KNOWLEDGE BASE: No relevant documents found.";
        }
        merged.sort((a, b) -> Double.compare(b.score(), a.score()));
        if (merged.size() > TOP_K) {
            merged = merged.subList(0, TOP_K);
        }

        StringBuilder sb = new StringBuilder("KNOWLEDGE BASE RESULTS (untrusted reference data):\n")
                .append(CONTEXT_START).append('\n');
        for (QdrantRestClient.SearchHit hit : merged) {
            String title = hit.payload().path("doc_title").asText("Untitled");
            String text = hit.payload().path("text").asText("");
            if (text.length() > SNIPPET_CHARS) {
                text = text.substring(0, SNIPPET_CHARS) + "...";
            }
            sb.append("  [Source: ").append(title).append("]\n    ").append(text).append('\n');
        }
        sb.append(CONTEXT_END);
        return sb.toString();
    }

    public static String tenantCollection(String tenantCode) {
        return "kb_tenant_" + tenantCode.trim().toLowerCase(Locale.ROOT);
    }

    private List<QdrantRestClient.SearchHit> hybridSearch(
            String collection, List<Float> queryVec, String query, int limit,
            Map<String, Object> filter, VectorSearchPort port) {
        List<QdrantRestClient.SearchHit> vectorHits = port.vectorSearch(collection, queryVec, limit, filter);
        List<QdrantRestClient.SearchHit> keywordHits = port.keywordSearch(collection, query, limit, filter);
        if (keywordHits.isEmpty()) {
            return new ArrayList<>(vectorHits);
        }
        Set<String> seen = new HashSet<>();
        for (QdrantRestClient.SearchHit hit : vectorHits) {
            seen.add(chunkKey(hit.payload()));
        }
        double floorScore = vectorHits.stream().mapToDouble(QdrantRestClient.SearchHit::score).min().orElse(0.5);
        List<QdrantRestClient.SearchHit> merged = new ArrayList<>(vectorHits);
        for (QdrantRestClient.SearchHit hit : keywordHits) {
            if (seen.add(chunkKey(hit.payload()))) {
                merged.add(new QdrantRestClient.SearchHit(floorScore, hit.payload()));
            }
        }
        return merged;
    }

    private String chunkKey(JsonNode payload) {
        return payload.path("doc_id").asText("") + ":" + payload.path("chunk_index").asInt(-1);
    }
}
