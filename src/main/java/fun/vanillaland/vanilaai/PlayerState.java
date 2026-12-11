package fun.vanillaland.vanilaai;

import com.google.gson.JsonObject;
import java.math.BigDecimal;
import java.util.Locale;
import java.util.regex.Pattern;
import org.bukkit.Location;
import org.bukkit.attribute.Attribute;
import org.bukkit.entity.Player;

final class PlayerState {
    private static final Pattern POSITION_SUBJECT = Pattern.compile("(?:^| )(?:тут|здесь|рядом|координат\\p{L}*|положение)(?: |$)");
    private static final Pattern HEALTH_SUBJECT = Pattern.compile("(?:^| )(?:здоровь\\p{L}*|хп|hp|серд(?:ца|ец))(?: |$)");
    private static final Pattern SELF = Pattern.compile("(?:^| )(?:у меня|мое|мои|мне|я)(?: |$)");

    private PlayerState() {
    }

    static Detail requested(String question) {
        return switch (question) {
            case "сколько у меня хп", "сколько у меня hp", "сколько у меня здоровья", "сколько у меня сердец",
                 "мое здоровье", "какое у меня здоровье", "сколько сейчас у меня хп", "сколько у меня сейчас сердец" -> Detail.HEALTH;
            case "где я", "мои координаты", "какие у меня координаты", "где я нахожусь", "где я сейчас",
                 "покажи мои координаты" -> Detail.POSITION;
            case "в каком я мире", "в каком мире я", "в каком мире я нахожусь", "какой у меня мир", "в каком мире я сейчас" -> Detail.WORLD;
            default -> null;
        };
    }

    static JsonObject context(Player player, String question) {
        JsonObject result = new JsonObject();
        var world = player.getWorld();
        result.addProperty("world", world.getName());
        result.addProperty("dimension", world.getEnvironment().name().toLowerCase(Locale.ROOT));
        if (POSITION_SUBJECT.matcher(question).find()) {
            Location location = player.getLocation();
            JsonObject position = new JsonObject();
            position.addProperty("x", location.getBlockX());
            position.addProperty("y", location.getBlockY());
            position.addProperty("z", location.getBlockZ());
            result.add("position", position);
        }
        if (HEALTH_SUBJECT.matcher(question).find() && SELF.matcher(question).find()) {
            JsonObject health = new JsonObject();
            health.addProperty("hp", player.getHealth());
            var maximum = player.getAttribute(Attribute.MAX_HEALTH);
            if (maximum != null) {
                health.addProperty("max_hp", maximum.getValue());
            }
            result.add("health", health);
        }
        return result;
    }

    static String answer(PluginConfig config, Player player, Detail detail) {
        if (player == null) {
            return config.message("answers.player-unavailable");
        }
        return switch (detail) {
            case WORLD -> config.message("answers.player-world", "world", player.getWorld().getName());
            case POSITION -> {
                Location location = player.getLocation();
                yield config.message("answers.player-position", "x", Integer.toString(location.getBlockX()),
                    "y", Integer.toString(location.getBlockY()), "z", Integer.toString(location.getBlockZ()),
                    "world", location.getWorld().getName());
            }
            case HEALTH -> {
                double health = player.getHealth();
                var maximum = player.getAttribute(Attribute.MAX_HEALTH);
                double max = maximum == null ? 0 : maximum.getValue();
                yield config.message("answers.player-health", "hp", decimal(health),
                    "max", maximum == null ? "—" : decimal(max), "hearts", decimal(health / 2),
                    "max-hearts", maximum == null ? "—" : decimal(max / 2));
            }
        };
    }

    private static String decimal(double number) {
        return BigDecimal.valueOf(number).stripTrailingZeros().toPlainString();
    }

    enum Detail { HEALTH, POSITION, WORLD }
}
