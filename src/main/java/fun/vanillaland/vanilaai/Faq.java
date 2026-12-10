package fun.vanillaland.vanilaai;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.Date;
import java.util.EnumMap;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;
import java.util.stream.Stream;

final class Faq {
    private static final String LEGACY_FAQ_SHA256 = "c45aa2b656783a0184f2c1575fa7ee5689de0da540a142c4c30593e1f3502abe";
    private static final String PRE_PUBLIC_FAQ_SHA256 = "cb78e950c0a35f539db71200721ab322262a05bd6cf1798704ef71ffb619c71e";
    private static final String PRE_LOCATION_ALIASES_SHA256 = "b187b0af018c9633e61d18f5a32d8ffff75b812e8f02f7716a1f7e0ab03940ec";
    private static final String PRE_CASE_ANSWERS_SHA256 = "1ce98a64d0fd5042e16785482ebd30507ce9d0870172cd9efc05b13084502049";
    private final List<Entry> entries;
    private final Map<String, Entry> byId;
    private final Map<String, Map<String, Entry>> byWorld;
    private final Map<String, Integer> termFrequency;

    private Faq(List<Entry> entries, Map<String, Entry> byId, Map<String, Map<String, Entry>> byWorld) {
        this.entries = List.copyOf(entries);
        this.byId = Map.copyOf(byId);
        this.byWorld = Map.copyOf(byWorld);
        Map<String, Integer> frequency = new HashMap<>();
        for (Entry entry : entries) {
            Stream.concat(entry.terms().stream(), entry.answerTerms().stream()).distinct()
                .forEach(term -> frequency.merge(term, 1, Integer::sum));
        }
        this.termFrequency = Map.copyOf(frequency);
    }

    static Faq load(Path file) throws IOException {
        var bundled = PluginConfig.bundledYaml("faq.yml");
        String content = Files.readString(file);
        var yaml = Set.of(LEGACY_FAQ_SHA256, PRE_PUBLIC_FAQ_SHA256, PRE_LOCATION_ALIASES_SHA256, PRE_CASE_ANSWERS_SHA256)
            .contains(PluginConfig.fingerprint(content))
            ? bundled : PluginConfig.readYaml(content, file.getFileName().toString());
        List<?> rows = yaml.getList("entries");
        if (rows == null) {
            throw new IllegalArgumentException("faq.yml: ожидается список entries");
        }
        List<Entry> entries = new ArrayList<>();
        Map<String, Entry> byId = new HashMap<>();
        Map<String, Map<String, Entry>> byWorld = new HashMap<>();
        Map<String, Map<?, ?>> defaults = new HashMap<>();
        for (Map<?, ?> row : bundled.getMapList("entries")) {
            if (row.get("id") instanceof String id) {
                defaults.put(id, row);
            }
        }
        for (int index = 0; index < rows.size(); index++) {
            if (!(rows.get(index) instanceof Map<?, ?> fields)) {
                throw new IllegalArgumentException("faq.yml: запись №" + (index + 1) + " должна быть объектом");
            }
            Entry entry = readEntry(fields, defaults.getOrDefault(fields.get("id"), Map.of()), index + 1);
            if (byId.putIfAbsent(entry.id(), entry) != null) {
                throw new IllegalArgumentException("faq.yml: повторяющийся ID " + entry.id());
            }
            var lookup = byWorld.computeIfAbsent(entry.world(), world -> new HashMap<>());
            for (String variant : entry.variants()) {
                Entry previous = lookup.putIfAbsent(variant, entry);
                if (previous != null) {
                    throw new IllegalArgumentException("faq.yml: совпадают вопросы записей " + previous.id() + " и " + entry.id());
                }
            }
            entries.add(entry);
        }
        return new Faq(entries, byId, byWorld);
    }

    private static Entry readEntry(Map<?, ?> fields, Map<?, ?> defaults, int index) {
        String id = PluginConfig.line(fields.get("id"), "faq.yml: ID записи №" + index, 64);
        if (!id.matches("[a-z][a-z0-9_]*")) {
            throw new IllegalArgumentException("faq.yml: ID должен состоять из строчных латинских букв, цифр и подчёркиваний");
        }
        String label = "faq.yml: " + id + ".";
        String section = PluginConfig.line(fields.get("section"), label + "section", 60);
        String question = PluginConfig.line(fields.get("question"), label + "question", 240);
        String answer = PluginConfig.line(fields.get("answer"), label + "answer", PluginConfig.ANSWER_LIMIT);
        Object configuredAnswers = fields.containsKey("case-answers") ? fields.get("case-answers")
            : answer.equals(defaults.get("answer")) ? defaults.get("case-answers") : null;
        CaseAnswers caseAnswers = readCaseAnswers(configuredAnswers, label + "case-answers", answer);
        String world = fields.containsKey("world") ? PluginConfig.line(fields.get("world"), label + "world", 100) : "";
        Object configuredTopic = fields.containsKey("topic") ? fields.get("topic") : defaults.get("topic");
        String topic = configuredTopic == null ? id : PluginConfig.line(configuredTopic, label + "topic", 64);
        List<String> aliases = questions(fields.get("aliases"), label + "aliases");
        Object configuredFollowUps = fields.containsKey("follow-ups") ? fields.get("follow-ups") : defaults.get("follow-ups");
        Set<String> followUps = questions(configuredFollowUps, label + "follow-ups").stream()
            .map(QuestionText::normalize).collect(Collectors.toUnmodifiableSet());
        Set<String> variants = new LinkedHashSet<>();
        variants.add(QuestionText.normalize(question));
        aliases.forEach(alias -> variants.add(QuestionText.normalize(alias)));
        if (variants.contains("") || followUps.contains("")) {
            throw new IllegalArgumentException(label + "вопросы должны содержать буквы или цифры");
        }
        Set<String> terms = variants.stream().flatMap(variant -> QuestionText.terms(variant).stream())
            .collect(Collectors.toUnmodifiableSet());
        return new Entry(id, section, question, aliases, answer, caseAnswers, world, topic, followUps,
            readExpiration(fields.get("expires-at"), label), List.copyOf(variants), terms,
            QuestionText.terms(QuestionText.normalize(answer)));
    }

    private static CaseAnswers readCaseAnswers(Object value, String label, String answer) {
        if (value == null) {
            return null;
        }
        if (!(value instanceof Map<?, ?> fields)) {
            throw new IllegalArgumentException(label + " должен быть объектом");
        }
        Map<CaseQuestion.Intent, String> variants = new EnumMap<>(CaseQuestion.Intent.class);
        for (var intent : CaseQuestion.Intent.values()) {
            if (fields.containsKey(intent.key())) {
                variants.put(intent, PluginConfig.line(fields.get(intent.key()), label + "." + intent.key(), PluginConfig.ANSWER_LIMIT));
            }
        }
        String note = fields.containsKey("amount-note")
            ? PluginConfig.line(fields.get("amount-note"), label + ".amount-note", PluginConfig.ANSWER_LIMIT) : "";
        if (!note.isEmpty() && QuestionText.length(variants.getOrDefault(CaseQuestion.Intent.PENALTY, answer) + " " + note)
            > PluginConfig.ANSWER_LIMIT) {
            throw new IllegalArgumentException(label + ": ответ о наказании вместе с amount-note превышает 240 символов");
        }
        return new CaseAnswers(Map.copyOf(variants), note);
    }

    private static List<String> questions(Object value, String label) {
        if (value == null) {
            return List.of();
        }
        if (!(value instanceof List<?> values)) {
            throw new IllegalArgumentException(label + " должен быть списком");
        }
        return values.stream().map(item -> PluginConfig.line(item, label, 240)).toList();
    }

    private static Instant readExpiration(Object value, String label) {
        if (value == null) {
            return null;
        }
        if (value instanceof Date date) {
            return date.toInstant();
        }
        try {
            return OffsetDateTime.parse(PluginConfig.line(value, label + "expires-at", 50)).toInstant();
        } catch (DateTimeParseException exception) {
            throw new IllegalArgumentException(label + "expires-at требует дату, время и часовой пояс ISO 8601");
        }
    }

    int size() {
        return entries.size();
    }

    List<Entry> active(String world, Instant time) {
        return entries.stream().filter(entry -> entry.active(world, time)).toList();
    }

    Entry find(String id, String world, Instant time) {
        Entry entry = byId.get(id);
        return entry != null && entry.active(world, time) ? entry : null;
    }

    String sectionOf(String id) {
        Entry entry = byId.get(id);
        return entry == null ? null : entry.section();
    }

    Entry exact(String normalized, String world, Instant time) {
        Entry specific = byWorld.getOrDefault(world, Map.of()).get(normalized);
        if (specific != null && specific.active(world, time)) {
            return specific;
        }
        Entry general = byWorld.getOrDefault("", Map.of()).get(normalized);
        return general != null && general.active(world, time) ? general : null;
    }

    Entry typo(String normalized, String world, Instant time) {
        String[] words = normalized.split(" ");
        Entry match = null;
        for (Entry entry : active(world, time)) {
            if (entry.isModRule()) {
                continue;
            }
            for (String variant : entry.variants()) {
                if (!QuestionText.oneTypo(words, variant.split(" "))) {
                    continue;
                }
                Entry candidate = exact(variant, world, time);
                if (candidate.isModRule()) {
                    continue;
                }
                if (match != null && match != candidate) {
                    return null;
                }
                match = candidate;
            }
        }
        return match;
    }

    List<Entry> candidates(String question, String world, Instant time, int limit) {
        return candidates(question, world, time, limit, null);
    }

    Entry followUp(String question, String world, Instant time, ConversationHistory.Dialogue dialogue) {
        List<Entry> matches = active(world, time).stream()
            .filter(entry -> entry.topic().equals(dialogue.topic()) && entry.followUps().contains(question)).toList();
        return matches.stream().filter(entry -> entry.id().equals(dialogue.last().id())).findFirst()
            .orElseGet(() -> matches.size() == 1 ? matches.getFirst() : null);
    }

    List<Entry> candidates(String question, String world, Instant time, int limit, ConversationHistory.Dialogue dialogue) {
        Set<String> terms = QuestionText.terms(question);
        String preferredRule = CaseQuestion.preferredRule(question);
        boolean followUpOnly = dialogue != null && !dialogue.topic().isEmpty() && QuestionText.fragment(question);
        return active(world, time).stream()
            .filter(entry -> !followUpOnly || entry.topic().equals(dialogue.topic()))
            .map(entry -> new Scored(entry, score(entry, terms) + contextScore(entry, dialogue)))
            .filter(match -> match.score() > 0 || match.entry().id().equals(preferredRule))
            .sorted(Comparator.comparing((Scored match) -> !match.entry().id().equals(preferredRule))
                .thenComparing(Comparator.comparingInt(Scored::score).reversed())
                .thenComparing(match -> match.entry().world().isEmpty()))
            .limit(limit).map(Scored::entry).toList();
    }

    private static int contextScore(Entry entry, ConversationHistory.Dialogue dialogue) {
        if (dialogue == null || !entry.topic().equals(dialogue.topic())) {
            return 0;
        }
        return entry.id().equals(dialogue.last().id()) ? 9 : 5;
    }

    private int score(Entry entry, Set<String> terms) {
        int score = 0;
        for (String term : terms) {
            // Редкое название вроде FreeCam важнее слов, встречающихся во многих правилах.
            int weight = 1 + Math.max(0, 4 - termFrequency.getOrDefault(term, 1));
            if (entry.terms().contains(term)) {
                score += 6 * weight;
            } else if (entry.terms().stream().anyMatch(word -> QuestionText.similarTerm(term, word))) {
                score += 3 * weight;
            } else if (entry.answerTerms().contains(term)) {
                score += weight;
            }
        }
        return score;
    }

    record Entry(String id, String section, String question, List<String> aliases, String answer, CaseAnswers caseAnswers,
                 String world, String topic, Set<String> followUps, Instant expiresAt,
                 List<String> variants, Set<String> terms, Set<String> answerTerms) {
        String answerFor(String question) {
            return caseAnswers == null ? answer : answerFor(CaseQuestion.intent(question), CaseQuestion.hasAmount(question));
        }

        String answerFor(CaseQuestion.Intent intent, boolean amount) {
            if (caseAnswers == null || intent == null) {
                return answer;
            }
            String text = caseAnswers.variants().getOrDefault(intent, answer);
            return amount && intent == CaseQuestion.Intent.PENALTY && !caseAnswers.amountNote().isEmpty()
                ? text + " " + caseAnswers.amountNote() : text;
        }

        boolean active(String queryWorld, Instant time) {
            return (world.isEmpty() || world.equals(queryWorld)) && (expiresAt == null || time.isBefore(expiresAt));
        }

        boolean isModRule() {
            return topic.equals("mods") || section.equals("Моды и ресурспаки");
        }
    }

    private record CaseAnswers(Map<CaseQuestion.Intent, String> variants, String amountNote) {
    }

    private record Scored(Entry entry, int score) {
    }
}
