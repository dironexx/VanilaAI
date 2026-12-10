package fun.vanillaland.vanilaai;

import java.time.DateTimeException;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayDeque;

final class CloudflareTraffic {
    private final ArrayDeque<Instant> attempts = new ArrayDeque<>();
    private Instant quotaUntil = Instant.EPOCH;
    private Instant rateLimitUntil = Instant.EPOCH;
    private int active;

    synchronized CloudflareClient.Failure begin(PluginConfig.Limits limits, Instant now) {
        if (active >= limits.maxInFlight()) {
            return CloudflareClient.Failure.LOCAL_LIMIT;
        }
        CloudflareClient.Failure failure = reserveAttempt(limits, now);
        if (failure == null) {
            active++;
        }
        return failure;
    }

    synchronized CloudflareClient.Failure reserveAttempt(PluginConfig.Limits limits, Instant now) {
        if (now.isBefore(quotaUntil)) {
            return CloudflareClient.Failure.QUOTA;
        }
        if (now.isBefore(rateLimitUntil)) {
            return CloudflareClient.Failure.RATE_LIMIT;
        }
        Instant windowStart = now.minusSeconds(60);
        while (!attempts.isEmpty() && !attempts.getFirst().isAfter(windowStart)) {
            attempts.removeFirst();
        }
        if (attempts.size() >= limits.requestsPerMinute()) {
            return CloudflareClient.Failure.LOCAL_LIMIT;
        }
        attempts.addLast(now);
        return null;
    }

    synchronized void finish() {
        active--;
    }

    synchronized void observe(CloudflareClient.Failure failure, Instant now, String retryAfter) {
        if (failure == CloudflareClient.Failure.QUOTA) {
            quotaUntil = now.atOffset(ZoneOffset.UTC).toLocalDate().plusDays(1).atStartOfDay().toInstant(ZoneOffset.UTC);
        } else if (failure == CloudflareClient.Failure.RATE_LIMIT) {
            Instant until = retryAt(now, retryAfter);
            if (until.isAfter(rateLimitUntil)) {
                rateLimitUntil = until;
            }
        }
    }

    private static Instant retryAt(Instant now, String value) {
        if (value == null || value.isBlank()) {
            return now.plusSeconds(30);
        }
        try {
            if (value.strip().matches("[0-9]+")) {
                return now.plusSeconds(Math.max(1, Long.parseLong(value.strip())));
            }
            Instant date = ZonedDateTime.parse(value.strip(), DateTimeFormatter.RFC_1123_DATE_TIME).toInstant();
            return date.isAfter(now) ? date : now.plusSeconds(30);
        } catch (DateTimeException | ArithmeticException | NumberFormatException exception) {
            return now.plusSeconds(30);
        }
    }
}
