package io.github.sathwikkotha.guardrails;

import io.github.sathwikkotha.guardrails.budget.HourlyRateLimiter;
import io.github.sathwikkotha.guardrails.budget.PooledMonthlyBudgetGuard;
import io.github.sathwikkotha.guardrails.streaming.PromptPrefixBuilder;
import io.github.sathwikkotha.guardrails.tenant.PrincipalIdentity;
import io.github.sathwikkotha.guardrails.tools.SmalltalkPolicy;
import io.github.sathwikkotha.guardrails.tools.ToolRegistry;
import org.junit.jupiter.api.Test;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.util.List;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;

class BudgetAndPromptCachingTest {

    @Test
    void pooledOrgBudgetSupportsSkewedHeavyUserUpToBackstop() {
        PooledMonthlyBudgetGuard guard = new PooledMonthlyBudgetGuard(1.0, 4.0, 2.50, 15.00);
        PrincipalIdentity heavyUser = new PrincipalIdentity(1L, 10L, "TENANT_A", "MEMBER", null, Set.of());

        // 10 employees -> $10 org pool; heavy user spent $2.50 (< $4.00 backstop), org spent $5.00 (< $10)
        PooledMonthlyBudgetGuard.UsageLedger withinPool = new PooledMonthlyBudgetGuard.UsageLedger() {
            @Override public PooledMonthlyBudgetGuard.TokenTotals userMonthlyTokens(Long id) {
                return new PooledMonthlyBudgetGuard.TokenTotals(1_000_000L, 0L); // $2.50
            }
            @Override public PooledMonthlyBudgetGuard.TokenTotals orgMonthlyTokens(Long id) {
                return new PooledMonthlyBudgetGuard.TokenTotals(2_000_000L, 0L); // $5.00
            }
            @Override public long orgHeadcount(String t, Long id) { return 10L; }
        };
        assertThat(guard.isWithinBudget(heavyUser, withinPool)).isTrue();

        // User hits 4.0x backstop ($4.00) -> blocked even though org pool ($5/$10) still has room
        PooledMonthlyBudgetGuard.UsageLedger overBackstop = new PooledMonthlyBudgetGuard.UsageLedger() {
            @Override public PooledMonthlyBudgetGuard.TokenTotals userMonthlyTokens(Long id) {
                return new PooledMonthlyBudgetGuard.TokenTotals(1_600_000L, 0L); // $4.00
            }
            @Override public PooledMonthlyBudgetGuard.TokenTotals orgMonthlyTokens(Long id) {
                return new PooledMonthlyBudgetGuard.TokenTotals(2_000_000L, 0L); // $5.00
            }
            @Override public long orgHeadcount(String t, Long id) { return 10L; }
        };
        assertThat(guard.isWithinBudget(heavyUser, overBackstop)).isFalse();
    }

    @Test
    void hourlyRateLimiterBlocksAboveThresholdAndResetsNextHour() {
        Instant t0 = Instant.parse("2026-12-01T10:00:00Z");
        Clock fixedStart = Clock.fixed(t0, ZoneId.of("UTC"));
        HourlyRateLimiter limiter = new HourlyRateLimiter(2, fixedStart);

        assertThat(limiter.allow("a@co.com")).isTrue();
        assertThat(limiter.allow("a@co.com")).isTrue();
        assertThat(limiter.allow("a@co.com")).isFalse();

        HourlyRateLimiter rolledWindow = new HourlyRateLimiter(2, Clock.fixed(t0.plusSeconds(3601), ZoneId.of("UTC")));
        assertThat(rolledWindow.allow("a@co.com")).isTrue();
    }

    @Test
    void staticRolePromptPrefixRemainsByteIdenticalAcrossUsersForPromptCaching() {
        PromptPrefixBuilder builder = new PromptPrefixBuilder();
        ToolRegistry registry = new ToolRegistry();

        PrincipalIdentity userOne = new PrincipalIdentity(1L, 10L, "TENANT_A", "MEMBER", null, Set.of());
        PrincipalIdentity userTwo = new PrincipalIdentity(99L, 20L, "TENANT_B", "MEMBER", null, Set.of());

        String promptOne = builder.buildInstructions(
                userOne, registry.definitionsFor(userOne, null), List.of(), "prefers concise replies");
        String promptTwo = builder.buildInstructions(
                userTwo, registry.definitionsFor(userTwo, null),
                List.of(
                        new SmalltalkPolicy.MessageTurn("user", "old turn 1"),
                        new SmalltalkPolicy.MessageTurn("assistant", "old reply 1"),
                        new SmalltalkPolicy.MessageTurn("user", "recent 1"),
                        new SmalltalkPolicy.MessageTurn("assistant", "recent 2"),
                        new SmalltalkPolicy.MessageTurn("user", "recent 3")),
                null);

        String prefixOne = promptOne.substring(0, promptOne.indexOf("\nCONTEXT (per-request tail):"));
        String prefixTwo = promptTwo.substring(0, promptTwo.indexOf("\nCONTEXT (per-request tail):"));
        assertThat(prefixOne).isEqualTo(prefixTwo);
        assertThat(promptTwo).contains("OLDER TURNS RECAP:\nuser: old turn 1 | assistant: old reply 1");
    }
}
