package io.github.sathwikkotha.guardrails.tenant;

import java.util.Set;

/**
 * Immutable caller identity passed across security, RBAC, RAG, and budget boundaries.
 */
public record PrincipalIdentity(
        Long userId,
        Long orgId,
        String tenantCode,
        String role,
        String actingRole,
        Set<Long> directAndIndirectReportIds
) {
    public PrincipalIdentity {
        directAndIndirectReportIds = directAndIndirectReportIds == null ? Set.of() : Set.copyOf(directAndIndirectReportIds);
    }

    public String effectiveRole() {
        return (actingRole != null && !actingRole.isBlank()) ? actingRole : (role == null ? "MEMBER" : role);
    }
}
