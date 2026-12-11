package fun.vanillaland.vanilaai;

import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.UUID;

final class ConversationHistory {
    private static final int MAX_PLAYERS = 512;
    private final LinkedHashMap<UUID, Dialogue> dialogues = new LinkedHashMap<>(16, 0.75f, true);

    Dialogue current(UUID player, String world, Instant time, PluginConfig config) {
        if (player == null || !config.history().enabled()) {
            return null;
        }
        Dialogue dialogue = dialogues.get(player);
        if (dialogue == null) {
            return null;
        }
        boolean outdated = !time.isBefore(dialogue.expiresAt()) || !dialogue.world().equals(world)
            || dialogue.turns().stream().anyMatch(turn -> !CloudflareClient.SPECIAL_REPLIES.containsKey(turn.id())
                && config.faq().find(turn.id(), world, time) == null);
        if (outdated) {
            dialogues.remove(player);
            return null;
        }
        return dialogue;
    }

    void remember(UUID player, Dialogue previous, Dialogue next) {
        if (player == null || next == null || next == previous || dialogues.get(player) != previous) {
            return;
        }
        dialogues.put(player, next);
        if (dialogues.size() > MAX_PLAYERS) {
            dialogues.pollFirstEntry();
        }
    }

    static Dialogue next(Dialogue previous, String world, String question, String id, Faq.Entry entry,
                         boolean continued, Instant time, PluginConfig.History settings) {
        String topic = topicFor(id, entry, continued ? previous : null);
        if (topic == null) {
            return null;
        }
        boolean keepPrevious = previous != null && time.isBefore(previous.expiresAt())
            && ((!topic.isEmpty() && topic.equals(previous.topic())) || continued && previous.topic().isEmpty());
        List<Turn> turns = keepPrevious ? new ArrayList<>(previous.turns()) : new ArrayList<>();
        turns.add(new Turn(RefusedRequests.safeText(question), id));
        int first = Math.max(0, turns.size() - settings.turns());
        return new Dialogue(world, topic, List.copyOf(turns.subList(first, turns.size())), time.plusSeconds(settings.idleMinutes() * 60L));
    }

    private static String topicFor(String id, Faq.Entry entry, Dialogue context) {
        if (entry != null) {
            return entry.topic();
        }
        return switch (id) {
            case "ABOUT_BOT" -> "assistant";
            case "CLARIFY" -> "building";
            case "CLARIFY_THEFT_OR_TRADE" -> "";
            case "UNKNOWN_MOD" -> "mods";
            case "CLARIFY_CONTEXT", "NO_INFO" -> context != null ? context.topic() : "";
            default -> null;
        };
    }

    void clear() {
        dialogues.clear();
    }

    record Dialogue(String world, String topic, List<Turn> turns, Instant expiresAt) {
        Turn last() {
            return turns.getLast();
        }

        boolean awaitingClarification() {
            return last().id().equals("CLARIFY") || last().id().equals("CLARIFY_CONTEXT")
                || last().id().equals("CLARIFY_THEFT_OR_TRADE");
        }

        boolean matches(String question, List<Faq.Entry> candidates) {
            return QuestionText.durationCondition(question)
                || awaitingClarification() && !topic.isEmpty() && question.split(" ").length <= 3
                || !candidates.isEmpty() && candidates.getFirst().topic().equals(topic);
        }
    }

    record Turn(String question, String id) {
    }
}
