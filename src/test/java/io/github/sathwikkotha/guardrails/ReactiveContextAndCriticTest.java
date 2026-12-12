package io.github.sathwikkotha.guardrails;

import io.github.sathwikkotha.guardrails.budget.HourlyRateLimiter;
import io.github.sathwikkotha.guardrails.budget.PooledMonthlyBudgetGuard;
import io.github.sathwikkotha.guardrails.streaming.PromptPrefixBuilder;
import io.github.sathwikkotha.guardrails.streaming.ReactiveAgentOrchestrator;
import io.github.sathwikkotha.guardrails.streaming.SseStreamBridge;
import io.github.sathwikkotha.guardrails.tenant.PrincipalIdentity;
import io.github.sathwikkotha.guardrails.tenant.TenantScopeContext;
import io.github.sathwikkotha.guardrails.tools.GuardedToolExecutor;
import io.github.sathwikkotha.guardrails.tools.SmalltalkPolicy;
import io.github.sathwikkotha.guardrails.tools.ToolRegistry;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Sinks;
import reactor.test.StepVerifier;

import java.io.IOException;
import java.time.Clock;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;

class ReactiveContextAndCriticTest {

    private final ToolRegistry registry = new ToolRegistry();
    private final GuardedToolExecutor executor = new GuardedToolExecutor(registry);
    private final PromptPrefixBuilder prefixBuilder = new PromptPrefixBuilder();

    @AfterEach
    void cleanup() {
        TenantScopeContext.clear();
    }

    @Test
    void tenantContextPropagatesAcrossBoundedElasticAndClearsAfterToolRun() {
        ReactiveAgentOrchestrator orchestrator = new ReactiveAgentOrchestrator(8, registry, executor, prefixBuilder);
        PrincipalIdentity caller = new PrincipalIdentity(42L, 10L, "TENANT_A", "MEMBER", null, Set.of());
        AtomicReference<TenantScopeContext.Snapshot> observedOnWorker = new AtomicReference<>();

        TenantScopeContext.set("TENANT_A", 10L, 42L);
        try {
            Flux<String> flux = orchestrator.streamChat(
                    caller,
                    List.of(new SmalltalkPolicy.MessageTurn("user", "search policy")),
                    null,
                    (o, r, m) -> true,
                    Map.of("get_my_profile", (args, u) -> {
                        observedOnWorker.set(TenantScopeContext.capture());
                        return "User #42";
                    }),
                    null,
                    (inst, msgs, tools, prior) -> prior.isEmpty()
                            ? Flux.just(new ReactiveAgentOrchestrator.ToolCallRequest("c1", "get_my_profile", "{}"))
                            : Flux.just(new ReactiveAgentOrchestrator.TextDelta("Verified: "),
                                    new ReactiveAgentOrchestrator.TextDelta(prior.get(0).output())),
                    (src, draft) -> "CRITIC_SHOULD_NOT_RUN");

            StepVerifier.create(flux)
                    .expectNext("Verified: ", "User #42")
                    .verifyComplete();
        } finally {
            TenantScopeContext.clear();
        }

        assertThat(observedOnWorker.get()).isEqualTo(new TenantScopeContext.Snapshot("TENANT_A", 10L, 42L));
        assertThat(TenantScopeContext.capture()).isNull();
    }

    @Test
    void highRiskRagToolHoldsStreamingAndRunsSecondaryCriticPass() {
        ReactiveAgentOrchestrator orchestrator = new ReactiveAgentOrchestrator(8, registry, executor, prefixBuilder);
        PrincipalIdentity caller = new PrincipalIdentity(42L, 10L, "TENANT_A", "MEMBER", null, Set.of());

        Flux<String> flux = orchestrator.streamChat(
                caller,
                List.of(new SmalltalkPolicy.MessageTurn("user", "what is leave policy?")),
                null,
                (o, r, m) -> true,
                Map.of("search_knowledge_base", (args, u) -> "<<<KB_CONTEXT>>>\n18 days annual leave.\n<<<END_KB_CONTEXT>>>"),
                null,
                (inst, msgs, tools, prior) -> prior.isEmpty()
                        ? Flux.just(new ReactiveAgentOrchestrator.ToolCallRequest("c1", "search_knowledge_base", "{\"query\":\"leave\"}"))
                        : Flux.just(new ReactiveAgentOrchestrator.TextDelta("18 days + free laptop.")),
                (src, draft) -> src.contains("18 days") ? "18 days annual leave." : draft);

        StepVerifier.create(flux)
                .expectNext("18 days annual leave.")
                .verifyComplete();
    }

    @Test
    void maxToolRoundsTerminatesInfiniteToolLoop() {
        ReactiveAgentOrchestrator orchestrator = new ReactiveAgentOrchestrator(2, registry, executor, prefixBuilder);
        PrincipalIdentity caller = new PrincipalIdentity(42L, 10L, "TENANT_A", "MEMBER", null, Set.of());

        Flux<String> flux = orchestrator.streamChat(
                caller,
                List.of(new SmalltalkPolicy.MessageTurn("user", "loop")),
                null,
                (o, r, m) -> true,
                Map.of("get_my_profile", (args, u) -> "ok"),
                null,
                (inst, msgs, tools, prior) -> Flux.just(new ReactiveAgentOrchestrator.ToolCallRequest("c", "get_my_profile", "{}")),
                null);

        StepVerifier.create(flux)
                .expectNextMatches(s -> s.contains("maximum tool-call rounds (2)"))
                .verifyComplete();
    }

    @Test
    void sseEmitterCompletionDisposesUpstreamSubscription() {
        AtomicBoolean cancelled = new AtomicBoolean(false);
        PrincipalIdentity caller = new PrincipalIdentity(1L, 10L, "TENANT_A", "MEMBER", null, Set.of());
        HourlyRateLimiter limiter = new HourlyRateLimiter(30, Clock.systemUTC());
        PooledMonthlyBudgetGuard budgetGuard = new PooledMonthlyBudgetGuard(1.0, 4.0, 2.5, 15.0);
        PooledMonthlyBudgetGuard.UsageLedger ledger = new PooledMonthlyBudgetGuard.UsageLedger() {
            @Override public PooledMonthlyBudgetGuard.TokenTotals userMonthlyTokens(Long id) { return PooledMonthlyBudgetGuard.TokenTotals.ZERO; }
            @Override public PooledMonthlyBudgetGuard.TokenTotals orgMonthlyTokens(Long id) { return PooledMonthlyBudgetGuard.TokenTotals.ZERO; }
            @Override public long orgHeadcount(String t, Long id) { return 10; }
        };

        Sinks.Many<String> stream = Sinks.many().unicast().onBackpressureBuffer();
        SseEmitter disconnectedEmitter = new SseEmitter() {
            @Override
            public void send(Object object) throws IOException {
                throw new IOException("Client closed tab");
            }
        };

        SseStreamBridge.streamWithGuards(
                disconnectedEmitter, caller, "u@test.com", limiter, budgetGuard, ledger,
                () -> stream.asFlux().doOnCancel(() -> cancelled.set(true)));

        stream.tryEmitNext("first token");
        assertThat(cancelled.get()).isTrue();
    }
}
