package io.github.sathwikkotha.guardrails.streaming;

import io.github.sathwikkotha.guardrails.budget.HourlyRateLimiter;
import io.github.sathwikkotha.guardrails.budget.PooledMonthlyBudgetGuard;
import io.github.sathwikkotha.guardrails.tenant.PrincipalIdentity;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;
import reactor.core.Disposable;
import reactor.core.publisher.Flux;

import java.io.IOException;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Supplier;

/**
 * Reusable SSE streaming bridge that enforces rate/budget guards before subscribing
 * and disposes the upstream Reactive subscription immediately on client disconnect,
 * timeout, or error so cancelled browser tabs never burn downstream LLM tokens.
 */
public final class SseStreamBridge {

    private SseStreamBridge() {
    }

    public static SseEmitter streamWithGuards(
            PrincipalIdentity caller,
            String rateKey,
            HourlyRateLimiter rateLimiter,
            PooledMonthlyBudgetGuard budgetGuard,
            PooledMonthlyBudgetGuard.UsageLedger ledger,
            Supplier<Flux<String>> upstreamSupplier) {
        return streamWithGuards(
                new SseEmitter(300_000L), caller, rateKey, rateLimiter, budgetGuard, ledger, upstreamSupplier);
    }

    public static SseEmitter streamWithGuards(
            SseEmitter emitter,
            PrincipalIdentity caller,
            String rateKey,
            HourlyRateLimiter rateLimiter,
            PooledMonthlyBudgetGuard budgetGuard,
            PooledMonthlyBudgetGuard.UsageLedger ledger,
            Supplier<Flux<String>> upstreamSupplier) {

        if (!rateLimiter.allow(rateKey)) {
            sendAndComplete(emitter, "Hourly request limit reached. Please try again shortly.");
            return emitter;
        }
        if (caller != null && !budgetGuard.isWithinBudget(caller, ledger)) {
            // Deliberately neutral wording: never expose internal budget quotas or reset windows.
            sendAndComplete(emitter, "The assistant is temporarily busy. Please try again shortly.");
            return emitter;
        }

        AtomicReference<Disposable> subRef = new AtomicReference<>();
        Disposable subscription = upstreamSupplier.get()
                .doOnNext(chunk -> {
                    try {
                        emitter.send(chunk);
                    } catch (IOException | IllegalStateException e) {
                        Disposable active = subRef.get();
                        if (active != null) {
                            active.dispose();
                        }
                        emitter.complete();
                    }
                })
                .doOnComplete(emitter::complete)
                .doOnError(err -> emitter.complete())
                .subscribe();
        subRef.set(subscription);

        emitter.onCompletion(subscription::dispose);
        emitter.onTimeout(subscription::dispose);
        emitter.onError(err -> subscription.dispose());
        return emitter;
    }

    private static void sendAndComplete(SseEmitter emitter, String msg) {
        try {
            emitter.send(msg);
        } catch (IOException ignored) {
        } finally {
            emitter.complete();
        }
    }
}
