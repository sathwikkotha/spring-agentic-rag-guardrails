package io.github.sathwikkotha.guardrails.tenant;

/**
 * Holds the active tenant and caller scope on the current thread and provides explicit
 * capture/restore primitives across reactive thread hops (Reactor Netty -> boundedElastic).
 */
public final class TenantScopeContext {

    private static final ThreadLocal<Snapshot> HOLDER = new ThreadLocal<>();

    private TenantScopeContext() {
    }

    public record Snapshot(String tenantCode, Long orgId, Long userId) {
    }

    public static void set(String tenantCode, Long orgId, Long userId) {
        HOLDER.set(new Snapshot(tenantCode, orgId, userId));
    }

    public static Snapshot capture() {
        return HOLDER.get();
    }

    public static void restore(Snapshot snapshot) {
        if (snapshot == null) {
            HOLDER.remove();
        } else {
            HOLDER.set(snapshot);
        }
    }

    public static void clear() {
        HOLDER.remove();
    }
}
