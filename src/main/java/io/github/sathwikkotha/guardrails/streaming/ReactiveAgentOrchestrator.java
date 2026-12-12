package io.github.sathwikkotha.guardrails.streaming;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.github.sathwikkotha.guardrails.tenant.PrincipalIdentity;
import io.github.sathwikkotha.guardrails.tenant.TenantScopeContext;
import io.github.sathwikkotha.guardrails.tools.GuardedToolExecutor;
import io.github.sathwikkotha.guardrails.tools.SmalltalkPolicy;
import io.github.sathwikkotha.guardrails.tools.ToolDefinition;
import io.github.sathwikkotha.guardrails.tools.ToolRegistry;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.core.publisher.Sinks;
import reactor.core.scheduler.Schedulers;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.function.BiFunction;

/**
 * Bounded reactive agent loop illustrating:
 * - Capturing ThreadLocal TenantScopeContext on the calling thread and restoring/clearing
 *   on Schedulers.boundedElastic() (never blocking Netty event loops).
 * - Capping tool recursion at MAX_TOOL_ROUNDS.
 * - Holding high-risk synthesis output for a secondary critic pass before emission.
 */
@Service
public class ReactiveAgentOrchestrator {

    public sealed interface ModelEvent permits TextDelta, ToolCallRequest {
    }

    public record TextDelta(String text) implements ModelEvent {
    }

    public record ToolCallRequest(String callId, String toolName, String rawArgsJson) implements ModelEvent {
    }

    public interface ModelStreamPort {
        Flux<ModelEvent> streamTurn(
                String instructions,
                List<SmalltalkPolicy.MessageTurn> messages,
                List<Map<String, Object>> tools,
                List<ToolCallOutcome> priorRoundOutcomes);
    }

    public interface CriticPort {
        String verifyDraft(String sourceData, String draft);
    }

    public record ToolCallOutcome(String callId, String toolName, String argsJson, String output) {
    }

    private final int maxToolRounds;
    private final ToolRegistry toolRegistry;
    private final GuardedToolExecutor toolExecutor;
    private final PromptPrefixBuilder prefixBuilder;
    private final ObjectMapper objectMapper = new ObjectMapper();

    public ReactiveAgentOrchestrator(
            @Value("${guardrails.llm.max-tool-rounds:8}") int maxToolRounds,
            ToolRegistry toolRegistry,
            GuardedToolExecutor toolExecutor,
            PromptPrefixBuilder prefixBuilder) {
        this.maxToolRounds = maxToolRounds;
        this.toolRegistry = toolRegistry;
        this.toolExecutor = toolExecutor;
        this.prefixBuilder = prefixBuilder;
    }

    public Flux<String> streamChat(
            PrincipalIdentity caller,
            List<SmalltalkPolicy.MessageTurn> history,
            String sessionMemory,
            ToolRegistry.ModulePermissionPort modulePort,
            Map<String, BiFunction<JsonNode, PrincipalIdentity, String>> handlers,
            GuardedToolExecutor.AuditRecorder auditRecorder,
            ModelStreamPort modelPort,
            CriticPort criticPort) {

        List<ToolDefinition> allowedDefs = toolRegistry.definitionsFor(caller, modulePort);
        String instructions = prefixBuilder.buildInstructions(caller, allowedDefs, history, sessionMemory);
        List<SmalltalkPolicy.MessageTurn> window = prefixBuilder.recentVerbatimWindow(history);
        List<Map<String, Object>> attachedTools = SmalltalkPolicy.shouldSkipTools(window)
                ? List.of()
                : allowedDefs.stream().map(ToolDefinition::toOpenAiFunctionTool).toList();

        return executeRound(
                caller, instructions, window, attachedTools, List.of(),
                modulePort, handlers, auditRecorder, modelPort, criticPort,
                new VerificationContext(), 0);
    }

    private Flux<String> executeRound(
            PrincipalIdentity caller,
            String instructions,
            List<SmalltalkPolicy.MessageTurn> window,
            List<Map<String, Object>> attachedTools,
            List<ToolCallOutcome> priorOutcomes,
            ToolRegistry.ModulePermissionPort modulePort,
            Map<String, BiFunction<JsonNode, PrincipalIdentity, String>> handlers,
            GuardedToolExecutor.AuditRecorder auditRecorder,
            ModelStreamPort modelPort,
            CriticPort criticPort,
            VerificationContext verification,
            int round) {

        Sinks.Many<String> sink = Sinks.many().unicast().onBackpressureBuffer();
        TenantScopeContext.Snapshot capturedScope = TenantScopeContext.capture();

        List<ToolCallRequest> pendingCalls = new ArrayList<>();
        StringBuilder collectedText = new StringBuilder();

        modelPort.streamTurn(instructions, window, attachedTools, priorOutcomes)
                .subscribe(
                        event -> {
                            if (event instanceof ToolCallRequest req) {
                                verification.observeToolCall(req.toolName());
                                pendingCalls.add(req);
                            } else if (event instanceof TextDelta delta && !delta.text().isEmpty()) {
                                collectedText.append(delta.text());
                                if (!verification.requiresCriticPass()) {
                                    sink.tryEmitNext(delta.text());
                                }
                            }
                        },
                        sink::tryEmitError,
                        () -> completeRound(
                                caller, instructions, window, attachedTools, priorOutcomes,
                                pendingCalls, collectedText.toString(),
                                capturedScope, modulePort, handlers, auditRecorder,
                                modelPort, criticPort, verification, round, sink));

        return sink.asFlux();
    }

    private void completeRound(
            PrincipalIdentity caller,
            String instructions,
            List<SmalltalkPolicy.MessageTurn> window,
            List<Map<String, Object>> attachedTools,
            List<ToolCallOutcome> priorOutcomes,
            List<ToolCallRequest> pendingCalls,
            String draftText,
            TenantScopeContext.Snapshot capturedScope,
            ToolRegistry.ModulePermissionPort modulePort,
            Map<String, BiFunction<JsonNode, PrincipalIdentity, String>> handlers,
            GuardedToolExecutor.AuditRecorder auditRecorder,
            ModelStreamPort modelPort,
            CriticPort criticPort,
            VerificationContext verification,
            int round,
            Sinks.Many<String> sink) {

        if (!pendingCalls.isEmpty() && round >= maxToolRounds) {
            sink.tryEmitNext("Reached maximum tool-call rounds (" + maxToolRounds + "). Please refine your request.");
            sink.tryEmitComplete();
            return;
        }

        if (!pendingCalls.isEmpty()) {
            Mono.fromRunnable(() -> runToolsOnWorker(
                            caller, instructions, window, attachedTools, priorOutcomes,
                            pendingCalls, capturedScope, modulePort, handlers, auditRecorder,
                            modelPort, criticPort, verification, round, sink))
                    .subscribeOn(Schedulers.boundedElastic())
                    .subscribe();
            return;
        }

        if (verification.requiresCriticPass() && criticPort != null && !draftText.isBlank()) {
            Mono.fromRunnable(() -> {
                        TenantScopeContext.restore(capturedScope);
                        try {
                            sink.tryEmitNext(criticPort.verifyDraft(verification.sourceData(), draftText));
                            sink.tryEmitComplete();
                        } finally {
                            TenantScopeContext.clear();
                        }
                    })
                    .subscribeOn(Schedulers.boundedElastic())
                    .subscribe();
            return;
        }

        sink.tryEmitComplete();
    }

    private void runToolsOnWorker(
            PrincipalIdentity caller,
            String instructions,
            List<SmalltalkPolicy.MessageTurn> window,
            List<Map<String, Object>> attachedTools,
            List<ToolCallOutcome> priorOutcomes,
            List<ToolCallRequest> pendingCalls,
            TenantScopeContext.Snapshot capturedScope,
            ToolRegistry.ModulePermissionPort modulePort,
            Map<String, BiFunction<JsonNode, PrincipalIdentity, String>> handlers,
            GuardedToolExecutor.AuditRecorder auditRecorder,
            ModelStreamPort modelPort,
            CriticPort criticPort,
            VerificationContext verification,
            int round,
            Sinks.Many<String> sink) {

        TenantScopeContext.restore(capturedScope);
        try {
            List<ToolCallOutcome> nextOutcomes = new ArrayList<>(priorOutcomes);
            for (ToolCallRequest call : pendingCalls) {
                String argsJson = (call.rawArgsJson() == null || call.rawArgsJson().isBlank()) ? "{}" : call.rawArgsJson();
                JsonNode args = objectMapper.readTree(argsJson);
                String output = toolExecutor.execute(call.toolName(), args, caller, modulePort, handlers, auditRecorder);
                verification.recordToolResult(call.toolName(), output);
                nextOutcomes.add(new ToolCallOutcome(call.callId(), call.toolName(), argsJson, output));
            }
            executeRound(
                    caller, instructions, window, attachedTools, nextOutcomes,
                    modulePort, handlers, auditRecorder, modelPort, criticPort,
                    verification, round + 1)
                    .subscribe(sink::tryEmitNext, sink::tryEmitError, sink::tryEmitComplete);
        } catch (Exception e) {
            sink.tryEmitError(e);
        } finally {
            TenantScopeContext.clear();
        }
    }
}
