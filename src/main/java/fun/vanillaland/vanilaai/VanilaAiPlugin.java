package fun.vanillaland.vanilaai;

import com.google.gson.JsonObject;
import io.papermc.paper.event.player.AsyncChatEvent;
import java.io.IOException;
import java.nio.file.Path;
import java.time.Instant;
import java.time.format.DateTimeFormatter;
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
    private static final int MAX_PARTS = 4;
    private static final int WORDING_HISTORY_LIMIT = 1024;
    private static final DateTimeFormatter MOSCOW_EVENT = DateTimeFormatter.ofPattern("dd.MM HH:mm", Locale.ROOT).withZone(AiSchedule.MOSCOW);

    private final Map<String, RequestSlot> requests = new HashMap<>();
    private final Map<UUID, Long> publicFaqReplies = new HashMap<>();
    private final Map<QuestionText.SmallTalk, Integer> smallTalkPosition = new EnumMap<>(QuestionText.SmallTalk.class);
    private final LinkedHashMap<CacheKey, CachedId> cache = new LinkedHashMap<>(16, 0.75f, true);
    private final LinkedHashMap<WordingKey, Integer> wordingPositions = new LinkedHashMap<>(16, 0.75f, true);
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
        wordingPositions.clear();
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
        var reply = faqReply(question, entry, source, false);
        deliver(player, current, question, List.of(Part.ready(question, reply)), false, time);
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
        String world = world(sender);
        Instant time = Instant.now();
        if (smallTalk == null) {
            normalized = lookupText(current, normalized, world, time);
        }
        Player inGame = sender instanceof Player player ? player : null;
        UUID player = inGame == null ? null : inGame.getUniqueId();
        var previous = history.current(player, world, time, current);
        var request = new Question(question, new CacheKey(world, normalized), player, previous, test, started);

        if (smallTalk != null) {
            result(sender, current, request, smallTalkReply(current, smallTalk), 0, 1);
            return;
        }

        List<String> questions = current.faq().exact(normalized, world, time) != null ? List.of(question)
            : QuestionText.parts(question, phrase -> current.faq().exact(phrase, world, time) != null
                || PlayerState.requested(phrase) != null || QuestionText.namedModQuestion(phrase) != null);
        boolean split = questions.size() > 1;
        if (split) {
            Map<String, String> distinct = new LinkedHashMap<>();
            for (String text : questions) {
                distinct.putIfAbsent(lookupText(current, QuestionText.normalize(text), world, time), text);
            }
            questions = List.copyOf(distinct.values());
        }
        boolean multiple = questions.size() > 1;
        boolean moreParts = questions.size() > MAX_PARTS;
        List<Part> parts = new ArrayList<>();
        var context = previous;
        for (String text : questions.subList(0, Math.min(MAX_PARTS, questions.size()))) {
            Question partQuestion = split ? new Question(text, new CacheKey(world, lookupText(current, QuestionText.normalize(text), world, time)),
                player, context, test, started) : request;
            Part part = preparePart(current, partQuestion, inGame, time, multiple);
            parts.add(part);
            if (multiple) {
                context = part.reply() == null ? null : nextContext(current, part, context, time, true);
            }
        }
        if (parts.stream().noneMatch(part -> part.query() != null)) {
            deliver(sender, current, request, parts, moreParts, time);
        } else {
            askModel(sender, current, request, List.copyOf(parts), moreParts, ModelRoute.AUTO);
        }
    }

    private static String lookupText(PluginConfig config, String normalized, String world, Instant time) {
        String question = QuestionText.withoutGreeting(normalized);
        if (config.faq().exact(question, world, time) != null) {
            return question;
        }
        question = QuestionText.withoutIntro(normalized);
        String brief = QuestionText.withoutCourtesy(question);
        if (!brief.equals(question) && (config.faq().exact(brief, world, time) != null || QuestionText.namedModQuestion(brief) != null
            || PlayerState.requested(brief) != null || QuestionText.readyReply(brief) != null)) {
            return brief;
        }
        return question;
    }

    private Reply smallTalkReply(PluginConfig current, QuestionText.SmallTalk kind) {
        List<String> replies = current.smallTalk(kind);
        int index = smallTalkPosition.getOrDefault(kind, 0) % replies.size();
        smallTalkPosition.put(kind, (index + 1) % replies.size());
        return Reply.local(replies.get(index), kind.name(), ResolutionSource.READY, false);
    }

    private Reply localReply(PluginConfig current, Question question, Player player, Instant time) {
        String normalized = question.key().question();
        String world = question.key().world();
        var smallTalk = QuestionText.smallTalk(normalized);
        if (smallTalk != null) {
            return smallTalkReply(current, smallTalk);
        }
        String shortcut = QuestionText.readyReply(normalized);
        if (shortcut != null) {
            return Reply.local(readyReply(current, question, shortcut, world, time), shortcut, ResolutionSource.READY, false);
        }
        String directQuestion = normalized.startsWith("а ") ? normalized.substring(2) : normalized;
        PlayerState.Detail detail = PlayerState.requested(directQuestion);
        if (detail != null) {
            String text = PlayerState.answer(current, player, detail);
            if (QuestionText.length(text) > PluginConfig.ANSWER_LIMIT) {
                return new Reply(current.message("answers.invalid-response"), null, ResolutionSource.INVALID, false,
                    false, CloudflareClient.Failure.INVALID_REPLY);
            }
            return Reply.local(text, "PLAYER_" + detail.name(), ResolutionSource.READY, false);
        }
        Faq.Entry exact = current.faq().exact(normalized, world, time);
        if (exact == null && !directQuestion.equals(normalized)) {
            exact = current.faq().exact(directQuestion, world, time);
        }
        if (exact != null) {
            return faqReply(question, exact, ResolutionSource.EXACT, false);
        }
        String modName = QuestionText.namedModQuestion(normalized);
        if (modName != null) {
            Faq.Entry mod = current.faq().exact(modName, world, time);
            return mod != null && mod.isModRule() ? faqReply(question, mod, ResolutionSource.EXACT, false)
                : Reply.local(current.message("answers.unknown-mod"), "UNKNOWN_MOD", ResolutionSource.READY, false);
        }
        Reply caseAnswer = caseReply(current, question, time);
        if (caseAnswer != null) {
            return caseAnswer;
        }
        var previous = question.previous();
        Faq.Entry followUp = previous == null ? null : current.faq().followUp(normalized, world, time, previous);
        if (followUp != null) {
            return faqReply(question, followUp, ResolutionSource.CONTEXT, true);
        }
        if (QuestionText.incomplete(normalized)) {
            return Reply.local(current.message("answers.incomplete-question"), "CLARIFY_CONTEXT", ResolutionSource.READY, false);
        }
        boolean fragment = QuestionText.fragment(normalized);
        boolean unspecifiedBuilding = QuestionText.unspecifiedBuilding(normalized);
        boolean durationFollowUp = previous != null && QuestionText.durationCondition(normalized)
            && current.faq().supportsDurationFollowUp(previous.topic(), world, time);
        if (unspecifiedBuilding || fragment && !durationFollowUp) {
            String clarification = unspecifiedBuilding ? "CLARIFY" : "CLARIFY_CONTEXT";
            return Reply.local(readyReply(current, question, clarification, world, time), clarification, ResolutionSource.READY, false);
        }
        Faq.Entry typo = current.fuzzyMatching() && !fragment ? current.faq().typo(normalized, world, time) : null;
        if (typo != null) {
            return faqReply(question, typo, ResolutionSource.TYPO, false);
        }
        return QuestionText.projectOwner(normalized)
            ? Reply.local(current.message("answers.project-owner-unknown"), "NO_INFO", ResolutionSource.READY, false) : null;
    }

    private Part preparePart(PluginConfig current, Question question, Player player, Instant time, boolean multiple) {
        Reply local = localReply(current, question, player, time);
        if (local != null) {
            return Part.ready(question, local);
        }
        String normalized = question.key().question();
        String world = question.key().world();
        var previous = question.previous();
        int limit = current.cloudflare().candidates();
        var candidates = current.faq().candidates(normalized, world, time, limit);
        var dialogue = previous != null && previous.matches(normalized, candidates) ? previous : null;
        if (!current.ai().enabledAt(time)) {
            return Part.ready(question, aiDenied(current, question, candidates, false, time));
        }
        JsonObject playerContext = current.playerContextEnabled() && current.modelAvailable() && player != null
            ? PlayerState.context(player, normalized) : new JsonObject();
        boolean cacheable = dialogue == null && !playerContext.has("position") && !playerContext.has("health");
        CachedId cached = cacheable ? cache.get(question.key()) : null;
        if (cached != null) {
            String answer = time.isBefore(cached.until()) ? readyReply(current, question, cached.id(), world, time) : null;
            if (answer != null) {
                return Part.ready(question, Reply.local(answer, cached.id(), ResolutionSource.CACHE, false));
            }
            cache.remove(question.key());
        }
        if (dialogue != null) {
            candidates = current.faq().candidates(normalized, world, time, limit, dialogue);
        }
        if (!current.modelAvailable()) {
            if (QuestionText.fragment(normalized)) {
                return Part.ready(question, Reply.local(current.message("answers.clarify-context"), "CLARIFY_CONTEXT",
                    ResolutionSource.READY, dialogue != null));
            }
            boolean missing = current.cloudflare().enabled();
            String key = multiple ? "answers.part-unavailable" : missing ? "answers.not-configured" : "answers.unavailable";
            return Part.ready(question, new Reply(current.message(key), null, ResolutionSource.UNAVAILABLE, false, false,
                missing ? CloudflareClient.Failure.NOT_CONFIGURED : null, diagnosticCandidates(question, candidates)));
        }
        return new Part(question, null, new CloudflareClient.Query(question.text(), candidates, dialogue, playerContext), cacheable);
    }

    private Reply caseReply(PluginConfig current, Question question, Instant time) {
        CaseQuestion.Match match = CaseQuestion.match(question.key().question(), question.previous());
        if (match == null) {
            return null;
        }
        String world = question.key().world();
        if (match.situation() == CaseQuestion.Situation.UNCLEAR) {
            List<String> alternatives = List.of(CaseQuestion.Situation.THEFT.id(), CaseQuestion.Situation.FRAUD.id());
            if (alternatives.stream().anyMatch(id -> current.faq().find(id, world, time) == null)) {
                return null;
            }
            return new Reply(current.message("answers.clarify-theft-or-trade"), match.situation().id(),
                ResolutionSource.READY, false, false, null, alternatives);
        }
        Faq.Entry entry = current.faq().find(match.situation().id(), world, time);
        if (entry == null) {
            return null;
        }
        ResolutionSource source = match.continued() ? ResolutionSource.CONTEXT : ResolutionSource.READY;
        return Reply.local(wording(question, entry.id(), entry.answersFor(match.intent(), match.amount())), entry.id(), source, match.continued());
    }

    void apiStatus(CommandSender sender) {
        aiStatus(sender);
        cloudflareStatus(sender);
        zaiStatus(sender);
    }

    void aiStatus(CommandSender sender) {
        PluginConfig current = config;
        AiSchedule schedule = current.ai();
        Instant time = Instant.now();
        Instant next = schedule.nextEvent(time);
        String empty = current.message("admin.test-empty");
        notice(sender, "admin.ai-status", "state", current.message(schedule.enabledAt(time) ? "admin.ai-on" : "admin.ai-off"),
            "on", schedule.enableAt() == null ? empty : schedule.enableAt().toString(),
            "off", schedule.disableAt() == null ? empty : schedule.disableAt().toString(),
            "next", next == null ? empty : MOSCOW_EVENT.format(next));
    }

    void updateAi(CommandSender sender, AiSchedule schedule) {
        try {
            PluginConfig.saveAi(getDataFolder().toPath().resolve("config.yml"), schedule);
        } catch (IOException exception) {
            notice(sender, "admin.ai-save-failed");
            getLogger().warning("Не удалось сохранить расписание ИИ в config.yml: " + exception.getClass().getSimpleName());
            return;
        }
        AiSchedule before = config.ai();
        Instant now = Instant.now();
        for (RequestSlot slot : requests.values()) {
            if (slot.waiting && (!schedule.enabledAt(now) || !before.permits(slot.requestedAt, now))) {
                slot.aiStopped = true;
            }
        }
        config = config.withAi(schedule);
        cache.clear();
        aiStatus(sender);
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
        if (!config.ai().enabledAt(Instant.now())) {
            notice(sender, "answers.ai-disabled");
            return;
        }
        if (!config.cloudflare().available()) {
            cloudflareStatus(sender);
            return;
        }
        checkModel(sender, ModelRoute.CLOUDFLARE);
    }

    void checkZai(CommandSender sender) {
        if (!config.ai().enabledAt(Instant.now())) {
            notice(sender, "answers.ai-disabled");
            return;
        }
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
        var query = new CloudflareClient.Query(text, candidates, null, new JsonObject());
        askModel(sender, current, request, List.of(new Part(request, null, query, false)), false, route);
    }

    private void askModel(CommandSender sender, PluginConfig current, Question question, List<Part> parts, boolean moreParts, ModelRoute route) {
        Instant requestedAt = Instant.now();
        if (!current.ai().enabledAt(requestedAt)) {
            denyModelParts(sender, current, question, parts, moreParts, false, requestedAt);
            return;
        }
        String requester = question.player() == null ? "console:" + sender.getName() : question.player().toString();
        long now = System.nanoTime();
        long cooldown = TimeUnit.SECONDS.toNanos(current.cloudflare().cooldownSeconds());
        requests.values().removeIf(slot -> !slot.waiting && now - slot.started >= cooldown);
        RequestSlot previous = requests.get(requester);
        if (previous != null) {
            String message = previous.waiting ? current.message("chat.busy") : current.message("chat.cooldown",
                "seconds", Long.toString(1 + TimeUnit.NANOSECONDS.toSeconds(cooldown - (now - previous.started) - 1)));
            if (!question.test() && parts.size() == 1) {
                sender.sendMessage(current.style().notice(message));
            } else {
                String text = question.test() ? message : current.message("answers.part-unavailable");
                var replies = parts.stream().map(part -> part.reply() != null ? part
                    : Part.ready(part.question(), Reply.local(text, null, ResolutionSource.LIMITED, false))).toList();
                deliver(sender, current, question, replies, moreParts, Instant.now());
            }
            return;
        }

        var slot = new RequestSlot(now, requestedAt, question.test());
        var pending = new Pending(sender, current, requester, slot, question, parts, moreParts, route);
        requests.put(requester, slot);
        try {
            var queries = parts.stream().filter(part -> part.query() != null).map(Part::query).toList();
            var modelRequest = CloudflareClient.prepare(current.prompt(), queries);
            chooseModel(current, modelRequest, route, () -> !slot.superseded && isEnabled() && config.faq() == current.faq()
                && modelPermitted(slot, Instant.now()))
                .whenComplete((selection, error) -> onServerThread(() -> complete(pending, selection, error)));
        } catch (RuntimeException error) {
            complete(pending, null, error);
        }
    }

    private CompletableFuture<CloudflareClient.Selection> chooseModel(PluginConfig current, CloudflareClient.Request request,
                                                                       ModelRoute route, BooleanSupplier canContinue) {
        if (!canContinue.getAsBoolean()) {
            return CompletableFuture.completedFuture(new CloudflareClient.Selection(List.of(), false,
                CloudflareClient.Failure.AI_DISABLED, null, false));
        }
        long start = System.nanoTime();
        long budget = TimeUnit.SECONDS.toNanos(current.cloudflare().timeoutSeconds());
        boolean independent = route == ModelRoute.AUTO && current.zai().available();
        if (route == ModelRoute.ZAI || (independent && !current.cloudflare().available())) {
            return zaiClient.choose(current.zai(), request, budget);
        }
        var main = cloudflare.choose(current.cloudflare(), request, canContinue, independent);
        if (!independent) {
            return main;
        }
        return main.thenCompose(primary -> {
            long remaining = budget - (System.nanoTime() - start);
            if (!primary.ids().isEmpty() || primary.fallback() || primary.failure() == CloudflareClient.Failure.LOCAL_LIMIT
                || remaining <= 0 || !canContinue.getAsBoolean()) {
                return CompletableFuture.completedFuture(primary);
            }
            return zaiClient.choose(current.zai(), request, remaining)
                .thenApply(reserve -> new CloudflareClient.Selection(reserve.ids(), reserve.apiUsed(), reserve.failure(),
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
        if (current.faq() != pending.config().faq()) {
            Part submitted = pending.parts().stream().filter(part -> part.query() != null).findFirst().orElseThrow();
            result(sender, current, question, new Reply(current.message("answers.reloaded-during-request"), null,
                ResolutionSource.RELOADED, true, submitted.query().dialogue() != null, null,
                diagnosticCandidates(question, submitted.query().candidates())), 0, 1);
            return;
        }
        Instant time = Instant.now();
        if (!modelPermitted(slot, time) || selection != null && selection.failure() == CloudflareClient.Failure.AI_DISABLED) {
            denyModelParts(sender, current, question, pending.parts(), pending.moreParts(), selection != null && selection.apiUsed(), time);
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
        String world = world(sender);
        var ids = selection == null ? List.<String>of().iterator() : selection.ids().iterator();
        var failure = error != null ? errorFailure : selection.diagnosticFailure();
        boolean multiple = pending.parts().size() > 1;
        List<Part> replies = new ArrayList<>(pending.parts().size());
        for (Part part : pending.parts()) {
            Reply answer;
            if (part.query() != null) {
                String id = ids.hasNext() ? ids.next() : "";
                answer = world.equals(question.key().world())
                    ? modelReply(current, part, id.isEmpty() ? null : id, selection, failure, world, time, multiple)
                    : new Reply(current.message("answers.world-changed"), null, ResolutionSource.WORLD_CHANGED,
                        selection != null && selection.apiUsed(), false, null, diagnosticCandidates(part.question(), part.query().candidates()));
            } else {
                answer = readyInWorld(current, part, world, time);
            }
            replies.add(Part.ready(part.question(), answer));
        }
        deliver(sender, current, question, replies, pending.moreParts(), time);
    }

    private boolean modelPermitted(RequestSlot slot, Instant now) {
        return !slot.aiStopped && config.ai().permits(slot.requestedAt, now);
    }

    private void denyModelParts(CommandSender sender, PluginConfig current, Question question, List<Part> parts,
                                boolean moreParts, boolean usedApi, Instant time) {
        String world = world(sender);
        var replies = parts.stream().map(part -> Part.ready(part.question(), part.query() == null
            ? readyInWorld(current, part, world, time) : aiDenied(current, part.question(), part.query().candidates(), usedApi, time))).toList();
        deliver(sender, current, question, replies, moreParts, time);
    }

    private static Reply aiDenied(PluginConfig current, Question question, List<Faq.Entry> candidates, boolean usedApi, Instant time) {
        String key = current.ai().enabledAt(time) ? "answers.ai-interrupted" : "answers.ai-disabled";
        return new Reply(current.message(key), null, ResolutionSource.AI_DISABLED, usedApi, false,
            CloudflareClient.Failure.AI_DISABLED, diagnosticCandidates(question, candidates));
    }

    private static Reply readyInWorld(PluginConfig current, Part part, String world, Instant time) {
        Reply answer = part.reply();
        String id = answer.id();
        if (id != null && id.startsWith("PLAYER_") && !world.equals(part.question().key().world())) {
            return Reply.local(current.message("answers.world-changed"), null, ResolutionSource.WORLD_CHANGED, false);
        }
        if (id != null && current.faq().sectionOf(id) != null && current.faq().find(id, world, time) == null) {
            return Reply.local(current.message("answers.part-unavailable"), null, ResolutionSource.UNAVAILABLE, false);
        }
        return answer;
    }

    private Reply modelReply(PluginConfig current, Part part, String id, CloudflareClient.Selection selection,
                             CloudflareClient.Failure failure, String world, Instant time, boolean multiple) {
        Question question = part.question();
        boolean continued = part.query().dialogue() != null;
        List<String> candidates = diagnosticCandidates(question, part.query().candidates());
        boolean usedApi = selection == null || selection.apiUsed();
        if (selection == null || selection.unavailable()) {
            String key = switch (failure) {
                case LOCAL_LIMIT, RATE_LIMIT, ZAI_RATE_LIMIT -> "answers.cloud-busy";
                case QUOTA -> "answers.cloud-quota";
                default -> "answers.unavailable";
            };
            ResolutionSource source = key.equals("answers.unavailable") ? ResolutionSource.UNAVAILABLE : ResolutionSource.LIMITED;
            return new Reply(current.message(multiple ? "answers.part-unavailable" : key), null, source, usedApi, continued, failure, candidates);
        }
        String answer = id == null ? null : readyReply(current, question, id, world, time);
        if (answer == null) {
            return new Reply(current.message(multiple ? "answers.part-unavailable" : "answers.invalid-response"), id,
                ResolutionSource.INVALID, usedApi, continued, CloudflareClient.Failure.INVALID_REPLY, candidates);
        }
        if (current.cacheSeconds() > 0 && part.cacheable()) {
            cache.put(question.key(), new CachedId(id, time.plusSeconds(current.cacheSeconds())));
            while (cache.size() > current.cacheLimit()) {
                cache.pollFirstEntry();
            }
        }
        ResolutionSource source = selection.zai() ? ResolutionSource.ZAI
            : selection.fallback() ? ResolutionSource.FALLBACK : ResolutionSource.MODEL;
        return new Reply(answer, id, source, usedApi, continued, failure, candidates);
    }

    private static List<String> diagnosticCandidates(Question question, List<Faq.Entry> candidates) {
        return question.test() ? candidates.stream().limit(3).map(Faq.Entry::id).toList() : List.of();
    }

    private void deliver(CommandSender sender, PluginConfig current, Question question, List<Part> parts, boolean moreParts, Instant time) {
        String world = question.key().world();
        if (!question.test() && question.player() != null && parts.stream().noneMatch(part -> part.reply().apiUsed())
            && parts.stream().anyMatch(VanilaAiPlugin::selected)) {
            RequestSlot waiting = requests.get(question.player().toString());
            if (waiting != null && waiting.waiting && !waiting.test) {
                waiting.superseded = true;
            }
        }
        if (!question.test() && current.history().enabled() && world.equals(world(sender))) {
            var context = question.previous();
            ConversationHistory.Dialogue clarification = null;
            for (Part part : parts) {
                var next = nextContext(current, part, context, time, parts.size() > 1);
                if (next != context && next.awaitingClarification()) {
                    clarification = next;
                } else if (next != context && part.reply().historyUsed() && context == clarification) {
                    clarification = null;
                }
                context = next;
            }
            history.remember(question.player(), question.previous(), clarification == null ? context : clarification);
        }
        for (int index = 0; index < parts.size(); index++) {
            Part part = parts.get(index);
            recordIfUnanswered(current, part.question(), part.reply(), time);
            recordIfRefused(sender, current, part.question(), part.reply(), time);
            result(sender, current, part.question(), part.reply(), index, parts.size());
        }
        if (moreParts) {
            sender.sendMessage(current.style().notice(current.message("answers.more-parts")));
        }
    }

    private static boolean selected(Part part) {
        return part.reply().id() != null && part.reply().source() != ResolutionSource.INVALID
            && !QuestionText.incomplete(part.question().key().question());
    }

    private static ConversationHistory.Dialogue nextContext(PluginConfig current, Part part, ConversationHistory.Dialogue previous,
                                                            Instant time, boolean multiple) {
        if (!selected(part) || multiple && "NO_INFO".equals(part.reply().id())) {
            return previous;
        }
        String world = part.question().key().world();
        String id = part.reply().id();
        var next = ConversationHistory.next(previous, world, part.question().text(), id,
            current.faq().find(id, world, time), part.reply().historyUsed(), time, current.history());
        return next == null ? previous : next;
    }

    private Reply faqReply(Question question, Faq.Entry entry, ResolutionSource source, boolean historyUsed) {
        return Reply.local(wording(question, entry.id(), entry.answersFor(question.key().question())), entry.id(), source, historyUsed);
    }

    private String wording(Question question, String id, List<String> options) {
        String first = options.getFirst();
        if (options.size() == 1 || question.player() == null || question.test()) {
            return first;
        }
        var key = new WordingKey(question.player(), question.key().world(), id, first);
        int position = wordingPositions.getOrDefault(key, 0) % options.size();
        wordingPositions.put(key, (position + 1) % options.size());
        if (wordingPositions.size() > WORDING_HISTORY_LIMIT) {
            wordingPositions.pollFirstEntry();
        }
        return options.get(position);
    }

    private String readyReply(PluginConfig current, Question question, String id, String world, Instant time) {
        String messageKey = CloudflareClient.SPECIAL_REPLIES.get(id);
        if (messageKey != null) {
            return current.message(messageKey);
        }
        Faq.Entry entry = current.faq().find(id, world, time);
        return entry == null ? null : wording(question, id, entry.answersFor(question.key().question()));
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
        if (noInfo && !reply.historyUsed() && !QuestionText.namesGameSubject(normalized) && !QuestionText.projectOwner(normalized)
            && current.faq().candidates(normalized, world, time, 1).isEmpty()) {
            return;
        }
        unanswered.record(question.text(), world, current.unansweredLimit(), time);
        scheduleLogSave();
    }

    private void recordIfRefused(CommandSender sender, PluginConfig current, Question question, Reply reply, Instant time) {
        if (!current.audit().enabled() || refusedRequests == null || question.test() || reply.id() == null
            || !(sender instanceof Player player)) {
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
            wordingPositions.clear();
            history.clear();
            cloudflare.resetBackups();
            lastCloudFailure = null;
            lastZaiFailure = null;
            notice(sender, "admin.reload-ok", "count", Integer.toString(loaded.faq().size()));
        } catch (IOException | IllegalArgumentException exception) {
            notice(sender, "admin.reload-failed", "error", exception.getMessage());
        }
    }

    private void result(CommandSender sender, PluginConfig current, Question question, Reply reply, int index, int count) {
        var style = current.style();
        if (!question.test()) {
            String label = count == 1 ? "" : (index + 1) + ". ";
            sender.sendMessage(style.reply(reply.text(), current.message("menu.open-link-hover"), label));
            return;
        }
        String suffix = count == 1 ? "" : " · " + (index + 1) + "/" + count;
        sender.sendMessage(style.heading(current.message("admin.test-title") + suffix));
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
        RELOADED("admin.source-reloaded"), AI_DISABLED("admin.source-ai-disabled"), WORLD_CHANGED("admin.source-world-changed");

        private final String messageKey;

        ResolutionSource(String messageKey) {
            this.messageKey = messageKey;
        }
    }

    private enum ModelRoute { AUTO, CLOUDFLARE, ZAI }

    private static final class RequestSlot {
        private final long started;
        private final Instant requestedAt;
        private final boolean test;
        private boolean waiting = true;
        private volatile boolean superseded;
        private volatile boolean aiStopped;

        private RequestSlot(long started, Instant requestedAt, boolean test) {
            this.started = started;
            this.requestedAt = requestedAt;
            this.test = test;
        }
    }

    private record CacheKey(String world, String question) {
    }

    private record WordingKey(UUID player, String world, String id, String firstAnswer) {
    }

    private record CachedId(String id, Instant until) {
    }

    private record Question(String text, CacheKey key, UUID player, ConversationHistory.Dialogue previous, boolean test, long started) {
    }

    private record Part(Question question, Reply reply, CloudflareClient.Query query, boolean cacheable) {
        static Part ready(Question question, Reply reply) {
            return new Part(question, reply, null, false);
        }
    }

    private record Pending(CommandSender sender, PluginConfig config, String requester, RequestSlot slot, Question question,
                           List<Part> parts, boolean moreParts, ModelRoute route) {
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
