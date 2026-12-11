package fun.vanillaland.vanilaai;

import java.util.regex.Pattern;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.TextComponent;
import net.kyori.adventure.text.event.ClickEvent;
import net.kyori.adventure.text.event.HoverEvent;
import net.kyori.adventure.text.format.TextColor;
import net.kyori.adventure.text.format.TextDecoration;

record ChatStyle(String title, TextColor start, TextColor end) {
    static final int MESSAGE_LIMIT = 256;
    private static final String OVERSIZE = "Ответ не помещается в одно сообщение чата.";
    private static final Pattern WEB_LINK = Pattern.compile("https://[^\\s]+[^\\s.,!?;:)]");
    private static final TextColor BODY = TextColor.color(0xDED6CF);

    Component text(String text) {
        return Component.text(text, BODY);
    }

    private Component gradient(String text) {
        int[] codePoints = text.codePoints().toArray();
        TextComponent.Builder builder = Component.text();
        for (int index = 0; index < codePoints.length; index++) {
            float fraction = (float) index / Math.max(1, codePoints.length - 1);
            builder.append(Component.text(new String(Character.toChars(codePoints[index])),
                TextColor.lerp(fraction, start, end)));
        }
        return builder.build();
    }

    Component heading(String label) {
        return gradient(label).decorate(TextDecoration.BOLD);
    }

    Component notice(String message) {
        String body = bounded(message, 0);
        return prefix(body.length()).append(text(body));
    }

    Component helpLine(String line) {
        int separator = line.indexOf(" — ");
        if (separator < 0) {
            return text(line);
        }
        return gradient(line.substring(0, separator)).append(text("  ·  " + line.substring(separator + 3)));
    }

    Component reply(String message, String linkHover, String label) {
        String body = bounded(message, label.length());
        return prefix(label.length() + body.length()).append(text(label)).append(answer(body, linkHover));
    }

    private Component prefix(int bodyLength) {
        // Префикс можно опустить, если иначе готовый ответ не поместится целиком.
        return title.length() + 2 + bodyLength <= MESSAGE_LIMIT ? gradient(title + ": ") : Component.empty();
    }

    private static String bounded(String message, int labelLength) {
        return message.length() + labelLength <= MESSAGE_LIMIT ? message : OVERSIZE;
    }

    Component link(String label, ClickEvent click, String hover) {
        return gradient(label).clickEvent(click).hoverEvent(HoverEvent.showText(text(hover)));
    }

    Component answer(String value, String linkHover) {
        value = bounded(value, 0);
        var matches = WEB_LINK.matcher(value);
        TextComponent.Builder builder = Component.text();
        int offset = 0;
        while (matches.find()) {
            builder.append(text(value.substring(offset, matches.start())));
            String url = matches.group();
            builder.append(gradient(url).decorate(TextDecoration.UNDERLINED)
                .clickEvent(ClickEvent.openUrl(url)).hoverEvent(HoverEvent.showText(text(linkHover))));
            offset = matches.end();
        }
        return builder.append(text(value.substring(offset))).build();
    }
}
