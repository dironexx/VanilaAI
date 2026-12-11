package fun.vanillaland.vanilaai;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.bukkit.configuration.file.YamlConfiguration;

final class UnansweredQuestions {
    private final Path file;
    private final Map<Key, Entry> entries = new HashMap<>();
    private boolean dirty;

    UnansweredQuestions(Path file, int limit) throws IOException {
        this.file = file;
        if (Files.notExists(file)) {
            return;
        }
        List<?> rows = PluginConfig.readYaml(file).getList("questions");
        if (rows == null) {
            throw new IllegalArgumentException("unanswered.yml: ожидается список questions");
        }
        for (Object row : rows) {
            if (!(row instanceof Map<?, ?> values) || !(values.get("question") instanceof String question)
                || !(values.get("world") instanceof String world) || !(values.get("count") instanceof Number count)
                || !(values.get("last-seen") instanceof String time) || question.isBlank() || count.longValue() < 1) {
                throw new IllegalArgumentException("unanswered.yml: неверная запись");
            }
            try {
                String filtered = RefusedRequests.safeText(question);
                var key = new Key(QuestionText.normalize(filtered), world);
                dirty |= !question.equals(filtered) || entries.containsKey(key);
                entries.merge(key, new Entry(filtered, world, count.longValue(), Instant.parse(time)), UnansweredQuestions::combine);
            } catch (DateTimeParseException exception) {
                throw new IllegalArgumentException("unanswered.yml: недопустимое время записи");
            }
        }
        trim(limit);
    }

    void record(String question, String world, int limit, Instant time) {
        String filtered = RefusedRequests.safeText(question);
        var key = new Key(QuestionText.normalize(filtered), world);
        entries.merge(key, new Entry(filtered, world, 1, time), UnansweredQuestions::combine);
        dirty = true;
        trim(limit);
    }

    private static Entry combine(Entry first, Entry second) {
        long count = first.count() + Math.min(second.count(), Long.MAX_VALUE - first.count());
        Instant time = first.lastSeen().isAfter(second.lastSeen()) ? first.lastSeen() : second.lastSeen();
        return new Entry(first.question(), first.world(), count, time);
    }

    private void trim(int limit) {
        while (entries.size() > limit) {
            Key oldest = entries.entrySet().stream()
                .min(Comparator.comparing((Map.Entry<Key, Entry> entry) -> entry.getValue().lastSeen()))
                .orElseThrow().getKey();
            entries.remove(oldest);
            dirty = true;
        }
    }

    List<Entry> top() {
        return entries.values().stream().sorted(Comparator.comparingLong(Entry::count).reversed()
            .thenComparing(Entry::lastSeen, Comparator.reverseOrder()).thenComparing(Entry::question)).toList();
    }

    void save() throws IOException {
        if (!dirty) {
            return;
        }
        List<Map<String, Object>> rows = top().stream().map(entry -> Map.<String, Object>of(
            "question", entry.question(), "world", entry.world(), "count", entry.count(),
            "last-seen", entry.lastSeen().toString())).toList();
        YamlConfiguration yaml = new YamlConfiguration();
        yaml.set("questions", rows);
        PluginConfig.writeYaml(file, yaml);
        dirty = false;
    }

    record Entry(String question, String world, long count, Instant lastSeen) {
    }

    private record Key(String question, String world) {
    }
}
