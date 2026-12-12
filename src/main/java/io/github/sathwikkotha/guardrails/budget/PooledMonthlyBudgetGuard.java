package io.github.sathwikkotha.guardrails.budget;

import io.github.sathwikkotha.guardrails.tenant.PrincipalIdentity;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/**
 * Enforces an organization-pooled monthly LLM token budget (headcount * perUserUsd)
 * paired with an individual per-user backstop multiplier so skewed heavy users are
 * supported without letting one runaway user exhaust the whole organization's allowance.
 *
 * Pricing conservatively ignores prompt-cache discounts so the guard never overshoots.
 */
@Component
public class PooledMonthlyBudgetGuard {

    public record TokenTotals(long inputTokens, long outputTokens) {
        public static final TokenTotals ZERO = new TokenTotals(0, 0);
    }

    public interface UsageLedger {
        TokenTotals userMonthlyTokens(Long userId);

        TokenTotals orgMonthlyTokens(Long orgId);

        long orgHeadcount(String tenantCode, Long orgId);
    }

    private final double monthlyUsdPerUser;
    private final double perUserBackstopMultiplier;
    private final double inputUsdPerMillion;
    private final double outputUsdPerMillion;

    public PooledMonthlyBudgetGuard(
            @Value("${guardrails.budget.monthly-usd-per-user:1.00}") double monthlyUsdPerUser,
            @Value("${guardrails.budget.per-user-backstop-multiplier:4.0}") double perUserBackstopMultiplier,
            @Value("${guardrails.budget.input-usd-per-million:2.50}") double inputUsdPerMillion,
            @Value("${guardrails.budget.output-usd-per-million:15.00}") double outputUsdPerMillion) {
        this.monthlyUsdPerUser = monthlyUsdPerUser;
        this.perUserBackstopMultiplier = perUserBackstopMultiplier;
        this.inputUsdPerMillion = inputUsdPerMillion;
        this.outputUsdPerMillion = outputUsdPerMillion;
    }

    public boolean isWithinBudget(PrincipalIdentity caller, UsageLedger ledger) {
        if (caller == null || caller.userId() == null || ledger == null) {
            return true;
        }
        double userSpent = computeCostUsd(ledger.userMonthlyTokens(caller.userId()));
        if (userSpent >= monthlyUsdPerUser * perUserBackstopMultiplier) {
            return false;
        }
        if (caller.orgId() == null) {
            return true;
        }
        long headcount = Math.max(ledger.orgHeadcount(caller.tenantCode(), caller.orgId()), 1L);
        double orgBudget = monthlyUsdPerUser * headcount;
        double orgSpent = computeCostUsd(ledger.orgMonthlyTokens(caller.orgId()));
        return orgSpent < orgBudget;
    }

    public double computeCostUsd(TokenTotals totals) {
        if (totals == null) {
            return 0.0;
        }
        return (Math.max(0L, totals.inputTokens()) / 1_000_000.0) * inputUsdPerMillion
                + (Math.max(0L, totals.outputTokens()) / 1_000_000.0) * outputUsdPerMillion;
    }
}
