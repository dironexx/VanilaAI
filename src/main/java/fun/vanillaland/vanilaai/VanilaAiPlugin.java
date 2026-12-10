package fun.vanillaland.vanilaai;

import com.google.gson.JsonObject;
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
        long started = System.nanoTime();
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
        Player inGame = sender instanceof Player player ? player : null;
        UUID player = inGame == null ? null : inGame.getUniqueId();
        var previous = history.current(player, world, time, current);
        var request = new Question(question, new CacheKey(world, normalized), player, previous, test, started);

        String shortcut = QuestionText.readyReply(normalized);
        if (shortcut != null) {
            selected(sender, current, request, Reply.local(readyReply(current, shortcut, world, time), shortcut,
                ResolutionSource.READY, false), time);
            return;
        }
        PlayerState.Detail detail = PlayerState.requested(normalized);
        if (detail != null) {
            String text = PlayerState.answer(current, inGame, detail);
            if (QuestionText.length(text) > PluginConfig.ANSWER_LIMIT) {
                result(sender, current, request, new Reply(current.message("answers.invalid-response"), null,
                    ResolutionSource.INVALID, false, false, CloudflareClient.Failure.INVALID_REPLY));
            } else {
                selected(sender, current, request, Reply.local(text, "PLAYER_" + detail.name(), ResolutionSource.READY, false), time);
            }
            return;
        }
        Faq.Entry exact = current.faq().exact(normalized, world, time);
        if (exact != null) {
            selected(sender, current, request, Reply.local(exact.answer(), exact.id(), ResolutionSource.EXACT, false), time);
            return;
        }
        String modName = QuestionText.namedModQuestion(normalized);
        if (modName != null) {
            Faq.Entry mod = current.faq().exact(modName, world, time);
            if (mod != null && mod.isModRule()) {
                selected(sender, current, request, Reply.local(mod.answer(), mod.id(), ResolutionSource.EXACT, false), time);
            } else {
                selected(sender, current, request, Reply.local(current.message("answers.unknown-mod"), "UNKNOWN_MOD",
                    ResolutionSource.READY, false), time);
            }
            return;
        }
        Faq.Entry followUp = previous == null ? null : current.faq().followUp(normalized, world, time, previous);
        if (followUp != null) {
            selected(sender, current, request, Reply.local(followUp.answer(), followUp.id(), ResolutionSource.CONTEXT, true), time);
            return;
        }
        boolean fragment = QuestionText.fragment(normalized);
        boolean unspecifiedBuilding = QuestionText.unspecifiedBuilding(normalized);
        if (unspecifiedBuilding || fragment && previous == null) {
            String clarification = unspecifiedBuilding ? "CLARIFY" : "CLARIFY_CONTEXT";
            selected(sender, current, request, Reply.local(readyReply(current, clarification, world, time), clarification,
                ResolutionSource.READY, false), time);
            return;
        }
        Faq.Entry typo = current.fuzzyMatching() && !fragment ? current.faq().typo(normalized, world, time) : null;
        if (typo != null) {
            selected(sender, current, request, Reply.local(typo.answer(), typo.id(), ResolutionSource.TYPO, false), time);
            return;
        }

        int limit = current.cloudflare().candidates();
        var candidates = current.faq().candidates(normalized, world, time, limit);
        var dialogue = previous != null && previous.matches(normalized, candidates) ? previous : null;
        JsonObject playerContext = current.playerContextEnabled() && current.cloudflare().available() && inGame != null
            ? PlayerState.context(inGame, normalized) : new JsonObject();
        boolean cacheable = dialogue == null && !playerContext.has("position") && !playerContext.has("health");
        CachedId cached = cacheable ? cache.get(request.key()) : null;
        if (cached != null) {
            String answer = time.isBefore(cached.until()) ? readyReply(current, cached.id(), world, time) : null;
            if (answer != null) {
                selected(sender, current, request, Reply.local(answer, cached.id(), ResolutionSource.CACHE, false), time);
                return;
            }
            cache.remove(request.key());
        }
        if (!current.cloudflare().available()) {
            if (fragment) {
                selected(sender, current, request, Reply.local(current.message("answers.clarify-context"), "CLARIFY_CONTEXT",
                    ResolutionSource.READY, dialogue != null), time);
            } else {
                result(sender, current, request, new Reply(current.message("answers.unavailable"), null,
                    ResolutionSource.UNAVAILABLE, false, false, CloudflareClient.Failure.UNAVAILABLE));
            }
            return;
        }
        if (dialogue != null) {
            candidates = current.faq().candidates(normalized, world, time, limit, dialogue);
        }
        askModel(sender, current, request, candidates, dialogue, playerContext, cacheable);
    }

    private void askModel(CommandSender sender, PluginConfig current, Question question, List<Faq.Entry> candidates,
                          ConversationHistory.Dialogue dialogue, JsonObject playerContext, boolean cacheable) {
        String requester = question.player() == null ? "console:" + sender.getName() : question.player().toString();
        long now = System.nanoTime();
        long cooldown = TimeUnit.SECONDS.toNanos(current.cloudflare().cooldownSeconds());
        requests.values().removeIf(slot -> !slot.waiting && now - slot.started >= cooldown);
        RequestSlot previous = requests.get(requester);
        if (previous != null) {
            String message = previous.waiting ? current.message("chat.busy") : current.message("chat.cooldown",
                "seconds", Long.toString(1 + TimeUnit.NANOSECONDS.toSeconds(cooldown - (now - previous.started) - 1)));
            if (question.test()) {
                result(sender, current, question, Reply.local(message, null, ResolutionSource.LIMITED, false));
            } else {
                sender.sendMessage(current.style().notice(message));
            }
            return;
        }

        var slot = new RequestSlot(now, question.test());
        var pending = new Pending(sender, current, requester, slot, question, dialogue, cacheable);
        requests.put(requester, slot);
        try {
            cloudflare.choose(current.cloudflare(), current.prompt(), question.text(), candidates, dialogue, playerContext,
                    () -> !slot.superseded && isEnabled() && config == current)
                .whenComplete((selection, error) -> onServerThread(() -> complete(pending, selection, error)));
        } catch (RuntimeException error) {
            complete(pending, null, error);
        }
    }

    private void complete(Pending pending, CloudflareClient.Selection selection, Throwable error) {
        RequestSlot slot = requests.get(pending.requester());
        if (slot != pending.slot() || !slot.waiting) {
            return;
        }
        slot.waiting = false;
        if (slot.superseded) {
            return;
        }
        CommandSender sender = pending.sender();
        if (sender instanceof Player player && !player.isOnline()) {
            return;
        }
        PluginConfig current = config;
        Question question = pending.question();
        boolean continued = pending.dialogue() != null;
        if (current != pending.config()) {
            result(sender, current, question, new Reply(current.message("answers.reloaded-during-request"), null,
                ResolutionSource.RELOADED, true, continued, null));
            return;
        }
        if (error != null || selection.unavailable()) {
            var failure = error != null ? CloudflareClient.Failure.UNAVAILABLE : selection.diagnosticFailure();
            result(sender, current, question, new Reply(current.message("answers.unavailable"), null,
                ResolutionSource.UNAVAILABLE, true, continued, failure));
            return;
        }
        Instant time = Instant.now();
        String id = selection.id();
        String answer = id == null ? null : readyReply(current, id, world(sender), time);
        if (answer == null) {
            result(sender, current, question, new Reply(current.message("answers.invalid-response"), id,
                ResolutionSource.INVALID, true, continued, CloudflareClient.Failure.INVALID_REPLY));
            return;
        }
        if (current.cacheSeconds() > 0 && pending.cacheable()) {
            cache.put(question.key(), new CachedId(id, time.plusSeconds(current.cacheSeconds())));
            while (cache.size() > current.cacheLimit()) {
                cache.pollFirstEntry();
            }
        }
        ResolutionSource source = selection.fallback() ? ResolutionSource.FALLBACK : ResolutionSource.MODEL;
        selected(sender, current, question, new Reply(answer, id, source, true, continued, selection.diagnosticFailure()), time);
    }

    private void selected(CommandSender sender, PluginConfig current, Question question, Reply reply, Instant time) {
        String world = question.key().world();
        if (!question.test() && !reply.apiUsed() && question.player() != null) {
            RequestSlot waiting = requests.get(question.player().toString());
            if (waiting != null && waiting.waiting && !waiting.test) {
                waiting.superseded = true;
            }
        }
        if (!question.test() && world.equals(world(sender))) {
            Faq.Entry entry = current.faq().find(reply.id(), world, time);
            history.remember(question.player(), question.previous(), world, question.text(), reply.id(), entry,
                reply.historyUsed(), time, current.history());
        }
        recordIfUnanswered(current, question, reply, time);
        result(sender, current, question, reply);
    }

    private static String readyReply(PluginConfig current, String id, String world, Instant time) {
        String messageKey = CloudflareClient.SPECIAL_REPLIES.get(id);
        if (messageKey != null) {
            return current.message(messageKey);
        }
        Faq.Entry entry = current.faq().find(id, world, time);
        return entry == null ? null : entry.answer();
    }

    private void recordIfUnanswered(PluginConfig current, Question question, Reply reply, Instant time) {
        boolean noInfo = "NO_INFO".equals(reply.id());
        if (question.test() || unanswered == null || !(noInfo || "UNKNOWN_MOD".equals(reply.id()))) {
            return;
        }
        String normalized = question.key().question();
        String world = question.key().world();
        if (reply.historyUsed() && QuestionText.fragment(normalized)) {
            return;
        }
        if (noInfo && !reply.historyUsed() && !QuestionText.namesGameSubject(normalized)
            && current.faq().candidates(normalized, world, time, 1).isEmpty()) {
            return;
        }
        unanswered.record(question.text(), world, current.unansweredLimit(), time);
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

    private void result(CommandSender sender, PluginConfig current, Question question, Reply reply) {
        String title = current.message(question.test() ? "admin.test-title" : "chat.answer-title");
        var style = current.style();
        sender.sendMessage(style.heading(title).append(style.text("  ")).append(style.button(
            current.message("menu.open-faq"), ClickEvent.runCommand("/faq"), current.message("menu.open-faq-hover"))));
        sender.sendMessage(style.answer(reply.text(), current.message("menu.open-link-hover")));
        if (question.test()) {
            sender.sendMessage(style.text(current.message("admin.test-result",
                "source", current.message(reply.source().messageKey),
                "api", current.message(reply.apiUsed() ? "admin.api-yes" : "admin.api-no"))));
            String empty = current.message("admin.test-empty");
            sender.sendMessage(style.text(current.message("admin.test-details",
                "id", reply.id() == null ? empty : reply.id(),
                "history", current.message(reply.historyUsed() ? "admin.test-history-yes" : "admin.test-history-no"),
                "elapsed", Long.toString(TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - question.started())),
                "reason", reply.issue() == null ? empty : current.message(reply.issue().messageKey()))));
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

    private static final class RequestSlot {
        private final long started;
        private final boolean test;
        private boolean waiting = true;
        private volatile boolean superseded;

        private RequestSlot(long started, boolean test) {
            this.started = started;
            this.test = test;
        }
    }

    private record CacheKey(String world, String question) {
    }

    private record CachedId(String id, Instant until) {
    }

    private record Question(String text, CacheKey key, UUID player, ConversationHistory.Dialogue previous, boolean test, long started) {
    }

    private record Pending(CommandSender sender, PluginConfig config, String requester, RequestSlot slot, Question question,
                           ConversationHistory.Dialogue dialogue, boolean cacheable) {
    }

    private record Reply(String text, String id, ResolutionSource source, boolean apiUsed, boolean historyUsed,
                         CloudflareClient.Failure issue) {
        static Reply local(String text, String id, ResolutionSource source, boolean historyUsed) {
            return new Reply(text, id, source, false, historyUsed, null);
        }
    }
}
