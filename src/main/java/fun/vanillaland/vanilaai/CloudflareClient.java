package fun.vanillaland.vanilaai;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParseException;
import com.google.gson.JsonParser;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

final class CloudflareClient {
    static final Map<String, String> SPECIAL_REPLIES = Map.of(
        "INTERNAL", "answers.internal",
        "NO_FILE_ACCESS", "answers.no-file-access",
        "OFF_TOPIC", "answers.off-topic",
        "ABOUT_BOT", "answers.about-bot",
        "CLARIFY", "answers.clarify",
        "CLARIFY_CONTEXT", "answers.clarify-context",
        "ONE_QUESTION", "answers.one-question",
        "UNKNOWN_MOD", "answers.unknown-mod",
        "NO_INFO", "answers.no-info"
    );
    private static final Pattern PLACEHOLDERS = Pattern.compile(
        Pattern.quote(PluginConfig.FAQ_PLACEHOLDER) + "|" + Pattern.quote(PluginConfig.CONVERSATION_PLACEHOLDER));
    private final HttpClient client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(8)).build();

    CompletableFuture<String> choose(PluginConfig.Cloudflare config, String prompt, String question,
                                     List<Faq.Entry> candidates, ConversationHistory.Dialogue dialogue) {
        var uri = URI.create("https://api.cloudflare.com/client/v4/accounts/" + config.account() + "/ai/run");
        HttpRequest request = HttpRequest.newBuilder(uri)
            .timeout(Duration.ofSeconds(config.timeoutSeconds()))
            .header("Authorization", "Bearer " + config.token())
            .header("Content-Type", "application/json; charset=utf-8")
            .POST(HttpRequest.BodyPublishers.ofString(body(config, prompt, question, candidates, dialogue)))
            .build();
        Set<String> allowed = candidates.stream().map(Faq.Entry::id).collect(Collectors.toUnmodifiableSet());
        return client.sendAsync(request, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8))
            .thenApply(response -> {
                if (response.statusCode() < 200 || response.statusCode() >= 300) {
                    throw new IllegalStateException("Cloudflare HTTP " + response.statusCode());
                }
                return acceptedId(response.body(), allowed);
            });
    }

    static String body(PluginConfig.Cloudflare config, String prompt, String question, List<Faq.Entry> candidates,
                       ConversationHistory.Dialogue dialogue) {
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
        String system = PLACEHOLDERS.matcher(prompt).replaceAll(match -> Matcher.quoteReplacement(
            match.group().equals(PluginConfig.FAQ_PLACEHOLDER) ? cards.toString() : previous.toString()));
        JsonArray messages = new JsonArray();
        messages.add(message("system", system));
        messages.add(message("user", question));
        JsonObject reasoning = new JsonObject();
        reasoning.addProperty("effort", config.reasoningEffort());
        JsonObject input = new JsonObject();
        input.add("messages", messages);
        input.add("reasoning", reasoning);
        input.addProperty("temperature", config.temperature());
        input.addProperty("max_tokens", config.maxTokens());
        JsonObject body = new JsonObject();
        body.addProperty("model", config.model());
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
            if (choice == null || !"stop".equals(string(choice.get("finish_reason")))) {
                return null;
            }
            JsonObject message = object(choice.get("message"));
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
}
