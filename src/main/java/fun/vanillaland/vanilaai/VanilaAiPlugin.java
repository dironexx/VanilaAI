package fun.vanillaland.vanilaai;

import com.google.gson.JsonObject;
import io.papermc.paper.event.player.AsyncChatEvent;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.EnumMap;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;
import net.kyori.adventure.text.serializer.plain.PlainTextComponentSerializer;
import org.bukkit.command.CommandSender;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.player.AsyncPlayerChatEvent;
import org.bukkit.event.player.PlayerCommandSendEvent;
import org.bukkit.plugin.IllegalPluginAccessException;
import org.bukkit.plugin.java.JavaPlugin;
import org.bukkit.scheduler.BukkitTask;

public final class VanilaAiPlugin extends JavaPlugin implements Listener {
    static final String USE_PERMISSION = "vanilaai.use";
    static final String ADMIN_PERMISSION = "vanilaai.admin";
    private static final List<String> RESOURCES = List.of("config.yml", "messages.yml", "faq.yml", "system-prompt.txt");

    private final Map<String, RequestSlot> requests = new HashMap<>();
    private final Map<UUID, Long> publicFaqReplies = new HashMap<>();
    private final Map<QuestionText.SmallTalk, Integer> smallTalkPosition = new EnumMap<>(QuestionText.SmallTalk.class);
    private final LinkedHashMap<CacheKey, CachedId> cache = new LinkedHashMap<>(16, 0.75f, true);
    private final ConversationHistory history = new ConversationHistory();
    private volatile PluginConfig config;
    private CloudflareClient cloudflare;
    private ZaiClient zaiClient;
    private CloudflareClient.Failure lastCloudFailure;
    private CloudflareClient.Failure lastZaiFailure;
    private UnansweredQuestions unanswered;
    private RefusedRequests refusedRequests;
    private BukkitTask logSave;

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
        try {
            refusedRequests = new RefusedRequests(directory.resolve("refused-requests.yml"), config.audit().maxEntries());
        } catch (IOException | IllegalArgumentException exception) {
            getLogger().warning("Журнал отказов не загружен: " + exception.getMessage());
        }

        cloudflare = new CloudflareClient();
        zaiClient = new ZaiClient();
        var faqHandler = new FaqCommand(this);
        var askCommand = Objects.requireNonNull(getCommand("vanilaai"));
        askCommand.setExecutor((sender, command, label, arguments) -> {
            if (arguments.length == 0 || arguments[0].equalsIgnoreCase("help")) {
                playerHelp(sender);
                return true;
            }
            String action = arguments[0].toLowerCase(Locale.ROOT);
            if (action.equals("faq")) {
                return faqHandler.execute(sender, Arrays.copyOfRange(arguments, 1, arguments.length));
            }
            if (action.equals("admin")) {
                return faqHandler.executeAdmin(sender, Arrays.copyOfRange(arguments, 1, arguments.length));
            }
            ask(sender, String.join(" ", arguments), false);
            return true;
        });
        askCommand.setTabCompleter((sender, command, alias, arguments) -> {
            if (arguments.length <= 1) {
                String prefix = arguments.length == 0 ? "" : arguments[0].toLowerCase(Locale.ROOT);
                List<String> children = sender.hasPermission(ADMIN_PERMISSION) ? List.of("help", "faq", "admin") : List.of("help", "faq");
                return children.stream().filter(child -> child.startsWith(prefix)).toList();
            }
            if (arguments[0].equalsIgnoreCase("admin")) {
                return faqHandler.completeAdmin(sender, Arrays.copyOfRange(arguments, 1, arguments.length));
            }
            return arguments[0].equalsIgnoreCase("faq") ? faqHandler.completeFaq(sender, Arrays.copyOfRange(arguments, 1, arguments.length)) : List.of();
        });
        var faqCommand = Objects.requireNonNull(getCommand("faq"));
        faqCommand.setExecutor(faqHandler);
        faqCommand.setTabCompleter(faqHandler);
        getServer().getPluginManager().registerEvents(this, this);
        getLogger().info("Загружено готовых ответов: " + config.faq().size());
        if (config.cloudflare().enabled() && !config.cloudflare().available()) {
            getLogger().warning("Cloudflare не настроен: " + String.join(", ", missingCloudflareFields(config.cloudflare()))
                + ". Подробнее: /vanilaai admin status");
        }
    }

    @Override
    public void onDisable() {
        if (logSave != null) {
            logSave.cancel();
        }
        saveLogs();
        if (cloudflare != null) {
            cloudflare.close();
        }
        if (zaiClient != null) {
            zaiClient.close();
        }
        requests.clear();
        publicFaqReplies.clear();
        smallTalkPosition.clear();
        cache.clear();
        history.clear();
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void onChat(AsyncChatEvent event) {
        String message = PlainTextComponentSerializer.plainText().serialize(event.originalMessage());
        if (routeChat(event.getPlayer(), message)) {
            event.setCancelled(true);
        }
    }

    // Некоторые чат-плагины публикуют только Bukkit-событие. Paper переносит его отмену в AsyncChatEvent.
    @SuppressWarnings("deprecation")
    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void onLegacyChat(AsyncPlayerChatEvent event) {
        if (routeChat(event.getPlayer(), event.getMessage())) {
            event.setCancelled(true);
        }
    }

    private boolean routeChat(Player player, String message) {
        PluginConfig current = config;
        String question = QuestionText.afterTrigger(message, current.chatTriggers());
        if (question == null) {
            if (current.publicFaq().enabled() && QuestionText.length(message) <= current.questionLimit()) {
                String normalized = QuestionText.withoutGreeting(QuestionText.normalize(message));
                if (QuestionText.publicQuestion(normalized) || (message.stripTrailing().endsWith("?") && normalized.contains(" "))) {
                    onServerThread(() -> answerPublicFaq(player, normalized));
                }
            }
            return false;
        }
        onServerThread(() -> {
            if (player.isOnline()) {
                ask(player, question, false);
            }
        });
        return true;
    }

    private void answerPublicFaq(Player player, String normalized) {
        PluginConfig current = config;
        if (!current.publicFaq().enabled() || !player.isOnline() || !player.hasPermission(USE_PERMISSION)) {
            return;
        }
        long now = System.nanoTime();
        long cooldown = TimeUnit.SECONDS.toNanos(current.publicFaq().cooldownSeconds());
        UUID id = player.getUniqueId();
        Long last = publicFaqReplies.get(id);
        if (last != null && now - last < cooldown) {
            return;
        }
        String world = world(player);
        Instant time = Instant.now();
        Faq.Entry entry = current.faq().exact(normalized, world, time);
        ResolutionSource source = ResolutionSource.EXACT;
        if (entry == null && current.fuzzyMatching()) {
            entry = current.faq().typo(normalized, world, time);
            source = ResolutionSource.TYPO;
        }
        if (entry == null) {
            return;
        }
        publicFaqReplies.values().removeIf(used -> now - used >= cooldown);
        publicFaqReplies.put(id, now);
        var previous = history.current(id, world, time, current);
        // В историю попадает формулировка из FAQ, а не текст сообщения из общего чата.
        var question = new Question(entry.question(), new CacheKey(world, normalized), id, previous, false, now);
        selected(player, current, question, Reply.local(entry.answerFor(normalized), entry.id(), source, false), time);
    }

    @EventHandler(priority = EventPriority.HIGHEST)
    public void hideDuplicateCommands(PlayerCommandSendEvent event) {
        if (event.getCommands().contains("vanilaai") && getServer().getPluginCommand("vanilaai") == getCommand("vanilaai")) {
            event.getCommands().remove("vanilaai:vanilaai");
            event.getCommands().remove("vanilaai:faq");
        }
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

        QuestionText.SmallTalk smallTalk = QuestionText.smallTalk(normalized);
        if (smallTalk == null) {
            normalized = QuestionText.withoutGreeting(normalized);
        }
        String world = world(sender);
        Instant time = Instant.now();
        Player inGame = sender instanceof Player player ? player : null;
        UUID player = inGame == null ? null : inGame.getUniqueId();
        var previous = history.current(player, world, time, current);
        var request = new Question(question, new CacheKey(world, normalized), player, previous, test, started);

        if (smallTalk != null) {
            List<String> replies = current.smallTalk(smallTalk);
            int index = smallTalkPosition.getOrDefault(smallTalk, 0) % replies.size();
            smallTalkPosition.put(smallTalk, (index + 1) % replies.size());
            result(sender, current, request, Reply.local(replies.get(index), smallTalk.name(), ResolutionSource.READY, false));
            return;
        }

        String shortcut = QuestionText.readyReply(normalized);
        if (shortcut != null) {
            selected(sender, current, request, Reply.local(readyReply(current, shortcut, world, time, normalized), shortcut,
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
            selected(sender, current, request, Reply.local(exact.answerFor(normalized), exact.id(), ResolutionSource.EXACT, false), time);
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
        if (answerCaseQuestion(sender, current, request, time)) {
            return;
        }
        Faq.Entry followUp = previous == null ? null : current.faq().followUp(normalized, world, time, previous);
        if (followUp != null) {
            selected(sender, current, request, Reply.local(followUp.answerFor(normalized), followUp.id(), ResolutionSource.CONTEXT, true), time);
            return;
        }
        if (QuestionText.incomplete(normalized)) {
            result(sender, current, request, Reply.local(current.message("answers.incomplete-question"), "CLARIFY_CONTEXT",
                ResolutionSource.READY, false));
            return;
        }
        boolean fragment = QuestionText.fragment(normalized);
        boolean unspecifiedBuilding = QuestionText.unspecifiedBuilding(normalized);
        if (unspecifiedBuilding || fragment && previous == null) {
            String clarification = unspecifiedBuilding ? "CLARIFY" : "CLARIFY_CONTEXT";
            selected(sender, current, request, Reply.local(readyReply(current, clarification, world, time, normalized), clarification,
                ResolutionSource.READY, false), time);
            return;
        }
        Faq.Entry typo = current.fuzzyMatching() && !fragment ? current.faq().typo(normalized, world, time) : null;
        if (typo != null) {
            selected(sender, current, request, Reply.local(typo.answerFor(normalized), typo.id(), ResolutionSource.TYPO, false), time);
            return;
        }

        int limit = current.cloudflare().candidates();
        var candidates = current.faq().candidates(normalized, world, time, limit);
        var dialogue = previous != null && previous.matches(normalized, candidates) ? previous : null;
        JsonObject playerContext = current.playerContextEnabled() && current.modelAvailable() && inGame != null
            ? PlayerState.context(inGame, normalized) : new JsonObject();
        boolean cacheable = dialogue == null && !playerContext.has("position") && !playerContext.has("health");
        CachedId cached = cacheable ? cache.get(request.key()) : null;
        if (cached != null) {
            String answer = time.isBefore(cached.until()) ? readyReply(current, cached.id(), world, time, normalized) : null;
            if (answer != null) {
                selected(sender, current, request, Reply.local(answer, cached.id(), ResolutionSource.CACHE, false), time);
                return;
            }
            cache.remove(request.key());
        }
        if (dialogue != null) {
            candidates = current.faq().candidates(normalized, world, time, limit, dialogue);
        }
        if (!current.modelAvailable()) {
            if (fragment) {
                selected(sender, current, request, Reply.local(current.message("answers.clarify-context"), "CLARIFY_CONTEXT",
                    ResolutionSource.READY, dialogue != null), time);
            } else {
                boolean missing = current.cloudflare().enabled();
                String text = current.message(missing ? "answers.not-configured" : "answers.unavailable");
                result(sender, current, request, new Reply(text, null, ResolutionSource.UNAVAILABLE, false, false,
                    missing ? CloudflareClient.Failure.NOT_CONFIGURED : null, diagnosticCandidates(request, candidates)));
            }
            return;
        }
        askModel(sender, current, request, candidates, dialogue, playerContext, cacheable, ModelRoute.AUTO);
    }

    private boolean answerCaseQuestion(CommandSender sender, PluginConfig current, Question question, Instant time) {
        CaseQuestion.Match match = CaseQuestion.match(question.key().question(), question.previous());
        if (match == null) {
            return false;
        }
        String world = question.key().world();
        if (match.situation() == CaseQuestion.Situation.UNCLEAR) {
            List<String> alternatives = List.of(CaseQuestion.Situation.THEFT.id(), CaseQuestion.Situation.FRAUD.id());
            if (alternatives.stream().anyMatch(id -> current.faq().find(id, world, time) == null)) {
                return false;
            }
            selected(sender, current, question, new Reply(current.message("answers.clarify-theft-or-trade"), match.situation().id(),
                ResolutionSource.READY, false, false, null, alternatives), time);
            return true;
        }
        Faq.Entry entry = current.faq().find(match.situation().id(), world, time);
        if (entry == null) {
            return false;
        }
        ResolutionSource source = match.continued() ? ResolutionSource.CONTEXT : ResolutionSource.READY;
        selected(sender, current, question, Reply.local(entry.answerFor(match.intent(), match.amount()), entry.id(),
            source, match.continued()), time);
        return true;
    }

    void apiStatus(CommandSender sender) {
        cloudflareStatus(sender);
        zaiStatus(sender);
    }

    private void cloudflareStatus(CommandSender sender) {
        var settings = config.cloudflare();
        if (!settings.enabled()) {
            notice(sender, "admin.status-disabled");
            return;
        }
        List<String> missing = missingCloudflareFields(settings);
        if (!missing.isEmpty()) {
            notice(sender, "admin.status-missing", "fields", String.join(", ", missing));
            return;
        }
        notice(sender, "admin.status-configured");
        notice(sender, "admin.status-limits", "requests", Integer.toString(settings.limits().requestsPerMinute()),
            "parallel", Integer.toString(settings.limits().maxInFlight()));
        if (lastCloudFailure != null) {
            notice(sender, "admin.status-last-failure", "reason", config.message(lastCloudFailure.messageKey()));
        }
    }

    private void zaiStatus(CommandSender sender) {
        var settings = config.zai();
        if (!settings.enabled()) {
            notice(sender, "admin.zai-status-disabled");
        } else if (!settings.available()) {
            notice(sender, "admin.zai-status-missing");
        } else {
            notice(sender, "admin.zai-status-configured");
            if (lastZaiFailure != null) {
                notice(sender, "admin.zai-status-last-failure", "reason", config.message(lastZaiFailure.messageKey()));
            }
        }
    }

    private static List<String> missingCloudflareFields(PluginConfig.Cloudflare settings) {
        List<String> missing = new ArrayList<>(2);
        if (settings.account().isEmpty()) {
            missing.add("cloudflare.account-id");
        }
        if (settings.token().isEmpty()) {
            missing.add("cloudflare.api-token");
        }
        return missing;
    }

    void checkCloudflare(CommandSender sender) {
        if (!config.cloudflare().available()) {
            cloudflareStatus(sender);
            return;
        }
        checkModel(sender, ModelRoute.CLOUDFLARE);
    }

    void checkZai(CommandSender sender) {
        if (!config.zai().available()) {
            zaiStatus(sender);
            return;
        }
        checkModel(sender, ModelRoute.ZAI);
    }

    private void checkModel(CommandSender sender, ModelRoute route) {
        PluginConfig current = config;
        String text = "Где почитать правила сервера?";
        String world = world(sender);
        String normalized = QuestionText.normalize(text);
        UUID player = sender instanceof Player inGame ? inGame.getUniqueId() : null;
        var request = new Question(text, new CacheKey(world, normalized), player, null, true, System.nanoTime());
        var rules = current.faq().find("official_rules", world, Instant.now());
        List<Faq.Entry> candidates = rules == null ? List.of() : List.of(rules);
        askModel(sender, current, request, candidates, null, new JsonObject(), false, route);
    }

    private void askModel(CommandSender sender, PluginConfig current, Question question, List<Faq.Entry> candidates,
                          ConversationHistory.Dialogue dialogue, JsonObject playerContext, boolean cacheable, ModelRoute route) {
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
        var pending = new Pending(sender, current, requester, slot, question, dialogue, cacheable, route,
            diagnosticCandidates(question, candidates));
        requests.put(requester, slot);
        try {
            chooseModel(current, question.text(), candidates, dialogue, playerContext, route,
                    () -> !slot.superseded && isEnabled() && config == current)
                .whenComplete((selection, error) -> onServerThread(() -> complete(pending, selection, error)));
        } catch (RuntimeException error) {
            complete(pending, null, error);
        }
    }

    private CompletableFuture<CloudflareClient.Selection> chooseModel(PluginConfig current, String question,
                                                                     List<Faq.Entry> candidates, ConversationHistory.Dialogue dialogue,
                                                                     JsonObject playerContext, ModelRoute route, BooleanSupplier canContinue) {
        long start = System.nanoTime();
        long budget = TimeUnit.SECONDS.toNanos(current.cloudflare().timeoutSeconds());
        boolean independent = route == ModelRoute.AUTO && current.zai().available();
        if (route == ModelRoute.ZAI || (independent && !current.cloudflare().available())) {
            return zaiClient.choose(current.zai(), current.prompt(), question, candidates, dialogue, playerContext, budget);
        }
        var main = cloudflare.choose(current.cloudflare(), current.prompt(), question, candidates, dialogue, playerContext,
            canContinue, independent);
        if (!independent) {
            return main;
        }
        return main.thenCompose(primary -> {
            long remaining = budget - (System.nanoTime() - start);
            if (primary.id() != null || primary.fallback() || primary.failure() == CloudflareClient.Failure.LOCAL_LIMIT
                || remaining <= 0 || !canContinue.getAsBoolean()) {
                return CompletableFuture.completedFuture(primary);
            }
            return zaiClient.choose(current.zai(), current.prompt(), question, candidates, dialogue, playerContext, remaining)
                .thenApply(reserve -> new CloudflareClient.Selection(reserve.id(), reserve.apiUsed(), reserve.failure(),
                    primary.failure(), primary.apiUsed() || reserve.apiUsed(), true));
        });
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
                ResolutionSource.RELOADED, true, continued, null, pending.candidates()));
            return;
        }
        boolean zaiReply = selection != null ? selection.zai() : pending.route() == ModelRoute.ZAI;
        var errorFailure = zaiReply ? CloudflareClient.Failure.ZAI_UNAVAILABLE : CloudflareClient.Failure.UNAVAILABLE;
        if (zaiReply) {
            lastZaiFailure = error != null ? errorFailure : selection.failure();
            if (selection != null && selection.primaryFailure() != null) {
                lastCloudFailure = selection.primaryFailure();
            }
        } else {
            lastCloudFailure = error != null ? errorFailure : selection.failure();
        }
        if (error != null || selection.unavailable()) {
            var failure = error != null ? errorFailure : selection.diagnosticFailure();
            String key = switch (failure) {
                case LOCAL_LIMIT, RATE_LIMIT, ZAI_RATE_LIMIT -> "answers.cloud-busy";
                case QUOTA -> "answers.cloud-quota";
                default -> "answers.unavailable";
            };
            ResolutionSource source = key.equals("answers.unavailable") ? ResolutionSource.UNAVAILABLE : ResolutionSource.LIMITED;
            result(sender, current, question, new Reply(current.message(key), null, source,
                error != null || selection.apiUsed(), continued, failure, pending.candidates()));
            return;
        }
        Instant time = Instant.now();
        String id = selection.id();
        String answer = id == null ? null : readyReply(current, id, world(sender), time, question.key().question());
        if (answer == null) {
            result(sender, current, question, new Reply(current.message("answers.invalid-response"), id,
                ResolutionSource.INVALID, true, continued, CloudflareClient.Failure.INVALID_REPLY, pending.candidates()));
            return;
        }
        if (current.cacheSeconds() > 0 && pending.cacheable()) {
            cache.put(question.key(), new CachedId(id, time.plusSeconds(current.cacheSeconds())));
            while (cache.size() > current.cacheLimit()) {
                cache.pollFirstEntry();
            }
        }
        ResolutionSource source = zaiReply ? ResolutionSource.ZAI
            : selection.fallback() ? ResolutionSource.FALLBACK : ResolutionSource.MODEL;
        selected(sender, current, question, new Reply(answer, id, source, true, continued, selection.diagnosticFailure(),
            pending.candidates()), time);
    }

    private static List<String> diagnosticCandidates(Question question, List<Faq.Entry> candidates) {
        return question.test() ? candidates.stream().limit(3).map(Faq.Entry::id).toList() : List.of();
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
        recordIfRefused(sender, current, question, reply, time);
        result(sender, current, question, reply);
    }

    private static String readyReply(PluginConfig current, String id, String world, Instant time, String normalized) {
        String messageKey = CloudflareClient.SPECIAL_REPLIES.get(id);
        if (messageKey != null) {
            return current.message(messageKey);
        }
        Faq.Entry entry = current.faq().find(id, world, time);
        return entry == null ? null : entry.answerFor(normalized);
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
        scheduleLogSave();
    }

    private void recordIfRefused(CommandSender sender, PluginConfig current, Question question, Reply reply, Instant time) {
        if (!current.audit().enabled() || refusedRequests == null || question.test() || !(sender instanceof Player player)) {
            return;
        }
        RefusedRequests.Reason reason = RefusedRequests.Reason.fromReply(reply.id());
        if (reason != null) {
            refusedRequests.record(player.getName(), question.text(), reason, time, current.audit().maxEntries());
            scheduleLogSave();
        }
    }

    private void scheduleLogSave() {
        if (logSave == null) {
            logSave = getServer().getScheduler().runTaskLater(this, () -> {
                logSave = null;
                saveLogs();
            }, 100L);
        }
    }

    private void saveLogs() {
        if (unanswered != null) {
            try {
                unanswered.save();
            } catch (IOException exception) {
                getLogger().warning("Не удалось сохранить unanswered.yml: " + exception.getMessage());
            }
        }
        if (refusedRequests != null) {
            try {
                refusedRequests.save();
            } catch (IOException exception) {
                getLogger().warning("Не удалось сохранить refused-requests.yml: " + exception.getMessage());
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
            lastCloudFailure = null;
            lastZaiFailure = null;
            notice(sender, "admin.reload-ok", "count", Integer.toString(loaded.faq().size()));
        } catch (IOException | IllegalArgumentException exception) {
            notice(sender, "admin.reload-failed", "error", exception.getMessage());
        }
    }

    private void result(CommandSender sender, PluginConfig current, Question question, Reply reply) {
        var style = current.style();
        if (!question.test()) {
            sender.sendMessage(style.reply(reply.text(), current.message("menu.open-link-hover")));
            return;
        }
        sender.sendMessage(style.heading(current.message("admin.test-title")));
        sender.sendMessage(style.answer(reply.text(), current.message("menu.open-link-hover")));
        sender.sendMessage(style.text(current.message("admin.test-result",
            "source", current.message(reply.source().messageKey),
            "api", current.message(reply.apiUsed() ? "admin.api-yes" : "admin.api-no"))));
        String empty = current.message("admin.test-empty");
        sender.sendMessage(style.text(current.message("admin.test-details",
            "id", reply.id() == null ? empty : reply.id(),
            "history", current.message(reply.historyUsed() ? "admin.test-history-yes" : "admin.test-history-no"),
            "elapsed", Long.toString(TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - question.started())),
            "reason", reply.issue() == null ? empty : current.message(reply.issue().messageKey()))));
        List<String> candidates = reply.candidates();
        if (candidates.isEmpty() && !reply.apiUsed() && reply.id() != null
            && current.faq().find(reply.id(), question.key().world(), Instant.now()) != null) {
            candidates = List.of(reply.id());
        }
        sender.sendMessage(style.text(current.message("admin.test-candidates", "ids", candidates.isEmpty() ? empty : String.join(", ", candidates))));
    }

    void notice(CommandSender sender, String key, String... values) {
        sender.sendMessage(config.style().notice(config.message(key, values)));
    }

    private void playerHelp(CommandSender sender) {
        if (!sender.hasPermission(USE_PERMISSION) && !sender.hasPermission(ADMIN_PERMISSION)) {
            notice(sender, "chat.no-permission");
            return;
        }
        PluginConfig current = config;
        var style = current.style();
        sender.sendMessage(style.heading(current.message("help.player-title")));
        sender.sendMessage(style.helpLine(current.message("help.player-question")));
        sender.sendMessage(style.helpLine(current.message("help.player-chat", "trigger", current.firstTrigger())));
        sender.sendMessage(style.helpLine(current.message("help.player-faq")));
        sender.sendMessage(style.helpLine(current.message("help.player-faq-help")));
        if (current.publicFaq().enabled()) {
            sender.sendMessage(style.text(current.message("help.player-auto")));
        }
        if (sender.hasPermission(ADMIN_PERMISSION)) {
            sender.sendMessage(style.helpLine(current.message("help.player-admin")));
        }
    }

    PluginConfig settings() {
        return config;
    }

    List<UnansweredQuestions.Entry> unanswered() {
        return unanswered == null ? List.of() : unanswered.top();
    }

    List<RefusedRequests.Entry> attempts() {
        return refusedRequests == null ? List.of() : refusedRequests.latest(config.audit().maxEntries());
    }

    static String world(CommandSender sender) {
        return sender instanceof Player player ? player.getWorld().getName() : "";
    }

    private enum ResolutionSource {
        EXACT("admin.source-exact"), TYPO("admin.source-typo"), CACHE("admin.source-cache"), MODEL("admin.source-model"),
        FALLBACK("admin.source-fallback"), ZAI("admin.source-zai"),
        CONTEXT("admin.source-context"), READY("admin.source-ready"),
        UNAVAILABLE("admin.source-unavailable"), INVALID("admin.source-invalid"), LIMITED("admin.source-limited"),
        RELOADED("admin.source-reloaded");

        private final String messageKey;

        ResolutionSource(String messageKey) {
            this.messageKey = messageKey;
        }
    }

    private enum ModelRoute { AUTO, CLOUDFLARE, ZAI }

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
                           ConversationHistory.Dialogue dialogue, boolean cacheable, ModelRoute route, List<String> candidates) {
    }

    private record Reply(String text, String id, ResolutionSource source, boolean apiUsed, boolean historyUsed,
                         CloudflareClient.Failure issue, List<String> candidates) {
        private Reply(String text, String id, ResolutionSource source, boolean apiUsed, boolean historyUsed,
                      CloudflareClient.Failure issue) {
            this(text, id, source, apiUsed, historyUsed, issue, List.of());
        }

        static Reply local(String text, String id, ResolutionSource source, boolean historyUsed) {
            return new Reply(text, id, source, false, historyUsed, null);
        }
    }
}
