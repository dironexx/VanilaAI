package fun.vanillaland.vanilaai;

import java.io.IOException;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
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
                entries.put(new Key(QuestionText.normalize(question), world),
                    new Entry(question, world, count.longValue(), Instant.parse(time)));
            } catch (DateTimeParseException exception) {
                throw new IllegalArgumentException("unanswered.yml: недопустимое время записи");
            }
        }
        trim(limit);
    }

    void record(String question, String world, int limit, Instant time) {
        var key = new Key(QuestionText.normalize(question), world);
        Entry current = entries.get(key);
        long count = current == null ? 1 : current.count() + 1;
        String label = current == null ? question : current.question();
        entries.put(key, new Entry(label, world, count, time));
        dirty = true;
        trim(limit);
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
        Path temporary = Files.createTempFile(file.getParent(), "unanswered-", ".tmp");
        try {
            Files.writeString(temporary, yaml.saveToString());
            try {
                Files.move(temporary, file, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
            } catch (AtomicMoveNotSupportedException exception) {
                Files.move(temporary, file, StandardCopyOption.REPLACE_EXISTING);
            }
            dirty = false;
        } finally {
            Files.deleteIfExists(temporary);
        }
    }

    record Entry(String question, String world, long count, Instant lastSeen) {
    }

    private record Key(String question, String world) {
    }
}
