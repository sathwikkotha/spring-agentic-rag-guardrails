package io.github.sathwikkotha.guardrails.tools;

import com.fasterxml.jackson.databind.JsonNode;
import io.github.sathwikkotha.guardrails.tenant.PrincipalIdentity;
import org.springframework.stereotype.Service;

import java.util.Map;
import java.util.function.BiFunction;

/**
 * Server-side tool execution gate:
 * 1) Re-verifies RBAC + module matrix permissions before running any tool.
 * 2) Rejects mutating tools unless `confirmed: true` is explicitly passed.
 * 3) Emits audit trail records only for mutating actions (never flooding logs with reads).
 */
@Service
public class GuardedToolExecutor {

    public interface AuditRecorder {
        void record(PrincipalIdentity caller, String toolName, String status, String reason);
    }

    private final ToolRegistry registry;

    public GuardedToolExecutor(ToolRegistry registry) {
        this.registry = registry;
    }

    public String execute(
            String toolName,
            JsonNode args,
            PrincipalIdentity caller,
            ToolRegistry.ModulePermissionPort modulePort,
            Map<String, BiFunction<JsonNode, PrincipalIdentity, String>> handlers,
            AuditRecorder auditRecorder) {

        if (!registry.isToolAllowed(toolName, caller, modulePort)) {
            return "NOT_ALLOWED: Tool '" + toolName + "' is not available for role "
                    + (caller == null ? "UNKNOWN" : caller.effectiveRole()) + ".";
        }

        ToolDefinition def = registry.find(toolName);
        if (def != null && def.mutating() && !isConfirmed(args)) {
            return "NEEDS_CONFIRMATION: Action '" + toolName + "' was not executed because confirmed=true was not provided.";
        }

        BiFunction<JsonNode, PrincipalIdentity, String> handler = handlers.get(toolName);
        if (handler == null) {
            return "UNIMPLEMENTED: No handler registered for '" + toolName + "'.";
        }

        if (def == null || !def.mutating()) {
            return handler.apply(args, caller);
        }

        try {
            String result = handler.apply(args, caller);
            if (auditRecorder != null) {
                auditRecorder.record(caller, toolName, "SUCCESS", null);
            }
            return result;
        } catch (RuntimeException ex) {
            if (auditRecorder != null) {
                auditRecorder.record(caller, toolName, "FAILURE", ex.getMessage());
            }
            throw ex;
        }
    }

    private boolean isConfirmed(JsonNode args) {
        return args != null && args.path("confirmed").asBoolean(false);
    }
}
