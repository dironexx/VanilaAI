package fun.vanillaland.vanilaai;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.time.LocalTime;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.EnumMap;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import net.kyori.adventure.text.format.TextColor;
import org.bukkit.configuration.ConfigurationSection;
import org.bukkit.configuration.InvalidConfigurationException;
import org.bukkit.configuration.file.YamlConfiguration;

record PluginConfig(
    Set<String> chatTriggers, String firstTrigger, int questionLimit,
    PublicFaq publicFaq,
    boolean fuzzyMatching, int pageSize, int unansweredLimit, int cacheSeconds, int cacheLimit,
    History history, boolean playerContextEnabled, Audit audit, Cloudflare cloudflare, Zai zai, ChatStyle style, Messages messages,
    Faq faq, String prompt, AiSchedule ai
) {
    static final String FAQ_PLACEHOLDER = "{{FAQ_ENTRIES_JSON}}";
    static final String CONVERSATION_PLACEHOLDER = "{{CONVERSATION_JSON}}";
    static final String CONTEXT_PLACEHOLDER = "{{PLAYER_CONTEXT_JSON}}";
    static final int ANSWER_LIMIT = 240;
    private static final Set<String> OLD_PROMPTS = Set.of(
        "048c019e46c56bff26d1a03d4b2c2433a32c9f551fb956a18dfb1d7149f1a5d6",
        "1f8e1554920da2423a9f6e8436a6822aa5870c94af9713b1c7828b31aabbdd21",
        "9fc8634e59166d30214f3ab01d20cb8f8a05eb316cf09f8fbf602235dde60fca",
        "b54e7df52772c50332afccde2c093d7b40eb149cf5d8df883979b420698cf071",
        "98559d8956535947c4fda79326fd9c6e01d619321058fa82a5fb76ced71b127c",
        "0a653e82c1b47fdd1691007f4aaaa5182a4fa908cebbb9f3146bace952112668",
        "2638a613928462139f44cc4d840ccefa033f3eac4ea32fd7a4efcecccdc6bcab"
    );
    private static final String FALLBACK_MODELS = "cloudflare.fallback.models";
    private static final List<Map<String, Object>> OLD_DEFAULT_RESERVES = List.of(
        Map.of("id", "@cf/openai/gpt-oss-120b", "reasoning-effort", "low", "max-tokens", 768),
        Map.of("id", "@cf/google/gemma-4-26b-a4b-it", "thinking", false, "max-tokens", 192),
        Map.of("id", "@cf/zai-org/glm-4.7-flash", "thinking", false, "max-tokens", 192)
    );
    private static final Map<String, String> OLD_MESSAGE_DEFAULTS = Map.ofEntries(
        Map.entry("answers.unavailable", "Помощник временно недоступен. Готовые ответы есть в /faq."),
        Map.entry("chat.help", "Задай вопрос: /vanilaai <вопрос> или {trigger} <вопрос>."),
        Map.entry("admin.test-usage", "/faq test <вопрос>"),
        Map.entry("menu.not-found", "Эта запись сейчас недоступна. Открой /faq."),
        Map.entry("help.player-question", "/vanilaai <вопрос> — задать вопрос."),
        Map.entry("help.player-chat", "{trigger}, <вопрос> — обратиться ко мне в чате."),
        Map.entry("help.player-faq", "/vanilaai faq — справочник. /vanilaai faq help — как им пользоваться."),
        Map.entry("help.player-auto", "На знакомые вопросы в общем чате отвечаю тебе лично из справочника."),
        Map.entry("help.player-admin", "/vanilaai admin help — справка для админов."),
        Map.entry("help.faq-menu", "Нажми на раздел, затем на вопрос. Для перехода листай страницы."),
        Map.entry("help.faq-local", "Справочник — готовые ответы VanillaLand. Для него не нужен Cloudflare."),
        Map.entry("help.faq-cloud", "Если не нашёл вопрос, задай его через /vanilaai <вопрос>. При необходимости подключится модель."),
        Map.entry("help.admin-status", "/vanilaai admin status — настройки и состояние Cloudflare."),
        Map.entry("help.admin-check", "/vanilaai admin check — проверить связь с Cloudflare."),
        Map.entry("help.admin-test", "/vanilaai admin test <вопрос> — источник, ID ответа и время."),
        Map.entry("help.admin-reload", "/vanilaai admin reload — перечитать настройки и FAQ."),
        Map.entry("help.admin-unanswered", "/vanilaai admin unanswered — игровые вопросы без ответа."),
        Map.entry("admin.unanswered-info", "Повторов: {count} · мир: {world} · последний: {time}")
    );
    static PluginConfig load(Path directory) throws IOException {
        var settingsFile = Resource.read(directory.resolve("config.yml"));
        var settings = readYaml(settingsFile.text(), "config.yml");
        var defaults = readYaml(settingsFile.bundled(), "config.yml");
        boolean settingsChanged = addMissingDefaults(settings, defaults);
        settingsChanged |= updateOldSettings(settings, defaults);

        var messagesFile = Resource.read(directory.resolve("messages.yml"));
        var messagesYaml = readYaml(messagesFile.text(), "messages.yml");
        var messageDefaults = readYaml(messagesFile.bundled(), "messages.yml");
        boolean messagesChanged = addMissingDefaults(messagesYaml, messageDefaults);
        for (var entry : OLD_MESSAGE_DEFAULTS.entrySet()) {
            if (entry.getValue().equals(messagesYaml.get(entry.getKey()))) {
                messagesYaml.set(entry.getKey(), messageDefaults.get(entry.getKey()));
                messagesChanged = true;
            }
        }

        var faqFile = Resource.read(directory.resolve("faq.yml"));
        var promptFile = Resource.read(directory.resolve("system-prompt.txt"));
        Path defaultsFile = directory.resolve(".defaults.yml");
        String previous = readOptional(defaultsFile);
        var previousDefaults = previous == null ? null : readYaml(previous, ".defaults.yml");
        var faq = Faq.load(faqFile.text(), faqFile.bundled(), previousDefaults);
        String promptChecksum = fingerprint(promptFile.text());
        boolean stockPrompt = OLD_PROMPTS.contains(promptChecksum)
            || previousDefaults != null && promptChecksum.equals(previousDefaults.getString("system-prompt-sha256"));
        String promptText = stockPrompt ? promptFile.bundled() : promptFile.text();
        PluginConfig config = readConfig(settings, readMessages(messagesYaml, messageDefaults), faq.faq(),
            loadPrompt(promptText, promptFile.bundled()));

        // Сперва проверяем все файлы, чтобы не переписать настройки при неудачной загрузке.
        Files.createDirectories(directory);
        settingsFile.save(settingsChanged ? settings.saveToString() : settingsFile.text());
        messagesFile.save(messagesChanged ? messagesYaml.saveToString() : messagesFile.text());
        faqFile.save(faq.text());
        promptFile.save(promptText);
        // Снимок поставки помогает отличить новые карточки от удалённых администратором.
        String currentDefaults = faqFile.bundled().stripTrailing() + "\n\nfaq-sha256: " + fingerprint(faqFile.bundled())
            + "\nsystem-prompt-sha256: " + fingerprint(promptFile.bundled()) + "\n";
        if (!currentDefaults.equals(previous)) {
            writeText(defaultsFile, currentDefaults);
        }
        return config;
    }

    private static PluginConfig readConfig(YamlConfiguration settings, Messages messages, Faq faq, String prompt) {
        List<?> triggers = settings.getList("chat.triggers");
        if (triggers == null || triggers.isEmpty()) {
            throw new IllegalArgumentException("chat.triggers должен содержать хотя бы одно обращение");
        }
        boolean acceptPlain = bool(settings, "chat.accept-without-exclamation");
        Set<String> normalizedTriggers = new LinkedHashSet<>();
        for (Object value : triggers) {
            String trigger = line(value, "chat.triggers", 40);
            if (!trigger.matches("!?[\\p{L}\\p{N}]+")) {
                throw new IllegalArgumentException("chat.triggers должен содержать обращения вида Ванилла или !Ванилла");
            }
            String normalized = trigger.toLowerCase(Locale.ROOT);
            normalizedTriggers.add(normalized);
            if (acceptPlain && normalized.startsWith("!")) {
                normalizedTriggers.add(normalized.substring(1));
            }
        }
        String firstTrigger = line(triggers.getFirst(), "chat.triggers", 40);
        if (acceptPlain && firstTrigger.startsWith("!")) {
            firstTrigger = firstTrigger.substring(1);
        }

        for (String path : List.of("history", "player-context", "audit", "chat.public-faq", "ai", "ai.schedule",
            "cloudflare.fallback", "cloudflare.limits", "zai")) {
            if (settings.isSet(path) && !settings.isConfigurationSection(path)) {
                throw new IllegalArgumentException(path + " должен быть разделом настроек");
            }
        }
        return new PluginConfig(
            Set.copyOf(normalizedTriggers), firstTrigger,
            integer(settings, "chat.question-max-length", 20, 512),
            new PublicFaq(bool(settings, "chat.public-faq.enabled"), integer(settings, "chat.public-faq.cooldown-seconds", 1, 300)),
            bool(settings, "faq.fuzzy-matching"), integer(settings, "faq.page-size", 1, 12),
            integer(settings, "faq.unanswered-limit", 1, 2000),
            integer(settings, "cache.ttl-seconds", 0, 3600), integer(settings, "cache.max-entries", 1, 4096),
            new History(bool(settings, "history.enabled"), integer(settings, "history.max-turns", 1, 8),
                integer(settings, "history.idle-minutes", 1, 1440)),
            bool(settings, "player-context.enabled"), new Audit(bool(settings, "audit.enabled"), integer(settings, "audit.max-entries", 1, 2000)),
            cloudflare(settings), zai(settings), new ChatStyle(
                line(settings.get("style.title"), "style.title", 60),
                color(settings, "style.gradient-start"), color(settings, "style.gradient-end")
            ), messages, faq, prompt, readAi(settings)
        );
    }

    private static AiSchedule readAi(YamlConfiguration settings) {
        String changed = optionalText(settings, "ai.changed-at");
        try {
            return new AiSchedule(bool(settings, "ai.enabled"), scheduleTime(settings, "ai.schedule.enable-at"),
                scheduleTime(settings, "ai.schedule.disable-at"), changed.isEmpty() ? null : Instant.parse(changed));
        } catch (DateTimeParseException exception) {
            throw new IllegalArgumentException("ai.changed-at: требуется дата ISO 8601 или пустая строка");
        }
    }

    private static LocalTime scheduleTime(YamlConfiguration settings, String key) {
        String time = optionalText(settings, key);
        if (time.isEmpty()) {
            return null;
        }
        try {
            return AiSchedule.parseTime(time);
        } catch (IllegalArgumentException exception) {
            throw new IllegalArgumentException(key + ": " + exception.getMessage());
        }
    }

    private static String optionalText(YamlConfiguration settings, String key) {
        if (!(settings.get(key) instanceof String value)) {
            throw new IllegalArgumentException(key + " должен быть строкой");
        }
        return value.strip();
    }

    PluginConfig withAi(AiSchedule next) {
        return new PluginConfig(chatTriggers, firstTrigger, questionLimit, publicFaq, fuzzyMatching, pageSize, unansweredLimit,
            cacheSeconds, cacheLimit, history, playerContextEnabled, audit, cloudflare, zai, style, messages, faq, prompt, next);
    }

    static void saveAi(Path file, AiSchedule schedule) throws IOException {
        var yaml = readYaml(file);
        for (String path : List.of("ai", "ai.schedule")) {
            if (yaml.isSet(path) && !yaml.isConfigurationSection(path)) {
                throw new IllegalArgumentException(path + " должен быть разделом настроек");
            }
        }
        yaml.set("ai.enabled", schedule.enabled());
        yaml.set("ai.schedule.enable-at", schedule.enableAt() == null ? "" : schedule.enableAt().toString());
        yaml.set("ai.schedule.disable-at", schedule.disableAt() == null ? "" : schedule.disableAt().toString());
        yaml.set("ai.changed-at", schedule.changedAt() == null ? "" : schedule.changedAt().toString());
        writeYaml(file, yaml);
    }

    private static boolean addMissingDefaults(ConfigurationSection yaml, ConfigurationSection defaults) {
        boolean changed = false;
        for (String key : defaults.getKeys(false)) {
            Object value = defaults.get(key);
            if (!yaml.contains(key)) {
                if (value instanceof ConfigurationSection section) {
                    addMissingDefaults(yaml.createSection(key), section);
                } else {
                    yaml.set(key, value);
                }
                yaml.setComments(key, defaults.getComments(key));
                yaml.setInlineComments(key, defaults.getInlineComments(key));
                changed = true;
            } else if (value instanceof ConfigurationSection section && yaml.isConfigurationSection(key)) {
                changed |= addMissingDefaults(yaml.getConfigurationSection(key), section);
            }
        }
        return changed;
    }

    private static boolean updateOldSettings(YamlConfiguration settings, YamlConfiguration defaults) {
        boolean changed = false;
        if (OLD_DEFAULT_RESERVES.equals(settings.getList(FALLBACK_MODELS))) {
            settings.set(FALLBACK_MODELS, defaults.getList(FALLBACK_MODELS));
            changed = true;
        }
        if ("VanillaLand · Помощник".equals(settings.getString("style.title"))) {
            settings.set("style.title", defaults.get("style.title"));
            changed = true;
        }
        if ("#D28C57".equalsIgnoreCase(settings.getString("style.gradient-start"))
            && "#E7B783".equalsIgnoreCase(settings.getString("style.gradient-end"))) {
            settings.set("style.gradient-start", defaults.get("style.gradient-start"));
            settings.set("style.gradient-end", defaults.get("style.gradient-end"));
            changed = true;
        }
        return changed;
    }

    private static String loadPrompt(String content, String bundled) {
        String prompt = content.replace("\r\n", "\n").strip();
        requireOnce(prompt, FAQ_PLACEHOLDER);
        if (prompt.contains(CONVERSATION_PLACEHOLDER)) {
            requireOnce(prompt, CONVERSATION_PLACEHOLDER);
        }
        if (prompt.contains(CONTEXT_PLACEHOLDER)) {
            requireOnce(prompt, CONTEXT_PLACEHOLDER);
            return prompt;
        }
        if (prompt.contains(CONVERSATION_PLACEHOLDER)) {
            return prompt + "\n\nДопустимый код REFUSED: просьба написать код, выполнить команду или обойти правила."
                + " Рецепты борща и плова вне игры (OFF_TOPIC); рецепт верстака относится к игре."
                + "\nСостояние игрока для выбора карточки (JSON):\n" + CONTEXT_PLACEHOLDER
                + "\nНе угадывай координаты или здоровье по пустым полям и не делай выводов о правах на участок.";
        }
        return bundled.strip() + "\n\nДополнительные указания сервера действуют только там, где согласуются с правилами выше:\n"
            + prompt.replace(FAQ_PLACEHOLDER, "Каталог карточек уже передан выше.");
    }

    static String fingerprint(String text) {
        try {
            byte[] normalized = text.replace("\r\n", "\n").strip().getBytes(StandardCharsets.UTF_8);
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(normalized));
        } catch (NoSuchAlgorithmException exception) {
            throw new IllegalStateException(exception);
        }
    }

    private static void requireOnce(String prompt, String marker) {
        int first = prompt.indexOf(marker);
        if (first < 0 || prompt.indexOf(marker, first + marker.length()) >= 0) {
            throw new IllegalArgumentException("system-prompt.txt должен содержать один " + marker);
        }
    }

    String message(String key, String... values) {
        String message = messages.text().get(key);
        for (int index = 0; index < values.length; index += 2) {
            message = message.replace("{" + values[index] + "}", values[index + 1]);
        }
        return message;
    }

    boolean modelAvailable() {
        return cloudflare.available() || zai.available();
    }

    List<String> smallTalk(QuestionText.SmallTalk kind) {
        return messages.smallTalk().get(kind);
    }

    private static Cloudflare cloudflare(YamlConfiguration config) {
        boolean enabled = bool(config, "cloudflare.enabled");
        String account = config.getString("cloudflare.account-id", "").strip();
        if (account.isEmpty()) {
            account = System.getenv().getOrDefault("CLOUDFLARE_ACCOUNT_ID", "").strip();
        }
        if (!account.isEmpty() && !account.matches("[a-fA-F0-9]{32}")) {
            throw new IllegalArgumentException("cloudflare.account-id должен содержать 32 шестнадцатеричных символа");
        }
        String tokenEnv = line(config.get("cloudflare.token-env"), "cloudflare.token-env", 80);
        if (!tokenEnv.matches("[a-zA-Z_][a-zA-Z0-9_]*")) {
            throw new IllegalArgumentException("cloudflare.token-env должен быть именем переменной окружения");
        }
        String token = System.getenv(tokenEnv);
        if (token == null || token.isBlank()) {
            token = config.getString("cloudflare.api-token", "");
        }
        token = token.strip();
        if (!token.matches("[a-zA-Z0-9_-]*")) {
            throw new IllegalArgumentException("cloudflare.api-token содержит недопустимые символы");
        }
        var model = new Model(line(config.get("cloudflare.model"), "cloudflare.model", 100),
            reasoningEffort(config.get("cloudflare.reasoning-effort"), "cloudflare.reasoning-effort"),
            integer(config, "cloudflare.max-tokens", 64, 2048), bool(config, "cloudflare.thinking"));
        Object temperature = config.get("cloudflare.temperature");
        if (!(temperature instanceof Number number) || !Double.isFinite(number.doubleValue())
            || number.doubleValue() < 0 || number.doubleValue() > 2) {
            throw new IllegalArgumentException("cloudflare.temperature должна быть числом от 0 до 2");
        }
        return new Cloudflare(enabled, account, token, model, number.doubleValue(),
            integer(config, "cloudflare.max-candidates", 1, 24), integer(config, "cloudflare.timeout-seconds", 1, 60),
            integer(config, "cloudflare.cooldown-seconds", 5, 300), fallback(config, model),
            new Limits(integer(config, "cloudflare.limits.requests-per-minute", 1, 600),
                integer(config, "cloudflare.limits.max-in-flight", 1, 50)));
    }

    private static Zai zai(YamlConfiguration config) {
        String tokenEnv = line(config.get("zai.token-env"), "zai.token-env", 80);
        if (!tokenEnv.matches("[a-zA-Z_][a-zA-Z0-9_]*")) {
            throw new IllegalArgumentException("zai.token-env должен быть именем переменной окружения");
        }
        String token = System.getenv(tokenEnv);
        if (token == null || token.isBlank()) {
            token = config.getString("zai.api-token", "");
        }
        token = token.strip();
        if (!token.matches("[a-zA-Z0-9._-]*")) {
            throw new IllegalArgumentException("zai.api-token содержит недопустимые символы");
        }
        String model = line(config.get("zai.model"), "zai.model", 80);
        if (!Set.of("glm-4.7-flash", "glm-4.5-flash").contains(model)) {
            throw new IllegalArgumentException("zai.model: выбери glm-4.7-flash или glm-4.5-flash");
        }
        return new Zai(bool(config, "zai.enabled"), token, model, integer(config, "zai.max-tokens", 64, 2048),
            new Limits(integer(config, "zai.requests-per-minute", 1, 600), 1));
    }

    private static Fallback fallback(YamlConfiguration config, Model primary) {
        boolean enabled = bool(config, "cloudflare.fallback.enabled");
        int primaryTimeout = integer(config, "cloudflare.fallback.primary-timeout-seconds", 1, 60);
        List<?> rows = config.getList("cloudflare.fallback.models");
        if (rows == null) {
            throw new IllegalArgumentException("cloudflare.fallback.models должен быть списком моделей");
        }
        Set<String> ids = new LinkedHashSet<>();
        List<Model> models = new ArrayList<>();
        for (Object row : rows) {
            if (!(row instanceof Map<?, ?> fields)) {
                throw new IllegalArgumentException("cloudflare.fallback.models: у каждой модели нужен id");
            }
            String id = line(fields.get("id"), "cloudflare.fallback.models.id", 100);
            if (!ids.add(id)) {
                throw new IllegalArgumentException("cloudflare.fallback.models: повторяющийся id " + id);
            }
            String path = "cloudflare.fallback.models (" + id + ").";
            String effort = fields.containsKey("reasoning-effort")
                ? reasoningEffort(fields.get("reasoning-effort"), path + "reasoning-effort") : primary.reasoningEffort();
            int tokens = fields.containsKey("max-tokens")
                ? integer(fields.get("max-tokens"), path + "max-tokens", 64, 2048) : primary.maxTokens();
            boolean thinking = fields.containsKey("thinking") && bool(fields.get("thinking"), path + "thinking");
            if (!id.equals(primary.id())) {
                models.add(new Model(id, effort, tokens, thinking));
            }
        }
        return new Fallback(primaryTimeout, enabled ? List.copyOf(models) : List.of());
    }

    private static String reasoningEffort(Object value, String path) {
        String effort = line(value, path, 12);
        if (!Set.of("low", "medium", "high").contains(effort)) {
            throw new IllegalArgumentException(path + ": low, medium или high");
        }
        return effort;
    }

    private static Messages readMessages(YamlConfiguration yaml, YamlConfiguration defaults) {
        Map<String, String> messages = new HashMap<>();
        for (String key : defaults.getKeys(true)) {
            if (defaults.isString(key)) {
                messages.put(key, line(yaml.get(key), "messages.yml: " + key, key.startsWith("answers.") ? ANSWER_LIMIT : 300));
            }
        }
        Map<QuestionText.SmallTalk, List<String>> smallTalk = new EnumMap<>(QuestionText.SmallTalk.class);
        for (var kind : QuestionText.SmallTalk.values()) {
            String key = "small-talk." + kind.key();
            Object value = yaml.get(key);
            if (!(value instanceof List<?> replies) || replies.isEmpty()) {
                throw new IllegalArgumentException("messages.yml: " + key + " должен содержать список ответов");
            }
            smallTalk.put(kind, replies.stream().map(reply -> line(reply, "messages.yml: " + key, ANSWER_LIMIT)).toList());
        }
        return new Messages(Map.copyOf(messages), Map.copyOf(smallTalk));
    }

    static YamlConfiguration readYaml(Path file) throws IOException {
        return readYaml(Files.readString(file), file.getFileName().toString());
    }

    static void writeYaml(Path file, YamlConfiguration yaml) throws IOException {
        writeText(file, yaml.saveToString());
    }

    private static void writeText(Path file, String text) throws IOException {
        Path temporary = Files.createTempFile(file.getParent(), file.getFileName() + "-", ".tmp");
        try {
            Files.writeString(temporary, text);
            try {
                Files.move(temporary, file, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
            } catch (AtomicMoveNotSupportedException exception) {
                Files.move(temporary, file, StandardCopyOption.REPLACE_EXISTING);
            }
        } finally {
            Files.deleteIfExists(temporary);
        }
    }

    private static String readOptional(Path file) throws IOException {
        try {
            return Files.readString(file);
        } catch (NoSuchFileException exception) {
            return null;
        }
    }

    private static String bundledText(String file) throws IOException {
        try (var input = PluginConfig.class.getResourceAsStream("/" + file)) {
            if (input == null) {
                throw new IOException("В плагине отсутствует " + file);
            }
            return new String(input.readAllBytes(), StandardCharsets.UTF_8);
        }
    }

    private record Resource(Path file, String existing, String bundled) {
        static Resource read(Path file) throws IOException {
            return new Resource(file, readOptional(file), bundledText(file.getFileName().toString()));
        }

        String text() {
            return existing == null ? bundled : existing;
        }

        void save(String text) throws IOException {
            if (!text.equals(existing)) {
                writeText(file, text);
            }
        }
    }

    static YamlConfiguration readYaml(String content, String file) {
        YamlConfiguration yaml = new YamlConfiguration();
        try {
            yaml.loadFromString(content);
        } catch (InvalidConfigurationException exception) {
            throw new IllegalArgumentException("Некорректный YAML в " + file, exception);
        }
        return yaml;
    }

    static String line(Object value, String field, int limit) {
        if (!(value instanceof String text) || text.isBlank() || QuestionText.length(text) > limit
            || text.codePoints().anyMatch(Character::isISOControl)) {
            throw new IllegalArgumentException(field + ": нужна непустая строка до " + limit + " символов");
        }
        return text.strip();
    }

    private static boolean bool(YamlConfiguration config, String path) {
        return bool(config.get(path), path);
    }

    private static boolean bool(Object value, String path) {
        if (!(value instanceof Boolean flag)) {
            throw new IllegalArgumentException(path + " должен быть true или false");
        }
        return flag;
    }

    private static int integer(YamlConfiguration config, String path, int min, int max) {
        return integer(config.get(path), path, min, max);
    }

    private static int integer(Object value, String path, int min, int max) {
        if (!(value instanceof Integer number) || number < min || number > max) {
            throw new IllegalArgumentException(path + ": нужно целое число от " + min + " до " + max);
        }
        return number;
    }

    private static TextColor color(YamlConfiguration config, String path) {
        String hex = line(config.get(path), path, 7);
        if (!hex.matches("#[a-fA-F0-9]{6}")) {
            throw new IllegalArgumentException(path + ": укажи цвет в формате #RRGGBB");
        }
        return TextColor.fromHexString(hex);
    }

    private record Messages(Map<String, String> text, Map<QuestionText.SmallTalk, List<String>> smallTalk) {
    }

    record PublicFaq(boolean enabled, int cooldownSeconds) {
    }

    record Audit(boolean enabled, int maxEntries) {
    }

    record History(boolean enabled, int turns, int idleMinutes) {
    }

    record Model(String id, String reasoningEffort, int maxTokens, boolean thinking) {
        boolean usesThinkingSwitch() {
            return id.equals("@cf/google/gemma-4-26b-a4b-it") || id.equals("@cf/zai-org/glm-4.7-flash");
        }
    }

    record Fallback(int primaryTimeoutSeconds, List<Model> models) {
    }

    record Limits(int requestsPerMinute, int maxInFlight) {
    }

    record Cloudflare(boolean enabled, String account, String token, Model model, double temperature,
                      int candidates, int timeoutSeconds, int cooldownSeconds, Fallback fallback, Limits limits) {
        boolean available() {
            return enabled && !account.isEmpty() && !token.isEmpty();
        }
    }

    record Zai(boolean enabled, String token, String model, int maxTokens, Limits limits) {
        boolean available() {
            return enabled && !token.isEmpty();
        }
    }
}
