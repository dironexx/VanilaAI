package fun.vanillaland.vanilaai;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.util.ArrayDeque;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;
import org.bukkit.configuration.file.YamlConfiguration;

final class RefusedRequests {
    private static final Pattern TOKENS = Pattern.compile(
        "(?i)\\b(?:cfat_[a-z0-9_-]{16,}|gh[pousr]_[a-z0-9_]{16,}|github_pat_[a-z0-9_]{16,}|sk-[a-z0-9_-]{16,}"
            + "|[a-f0-9]{32}\\.[a-z0-9_-]{12,}"
            + "|bearer\\s+[a-z0-9._~+/-]{12,}={0,2})"
    );
    private static final Pattern CREDENTIAL_FIELDS = Pattern.compile(
        "(?iu)((?:api[-_ ]?(?:token|key)|cloudflare[-_ ]?api[-_ ]?token|account[-_ ]?id|password|пароль|токен)"
            + "\\s*[:=]\\s*)(?:\"[^\"]*\"|'[^']*'|[^\\s,;]+)"
    );
    private final Path file;
    private final ArrayDeque<Entry> entries = new ArrayDeque<>();
    private boolean dirty;

    RefusedRequests(Path file, int limit) throws IOException {
        this.file = file;
        if (Files.notExists(file)) {
            return;
        }
        List<?> rows = PluginConfig.readYaml(file).getList("attempts");
        if (rows == null) {
            throw new IllegalArgumentException("refused-requests.yml: ожидается список attempts");
        }
        for (Object row : rows) {
            if (!(row instanceof Map<?, ?> values) || !(values.get("player") instanceof String player)
                || !(values.get("question") instanceof String question) || !(values.get("reason") instanceof String reason)
                || !(values.get("time") instanceof String time) || player.isBlank() || question.isBlank()) {
                throw new IllegalArgumentException("refused-requests.yml: неверная запись");
            }
            try {
                String filtered = safeText(question);
                entries.addLast(new Entry(player, filtered, Reason.valueOf(reason), Instant.parse(time)));
                dirty |= !question.equals(filtered);
            } catch (IllegalArgumentException | DateTimeParseException exception) {
                throw new IllegalArgumentException("refused-requests.yml: недопустимая причина или время записи", exception);
            }
        }
        trim(limit);
    }

    void record(String player, String question, Reason reason, Instant time, int limit) {
        entries.addFirst(new Entry(player, safeText(question), reason, time));
        dirty = true;
        trim(limit);
    }

    List<Entry> latest(int limit) {
        return entries.stream().limit(limit).toList();
    }

    private void trim(int limit) {
        while (entries.size() > limit) {
            entries.removeLast();
            dirty = true;
        }
    }

    private static String safeText(String question) {
        String filtered = TOKENS.matcher(question).replaceAll("<скрыто>");
        return CREDENTIAL_FIELDS.matcher(filtered).replaceAll("$1<скрыто>").replaceAll("\\p{Cntrl}+", " ").strip();
    }

    void save() throws IOException {
        if (!dirty) {
            return;
        }
        var yaml = new YamlConfiguration();
        yaml.set("attempts", entries.stream().map(entry -> Map.of(
            "player", entry.player(), "question", entry.question(), "reason", entry.reason().name(), "time", entry.time().toString()
        )).toList());
        PluginConfig.writeYaml(file, yaml);
        dirty = false;
    }

    record Entry(String player, String question, Reason reason, Instant time) {
    }

    enum Reason {
        INTERNAL("admin.attempt-internal"), NO_FILE_ACCESS("admin.attempt-files"), REFUSED("admin.attempt-refused");

        private final String messageKey;

        Reason(String messageKey) {
            this.messageKey = messageKey;
        }

        String messageKey() {
            return messageKey;
        }

        static Reason fromReply(String id) {
            return switch (id) {
                case "INTERNAL" -> INTERNAL;
                case "NO_FILE_ACCESS" -> NO_FILE_ACCESS;
                case "REFUSED" -> REFUSED;
                default -> null;
            };
        }
    }
}
