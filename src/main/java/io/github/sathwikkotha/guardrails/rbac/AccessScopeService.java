package io.github.sathwikkotha.guardrails.rbac;

import io.github.sathwikkotha.guardrails.tenant.PrincipalIdentity;
import org.springframework.stereotype.Service;

import java.util.Objects;

/**
 * Single authorization boundary deciding which principals a caller may inspect or mutate.
 */
@Service
public class AccessScopeService {

    public enum ScopeLevel {
        SELF,
        HIERARCHY,
        ORG,
        PLATFORM
    }

    public ScopeLevel resolveScope(PrincipalIdentity caller) {
        if (caller == null) {
            return ScopeLevel.SELF;
        }
        return switch (caller.effectiveRole()) {
            case "PLATFORM_ADMIN" -> ScopeLevel.PLATFORM;
            case "ORG_ADMIN", "FINANCE_ADMIN", "SECURITY_ADMIN" -> ScopeLevel.ORG;
            case "TEAM_LEAD", "MANAGER" -> ScopeLevel.HIERARCHY;
            default -> ScopeLevel.SELF;
        };
    }

    public boolean canAccessPrincipal(PrincipalIdentity caller, PrincipalIdentity target) {
        if (caller == null || target == null || caller.userId() == null || target.userId() == null) {
            return false;
        }
        ScopeLevel scope = resolveScope(caller);
        if (scope == ScopeLevel.PLATFORM) {
            // Platform operators must explicitly bind an org context; never silently scan all tenants.
            return caller.orgId() != null && Objects.equals(caller.orgId(), target.orgId());
        }
        if (!sameTenant(caller.tenantCode(), target.tenantCode())
                || !Objects.equals(caller.orgId(), target.orgId())) {
            return false;
        }
        return switch (scope) {
            case SELF -> caller.userId().equals(target.userId());
            case HIERARCHY -> caller.userId().equals(target.userId())
                    || caller.directAndIndirectReportIds().contains(target.userId());
            case ORG -> true;
            case PLATFORM -> false;
        };
    }

    private boolean sameTenant(String a, String b) {
        return a != null && b != null && a.equalsIgnoreCase(b);
    }
}
