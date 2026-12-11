package fun.vanillaland.vanilaai;

import java.time.Instant;
import java.time.LocalTime;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.util.regex.Pattern;

record AiSchedule(boolean enabled, LocalTime enableAt, LocalTime disableAt, Instant changedAt) {
    static final ZoneId MOSCOW = ZoneId.of("Europe/Moscow");
    private static final Pattern TIME = Pattern.compile("(0?[0-9]|1[0-9]|2[0-3]):([0-5][0-9])");

    AiSchedule {
        if (enableAt != null && enableAt.equals(disableAt)) {
            throw new IllegalArgumentException("Время включения и выключения ИИ должно различаться.");
        }
    }

    static LocalTime parseTime(String value) {
        var match = TIME.matcher(value);
        if (!match.matches()) {
            throw new IllegalArgumentException("Укажи время по Москве в формате ЧЧ:ММ, например 09:30.");
        }
        return LocalTime.of(Integer.parseInt(match.group(1)), Integer.parseInt(match.group(2)));
    }

    boolean enabledAt(Instant time) {
        Instant on = latestAfterChange(enableAt, time);
        Instant off = latestAfterChange(disableAt, time);
        if (on == null && off == null) {
            return enabled;
        }
        return on != null && (off == null || on.isAfter(off));
    }

    boolean permits(Instant requestedAt, Instant now) {
        Instant off = latestAfterChange(disableAt, now);
        return enabledAt(now) && (off == null || off.isBefore(requestedAt));
    }

    AiSchedule withEnabled(boolean value, Instant now) {
        return new AiSchedule(value, enableAt, disableAt, now);
    }

    AiSchedule withTimes(LocalTime on, LocalTime off, Instant now) {
        return new AiSchedule(enabledAt(now), on, off, now);
    }

    Instant nextEvent(Instant time) {
        Instant on = occurrence(enableAt, time, true);
        Instant off = occurrence(disableAt, time, true);
        return on == null || off != null && off.isBefore(on) ? off : on;
    }

    private Instant latestAfterChange(LocalTime slot, Instant time) {
        Instant event = occurrence(slot, time, false);
        return event == null || changedAt != null && !event.isAfter(changedAt) ? null : event;
    }

    private static Instant occurrence(LocalTime slot, Instant time, boolean next) {
        if (slot == null) {
            return null;
        }
        ZonedDateTime now = time.atZone(MOSCOW);
        ZonedDateTime today = now.toLocalDate().atTime(slot).atZone(MOSCOW);
        if (next) {
            return (today.isAfter(now) ? today : today.plusDays(1)).toInstant();
        }
        return (today.isAfter(now) ? today.minusDays(1) : today).toInstant();
    }
}
