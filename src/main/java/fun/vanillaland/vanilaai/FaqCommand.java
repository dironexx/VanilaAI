package fun.vanillaland.vanilaai;

import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.function.IntFunction;
import java.util.stream.Stream;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.event.ClickEvent;
import org.bukkit.command.Command;
import org.bukkit.command.CommandSender;
import org.bukkit.command.TabExecutor;

final class FaqCommand implements TabExecutor {
    private static final List<String> ADMIN_COMMANDS = List.of("status", "ai", "check", "reload", "test", "unanswered", "attempts");
    private static final String FAQ_ROUTE = "/vanilaai faq";
    private static final DateTimeFormatter LOG_TIME = DateTimeFormatter.ofPattern("dd.MM HH:mm 'UTC'", Locale.ROOT)
        .withZone(ZoneOffset.UTC);
    private final VanilaAiPlugin plugin;

    FaqCommand(VanilaAiPlugin plugin) {
        this.plugin = plugin;
    }

    @Override
    public boolean onCommand(CommandSender sender, Command command, String label, String[] args) {
        return execute(sender, args);
    }

    boolean executeAdmin(CommandSender sender, String[] args) {
        if (!sender.hasPermission(VanilaAiPlugin.ADMIN_PERMISSION)) {
            plugin.notice(sender, "admin.no-permission");
            return true;
        }
        if (args.length == 0 || !ADMIN_COMMANDS.contains(args[0].toLowerCase(Locale.ROOT))) {
            adminHelp(sender);
            return true;
        }
        return execute(sender, args);
    }

    boolean execute(CommandSender sender, String[] args) {
        String action = args.length == 0 ? "page" : args[0].toLowerCase(Locale.ROOT);
        boolean admin = ADMIN_COMMANDS.contains(action);
        String permission = admin ? VanilaAiPlugin.ADMIN_PERMISSION : VanilaAiPlugin.USE_PERMISSION;
        if (!sender.hasPermission(permission)) {
            plugin.notice(sender, admin ? "admin.no-permission" : "chat.no-permission");
            return true;
        }

        PluginConfig config = plugin.settings();
        switch (action) {
            case "page" -> sections(sender, config, requestedPage(args, 1));
            case "help" -> faqHelp(sender, config);
            case "section" -> section(sender, config, args);
            case "show" -> show(sender, config, args);
            case "status" -> plugin.apiStatus(sender);
            case "ai" -> ai(sender, config.ai(), args);
            case "check" -> {
                if (args.length == 1 || (args.length == 2 && args[1].equalsIgnoreCase("cloudflare"))) {
                    plugin.checkCloudflare(sender);
                } else if (args.length == 2 && args[1].equalsIgnoreCase("zai")) {
                    plugin.checkZai(sender);
                } else {
                    plugin.notice(sender, "admin.check-usage");
                }
            }
            case "reload" -> plugin.reloadSettings(sender);
            case "test" -> plugin.ask(sender, String.join(" ", Arrays.copyOfRange(args, 1, args.length)), true);
            case "unanswered" -> unanswered(sender, config, requestedPage(args, 1));
            case "attempts" -> attempts(sender, config, requestedPage(args, 1));
            default -> faqHelp(sender, config);
        }
        return true;
    }

    @Override
    public List<String> onTabComplete(CommandSender sender, Command command, String alias, String[] args) {
        return sender.hasPermission(VanilaAiPlugin.ADMIN_PERMISSION) ? completeAdmin(sender, args) : completeFaq(sender, args);
    }

    List<String> completeAdmin(CommandSender sender, String[] args) {
        if (!sender.hasPermission(VanilaAiPlugin.ADMIN_PERMISSION)) {
            return List.of();
        }
        if (args.length == 2 && args[0].equalsIgnoreCase("check")) {
            return matching(List.of("cloudflare", "zai"), args[1]);
        }
        if (args.length >= 2 && args[0].equalsIgnoreCase("ai")) {
            if (args.length == 2) {
                return matching(List.of("status", "on", "off", "schedule"), args[1]);
            }
            if (args[1].equalsIgnoreCase("schedule")) {
                if (args.length == 3) {
                    return matching(List.of("on", "off", "clear"), args[2]);
                }
                if (args.length == 4 && args[2].equalsIgnoreCase("clear")) {
                    return matching(List.of("on", "off"), args[3]);
                }
            }
            return List.of();
        }
        if (args.length != 1) {
            return List.of();
        }
        String search = args[0].toLowerCase(Locale.ROOT);
        return Stream.concat(Stream.of("help"), ADMIN_COMMANDS.stream()).filter(option -> option.startsWith(search)).toList();
    }

    private static List<String> matching(List<String> options, String input) {
        String prefix = input.toLowerCase(Locale.ROOT);
        return options.stream().filter(option -> option.startsWith(prefix)).toList();
    }

    private void ai(CommandSender sender, AiSchedule schedule, String[] args) {
        String action = args.length < 2 ? "status" : args[1].toLowerCase(Locale.ROOT);
        Instant now = Instant.now();
        try {
            if (action.equals("status") && args.length <= 2) {
                plugin.aiStatus(sender);
            } else if (args.length == 2 && (action.equals("on") || action.equals("off"))) {
                plugin.updateAi(sender, schedule.withEnabled(action.equals("on"), now));
            } else if (action.equals("schedule") && args.length >= 3 && args.length <= 4) {
                aiSchedule(sender, schedule, args, now);
            } else {
                plugin.notice(sender, "admin.ai-usage");
            }
        } catch (IllegalArgumentException exception) {
            plugin.notice(sender, "admin.ai-invalid", "error", exception.getMessage());
        }
    }

    private void aiSchedule(CommandSender sender, AiSchedule schedule, String[] args, Instant now) {
        var on = schedule.enableAt();
        var off = schedule.disableAt();
        String change = args[2].toLowerCase(Locale.ROOT);
        String value = args.length == 4 ? args[3].toLowerCase(Locale.ROOT) : "";
        if (change.equals("clear") && (args.length == 3 || value.equals("on") || value.equals("off"))) {
            on = value.equals("off") ? on : null;
            off = value.equals("on") ? off : null;
        } else if (change.equals("on") && args.length == 4) {
            on = AiSchedule.parseTime(value);
        } else if (change.equals("off") && args.length == 4) {
            off = AiSchedule.parseTime(value);
        } else {
            plugin.notice(sender, "admin.ai-usage");
            return;
        }
        plugin.updateAi(sender, schedule.withTimes(on, off, now));
    }

    List<String> completeFaq(CommandSender sender, String[] args) {
        return args.length == 1 && sender.hasPermission(VanilaAiPlugin.USE_PERMISSION)
            && "help".startsWith(args[0].toLowerCase(Locale.ROOT)) ? List.of("help") : List.of();
    }

    private void adminHelp(CommandSender sender) {
        PluginConfig config = plugin.settings();
        var style = config.style();
        sender.sendMessage(style.heading(config.message("help.admin-title")));
        for (String action : ADMIN_COMMANDS) {
            sender.sendMessage(style.helpLine(config.message("help.admin-" + action)));
        }
    }

    private static void faqHelp(CommandSender sender, PluginConfig config) {
        var style = config.style();
        sender.sendMessage(style.heading(config.message("help.faq-title")));
        sender.sendMessage(style.text(config.message("help.faq-menu")));
        sender.sendMessage(style.text(config.message("help.faq-local")));
        sender.sendMessage(style.helpLine(config.message("help.faq-cloud")));
    }

    private void sections(CommandSender sender, PluginConfig config, int number) {
        Map<String, String> sections = new LinkedHashMap<>();
        for (Faq.Entry entry : config.faq().active(VanilaAiPlugin.world(sender), Instant.now())) {
            sections.putIfAbsent(entry.section(), entry.id());
        }
        var style = config.style();
        sender.sendMessage(style.heading(config.message("menu.sections")));
        if (sections.isEmpty()) {
            sender.sendMessage(style.text(config.message("menu.empty")));
            return;
        }
        var page = Page.of(List.copyOf(sections.entrySet()), number, config.pageSize());
        for (var item : page.items()) {
            sender.sendMessage(style.text("  ").append(style.link(item.getKey(),
                ClickEvent.runCommand(FAQ_ROUTE + " section " + item.getValue()), config.message("menu.open-section-hover"))));
        }
        navigation(sender, config, page, next -> FAQ_ROUTE + " page " + next);
    }

    private void section(CommandSender sender, PluginConfig config, String[] args) {
        String name = args.length < 2 ? null : config.faq().sectionOf(args[1]);
        if (name == null) {
            plugin.notice(sender, "menu.not-found");
            return;
        }
        var entries = config.faq().active(VanilaAiPlugin.world(sender), Instant.now()).stream()
            .filter(entry -> entry.section().equals(name)).toList();
        var style = config.style();
        sender.sendMessage(style.heading(name));
        if (entries.isEmpty()) {
            sender.sendMessage(style.text(config.message("menu.empty")));
            sender.sendMessage(backLink(config));
            return;
        }
        var page = Page.of(entries, requestedPage(args, 2), config.pageSize());
        for (Faq.Entry entry : page.items()) {
            sender.sendMessage(style.text("  ").append(style.link(entry.question(),
                ClickEvent.runCommand(FAQ_ROUTE + " show " + entry.id()), config.message("menu.show-answer-hover"))));
        }
        navigation(sender, config, page, next -> FAQ_ROUTE + " section " + args[1] + " " + next);
        sender.sendMessage(backLink(config));
    }

    private void show(CommandSender sender, PluginConfig config, String[] args) {
        Faq.Entry entry = args.length < 2 ? null : config.faq().find(args[1], VanilaAiPlugin.world(sender), Instant.now());
        if (entry == null) {
            plugin.notice(sender, "menu.not-found");
            return;
        }
        var style = config.style();
        sender.sendMessage(style.heading(entry.question()));
        sender.sendMessage(style.answer(entry.answer(), config.message("menu.open-link-hover")));
    }

    private void unanswered(CommandSender sender, PluginConfig config, int number) {
        var style = config.style();
        sender.sendMessage(style.heading(config.message("admin.unanswered-title")));
        var questions = plugin.unanswered();
        if (questions.isEmpty()) {
            sender.sendMessage(style.text(config.message("admin.unanswered-empty")));
            return;
        }
        var page = Page.of(questions, number, config.pageSize());
        for (var entry : page.items()) {
            sender.sendMessage(style.text(entry.question()));
            sender.sendMessage(style.text(config.message("admin.unanswered-info",
                "count", Long.toString(entry.count()),
                "world", entry.world().isEmpty() ? config.message("admin.global-world") : entry.world(),
                "time", LOG_TIME.format(entry.lastSeen()))));
        }
        navigation(sender, config, page, next -> "/vanilaai admin unanswered " + next);
    }

    private void attempts(CommandSender sender, PluginConfig config, int number) {
        var style = config.style();
        sender.sendMessage(style.heading(config.message("admin.attempts-title")));
        if (!config.audit().enabled()) {
            sender.sendMessage(style.text(config.message("admin.attempts-disabled")));
            return;
        }
        var entries = plugin.attempts();
        if (entries.isEmpty()) {
            sender.sendMessage(style.text(config.message("admin.attempts-empty")));
            return;
        }
        var page = Page.of(entries, number, config.pageSize());
        for (var entry : page.items()) {
            sender.sendMessage(style.text(config.message("admin.attempt-info", "player", entry.player(),
                "time", LOG_TIME.format(entry.time()), "reason", config.message(entry.reason().messageKey()))));
            sender.sendMessage(style.text("  " + entry.question()));
        }
        navigation(sender, config, page, next -> "/vanilaai admin attempts " + next);
    }

    private static Component backLink(PluginConfig config) {
        return config.style().link(config.message("menu.back"), ClickEvent.runCommand(FAQ_ROUTE),
            config.message("menu.open-faq-hover"));
    }

    private static void navigation(CommandSender sender, PluginConfig config, Page<?> page, IntFunction<String> command) {
        if (page.total() < 2) {
            return;
        }
        var style = config.style();
        Component line = style.text(config.message("menu.page",
            "page", Integer.toString(page.number()), "total", Integer.toString(page.total())));
        if (page.number() > 1) {
            String label = config.message("menu.previous");
            line = line.append(style.text("  ")).append(style.link(label,
                ClickEvent.runCommand(command.apply(page.number() - 1)), label));
        }
        if (page.number() < page.total()) {
            String label = config.message("menu.next");
            line = line.append(style.text("  ")).append(style.link(label,
                ClickEvent.runCommand(command.apply(page.number() + 1)), label));
        }
        sender.sendMessage(line);
    }

    private static int requestedPage(String[] args, int index) {
        try {
            return args.length > index ? Integer.parseInt(args[index]) : 1;
        } catch (NumberFormatException exception) {
            return 1;
        }
    }

    private record Page<T>(List<T> items, int number, int total) {
        static <T> Page<T> of(List<T> entries, int requested, int size) {
            int total = Math.max(1, (entries.size() + size - 1) / size);
            int number = Math.clamp(requested, 1, total);
            int first = (number - 1) * size;
            return new Page<>(entries.subList(first, Math.min(first + size, entries.size())), number, total);
        }
    }
}
