package io.github.sathwikkotha.guardrails;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.github.sathwikkotha.guardrails.rag.HybridTenantKnowledgeService;
import io.github.sathwikkotha.guardrails.rag.QdrantRestClient;
import io.github.sathwikkotha.guardrails.rbac.AccessScopeService;
import io.github.sathwikkotha.guardrails.tenant.PrincipalIdentity;
import io.github.sathwikkotha.guardrails.tools.ToolDefinition;
import io.github.sathwikkotha.guardrails.tools.ToolRegistry;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;

class CrossTenantAndRbacLeakageTest {

    private final AccessScopeService accessScope = new AccessScopeService();
    private final HybridTenantKnowledgeService kbService = new HybridTenantKnowledgeService();
    private final ToolRegistry toolRegistry = new ToolRegistry();
    private final ObjectMapper mapper = new ObjectMapper();

    @Test
    void tenantUsersCannotCrossTenantBoundary() {
        PrincipalIdentity adminA = new PrincipalIdentity(1L, 10L, "TENANT_A", "ORG_ADMIN", null, Set.of());
        PrincipalIdentity userB = new PrincipalIdentity(2L, 20L, "TENANT_B", "MEMBER", null, Set.of());

        assertThat(accessScope.canAccessPrincipal(adminA, userB)).isFalse();
    }

    @Test
    void actingRoleElevatesHierarchyAndToolsDynamically() {
        PrincipalIdentity actingManager = new PrincipalIdentity(
                5L, 10L, "TENANT_A", "MEMBER", "MANAGER", Set.of(6L, 7L));
        PrincipalIdentity directReport = new PrincipalIdentity(6L, 10L, "TENANT_A", "MEMBER", null, Set.of());
        PrincipalIdentity peerOutsideTree = new PrincipalIdentity(9L, 10L, "TENANT_A", "MEMBER", null, Set.of());

        assertThat(accessScope.canAccessPrincipal(actingManager, directReport)).isTrue();
        assertThat(accessScope.canAccessPrincipal(actingManager, peerOutsideTree)).isFalse();
        assertThat(toolRegistry.isToolAllowed("approve_request", actingManager, (o, r, m) -> true)).isTrue();
    }

    @Test
    void platformAdminImpersonatingTenantStillSearchesOnlyGlobalCollection() throws Exception {
        PrincipalIdentity impersonatingPlatformAdmin = new PrincipalIdentity(
                99L, 10L, "TENANT_A", "PLATFORM_ADMIN", null, Set.of());
        List<String> queriedCollections = new ArrayList<>();

        HybridTenantKnowledgeService.VectorSearchPort port = new HybridTenantKnowledgeService.VectorSearchPort() {
            @Override
            public List<QdrantRestClient.SearchHit> vectorSearch(String collection, List<Float> vec, int limit, Map<String, Object> filter) {
                queriedCollections.add(collection);
                try {
                    return List.of(new QdrantRestClient.SearchHit(0.91,
                            mapper.readTree("{\"doc_id\":1,\"chunk_index\":0,\"doc_title\":\"Platform Guide\",\"text\":\"Global policy\"}")));
                } catch (Exception e) {
                    throw new RuntimeException(e);
                }
            }

            @Override
            public List<QdrantRestClient.SearchHit> keywordSearch(String collection, String queryText, int limit, Map<String, Object> filter) {
                queriedCollections.add(collection);
                return List.of();
            }
        };

        String result = kbService.search(impersonatingPlatformAdmin, "onboarding", List.of(0.1f, 0.2f), port);

        assertThat(queriedCollections).containsOnly(HybridTenantKnowledgeService.GLOBAL_COLLECTION);
        assertThat(queriedCollections).doesNotContain("kb_tenant_tenant_a");
        assertThat(result).contains("Platform Guide");
    }

    @Test
    void selfServiceToolsRemainAllowedEvenWhenOptionalModulesDisabled() {
        PrincipalIdentity member = new PrincipalIdentity(1L, 10L, "TENANT_A", "MEMBER", null, Set.of());
        ToolRegistry.ModulePermissionPort allDisabled = (orgId, role, moduleKey) -> false;

        List<String> names = toolRegistry.definitionsFor(member, allDisabled).stream()
                .map(ToolDefinition::name)
                .toList();

        assertThat(names).containsExactly("get_my_profile");
    }
}
