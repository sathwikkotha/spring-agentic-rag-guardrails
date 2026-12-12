# spring-agentic-rag-guardrails

[![CI](https://github.com/sathwikkotha/spring-agentic-rag-guardrails/actions/workflows/ci.yml/badge.svg)](https://github.com/sathwikkotha/spring-agentic-rag-guardrails/actions/workflows/ci.yml)

Production-grade **Java 17 / Spring Boot 3.2 + Reactor Netty SSE + Qdrant** reference implementation of defense-in-depth guardrails for multi-tenant enterprise AI assistants.

Extracted as a **clean-room open-source blueprint** of the architecture and edge-case mitigations engineered for production enterprise deployments.

## Architecture

```mermaid
flowchart LR
    C[Client SSE] -->|"POST /api/agent/chat"| G1[HourlyRateLimiter + PooledMonthlyBudgetGuard]
    G1 --> RBAC[AccessScopeService + ToolRegistry]
    RBAC --> P[PromptPrefixBuilder\nStatic Prefix + Tail Context]
    P --> R[ReactiveAgentOrchestrator\nNetty SSE -> boundedElastic]
    R -->|Mutating Tools| GATE[GuardedToolExecutor\nconfirmed:true + Audit]
    R -->|KB Search| KB[HybridTenantKnowledgeService\nkb_tenant_code + Fence]
    KB --> Q[(Qdrant REST WebClient\n16 MB Codec + Idle Pool)]
    R -->|High-Risk Synthesis| CRITIC[Secondary Critic Pass]
    CRITIC --> C
```

## Production Failure Modes Solved

| Category | Real-World Failure Mode | Mitigation in This Repo |
|---|---|---|
| **Reactive Threading** | Reactor Netty thread switches wipe `ThreadLocal` tenant/auth context; `.block()` throws on event-loop threads | [`TenantScopeContext`](src/main/java/io/github/sathwikkotha/guardrails/tenant/TenantScopeContext.java) + `Schedulers.boundedElastic()` capture/restore/finally-clear in [`ReactiveAgentOrchestrator`](src/main/java/io/github/sathwikkotha/guardrails/streaming/ReactiveAgentOrchestrator.java) |
| **SSE Billing Leak** | Closing a browser tab completes `SseEmitter` without cancelling the upstream LLM `Flux` | [`SseStreamBridge`](src/main/java/io/github/sathwikkotha/guardrails/streaming/SseStreamBridge.java) wires `onCompletion` / `onTimeout` / `onError` to `subscription::dispose` |
| **WebClient `200 OK` Crash** | Vector batches >256 KB hit `DataBufferLimitException` wrapped as a `200 OK` error; idle pooled TCP sockets reset behind NAT | [`QdrantRestClient`](src/main/java/io/github/sathwikkotha/guardrails/rag/QdrantRestClient.java) sets `16 MB` codec buffer + `20s` idle eviction pool |
| **Impersonation Leakage** | Platform operator impersonating a tenant reads/deletes inside the tenant's collection | [`HybridTenantKnowledgeService`](src/main/java/io/github/sathwikkotha/guardrails/rag/HybridTenantKnowledgeService.java) confines `PLATFORM_ADMIN` unconditionally to `kb_global` |
| **Mutation Hallucination** | Prompt-only "confirm before acting" fails under non-compliant outputs or polite `"ok"`/`"thanks"` confirmations | [`ToolDefinition`](src/main/java/io/github/sathwikkotha/guardrails/tools/ToolDefinition.java) injects `confirmed`, [`GuardedToolExecutor`](src/main/java/io/github/sathwikkotha/guardrails/tools/GuardedToolExecutor.java) blocks unless `confirmed: true`, and [`SmalltalkPolicy`](src/main/java/io/github/sathwikkotha/guardrails/tools/SmalltalkPolicy.java) preserves tools when `[[AWAITING_CONFIRMATION]]` is active |
| **Prompt Cache Misses** | User/date/memory injected at prompt start breaks prefix caching across users | [`PromptPrefixBuilder`](src/main/java/io/github/sathwikkotha/guardrails/streaming/PromptPrefixBuilder.java) locks a byte-identical per-role prefix and appends volatile context at the tail |
| **Budget & Rate Exhaustion** | Per-user caps starve heavy users while hourly caps fail to bound monthly dollar spend | [`PooledMonthlyBudgetGuard`](src/main/java/io/github/sathwikkotha/guardrails/budget/PooledMonthlyBudgetGuard.java) pools `headcount × rate` with a `4.0×` individual backstop |
| **Unverified Synthesis** | RAG / cross-tool summaries hallucinate claims mid-stream | [`VerificationContext`](src/main/java/io/github/sathwikkotha/guardrails/streaming/VerificationContext.java) holds streaming on high-risk tools for a secondary critic pass |

## Run Tests

```bash
./mvnw test
```

No external services or API keys are required — `QdrantBufferAndFencingTest` uses an in-process JDK `HttpServer` and `ReactiveContextAndCriticTest` verifies thread hops via Reactor `StepVerifier`.

## Optional Local Qdrant

```bash
docker compose up -d
```
