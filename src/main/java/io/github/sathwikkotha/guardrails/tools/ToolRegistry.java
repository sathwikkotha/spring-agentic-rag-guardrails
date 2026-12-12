package io.github.sathwikkotha.guardrails.tools;

import io.github.sathwikkotha.guardrails.tenant.PrincipalIdentity;
import org.springframework.stereotype.Service;

import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Role- and module-matrix-scoped catalog of tools offered to the LLM.
 * Self-service tools with null requiredModule remain accessible across roles.
 */
@Service
public class ToolRegistry {

    public interface ModulePermissionPort {
        boolean isModuleEnabled(Long orgId, String role, String moduleKey);
    }

    private static final Map<String, Set<String>> ROLE_TOOLS = Map.of(
            "MEMBER", Set.of("get_my_profile", "search_knowledge_base", "submit_request"),
            "TEAM_LEAD", Set.of("get_my_profile", "search_knowledge_base", "get_team_summary", "submit_request"),
            "MANAGER", Set.of("get_my_profile", "search_knowledge_base", "get_team_summary", "submit_request", "approve_request"),
            "FINANCE_ADMIN", Set.of("get_my_profile", "search_knowledge_base", "get_org_ledger", "approve_expense"),
            "ORG_ADMIN", Set.of("get_my_profile", "search_knowledge_base", "get_team_summary", "get_org_ledger",
                    "submit_request", "approve_request", "approve_expense", "publish_announcement"),
            "PLATFORM_ADMIN", Set.of("search_knowledge_base", "get_platform_health")
    );

    private static final List<ToolDefinition> CATALOG = List.of(
            new ToolDefinition("get_my_profile", "Fetch caller's own profile details.",
                    Map.of("type", "object", "properties", Map.of()), false, null),
            new ToolDefinition("search_knowledge_base", "Search organization policies and docs.",
                    Map.of("type", "object", "properties", Map.of("query", Map.of("type", "string")), "required", List.of("query")),
                    false, "KNOWLEDGE_BASE"),
            new ToolDefinition("get_team_summary", "Fetch reporting-tree status summary.",
                    Map.of("type", "object", "properties", Map.of()), false, "TEAM"),
            new ToolDefinition("get_org_ledger", "Fetch organization-wide budget ledger.",
                    Map.of("type", "object", "properties", Map.of()), false, "FINANCE"),
            new ToolDefinition("get_platform_health", "Fetch platform diagnostics.",
                    Map.of("type", "object", "properties", Map.of()), false, null),
            new ToolDefinition("submit_request", "Create a new workflow request.",
                    Map.of("type", "object", "properties", Map.of("reason", Map.of("type", "string")), "required", List.of("reason")),
                    true, "WORKFLOW"),
            new ToolDefinition("approve_request", "Approve a pending team request.",
                    Map.of("type", "object", "properties", Map.of("requestId", Map.of("type", "string")), "required", List.of("requestId")),
                    true, "WORKFLOW"),
            new ToolDefinition("approve_expense", "Approve a finance expense claim.",
                    Map.of("type", "object", "properties", Map.of("claimId", Map.of("type", "string")), "required", List.of("claimId")),
                    true, "FINANCE"),
            new ToolDefinition("publish_announcement", "Broadcast an announcement to the entire organization.",
                    Map.of("type", "object", "properties", Map.of("title", Map.of("type", "string"), "body", Map.of("type", "string")),
                            "required", List.of("title", "body")),
                    true, "COMMS")
    );

    public List<ToolDefinition> definitionsFor(PrincipalIdentity caller, ModulePermissionPort modulePort) {
        String role = caller == null ? "MEMBER" : caller.effectiveRole();
        Set<String> allowedByRole = ROLE_TOOLS.getOrDefault(role, ROLE_TOOLS.get("MEMBER"));
        return CATALOG.stream()
                .filter(def -> allowedByRole.contains(def.name()))
                .filter(def -> allowedByModuleMatrix(def, caller, role, modulePort))
                .toList();
    }

    public boolean isToolAllowed(String toolName, PrincipalIdentity caller, ModulePermissionPort modulePort) {
        if (toolName == null || toolName.isBlank()) {
            return false;
        }
        return definitionsFor(caller, modulePort).stream().anyMatch(d -> d.name().equals(toolName));
    }

    public ToolDefinition find(String toolName) {
        return CATALOG.stream().filter(d -> d.name().equals(toolName)).findFirst().orElse(null);
    }

    private boolean allowedByModuleMatrix(
            ToolDefinition def, PrincipalIdentity caller, String role, ModulePermissionPort modulePort) {
        if (def.requiredModule() == null || modulePort == null || caller == null || caller.orgId() == null) {
            return true;
        }
        return modulePort.isModuleEnabled(caller.orgId(), role, def.requiredModule());
    }
}
