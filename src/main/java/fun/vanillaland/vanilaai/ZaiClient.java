package fun.vanillaland.vanilaai;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.HttpTimeoutException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.stream.Collectors;

import static fun.vanillaland.vanilaai.CloudflareClient.Failure;
import static fun.vanillaland.vanilaai.CloudflareClient.Selection;

final class ZaiClient {
    private static final URI API = URI.create("https://api.z.ai/api/paas/v4/chat/completions");
    private final HttpClient client;
    private final ApiTraffic traffic = new ApiTraffic();

    ZaiClient() {
        this(HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(8)).build());
    }

    ZaiClient(HttpClient client) {
        this.client = client;
    }

    CompletableFuture<Selection> choose(PluginConfig.Zai config, String prompt, String question,
                                        List<Faq.Entry> candidates, ConversationHistory.Dialogue dialogue,
                                        JsonObject playerContext, long budget) {
        long start = System.nanoTime();
        Failure blocked = traffic.begin(config.limits(), Instant.now());
        if (blocked != null) {
            return CompletableFuture.completedFuture(result(null, blocked == Failure.RATE_LIMIT ? Failure.ZAI_RATE_LIMIT : blocked, false));
        }
        try {
            JsonArray messages = CloudflareClient.messages(prompt, question, candidates, dialogue, playerContext);
            Set<String> allowed = candidates.stream().map(Faq.Entry::id).collect(Collectors.toUnmodifiableSet());
            String payload = body(config, messages);
            long remaining = budget - (System.nanoTime() - start);
            if (remaining <= 0) {
                traffic.finish();
                return CompletableFuture.completedFuture(result(null, Failure.ZAI_TIMEOUT, false));
            }
            HttpRequest request = HttpRequest.newBuilder(API)
                .timeout(Duration.ofNanos(remaining))
                .header("Authorization", "Bearer " + config.token())
                .header("Content-Type", "application/json; charset=utf-8")
                .POST(HttpRequest.BodyPublishers.ofString(payload))
                .build();
            return client.sendAsync(request, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8))
                .orTimeout(remaining, TimeUnit.NANOSECONDS)
                .handle((response, error) -> error == null ? read(response, allowed) : result(null, transportFailure(error), true))
                .whenComplete((selection, error) -> traffic.finish());
        } catch (RuntimeException | Error error) {
            traffic.finish();
            throw error;
        }
    }

    private Selection read(HttpResponse<String> response, Set<String> allowed) {
        int status = response.statusCode();
        if (status >= 200 && status < 300) {
            String id = CloudflareClient.acceptedId(response.body(), allowed);
            return result(id, id == null ? Failure.INVALID_REPLY : null, true);
        }
        if (status == 429) {
            traffic.observe(Failure.RATE_LIMIT, Instant.now(), response.headers().firstValue("Retry-After").orElse(null));
            return result(null, Failure.ZAI_RATE_LIMIT, true);
        }
        Failure failure = switch (status) {
            case 401, 403 -> Failure.ZAI_AUTHORIZATION;
            case 408, 504 -> Failure.ZAI_TIMEOUT;
            default -> Failure.ZAI_UNAVAILABLE;
        };
        return result(null, failure, true);
    }

    private static Failure transportFailure(Throwable error) {
        Throwable cause = error instanceof CompletionException ? error.getCause() : error;
        if (cause instanceof HttpTimeoutException || cause instanceof TimeoutException) {
            return Failure.ZAI_TIMEOUT;
        }
        return cause instanceof IOException ? Failure.ZAI_NETWORK : Failure.ZAI_UNAVAILABLE;
    }

    static String body(PluginConfig.Zai config, JsonArray messages) {
        JsonObject thinking = new JsonObject();
        thinking.addProperty("type", "disabled");
        JsonObject request = new JsonObject();
        request.addProperty("model", config.model());
        request.add("messages", messages);
        request.add("thinking", thinking);
        request.addProperty("temperature", 0.1);
        request.addProperty("max_tokens", config.maxTokens());
        request.addProperty("stream", false);
        return request.toString();
    }

    private static Selection result(String id, Failure failure, boolean apiUsed) {
        return new Selection(id, false, failure, null, apiUsed, true);
    }

    void close() {
        client.shutdownNow();
    }
}
