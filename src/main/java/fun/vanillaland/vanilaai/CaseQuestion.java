package fun.vanillaland.vanilaai;

import java.util.Locale;
import java.util.regex.Pattern;

final class CaseQuestion {
    private static final Pattern THEFT = words("украл[аи]?|обокрал[аи]?|красть|воровать|воровств\\p{L}*|краж\\p{L}*|гриферств\\p{L}*|гриферить");
    private static final Pattern TAKING = words("взял[аи]?|забрал[аи]?|вынес(?:ла|ли)?|унес(?:ла|ли)?|утащил[аи]?");
    private static final Pattern UNCLEAR_TAKING = words("забрал[аи]?|унес(?:ла|ли)?|утащил[аи]?");
    private static final Pattern ITEMS = words("вещ\\p{L}*|ресурс\\p{L}*|предмет\\p{L}*|алмаз\\p{L}*|золото|изумруд\\p{L}*");
    private static final Pattern CHEST = words("из (?:(?:чужого|моего|нашего|его|ее) )?сундука");
    private static final Pattern NO_CONSENT = words("без (?:согласия|разрешения|спроса)");
    private static final Pattern TRADE = words("обмен\\p{L}*|сделк\\p{L}*|торг\\p{L}*|оплат\\p{L}*|заплатил[аи]?|купил[аи]?|продал[аи]?");
    private static final Pattern DECEIT = words("обман\\p{L}*|скам\\p{L}*|мошенничеств\\p{L}*");
    private static final Pattern MISSING_PAYMENT_OR_GOODS = words("не (?:получил[аи]?|отдал[аи]?|передал[аи]?|заплатил[аи]?|вернул[аи]?"
        + "|выдал[аи]?|доставил[аи]?|прислал[аи]?)");
    private static final String ACCOUNT_TAKEN = "(?:украл[аи]?|угнал[аи]?|взломал[аи]?)";
    private static final Pattern LOST_ACCOUNT = words(ACCOUNT_TAKEN + " (?:мой )?(?:игровой )?аккаунт|аккаунт (?:у меня )?" + ACCOUNT_TAKEN
        + "|потерял[аи]? доступ к (?:своему )?(?:игровому )?аккаунту");
    private static final Pattern APPEAL = words("апелл\\p{L}*|обжал\\p{L}*|разбан\\p{L}*|снять бан|меня забанили");
    private static final Pattern OUTSIDE_GAME = words("паспорт\\p{L}*|банковск\\p{L}*|кошел(?:ек|ьк\\p{L}*)|парол\\p{L}*|реальн\\p{L}* деньг\\p{L}*|на улице"
        + "|аккаунт[ау]? (?:discord|дискорд\\p{L}*|банка)");
    private static final Pattern PENALTY = words("наказан\\p{L}*|санкц\\p{L}*|бан|бана|баном|банят|мут|мута"
        + "|(?:какой|на какой) срок|сколько дают|что будет за");
    private static final Pattern REPORT = words("что делать|как быть|куда (?:писать|обратиться|жаловаться)|как (?:пожаловаться|подать жалобу|сообщить)"
        + "|что приложить|меня обокрали|у меня украли|меня обманули при обмене");
    private static final Pattern PERMISSION = words("можно|нельзя|разрешен[оаы]?|запрещен[оаы]?");
    private static final Pattern AMOUNT = words("(?:[0-9]+|один|одна|два|две|двух|три|четыре|пять|шесть|семь|восемь|девять|десять) "
        + "(?:стак\\p{L}*|алмаз\\p{L}*|изумруд\\p{L}*|золот\\p{L}*|предмет\\p{L}*|блок\\p{L}*|штук\\p{L}*)");
    private static final Pattern FOLLOW_UP = Pattern.compile("(?:а |и )?(?:(?:какой|на какой) срок(?: за (?:это|него|нее))?"
        + "|какое наказание|сколько банят|что делать"
        + "|куда писать|куда обратиться|как пожаловаться|что приложить к тикету)");

    private static final String ACCOUNT = "(?:аккаунт\\p{L}*|акк(?:а|е|ом|и|ов|ах)?)";
    private static final String MAIN = "(?:основ[ауеы]|основн(?:ой|ого|ом|ому|ым)(?: " + ACCOUNT + ")?)";
    private static final String ALT = "(?:твинк\\p{L}*|мульти ?аккаунт\\p{L}*|(?:втор\\p{L}*|друг\\p{L}*|запасн\\p{L}*|альтернативн\\p{L}*) "
        + ACCOUNT + ")";
    private static final String BANNED = "(?:забанил[аи]?|забанен[ао]?|заблокировал[аи]?|заблокирован[ао]?|в бане|(?:получил[аи]?|дали) бан)";
    private static final String OTHER_ACCOUNT = "(?:" + ALT + "|(?:два|двух) " + ACCOUNT + ")";
    private static final Pattern ALT_ACCOUNT = words(OTHER_ACCOUNT);
    private static final Pattern MAIN_BANNED = words(MAIN + " (?:(?:у меня|мне|уже|сейчас|пока) )?" + BANNED + "|" + BANNED
        + " (?:(?:мой|мою|мне|на) )?" + MAIN);
    private static final Pattern BAN_TIMING = words("(?:пока|если) (?:меня |я )?" + BANNED
        + "|меня забанили|после бана|во время бана|до разбана");
    private static final Pattern ALT_BANNED = words(ALT + " " + BANNED + "|" + BANNED + " (?:за |мой )?" + ALT);
    private static final Pattern BAN_ENDED = words("разбанил[аи]?|бан (?:уже )?(?:истек|закончился|снят)");
    private static final Pattern EVASION = words("(?:обход\\p{L}*|обойти|обош(?:ел|ла|ли)) (?:бан|бана|наказани[ея]|блокировк[уи])");
    private static final String BORROWED = "(?:чуж\\p{L}* " + ACCOUNT + "|" + ACCOUNT + " (?:друга|подруги|брата|сестры))";
    private static final Pattern ALT_ACCESS = words("(?:с|со|на|через) (?:" + ALT + "|" + BORROWED + ")");
    private static final Pattern TRANSFER = words("(?:передач\\p{L}*|передать|давать|дать|одолжить) (?:сво\\p{L}* )?" + ACCOUNT
        + "|(?:с|со|на|через) " + BORROWED);
    private static final Pattern ACCOUNT_PERMISSION = words("нормально ли|это нормально|можно так|так можно");
    private static final Pattern ACCOUNT_CAN = words("могу (?:ли )?(?:зайти|войти|играть|иметь)");
    private static final Pattern ALT_RULE = words("(?:иметь|играть|владеть|создать|завести|использовать|зайти|войти) (?:с |со |на |через )?"
        + OTHER_ACCOUNT + "|(?:разрешен[оаы]?|запрещен[оаы]?)(?: ли)? " + OTHER_ACCOUNT
        + "|(?:бан\\p{L}*|забанят|блокировк\\p{L}*|наказан\\p{L}*|что будет) (?:за |на )?" + OTHER_ACCOUNT
        + "|" + OTHER_ACCOUNT + " (?:можно|нельзя)$");
    private static final Pattern MAIN_ACCESS = words("(?:можно|могу)(?: ли)? (?:зайти|войти|играть) (?:с |на )?" + MAIN);
    private static final Pattern APPEAL_ACCOUNT = words("обжал\\p{L}*|апелл\\p{L}*|снять бан|разбан(?:ят|ить|иться)");
    private static final String FOCUSED_QUESTION = "(?:что (?:будет )?с|что насчет|(?:сколько|на сколько) (?:банят|забанят|дадут бан на)) ";
    private static final Pattern MAIN_FOCUS = words(FOCUSED_QUESTION + MAIN);
    private static final Pattern ALT_FOCUS = words(FOCUSED_QUESTION + ALT);
    private static final Pattern MAIN_FOLLOW_UP = Pattern.compile("(?:а |и )?(?:с |на )?" + MAIN);
    private static final Pattern ALT_FOLLOW_UP = Pattern.compile("(?:а |и )?(?:с |на )?" + ALT);

    private CaseQuestion() {
    }

    static Match match(String question, ConversationHistory.Dialogue previous) {
        if (outOfScope(question)) {
            return null;
        }
        if (LOST_ACCOUNT.matcher(question).find()) {
            return new Match(Situation.ACCOUNT_ACCESS, intent(question), false, false);
        }
        Match account = accountMatch(question, previous);
        if (account != null) {
            return account;
        }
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
                    case "из сундука", "без согласия", "без разрешения", "без спроса", "взяли без согласия" -> Situation.THEFT;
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
        Match result = match(question, null);
        return result == null || result.situation() == Situation.UNCLEAR ? null : result.situation().id();
    }

    static Intent intentFor(String question, String id) {
        return switch (id) {
            case "punishment_evasion" -> accountIntent(question, Situation.EVASION);
            case "account_ownership" -> accountIntent(question, Situation.ALTERNATE);
            case "account_transfer" -> accountIntent(question, Situation.TRANSFER);
            default -> intent(question);
        };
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
        return APPEAL.matcher(question).find() || outOfScope(question);
    }

    private static boolean outOfScope(String question) {
        return OUTSIDE_GAME.matcher(question).find() || question.startsWith("что такое ") || question.startsWith("что считается ")
            || question.startsWith("что значит ");
    }

    private static Match accountMatch(String question, ConversationHistory.Dialogue previous) {
        if (APPEAL_ACCOUNT.matcher(question).find()) {
            return null;
        }
        boolean alternate = ALT_ACCOUNT.matcher(question).find();
        boolean transfer = TRANSFER.matcher(question).find();
        boolean otherLogin = ALT_ACCESS.matcher(question).find();
        boolean activeBan = !BAN_ENDED.matcher(question).find() && (MAIN_BANNED.matcher(question).find()
            || otherLogin && BAN_TIMING.matcher(question).find());
        if (EVASION.matcher(question).find() || activeBan && (alternate || otherLogin)
            && (!ALT_BANNED.matcher(question).find() || otherLogin)) {
            return new Match(Situation.EVASION, accountIntent(question, Situation.EVASION), false, false);
        }
        if (previous != null && Situation.EVASION.id().equals(previous.last().id())) {
            Intent focus = accountFocus(question);
            if (focus != null) {
                return new Match(Situation.EVASION, focus, false, true);
            }
            if (FOLLOW_UP.matcher(question).matches()) {
                return new Match(Situation.EVASION, accountIntent(question, Situation.EVASION), false, true);
            }
        }
        if (transfer) {
            return new Match(Situation.TRANSFER, accountIntent(question, Situation.TRANSFER), false, false);
        }
        if (!alternate || situation(question) != null
            || !(ALT_RULE.matcher(question).find() || ALT_BANNED.matcher(question).find() || ACCOUNT_PERMISSION.matcher(question).find())) {
            return null;
        }
        Intent intent = accountIntent(question, Situation.ALTERNATE);
        return intent == null ? null : new Match(Situation.ALTERNATE, intent, false, false);
    }

    private static Intent accountIntent(String question, Situation situation) {
        boolean alternateBanned = situation == Situation.ALTERNATE && ALT_BANNED.matcher(question).find();
        if (alternateBanned && MAIN_ACCESS.matcher(question).find()) {
            return Intent.MAIN_ACCOUNT;
        }
        if (REPORT.matcher(question).find()) {
            return Intent.REPORT;
        }
        if (alternateBanned && ACCOUNT_PERMISSION.matcher(question).find()) {
            return Intent.PENALTY;
        }
        if (PERMISSION.matcher(question).find() || ACCOUNT_PERMISSION.matcher(question).find() || ACCOUNT_CAN.matcher(question).find()) {
            return Intent.PERMISSION;
        }
        Intent focus = situation == Situation.EVASION ? accountFocus(question) : null;
        return focus != null ? focus : intent(question);
    }

    private static Intent accountFocus(String question) {
        if (MAIN_FOLLOW_UP.matcher(question).matches() || MAIN_FOCUS.matcher(question).find()) {
            return Intent.MAIN_ACCOUNT;
        }
        return ALT_FOLLOW_UP.matcher(question).matches() || ALT_FOCUS.matcher(question).find() ? Intent.ALT_ACCOUNT : null;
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
        PERMISSION, PENALTY, REPORT, MAIN_ACCOUNT, ALT_ACCOUNT;

        String key() {
            return name().toLowerCase(Locale.ROOT).replace('_', '-');
        }
    }

    enum Situation {
        THEFT("griefing_and_theft"), FRAUD("material_fraud"), UNCLEAR("CLARIFY_THEFT_OR_TRADE"),
        EVASION("punishment_evasion"), ALTERNATE("account_ownership"), TRANSFER("account_transfer"), ACCOUNT_ACCESS("account_access");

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
                case "account_ownership" -> ALTERNATE;
                case "account_transfer" -> TRANSFER;
                default -> null;
            };
        }
    }

    record Match(Situation situation, Intent intent, boolean amount, boolean continued) {
    }
}
