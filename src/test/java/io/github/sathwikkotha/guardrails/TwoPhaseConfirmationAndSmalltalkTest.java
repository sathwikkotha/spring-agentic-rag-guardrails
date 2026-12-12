package io.github.sathwikkotha.guardrails;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.github.sathwikkotha.guardrails.tenant.PrincipalIdentity;
import io.github.sathwikkotha.guardrails.tools.GuardedToolExecutor;
import io.github.sathwikkotha.guardrails.tools.SmalltalkPolicy;
import io.github.sathwikkotha.guardrails.tools.ToolDefinition;
import io.github.sathwikkotha.guardrails.tools.ToolRegistry;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;

class TwoPhaseConfirmationAndSmalltalkTest {

    private final ToolRegistry registry = new ToolRegistry();
    private final GuardedToolExecutor executor = new GuardedToolExecutor(registry);
    private final ObjectMapper mapper = new ObjectMapper();

    @Test
    void mutatingSchemasInjectRequiredConfirmedFlagWhileReadToolsDoNot() {
        ToolDefinition mutating = registry.find("approve_expense");
        ToolDefinition readOnly = registry.find("get_my_profile");

        @SuppressWarnings("unchecked")
        Map<String, Object> mutParams = (Map<String, Object>) mutating.toOpenAiFunctionTool().get("parameters");
        @SuppressWarnings("unchecked")
        Map<String, Object> readParams = (Map<String, Object>) readOnly.toOpenAiFunctionTool().get("parameters");

        @SuppressWarnings("unchecked")
        List<String> required = (List<String>) mutParams.get("required");
        assertThat(required).contains("confirmed");
        assertThat(readParams).doesNotContainKey("required");
    }

    @Test
    void mutatingToolIsBlockedWithoutConfirmedTrueAndAuditedOnlyWhenExecuted() throws Exception {
        PrincipalIdentity finance = new PrincipalIdentity(1L, 10L, "TENANT_A", "FINANCE_ADMIN", null, Set.of());
        AtomicInteger sideEffects = new AtomicInteger();
        List<String> audits = new ArrayList<>();

        Map<String, java.util.function.BiFunction<com.fasterxml.jackson.databind.JsonNode, PrincipalIdentity, String>> handlers = Map.of(
                "get_my_profile", (args, u) -> "ok",
                "approve_expense", (args, u) -> {
                    sideEffects.incrementAndGet();
                    return "APPROVED:" + args.path("claimId").asText();
                }
        );

        String blocked = executor.execute(
                "approve_expense", mapper.readTree("{\"claimId\":\"C-1\",\"confirmed\":false}"),
                finance, (o, r, m) -> true, handlers, (u, t, s, err) -> audits.add(t + ":" + s));

        assertThat(blocked).startsWith("NEEDS_CONFIRMATION");
        assertThat(sideEffects.get()).isZero();
        assertThat(audits).isEmpty();

        // Read-only calls also stay out of mutating audit logs
        executor.execute("get_my_profile", mapper.readTree("{}"), finance, (o, r, m) -> true,
                handlers, (u, t, s, err) -> audits.add(t + ":" + s));
        assertThat(audits).isEmpty();

        String confirmed = executor.execute(
                "approve_expense", mapper.readTree("{\"claimId\":\"C-1\",\"confirmed\":true}"),
                finance, (o, r, m) -> true, handlers, (u, t, s, err) -> audits.add(t + ":" + s));

        assertThat(confirmed).isEqualTo("APPROVED:C-1");
        assertThat(sideEffects.get()).isEqualTo(1);
        assertThat(audits).containsExactly("approve_expense:SUCCESS");
    }

    @Test
    void roleGapIsEnforcedServerSideOnExecute() throws Exception {
        PrincipalIdentity finance = new PrincipalIdentity(1L, 10L, "TENANT_A", "FINANCE_ADMIN", null, Set.of());
        String result = executor.execute(
                "publish_announcement",
                mapper.readTree("{\"title\":\"Hi\",\"body\":\"All\",\"confirmed\":true}"),
                finance, (o, r, m) -> true, Map.of(), null);

        assertThat(result).startsWith("NOT_ALLOWED");
    }

    @Test
    void smalltalkSkipsToolsOnlyWhenNoConfirmationIsPending() {
        assertThat(SmalltalkPolicy.shouldSkipTools(List.of(
                new SmalltalkPolicy.MessageTurn("user", "thanks!")))).isTrue();

        assertThat(SmalltalkPolicy.shouldSkipTools(List.of(
                new SmalltalkPolicy.MessageTurn("assistant", "Approve claim C-1? " + SmalltalkPolicy.AWAITING_CONFIRMATION_TOKEN),
                new SmalltalkPolicy.MessageTurn("user", "thanks")))).isFalse();

        assertThat(SmalltalkPolicy.shouldSkipTools(List.of(
                new SmalltalkPolicy.MessageTurn("assistant", "Should I go ahead and submit this?"),
                new SmalltalkPolicy.MessageTurn("user", "ok")))).isFalse();
    }
}
