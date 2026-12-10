package fun.vanillaland.vanilaai;

import java.util.Locale;
import java.util.regex.Pattern;

final class CaseQuestion {
    private static final Pattern THEFT = words("украл[аи]?|обокрал[аи]?|красть|воровать|воровств\\p{L}*|краж\\p{L}*|гриферств\\p{L}*|гриферить");
    private static final Pattern TAKING = words("взял[аи]?|забрал[аи]?|вынес(?:ла|ли)?|унес(?:ла|ли)?|утащил[аи]?");
    private static final Pattern UNCLEAR_TAKING = words("забрал[аи]?|унес(?:ла|ли)?|утащил[аи]?");
    private static final Pattern ITEMS = words("вещ\\p{L}*|ресурс\\p{L}*|предмет\\p{L}*|алмаз\\p{L}*|золото|изумруд\\p{L}*");
    private static final Pattern CHEST = words("из (?:чужого )?сундука");
    private static final Pattern NO_CONSENT = words("без (?:согласия|разрешения)");
    private static final Pattern TRADE = words("обмен\\p{L}*|сделк\\p{L}*|торг\\p{L}*|оплат\\p{L}*|заплатил[аи]?|купил[аи]?|продал[аи]?");
    private static final Pattern DECEIT = words("обман\\p{L}*|скам\\p{L}*|мошенничеств\\p{L}*");
    private static final Pattern MISSING_PAYMENT_OR_GOODS = words("не (?:получил[аи]?|отдал[аи]?|передал[аи]?|заплатил[аи]?|вернул[аи]?)");
    private static final Pattern APPEAL = words("апелл\\p{L}*|обжал\\p{L}*|разбан\\p{L}*|снять бан|меня забанили");
    private static final Pattern OUTSIDE_GAME = words("паспорт\\p{L}*|банковск\\p{L}*|кошел(?:ек|ьк\\p{L}*)|парол\\p{L}*|реальн\\p{L}* деньг\\p{L}*|на улице");
    private static final Pattern PENALTY = words("наказан\\p{L}*|санкц\\p{L}*|бан|бана|баном|банят|мут|мута"
        + "|(?:какой|на какой) срок|сколько дают|что будет за");
    private static final Pattern REPORT = words("что делать|как быть|куда (?:писать|обратиться|жаловаться)|как (?:пожаловаться|подать жалобу|сообщить)"
        + "|что приложить|меня обокрали|у меня украли|меня обманули при обмене");
    private static final Pattern PERMISSION = words("можно|нельзя|разрешен[оаы]?|запрещен[оаы]?");
    private static final Pattern AMOUNT = words("(?:[0-9]+|один|одна|два|две|двух|три|четыре|пять|шесть|семь|восемь|девять|десять) "
        + "(?:стак\\p{L}*|алмаз\\p{L}*|изумруд\\p{L}*|золот\\p{L}*|предмет\\p{L}*|блок\\p{L}*|штук\\p{L}*)");
    private static final Pattern FOLLOW_UP = Pattern.compile("(?:а |и )?(?:какой срок|на какой срок|какое наказание|сколько банят|что делать"
        + "|куда писать|куда обратиться|как пожаловаться|что приложить к тикету)");

    private CaseQuestion() {
    }

    static Match match(String question, ConversationHistory.Dialogue previous) {
        if (defer(question)) {
            return null;
        }
        Intent intent = intent(question);
        Situation situation = situation(question);
        if (situation == Situation.UNCLEAR) {
            return new Match(situation, intent, hasAmount(question), false);
        }

        if (previous != null && Situation.UNCLEAR.id().equals(previous.last().id())) {
            if (situation == null) {
                situation = switch (question) {
                    case "из сундука", "без согласия", "без разрешения", "взяли без согласия" -> Situation.THEFT;
                    case "обмен", "был обмен", "это был обмен", "это обмен", "при обмене" -> Situation.FRAUD;
                    default -> null;
                };
            }
            if (situation != null) {
                String earlier = QuestionText.normalize(previous.last().question());
                Intent earlierIntent = intent(earlier);
                Intent chosen = intent != null ? intent : earlierIntent != null ? earlierIntent : Intent.REPORT;
                return new Match(situation, chosen, hasAmount(question) || hasAmount(earlier), true);
            }
        }

        if (previous != null && situation == null && FOLLOW_UP.matcher(question).matches()) {
            Situation preceding = Situation.forRule(previous.last().id());
            if (preceding != null) {
                String earlier = QuestionText.normalize(previous.last().question());
                return new Match(preceding, intent, hasAmount(earlier), true);
            }
        }
        boolean amount = hasAmount(question);
        Intent chosen = intent == null && amount ? Intent.PENALTY : intent;
        return situation == null ? null : new Match(situation, chosen, amount, false);
    }

    static String preferredRule(String question) {
        Situation result = defer(question) ? null : situation(question);
        return result == null || result == Situation.UNCLEAR ? null : result.id();
    }

    static Intent intent(String question) {
        if (defer(question)) {
            return null;
        }
        if (PENALTY.matcher(question).find()) {
            return Intent.PENALTY;
        }
        if (REPORT.matcher(question).find()) {
            return Intent.REPORT;
        }
        return PERMISSION.matcher(question).find() ? Intent.PERMISSION : null;
    }

    static boolean hasAmount(String question) {
        return AMOUNT.matcher(question).find();
    }

    private static boolean defer(String question) {
        return APPEAL.matcher(question).find() || OUTSIDE_GAME.matcher(question).find()
            || question.startsWith("что такое ") || question.startsWith("что считается ")
            || question.startsWith("что значит ");
    }

    private static Situation situation(String question) {
        boolean taking = TAKING.matcher(question).find();
        boolean items = ITEMS.matcher(question).find();
        boolean withoutConsent = NO_CONSENT.matcher(question).find();
        boolean directTheft = withoutConsent && (CHEST.matcher(question).find() || taking && items);
        boolean trade = TRADE.matcher(question).find();
        boolean fraud = (trade && (DECEIT.matcher(question).find() || MISSING_PAYMENT_OR_GOODS.matcher(question).find()))
            || question.contains("материальный обман");
        if (fraud) {
            return directTheft ? Situation.UNCLEAR : Situation.FRAUD;
        }
        if (directTheft || THEFT.matcher(question).find()) {
            return trade && !directTheft ? Situation.UNCLEAR : Situation.THEFT;
        }
        return items && UNCLEAR_TAKING.matcher(question).find() ? Situation.UNCLEAR : null;
    }

    private static Pattern words(String alternatives) {
        return Pattern.compile("(?:^| )(?:" + alternatives + ")(?: |$)");
    }

    enum Intent {
        PERMISSION, PENALTY, REPORT;

        String key() {
            return name().toLowerCase(Locale.ROOT);
        }
    }

    enum Situation {
        THEFT("griefing_and_theft"), FRAUD("material_fraud"), UNCLEAR("CLARIFY_THEFT_OR_TRADE");

        private final String id;

        Situation(String id) {
            this.id = id;
        }

        String id() {
            return id;
        }

        private static Situation forRule(String id) {
            return switch (id) {
                case "griefing_and_theft" -> THEFT;
                case "material_fraud" -> FRAUD;
                default -> null;
            };
        }
    }

    record Match(Situation situation, Intent intent, boolean amount, boolean continued) {
    }
}
