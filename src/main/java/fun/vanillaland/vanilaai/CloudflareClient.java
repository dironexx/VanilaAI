package fun.vanillaland.vanilaai;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParseException;
import com.google.gson.JsonParser;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.HttpTimeoutException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.BooleanSupplier;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

final class CloudflareClient {
    static final Map<String, String> SPECIAL_REPLIES = Map.ofEntries(
        Map.entry("INTERNAL", "answers.internal"),
        Map.entry("NO_FILE_ACCESS", "answers.no-file-access"),
        Map.entry("REFUSED", "answers.refused"),
        Map.entry("OFF_TOPIC", "answers.off-topic"),
        Map.entry("ABOUT_BOT", "answers.about-bot"),
        Map.entry("CLARIFY", "answers.clarify"),
        Map.entry("CLARIFY_CONTEXT", "answers.clarify-context"),
        Map.entry("CLARIFY_THEFT_OR_TRADE", "answers.clarify-theft-or-trade"),
        Map.entry("ONE_QUESTION", "answers.one-question"),
        Map.entry("UNKNOWN_MOD", "answers.unknown-mod"),
        Map.entry("NO_INFO", "answers.no-info")
    );
    private static final Pattern PLACEHOLDERS = Pattern.compile(
        Pattern.quote(PluginConfig.FAQ_PLACEHOLDER) + "|" + Pattern.quote(PluginConfig.CONVERSATION_PLACEHOLDER)
            + "|" + Pattern.quote(PluginConfig.CONTEXT_PLACEHOLDER));
    // В Workers AI 3040 — занятость модели, а 3036 — общая квота аккаунта.
    private static final Set<Integer> MODEL_ERRORS = Set.of(3040, 3041, 5007, 5016, 5018, 5028, 5035);
    private static final long BACKUP_PAUSE = TimeUnit.SECONDS.toNanos(30);
    private final HttpClient client;
    private final ConcurrentMap<String, Long> pausedBackups = new ConcurrentHashMap<>();
    private final ConcurrentMap<String, ApiTraffic> accountTraffic = new ConcurrentHashMap<>();

    CloudflareClient() {
        this(HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(8)).build());
    }

    CloudflareClient(HttpClient client) {
        this.client = client;
    }

    CompletableFuture<Selection> choose(PluginConfig.Cloudflare config, String prompt, String question,
                                        List<Faq.Entry> candidates, ConversationHistory.Dialogue dialogue,
                                        JsonObject playerContext, BooleanSupplier canContinue, boolean independentReserve) {
        ApiTraffic traffic = accountTraffic.computeIfAbsent(config.account().toLowerCase(Locale.ROOT), id -> new ApiTraffic());
        Failure blocked = traffic.begin(config.limits(), Instant.now());
        if (blocked != null) {
            return CompletableFuture.completedFuture(new Selection(null, false, blocked, null, false));
        }
        try {
            return chooseWithPermit(config, prompt, question, candidates, dialogue, playerContext, canContinue, traffic, independentReserve)
                .whenComplete((selection, error) -> traffic.finish());
        } catch (RuntimeException | Error error) {
            traffic.finish();
            throw error;
        }
    }

    private CompletableFuture<Selection> chooseWithPermit(PluginConfig.Cloudflare config, String prompt, String question,
                                                          List<Faq.Entry> candidates, ConversationHistory.Dialogue dialogue,
                                                          JsonObject playerContext, BooleanSupplier canContinue,
                                                          ApiTraffic traffic, boolean independentReserve) {
        long start = System.nanoTime();
        long totalBudget = TimeUnit.SECONDS.toNanos(config.timeoutSeconds());
        List<PluginConfig.Model> backups = config.fallback().models();
        long primaryBudget = !independentReserve && nextBackup(backups) == null ? totalBudget : Math.min(
            TimeUnit.SECONDS.toNanos(config.fallback().primaryTimeoutSeconds()), totalBudget * 3 / 4);
        JsonArray messages = messages(prompt, question, candidates, dialogue, playerContext);
        Set<String> allowed = candidates.stream().map(Faq.Entry::id).collect(Collectors.toUnmodifiableSet());
        CompletableFuture<Selection> selection = request(config, config.model(), messages, allowed, primaryBudget, traffic)
            .thenCompose(primary -> {
                if (!primary.canFallback() || !canContinue.getAsBoolean()
                    || (independentReserve && primary.failure() == Failure.NETWORK)) {
                    return CompletableFuture.completedFuture(primary.selected(false, null));
                }
                PluginConfig.Model backup = nextBackup(backups);
                long remaining = totalBudget - (System.nanoTime() - start);
                if (backup == null || remaining <= 0) {
                    return CompletableFuture.completedFuture(primary.selected(false, null));
                }
                Failure busy = traffic.reserveAttempt(config.limits(), Instant.now());
                if (busy != null) {
                    return CompletableFuture.completedFuture(new Selection(null, false, busy, primary.failure(), true));
                }
                return request(config, backup, messages, allowed, remaining, traffic).thenApply(retry -> {
                    if (retry.canFallback() && canContinue.getAsBoolean()) {
                        pausedBackups.put(backup.id(), System.nanoTime());
                    }
                    return retry.selected(true, primary.failure());
                });
            });
        long remaining = Math.max(1, totalBudget - (System.nanoTime() - start));
        return selection.completeOnTimeout(new Selection(null, false, Failure.TIMEOUT, null, true), remaining, TimeUnit.NANOSECONDS);
    }

    private PluginConfig.Model nextBackup(List<PluginConfig.Model> backups) {
        if (backups.isEmpty()) {
            return null;
        }
        long now = System.nanoTime();
        pausedBackups.entrySet().removeIf(entry -> now - entry.getValue() >= BACKUP_PAUSE);
        return backups.stream().filter(model -> !pausedBackups.containsKey(model.id())).findFirst().orElse(null);
    }

    private CompletableFuture<Attempt> request(PluginConfig.Cloudflare config, PluginConfig.Model model,
                                                JsonArray messages, Set<String> allowed, long budget, ApiTraffic traffic) {
        var uri = URI.create("https://api.cloudflare.com/client/v4/accounts/" + config.account() + "/ai/run");
        HttpRequest request = HttpRequest.newBuilder(uri)
            .timeout(Duration.ofNanos(budget))
            .header("Authorization", "Bearer " + config.token())
            .header("Content-Type", "application/json; charset=utf-8")
            .POST(HttpRequest.BodyPublishers.ofString(body(model, config.temperature(), messages)))
            .build();
        return client.sendAsync(request, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8))
            .orTimeout(budget, TimeUnit.NANOSECONDS)
            .handle((response, error) -> {
                if (error != null) {
                    Throwable cause = error instanceof CompletionException ? error.getCause() : error;
                    if (cause instanceof HttpTimeoutException || cause instanceof TimeoutException) {
                        return new Attempt(null, Failure.TIMEOUT);
                    }
                    return new Attempt(null, cause instanceof IOException ? Failure.NETWORK : Failure.UNAVAILABLE);
                }
                Failure failure = responseFailure(response.statusCode(), response.body());
                if (failure != null) {
                    traffic.observe(failure, Instant.now(), response.headers().firstValue("Retry-After").orElse(null));
                    return new Attempt(null, failure);
                }
                String id = acceptedId(response.body(), allowed);
                return new Attempt(id, id == null ? Failure.INVALID_REPLY : null);
            });
    }

    private static Failure responseFailure(int status, String body) {
        Set<Integer> codes = errorCodes(body);
        if (codes.contains(3036)) {
            return Failure.QUOTA;
        }
        if (status == 401 || codes.contains(3023)) {
            return Failure.AUTHORIZATION;
        }
        if (status == 408 || status == 504 || codes.contains(3008)) {
            return Failure.TIMEOUT;
        }
        if (status >= 500 || codes.stream().anyMatch(MODEL_ERRORS::contains)) {
            return Failure.MODEL_UNAVAILABLE;
        }
        if (status == 403) {
            return Failure.AUTHORIZATION;
        }
        if (status == 429) {
            return Failure.RATE_LIMIT;
        }
        return status >= 200 && status < 300 ? null : Failure.UNAVAILABLE;
    }

    private static Set<Integer> errorCodes(String body) {
        try {
            JsonObject response = object(JsonParser.parseString(body));
            if (response == null) {
                return Set.of();
            }
            Set<Integer> codes = new HashSet<>();
            JsonElement errors = response.get("errors");
            if (errors != null && errors.isJsonArray()) {
                errors.getAsJsonArray().forEach(error -> addErrorCode(codes, error));
            }
            addErrorCode(codes, response.get("error"));
            return codes;
        } catch (JsonParseException exception) {
            return Set.of();
        }
    }

    private static void addErrorCode(Set<Integer> codes, JsonElement error) {
        JsonObject entry = object(error);
        JsonElement code = entry == null ? null : entry.get("code");
        if (code != null && code.isJsonPrimitive()) {
            try {
                codes.add(Integer.parseInt(code.getAsString()));
            } catch (NumberFormatException ignored) {
                // Другие ответы API могут содержать текстовый код ошибки.
            }
        }
    }

    static JsonArray messages(String prompt, String question, List<Faq.Entry> candidates,
                              ConversationHistory.Dialogue dialogue, JsonObject playerContext) {
        JsonArray cards = new JsonArray();
        for (Faq.Entry candidate : candidates) {
            JsonObject card = new JsonObject();
            card.addProperty("id", candidate.id());
            card.addProperty("section", candidate.section());
            card.addProperty("question", candidate.question());
            JsonArray aliases = new JsonArray();
            candidate.aliases().forEach(aliases::add);
            card.add("aliases", aliases);
            card.addProperty("answer", candidate.answer());
            if (!candidate.world().isEmpty()) {
                card.addProperty("world", candidate.world());
            }
            cards.add(card);
        }
        JsonArray previous = new JsonArray();
        if (dialogue != null) {
            for (ConversationHistory.Turn turn : dialogue.turns()) {
                JsonObject item = new JsonObject();
                item.addProperty("question", turn.question());
                item.addProperty("reply_id", turn.id());
                previous.add(item);
            }
        }
        String system = PLACEHOLDERS.matcher(prompt).replaceAll(match -> Matcher.quoteReplacement(switch (match.group()) {
            case PluginConfig.FAQ_PLACEHOLDER -> cards.toString();
            case PluginConfig.CONVERSATION_PLACEHOLDER -> previous.toString();
            default -> playerContext.toString();
        }));
        JsonArray messages = new JsonArray();
        messages.add(message("system", system));
        messages.add(message("user", question));
        return messages;
    }

    static String body(PluginConfig.Model model, double temperature, JsonArray messages) {
        JsonObject input = new JsonObject();
        input.add("messages", messages);
        input.addProperty("temperature", temperature);
        if (model.usesThinkingSwitch()) {
            JsonObject options = new JsonObject();
            options.addProperty("enable_thinking", model.thinking());
            input.add("chat_template_kwargs", options);
            input.addProperty("max_completion_tokens", model.maxTokens());
        } else {
            JsonObject reasoning = new JsonObject();
            reasoning.addProperty("effort", model.reasoningEffort());
            input.add("reasoning", reasoning);
            input.addProperty("max_tokens", model.maxTokens());
        }
        JsonObject body = new JsonObject();
        body.addProperty("model", model.id());
        body.add("input", input);
        return body.toString();
    }

    private static JsonObject message(String role, String text) {
        JsonObject message = new JsonObject();
        message.addProperty("role", role);
        message.addProperty("content", text);
        return message;
    }

    static String acceptedId(String body, Set<String> candidates) {
        try {
            JsonObject response = object(JsonParser.parseString(body));
            if (response == null) {
                return null;
            }
            JsonElement success = response.get("success");
            if (success != null && (!success.isJsonPrimitive() || !success.getAsJsonPrimitive().isBoolean()
                || !success.getAsBoolean())) {
                return null;
            }
            JsonObject result = object(response.get("result"));
            if (result == null) {
                result = response;
            }
            JsonElement choices = result.get("choices");
            if (choices == null || !choices.isJsonArray() || choices.getAsJsonArray().size() != 1) {
                return null;
            }
            JsonObject choice = object(choices.getAsJsonArray().get(0));
            if (choice == null) {
                return null;
            }
            String finish = string(choice.get("finish_reason"));
            JsonObject message = object(choice.get("message"));
            String refusal = message == null ? null : string(message.get("refusal"));
            if ("content_filter".equals(finish) || refusal != null && !refusal.isBlank()) {
                return "REFUSED";
            }
            if (!"stop".equals(finish)) {
                return null;
            }
            String text = message == null ? null : string(message.get("content"));
            if (text == null) {
                return null;
            }
            String id = text.strip();
            return candidates.contains(id) || SPECIAL_REPLIES.containsKey(id) ? id : null;
        } catch (JsonParseException exception) {
            return null;
        }
    }

    private static JsonObject object(JsonElement value) {
        return value != null && value.isJsonObject() ? value.getAsJsonObject() : null;
    }

    private static String string(JsonElement value) {
        return value != null && value.isJsonPrimitive() && value.getAsJsonPrimitive().isString()
            ? value.getAsString() : null;
    }

    void close() {
        client.shutdownNow();
    }

    void resetBackups() {
        pausedBackups.clear();
    }

    record Selection(String id, boolean fallback, Failure failure, Failure primaryFailure, boolean apiUsed, boolean zai) {
        Selection(String id, boolean fallback, Failure failure, Failure primaryFailure, boolean apiUsed) {
            this(id, fallback, failure, primaryFailure, apiUsed, false);
        }
        boolean unavailable() {
            return failure != null && failure != Failure.INVALID_REPLY;
        }

        Failure diagnosticFailure() {
            return failure != null ? failure : primaryFailure;
        }
    }

    enum Failure {
        INVALID_REPLY("admin.test-failure-id"), TIMEOUT("admin.test-failure-timeout"),
        QUOTA("admin.test-failure-quota"), MODEL_UNAVAILABLE("admin.test-failure-unavailable"),
        UNAVAILABLE("admin.test-failure-unavailable"), NOT_CONFIGURED("admin.test-failure-config"),
        AUTHORIZATION("admin.test-failure-auth"), NETWORK("admin.test-failure-network"),
        RATE_LIMIT("admin.test-failure-rate"), LOCAL_LIMIT("admin.test-failure-local-limit"),
        ZAI_UNAVAILABLE("admin.test-failure-zai-unavailable"), ZAI_TIMEOUT("admin.test-failure-zai-timeout"),
        ZAI_AUTHORIZATION("admin.test-failure-zai-auth"), ZAI_NETWORK("admin.test-failure-zai-network"),
        ZAI_RATE_LIMIT("admin.test-failure-zai-rate");

        private final String messageKey;

        Failure(String messageKey) {
            this.messageKey = messageKey;
        }

        String messageKey() {
            return messageKey;
        }
    }

    private record Attempt(String id, Failure failure) {
        boolean canFallback() {
            return failure == Failure.INVALID_REPLY || failure == Failure.MODEL_UNAVAILABLE || failure == Failure.TIMEOUT
                || failure == Failure.NETWORK;
        }

        Selection selected(boolean fallback, Failure primaryFailure) {
            return new Selection(id, fallback, failure, primaryFailure, true);
        }
    }
}
