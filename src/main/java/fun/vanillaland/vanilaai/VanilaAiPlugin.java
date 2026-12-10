package fun.vanillaland.vanilaai;

import io.papermc.paper.event.player.AsyncChatEvent;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import net.kyori.adventure.text.event.ClickEvent;
import net.kyori.adventure.text.serializer.plain.PlainTextComponentSerializer;
import org.bukkit.command.CommandSender;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.plugin.IllegalPluginAccessException;
import org.bukkit.plugin.java.JavaPlugin;
import org.bukkit.scheduler.BukkitTask;

public final class VanilaAiPlugin extends JavaPlugin implements Listener {
    static final String USE_PERMISSION = "vanilaai.use";
    static final String ADMIN_PERMISSION = "vanilaai.admin";
    private static final List<String> RESOURCES = List.of("config.yml", "messages.yml", "faq.yml", "system-prompt.txt");

    private final Map<String, RequestSlot> requests = new HashMap<>();
    private final LinkedHashMap<CacheKey, CachedId> cache = new LinkedHashMap<>(16, 0.75f, true);
    private final ConversationHistory history = new ConversationHistory();
    private volatile PluginConfig config;
    private CloudflareClient cloudflare;
    private UnansweredQuestions unanswered;
    private BukkitTask unansweredSave;

    @Override
    public void onEnable() {
        Path directory = getDataFolder().toPath();
        try {
            for (String resource : RESOURCES) {
                if (Files.notExists(directory.resolve(resource))) {
                    saveResource(resource, false);
                }
            }
            config = PluginConfig.load(directory);
        } catch (IOException | IllegalArgumentException exception) {
            getLogger().severe("Не удалось загрузить VanilaAI: " + exception.getMessage());
            getServer().getPluginManager().disablePlugin(this);
            return;
        }
        try {
            unanswered = new UnansweredQuestions(directory.resolve("unanswered.yml"), config.unansweredLimit());
        } catch (IOException | IllegalArgumentException exception) {
            getLogger().warning("Список вопросов не загружен: " + exception.getMessage());
        }

        cloudflare = new CloudflareClient();
        var askCommand = Objects.requireNonNull(getCommand("vanilaai"));
        askCommand.setExecutor((sender, command, label, arguments) -> {
            ask(sender, String.join(" ", arguments), false);
            return true;
        });
        askCommand.setTabCompleter((sender, command, alias, arguments) -> List.of());
        var faqCommand = Objects.requireNonNull(getCommand("faq"));
        var faqHandler = new FaqCommand(this);
        faqCommand.setExecutor(faqHandler);
        faqCommand.setTabCompleter(faqHandler);
        getServer().getPluginManager().registerEvents(this, this);
        getLogger().info("Загружено готовых ответов: " + config.faq().size());
    }

    @Override
    public void onDisable() {
        if (unansweredSave != null) {
            unansweredSave.cancel();
        }
        saveUnanswered();
        if (cloudflare != null) {
            cloudflare.close();
        }
        requests.clear();
        cache.clear();
        history.clear();
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void onChat(AsyncChatEvent event) {
        String message = PlainTextComponentSerializer.plainText().serialize(event.message());
        String question = QuestionText.afterTrigger(message, config.chatTriggers());
        if (question == null) {
            return;
        }
        event.setCancelled(true);
        Player player = event.getPlayer();
        onServerThread(() -> {
            if (player.isOnline()) {
                ask(player, question, false);
            }
        });
    }

    void ask(CommandSender sender, String input, boolean test) {
        PluginConfig current = config;
        if (!sender.hasPermission(test ? ADMIN_PERMISSION : USE_PERMISSION)) {
            notice(sender, "chat.no-permission");
            return;
        }
        String question = input.strip();
        if (QuestionText.length(question) > current.questionLimit()) {
            notice(sender, "chat.question-too-long", "limit", Integer.toString(current.questionLimit()));
            return;
        }
        String normalized = QuestionText.normalize(question);
        if (normalized.isEmpty()) {
            if (test) {
                notice(sender, "admin.test-usage");
            } else {
                notice(sender, "chat.help", "trigger", current.firstTrigger());
            }
            return;
        }

        String world = world(sender);
        Instant time = Instant.now();
        UUID player = sender instanceof Player inGame ? inGame.getUniqueId() : null;
        var previous = history.current(player, world, time, current);
        var request = new Question(question, new CacheKey(world, normalized), player, previous, test);

        String shortcut = QuestionText.readyReply(normalized);
        if (shortcut != null) {
            selected(sender, current, request, shortcut, readyReply(current, shortcut, world, time),
                ResolutionSource.READY, false, false, time);
            return;
        }
        Faq.Entry exact = current.faq().exact(normalized, world, time);
        if (exact != null) {
            selected(sender, current, request, exact.id(), exact.answer(), ResolutionSource.EXACT, false, false, time);
            return;
        }
        String modName = QuestionText.namedModQuestion(normalized);
        if (modName != null) {
            Faq.Entry mod = current.faq().exact(modName, world, time);
            if (mod != null && mod.isModRule()) {
                selected(sender, current, request, mod.id(), mod.answer(), ResolutionSource.EXACT, false, false, time);
            } else {
                selected(sender, current, request, "UNKNOWN_MOD", current.message("answers.unknown-mod"),
                    ResolutionSource.READY, false, false, time);
            }
            return;
        }
        Faq.Entry followUp = previous == null ? null : current.faq().followUp(normalized, world, time, previous);
        if (followUp != null) {
            selected(sender, current, request, followUp.id(), followUp.answer(), ResolutionSource.CONTEXT, false, true, time);
            return;
        }
        boolean fragment = QuestionText.fragment(normalized);
        boolean unspecifiedBuilding = QuestionText.unspecifiedBuilding(normalized);
        if (unspecifiedBuilding || fragment && previous == null) {
            String clarification = unspecifiedBuilding ? "CLARIFY" : "CLARIFY_CONTEXT";
            selected(sender, current, request, clarification, readyReply(current, clarification, world, time),
                ResolutionSource.READY, false, false, time);
            return;
        }
        Faq.Entry typo = current.fuzzyMatching() && !fragment ? current.faq().typo(normalized, world, time) : null;
        if (typo != null) {
            selected(sender, current, request, typo.id(), typo.answer(), ResolutionSource.TYPO, false, false, time);
            return;
        }

        int limit = current.cloudflare().candidates();
        var candidates = current.faq().candidates(normalized, world, time, limit);
        var dialogue = previous != null && previous.matches(normalized, candidates) ? previous : null;
        CachedId cached = dialogue == null ? cache.get(request.key()) : null;
        if (cached != null) {
            String answer = time.isBefore(cached.until()) ? readyReply(current, cached.id(), world, time) : null;
            if (answer != null) {
                selected(sender, current, request, cached.id(), answer, ResolutionSource.CACHE, false, false, time);
                return;
            }
            cache.remove(request.key());
        }
        if (!current.cloudflare().available()) {
            if (fragment) {
                selected(sender, current, request, "CLARIFY_CONTEXT", current.message("answers.clarify-context"),
                    ResolutionSource.READY, false, dialogue != null, time);
            } else {
                result(sender, current, current.message("answers.unavailable"), ResolutionSource.UNAVAILABLE, false, test);
            }
            return;
        }
        if (dialogue != null) {
            candidates = current.faq().candidates(normalized, world, time, limit, dialogue);
        }
        askModel(sender, current, request, candidates, dialogue);
    }

    private void askModel(CommandSender sender, PluginConfig current, Question question, List<Faq.Entry> candidates,
                          ConversationHistory.Dialogue dialogue) {
        String requester = question.player() == null ? "console:" + sender.getName() : question.player().toString();
        long now = System.nanoTime();
        long cooldown = TimeUnit.SECONDS.toNanos(current.cloudflare().cooldownSeconds());
        requests.values().removeIf(slot -> !slot.waiting() && now - slot.started() >= cooldown);
        RequestSlot previous = requests.get(requester);
        if (previous != null) {
            String message = previous.waiting() ? current.message("chat.busy") : current.message("chat.cooldown",
                "seconds", Long.toString(1 + TimeUnit.NANOSECONDS.toSeconds(cooldown - (now - previous.started()) - 1)));
            if (question.test()) {
                result(sender, current, message, ResolutionSource.LIMITED, false, true);
            } else {
                sender.sendMessage(current.style().notice(message));
            }
            return;
        }

        var pending = new Pending(sender, current, requester, now, question, dialogue);
        requests.put(requester, new RequestSlot(now, true));
        try {
            cloudflare.choose(current.cloudflare(), current.prompt(), question.text(), candidates, dialogue,
                    () -> isEnabled() && config == current)
                .whenComplete((selection, error) -> onServerThread(() -> complete(pending, selection, error)));
        } catch (RuntimeException error) {
            complete(pending, null, error);
        }
    }

    private void complete(Pending pending, CloudflareClient.Selection selection, Throwable error) {
        RequestSlot slot = requests.get(pending.requester());
        if (slot == null || !slot.waiting() || slot.started() != pending.started()) {
            return;
        }
        requests.put(pending.requester(), new RequestSlot(slot.started(), false));
        CommandSender sender = pending.sender();
        if (sender instanceof Player player && !player.isOnline()) {
            return;
        }
        PluginConfig current = config;
        Question question = pending.question();
        if (current != pending.config()) {
            result(sender, current, current.message("answers.reloaded-during-request"),
                ResolutionSource.RELOADED, true, question.test());
            return;
        }
        if (error != null || selection.unavailable()) {
            result(sender, current, current.message("answers.unavailable"), ResolutionSource.UNAVAILABLE, true, question.test());
            return;
        }
        Instant time = Instant.now();
        String id = selection.id();
        String answer = id == null ? null : readyReply(current, id, world(sender), time);
        if (answer == null) {
            result(sender, current, current.message("answers.invalid-response"), ResolutionSource.INVALID, true, question.test());
            return;
        }
        boolean continued = pending.dialogue() != null;
        if (current.cacheSeconds() > 0 && !continued) {
            cache.put(question.key(), new CachedId(id, time.plusSeconds(current.cacheSeconds())));
            while (cache.size() > current.cacheLimit()) {
                cache.pollFirstEntry();
            }
        }
        ResolutionSource source = selection.fallback() ? ResolutionSource.FALLBACK : ResolutionSource.MODEL;
        selected(sender, current, question, id, answer, source, true, continued, time);
    }

    private void selected(CommandSender sender, PluginConfig current, Question question, String id, String answer,
                          ResolutionSource source, boolean apiUsed, boolean continued, Instant time) {
        String world = question.key().world();
        if (!question.test() && world.equals(world(sender))) {
            Faq.Entry entry = current.faq().find(id, world, time);
            history.remember(question.player(), question.previous(), world, question.text(), id, entry,
                continued, time, current.history());
        }
        if (!continued || !QuestionText.fragment(question.key().question())) {
            recordIfUnanswered(current, id, question.text(), world, time, question.test());
        }
        result(sender, current, answer, source, apiUsed, question.test());
    }

    private static String readyReply(PluginConfig current, String id, String world, Instant time) {
        String messageKey = CloudflareClient.SPECIAL_REPLIES.get(id);
        if (messageKey != null) {
            return current.message(messageKey);
        }
        Faq.Entry entry = current.faq().find(id, world, time);
        return entry == null ? null : entry.answer();
    }

    private void recordIfUnanswered(PluginConfig current, String id, String question, String world, Instant time, boolean test) {
        if (test || unanswered == null || !("NO_INFO".equals(id) || "UNKNOWN_MOD".equals(id))) {
            return;
        }
        unanswered.record(question, world, current.unansweredLimit(), time);
        if (unansweredSave == null) {
            unansweredSave = getServer().getScheduler().runTaskLater(this, () -> {
                unansweredSave = null;
                saveUnanswered();
            }, 100L);
        }
    }

    private void saveUnanswered() {
        if (unanswered != null) {
            try {
                unanswered.save();
            } catch (IOException exception) {
                getLogger().warning("Не удалось сохранить unanswered.yml: " + exception.getMessage());
            }
        }
    }

    private void onServerThread(Runnable action) {
        if (isEnabled()) {
            try {
                getServer().getScheduler().runTask(this, action);
            } catch (IllegalPluginAccessException exception) {
                if (isEnabled()) {
                    throw exception;
                }
            }
        }
    }

    void reloadSettings(CommandSender sender) {
        try {
            PluginConfig loaded = PluginConfig.load(getDataFolder().toPath());
            config = loaded;
            cache.clear();
            history.clear();
            cloudflare.resetBackups();
            notice(sender, "admin.reload-ok", "count", Integer.toString(loaded.faq().size()));
        } catch (IOException | IllegalArgumentException exception) {
            notice(sender, "admin.reload-failed", "error", exception.getMessage());
        }
    }

    private void result(CommandSender sender, PluginConfig current, String text, ResolutionSource source,
                        boolean apiUsed, boolean test) {
        String title = current.message(test ? "admin.test-title" : "chat.answer-title");
        var style = current.style();
        sender.sendMessage(style.heading(title).append(style.text("  ")).append(style.button(
            current.message("menu.open-faq"), ClickEvent.runCommand("/faq"), current.message("menu.open-faq-hover"))));
        sender.sendMessage(style.answer(text, current.message("menu.open-link-hover")));
        if (test) {
            sender.sendMessage(style.text(current.message("admin.test-result",
                "source", current.message(source.messageKey),
                "api", current.message(apiUsed ? "admin.api-yes" : "admin.api-no"))));
        }
    }

    void notice(CommandSender sender, String key, String... values) {
        sender.sendMessage(config.style().notice(config.message(key, values)));
    }

    PluginConfig settings() {
        return config;
    }

    List<UnansweredQuestions.Entry> unanswered() {
        return unanswered == null ? List.of() : unanswered.top();
    }

    static String world(CommandSender sender) {
        return sender instanceof Player player ? player.getWorld().getName() : "";
    }

    private enum ResolutionSource {
        EXACT("admin.source-exact"), TYPO("admin.source-typo"), CACHE("admin.source-cache"), MODEL("admin.source-model"),
        FALLBACK("admin.source-fallback"),
        CONTEXT("admin.source-context"), READY("admin.source-ready"),
        UNAVAILABLE("admin.source-unavailable"), INVALID("admin.source-invalid"), LIMITED("admin.source-limited"),
        RELOADED("admin.source-reloaded");

        private final String messageKey;

        ResolutionSource(String messageKey) {
            this.messageKey = messageKey;
        }
    }

    private record RequestSlot(long started, boolean waiting) {
    }

    private record CacheKey(String world, String question) {
    }

    private record CachedId(String id, Instant until) {
    }

    private record Question(String text, CacheKey key, UUID player, ConversationHistory.Dialogue previous, boolean test) {
    }

    private record Pending(CommandSender sender, PluginConfig config, String requester, long started, Question question,
                           ConversationHistory.Dialogue dialogue) {
    }
}
