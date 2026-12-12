package io.github.sathwikkotha.guardrails.budget;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.time.Clock;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Fixed-window per-user hourly request limiter blocking rapid burst loops before LLM calls.
 */
@Component
public class HourlyRateLimiter {

    private final int maxRequestsPerHour;
    private final Clock clock;
    private final ConcurrentHashMap<String, WindowCounter> counters = new ConcurrentHashMap<>();

    public HourlyRateLimiter(
            @Value("${guardrails.budget.hourly-requests-per-user:30}") int maxRequestsPerHour) {
        this(maxRequestsPerHour, Clock.systemUTC());
    }

    public HourlyRateLimiter(int maxRequestsPerHour, Clock clock) {
        this.maxRequestsPerHour = maxRequestsPerHour;
        this.clock = clock;
    }

    public boolean allow(String principalKey) {
        if (principalKey == null || principalKey.isBlank()) {
            return false;
        }
        long nowEpochSec = clock.instant().getEpochSecond();
        WindowCounter state = counters.compute(principalKey, (k, existing) -> {
            if (existing == null || nowEpochSec - existing.windowStartSec >= 3600) {
                return new WindowCounter(nowEpochSec, new AtomicInteger(0));
            }
            return existing;
        });
        return state.count.incrementAndGet() <= maxRequestsPerHour;
    }

    private record WindowCounter(long windowStartSec, AtomicInteger count) {
    }
}
