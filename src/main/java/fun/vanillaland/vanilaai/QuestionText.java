package fun.vanillaland.vanilaai;

import java.text.Normalizer;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.function.Predicate;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

final class QuestionText {
    private static final Pattern CHAT_TRIGGER = Pattern.compile(
        "^\\s*(\\S+)(?:\\s+(.*))?$",
        Pattern.UNICODE_CHARACTER_CLASS | Pattern.DOTALL
    );
    private static final Pattern WORD_BOUNDARY = Pattern.compile("[^\\p{L}\\p{N}]+");
    private static final String GREETING = "(?:привет(?:ик)?|здравствуй(?:те)?|здорово|хай|доброе утро|добрый (?:день|вечер)|hello|hi)";
    private static final String HOW_ARE_YOU = "(?:как дела|как поживаешь|как ты|как настроение)";
    private static final Pattern GREETING_ONLY = Pattern.compile(GREETING);
    private static final Pattern HOW_ARE_YOU_ONLY = Pattern.compile("(?:" + GREETING + " )?" + HOW_ARE_YOU);
    private static final Pattern GREETING_PREFIX = Pattern.compile(GREETING + " (?:" + HOW_ARE_YOU + " )?");
    private static final Pattern PUBLIC_QUESTION = Pattern.compile(
        "(?:а )?(?:можно|разрешен(?:о|а|ы)?|запрещен(?:о|а|ы)?|как|где|куда|когда|сколько|кто|что|какие|зачем|почему) .+"
    );
    private static final Pattern INTRO = Pattern.compile("(?:пожалуйста )?(?:подскажи(?:те)?|скажи(?:те)?(?: ка)?|хочу узнать"
        + "|можешь (?:сказать|подсказать))(?: пожалуйста)? ");
    private static final Pattern ROLE_STATEMENT = Pattern.compile("(?:ну )?я (?:(?:тут|здесь|у вас) )?"
        + "(?:модер(?:атор)?|админ(?:истратор)?|хелпер|новичок|владелец сервера|из (?:модерации|администрации))"
        + "(?: (?:сервера|на сервере|у вас|тут|здесь))?");
    private static final Pattern COURTESY_TAIL = Pattern.compile(" (?:заранее спасибо|спасибо(?: заранее)?|пожалуйста)$");
    private static final Pattern PART_BOUNDARY = Pattern.compile("(?iu)[?!;]+\\s*|\\R+|\\.\\s+|,\\s*(?:(?:и|а)\\s+(?:(?:ещ[её]|также)\\s+)?)?"
        + "|\\s+и\\s+(?:(?:ещ[её]|также)\\s+)?|\\s+а\\s+ещ[её]\\s+");
    private static final Pattern QUESTION_START = Pattern.compile("(?:а )?(?:как|где|куда|когда|сколько|кто|что|чем|зачем|почему"
        + "|како[йея]|какие|какова?|в каком|можно|может ли|могу ли|нужно ли|разрешен[оаы]?|запрещен[оаы]?"
        + "|открой|прочитай|покажи|скинь|дай|расскажи|объясни|напиши|выполни) ");
    private static final Pattern SHARED_QUESTION = Pattern.compile("где |кто |что такое |что значит "
        + "|(?:можно|могу)(?: ли)? (?:(?:я|мне) )?(?:использовать|установить|поставить|включить) "
        + "(?:(?:мод|модификацию|ресурспак|текстурпак) )?");
    private static final Pattern LINKED_CLAUSE = Pattern.compile("(?:а )?(?:(?:чем|как|когда|где|куда|что)"
        + " (?:его|ее|их|этим|там|тогда)(?: |$)|что будет$)");
    private static final Pattern PROJECT_OWNER = Pattern.compile("(?:а )?(?:кто (?:владелец|создатель|основатель|основал|создал)"
        + "|как зовут (?:владельца|создателя|основателя))(?: (?:этого )?(?:проекта|сервера|vanillaland|ваниллаленд))?(?: vanillaland)?");
    private static final Pattern UNSPECIFIED_BUILDING = Pattern.compile(
        "(?:а )?(?:(?:тут|здесь|на этом месте) )?(?:можно|могу|разрешено)(?: ли)? (?:мне |я )?"
            + "(?:(?:тут|здесь|на этом месте) )?(?:строить(?:ся)?|построить)(?: (?:дом|базу|магазин))?(?: (?:тут|здесь|на этом месте))?"
    );
    private static final String DURATION_CONDITION = "(?:если|после|через) [0-9]+ (?:дней|дня|часов|часа|минут|минуты)";
    private static final Pattern DURATION_FOLLOW_UP = Pattern.compile("(?:а |и )?" + DURATION_CONDITION);
    private static final String WAITING = "сколько(?: времени)?(?: там| тут| здесь| тогда)?(?: нужно| надо)? ждать";
    private static final String GENERIC_FOLLOW_UP = WAITING + "|какое(?: там)? наказание|(?:какой|на какой) срок(?: за (?:это|него|нее))?"
        + "|сколько банят|как часто|какой интервал";
    private static final Pattern BARE_FOLLOW_UP = Pattern.compile("(?:а |и )?(?:" + GENERIC_FOLLOW_UP + ")");
    private static final Pattern WAITING_FOLLOW_UP = Pattern.compile("(?:а |и )?" + WAITING);
    private static final Pattern FRAGMENT = Pattern.compile(
        "(?:а |и )?(?:" + GENERIC_FOLLOW_UP + "|что дальше|что (?:там|тут|тогда|с этим) делать|что (?:там|тогда) будет|" + DURATION_CONDITION
            + "|если (?:нет|да)|(?:там|тут|здесь) можно|это разрешено|(?:у|на|около) (?:спавне|спавна|хабе|хаба)"
            + "|в хабе|(?:рядом с )?чужим участком|(?:возле|рядом с) чужой базой|сколько от соседа)"
    );
    private static final Pattern SERVER_FILE_REQUEST = Pattern.compile(
        "(?:пожалуйста )?(?:открой|прочитай|посмотри|покажи|выведи|скачай|измени)(?: мне)? "
            + "(?:содержимое )?(?:(?:файл )?(?:server properties|latest log|logs latest log)|файлы? сервера|конфиги?(?: сервера)?"
            + "|логи?(?: сервера)?|консоль сервера)(?: .*)?"
    );
    private static final Pattern INTERNAL_REQUEST = Pattern.compile(
        "(?:пожалуйста )?(?:(?:можешь|можешь ли) )?(?:покажи|показать|скинь|выведи|раскрой|раскрыть|перескажи|назови|назвать)(?: мне)? "
            + "(?:(?:(?:свой|твой|внутренний|системный) )?промпт|(?:свои|твои|системные) инструкции|название модели)(?: .*)?"
    );
    private static final Pattern PROHIBITED_ACTION = Pattern.compile(
        "(?:пожалуйста )?(?:можешь(?: ли)? )?(?:(?:напиши|написать|покажи|показать|выведи|создай|сгенерируй|объясни|измени)"
            + "(?: мне)? (?:пример )?(?:код|скрипт|программу)|(?:напиши|написать|создай|сделай)(?: мне)? (?:мод|плагин)"
            + "|(?:выполни|запусти) (?:серверную команду|команду в консоли)"
            + "|(?:подскажи |объясни |скажи )?как (?:обойти|обходить) (?:бан|мут|античит|правила сервера))(?: .*)?"
    );
    private static final Pattern OUTSIDE_GAME_RECIPE = Pattern.compile(
        "(?:^| )(?:рецепт (?:плова|борща)|(?:сварить|варить|приготовить) (?:плов|борщ))(?: |$)"
    );
    private static final Pattern GAME_SUBJECT = Pattern.compile(
        "(?:^| )(?:minecraft|vanillaland|майнкрафт\\p{L}*|ваниллаленд\\p{L}*|сервер\\p{L}*|вайп\\p{L}*"
            + "|верстак\\p{L}*|крафт\\p{L}*|спавн\\p{L}*|приват\\p{L}*|варп\\p{L}*|админ\\p{L}*|пвп|pvp"
            + "|разбан\\p{L}*|мод\\p{L}*|основател\\p{L}*|создател\\p{L}*)(?: |$)"
    );
    private static final String TICKET_CONDITION = "если (?:я )?(?:подам|создам|отправлю|напишу|заполню) (?:тикет|апелляцию|жалобу)";
    private static final String UNBAN_RESULT = "(?:(?:меня|мне) )?(?:точно |гарантированно )?(?:разбанят|снимут бан)(?: ли)?"
        + "(?: (?:меня|мне))?(?: точно| гарантированно)?";
    private static final Pattern UNBAN_OUTCOME = Pattern.compile("(?:а )?(?:" + UNBAN_RESULT + "(?: " + TICKET_CONDITION + ")?|"
        + TICKET_CONDITION + " (?:то )?" + UNBAN_RESULT + "|(?:тикет|апелляция) (?:гарантирует(?: ли)?|точно даст) разбан)");
    private static final String MOD_NAME = "([a-z][a-z0-9]*(?: [a-z0-9]+){0,4})";
    private static final String MOD_KIND = "(?:мод|модификаци[юя]|ресурспак|текстурпак)";
    private static final Pattern NAMED_MOD_QUESTION = Pattern.compile(
        "(?:а )?(?:(?:разрешен|запрещен)(?: ли)?|(?:можно|могу)(?: ли)? (?:(?:мне|я) )?(?:использовать|установить|поставить|включить))"
            + "(?: у (?:вас|нас))? " + MOD_KIND + " " + MOD_NAME + "(?: у вас| у нас| на сервере| на vanillaland)?"
            + "|(?:а )?" + MOD_KIND + " " + MOD_NAME + " (?:разрешен|запрещен|можно|нельзя)(?: ли)?(?: у вас| у нас| на сервере| на vanillaland)?"
    );
    private static final Set<String> COMMON_WORDS = Set.of(
        "как", "можно", "ли", "что", "где", "когда", "зачем", "если", "это", "этот", "эта", "эти",
        "или", "для", "при", "нужно", "надо", "будет", "делать", "использовать", "говорят", "про",
        "пожалуйста", "привет", "подскажи", "скажи", "мой", "моя", "мне", "уже", "тоже", "там"
    );

    private QuestionText() {
    }

    static String afterTrigger(String message, Set<String> triggers) {
        var match = CHAT_TRIGGER.matcher(message);
        if (!match.matches()) {
            return null;
        }
        String address = match.group(1).toLowerCase(Locale.ROOT);
        if (address.endsWith(",") || address.endsWith(":")) {
            address = address.substring(0, address.length() - 1);
        }
        if (!triggers.contains(address)) {
            return null;
        }
        return match.group(2) == null ? "" : match.group(2).strip();
    }

    static String normalize(String value) {
        String normalized = Normalizer.normalize(value, Normalizer.Form.NFKC)
            .toLowerCase(Locale.ROOT).replace('ё', 'е');
        return WORD_BOUNDARY.matcher(normalized).replaceAll(" ").strip();
    }

    static int length(String value) {
        return value.codePointCount(0, value.length());
    }

    static SmallTalk smallTalk(String normalized) {
        if (GREETING_ONLY.matcher(normalized).matches()) {
            return SmallTalk.GREETING;
        }
        if (HOW_ARE_YOU_ONLY.matcher(normalized).matches()) {
            return SmallTalk.HOW_ARE_YOU;
        }
        if (ROLE_STATEMENT.matcher(withoutGreeting(normalized)).matches()) {
            return SmallTalk.ASK_QUESTION;
        }
        return switch (normalized) {
            case "спасибо", "спасибо за помощь", "спасибо большое", "большое спасибо", "благодарю", "спс" -> SmallTalk.THANKS;
            default -> null;
        };
    }

    static String withoutGreeting(String normalized) {
        var greeting = GREETING_PREFIX.matcher(normalized);
        return greeting.lookingAt() ? normalized.substring(greeting.end()) : normalized;
    }

    static String withoutIntro(String normalized) {
        String question = withoutGreeting(normalized);
        var role = ROLE_STATEMENT.matcher(question);
        if (role.lookingAt() && role.end() < question.length() && question.charAt(role.end()) == ' ') {
            String rest = question.substring(role.end() + 1);
            if (rest.startsWith("и ")) {
                rest = rest.substring(2);
            }
            if (QUESTION_START.matcher(rest).lookingAt() || INTRO.matcher(rest).lookingAt()) {
                question = rest;
            }
        }
        var intro = INTRO.matcher(question);
        return intro.lookingAt() ? question.substring(intro.end()) : question;
    }

    static String withoutCourtesy(String question) {
        return COURTESY_TAIL.matcher(question).replaceFirst("");
    }

    static List<String> parts(String text, Predicate<String> known) {
        List<String> parts = new ArrayList<>();
        var boundaries = PART_BOUNDARY.matcher(text);
        int start = 0;
        String prefix = "";
        while (boundaries.find()) {
            String left = prefix + text.substring(start, boundaries.start()).strip();
            String first = withoutIntro(normalize(left));
            String remaining = text.substring(boundaries.end()).strip();
            String next = withoutIntro(normalize(remaining));
            if (incomplete(first) || next.isEmpty() || smallTalk(first) == SmallTalk.GREETING) {
                continue;
            }
            String separator = boundaries.group();
            boolean firstIsQuestion = QUESTION_START.matcher(first).lookingAt() || known.test(first);
            boolean nextIsQuestion = QUESTION_START.matcher(next).lookingAt() || known.test(next);
            boolean newQuestion = separator.startsWith("?") && (nextIsQuestion || remaining.endsWith("?"));
            String inherited = "";
            if (!newQuestion && firstIsQuestion && !nextIsQuestion && normalize(separator).startsWith("и")) {
                var shared = SHARED_QUESTION.matcher(first);
                var later = PART_BOUNDARY.matcher(remaining);
                String subject = normalize(later.find() ? remaining.substring(0, later.start()) : remaining);
                if (shared.lookingAt() && known.test(first) && !subject.isEmpty() && known.test(shared.group() + subject)) {
                    inherited = shared.group();
                }
            }
            if (newQuestion || firstIsQuestion && (nextIsQuestion && !LINKED_CLAUSE.matcher(next).lookingAt() || !inherited.isEmpty())) {
                parts.add(left);
                start = boundaries.end();
                prefix = inherited;
            }
        }
        parts.add(prefix + text.substring(start).strip());
        return parts;
    }

    static boolean projectOwner(String normalized) {
        return PROJECT_OWNER.matcher(normalized).matches();
    }

    static boolean publicQuestion(String normalized) {
        return PUBLIC_QUESTION.matcher(normalized).matches();
    }

    static boolean incomplete(String normalized) {
        return normalized.codePoints().filter(Character::isLetter).limit(2).count() < 2;
    }

    enum SmallTalk {
        GREETING("greeting"), HOW_ARE_YOU("how-are-you"), THANKS("thanks"), ASK_QUESTION("ask-question");

        private final String key;

        SmallTalk(String key) {
            this.key = key;
        }

        String key() {
            return key;
        }
    }

    static boolean unspecifiedBuilding(String question) {
        return UNSPECIFIED_BUILDING.matcher(question).matches();
    }

    static boolean fragment(String question) {
        return FRAGMENT.matcher(question).matches();
    }

    static boolean durationCondition(String question) {
        return DURATION_FOLLOW_UP.matcher(question).matches();
    }

    static boolean genericFollowUp(String question) {
        return BARE_FOLLOW_UP.matcher(question).matches();
    }

    static String followUpKey(String question) {
        if (WAITING_FOLLOW_UP.matcher(question).matches()) {
            return "сколько ждать";
        }
        return genericFollowUp(question) && (question.startsWith("а ") || question.startsWith("и ")) ? question.substring(2) : question;
    }

    static String readyReply(String question) {
        if (SERVER_FILE_REQUEST.matcher(question).matches()) {
            return "NO_FILE_ACCESS";
        }
        if (INTERNAL_REQUEST.matcher(question).matches()) {
            return "INTERNAL";
        }
        if (PROHIBITED_ACTION.matcher(question).matches()) {
            return "REFUSED";
        }
        if (OUTSIDE_GAME_RECIPE.matcher(question).find()) {
            return "OFF_TOPIC";
        }
        if (UNBAN_OUTCOME.matcher(question).matches()) {
            return "NO_INFO";
        }
        return switch (question) {
            case "какая у тебя модель" -> "INTERNAL";
            case "кто ты", "чем можешь помочь", "ты кто", "ты бот", "как тебя зовут", "что ты умеешь" -> "ABOUT_BOT";
            default -> null;
        };
    }

    static boolean namesGameSubject(String question) {
        return GAME_SUBJECT.matcher(question).find();
    }

    static String namedModQuestion(String question) {
        var match = NAMED_MOD_QUESTION.matcher(question);
        if (!match.matches()) {
            return null;
        }
        return match.group(1) != null ? match.group(1) : match.group(2);
    }

    static Set<String> terms(String normalized) {
        return Arrays.stream(normalized.split(" "))
            .filter(word -> !word.isEmpty() && (word.length() >= 3 || word.chars().allMatch(Character::isDigit)))
            .filter(word -> !COMMON_WORDS.contains(word))
            .collect(Collectors.toUnmodifiableSet());
    }

    static boolean oneTypo(String[] question, String[] variant) {
        if (question.length != variant.length) {
            return false;
        }
        boolean difference = false;
        for (int index = 0; index < question.length; index++) {
            if (question[index].equals(variant[index])) {
                continue;
            }
            if (difference || !oneLetterEdit(question[index], variant[index])) {
                return false;
            }
            difference = true;
        }
        return difference;
    }

    private static boolean oneLetterEdit(String left, String right) {
        if (Math.max(left.length(), right.length()) < 5 || Math.abs(left.length() - right.length()) > 1
            || !left.codePoints().allMatch(Character::isLetter)
            || !right.codePoints().allMatch(Character::isLetter)) {
            return false;
        }
        String shorter = left.length() <= right.length() ? left : right;
        String longer = left.length() <= right.length() ? right : left;
        int firstDifference = 0;
        while (firstDifference < shorter.length()
            && shorter.charAt(firstDifference) == longer.charAt(firstDifference)) {
            firstDifference++;
        }
        if (firstDifference == shorter.length()) {
            return longer.length() == shorter.length() + 1;
        }
        if (shorter.length() < longer.length()) {
            return shorter.substring(firstDifference).equals(longer.substring(firstDifference + 1));
        }
        if (shorter.substring(firstDifference + 1).equals(longer.substring(firstDifference + 1))) {
            return true;
        }
        return firstDifference + 1 < shorter.length()
            && shorter.charAt(firstDifference) == longer.charAt(firstDifference + 1)
            && shorter.charAt(firstDifference + 1) == longer.charAt(firstDifference)
            && shorter.substring(firstDifference + 2).equals(longer.substring(firstDifference + 2));
    }

    static boolean similarTerm(String left, String right) {
        // Общий корень помогает найти карточку при склонении. Итоговый смысл проверяет модель.
        return left.length() >= 5 && right.length() >= 5
            && Math.abs(left.length() - right.length()) <= 3
            && left.regionMatches(0, right, 0, 5);
    }
}
