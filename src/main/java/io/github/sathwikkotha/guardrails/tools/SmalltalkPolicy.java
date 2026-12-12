package io.github.sathwikkotha.guardrails.tools;

import java.util.List;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * Deterministic smalltalk vs. pending-confirmation guard.
 *
 * Only exact greetings/gratitude skip tool attachment, and never when the assistant's
 * previous turn asked for action confirmation (detected via hidden token or phrasing regex).
 * Affirmative words ("ok", "yes", "sure") are deliberately excluded from smalltalk.
 */
public final class SmalltalkPolicy {

    public static final String AWAITING_CONFIRMATION_TOKEN = "[[AWAITING_CONFIRMATION]]";

    private static final Set<String> SMALL_TALK_WHITELIST = Set.of(
            "hi", "hello", "hey", "thanks", "thank you", "thanks a lot", "bye", "goodbye"
    );

    private static final Pattern PENDING_CONFIRMATION_PATTERN = Pattern.compile(
            "\\b(should i|shall i|do you want me to|would you like me to|can i go ahead|confirm|proceed\\??$|go ahead\\??$)\\b",
            Pattern.CASE_INSENSITIVE
    );

    private SmalltalkPolicy() {
    }

    public record MessageTurn(String role, String content) {
    }

    public static boolean shouldSkipTools(List<MessageTurn> history) {
        if (history == null || history.isEmpty()) {
            return false;
        }
        String lastUser = lastMessageByRole(history, "user");
        return isPureSmalltalk(lastUser) && !isPendingConfirmation(history);
    }

    static boolean isPureSmalltalk(String text) {
        if (text == null) {
            return false;
        }
        String normalized = text.trim().toLowerCase().replaceAll("[!.?]+$", "");
        return SMALL_TALK_WHITELIST.contains(normalized);
    }

    static boolean isPendingConfirmation(List<MessageTurn> history) {
        String lastAssistant = lastMessageByRole(history, "assistant");
        if (lastAssistant == null) {
            return false;
        }
        return lastAssistant.contains(AWAITING_CONFIRMATION_TOKEN)
                || PENDING_CONFIRMATION_PATTERN.matcher(lastAssistant).find();
    }

    private static String lastMessageByRole(List<MessageTurn> history, String role) {
        for (int i = history.size() - 1; i >= 0; i--) {
            MessageTurn turn = history.get(i);
            if (role.equals(turn.role())) {
                return turn.content() == null ? "" : turn.content();
            }
        }
        return null;
    }
}
