package io.github.sathwikkotha.guardrails.streaming;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;

/**
 * Tracks whether a high-risk synthesis/RAG tool ran during a turn.
 * Deterministic lookups stream tokens immediately; high-risk turns hold the draft
 * so a secondary critic pass can verify every claim against collected tool outputs.
 */
public final class VerificationContext {

    private static final Set<String> HIGH_RISK_TOOLS = Set.of(
            "search_knowledge_base",
            "get_org_ledger",
            "get_team_summary"
    );

    private final List<String> recordedOutputs = new ArrayList<>();
    private boolean verificationRequired;

    public void observeToolCall(String toolName) {
        if (HIGH_RISK_TOOLS.contains(toolName)) {
            verificationRequired = true;
        }
    }

    public void recordToolResult(String toolName, String output) {
        observeToolCall(toolName);
        recordedOutputs.add("TOOL: " + toolName + "\nOUTPUT:\n" + (output == null ? "" : output));
    }

    public boolean requiresCriticPass() {
        return verificationRequired;
    }

    public String sourceData() {
        return String.join("\n\n", recordedOutputs);
    }
}
