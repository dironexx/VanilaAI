package fun.vanillaland.vanilaai;

import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.Date;
import java.util.EnumMap;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import org.bukkit.configuration.file.YamlConfiguration;

final class Faq {
    private static final Set<String> OLD_FAQS = Set.of(
        "c45aa2b656783a0184f2c1575fa7ee5689de0da540a142c4c30593e1f3502abe",
        "cb78e950c0a35f539db71200721ab322262a05bd6cf1798704ef71ffb619c71e",
        "b187b0af018c9633e61d18f5a32d8ffff75b812e8f02f7716a1f7e0ab03940ec",
        "1ce98a64d0fd5042e16785482ebd30507ce9d0870172cd9efc05b13084502049",
        "70ae18bd9ca26fed759ac3be1bfc73a51be43cbe6c9dfc34811d6281462b944e",
        "abdf36ff9c8269078abf63f525fa5185bdd86cae585d776a670b9d7ca01e4058",
        "fdc172822cf344498ed48ec5f2eb69e6e3f07f7172521bc3562639a485d999f6",
        "5bf3f005889743998506f081071be2311778cea9a1b9e4eeac802895f0c07e67"
    );
    private static final Set<String> NEW_CARDS_WITHOUT_SNAPSHOT = Set.of("account_transfer", "project_history", "account_access");
    // Эти значения нужны для обновления изменённых FAQ, созданных до появления снимка поставки.
    private static final Map<String, Map<?, ?>> PREVIOUS_ACCOUNT_CARDS = Map.of(
        "punishment_evasion", Map.of(
            "aliases", List.of("Что будет за обход бана?", "Можно зайти с твинка после бана?"),
            "answer", "При обходе наказания срок на основном аккаунте удваивается, а все использованные альтернативные аккаунты и IP-адреса блокируются бессрочно."
        ),
        "account_ownership", Map.of(
            "question", "Можно ли иметь второй аккаунт или дать кому-то свой?",
            "aliases", List.of("Можно ли играть с двух аккаунтов?", "Разрешены ли твинки?", "Можно дать аккаунт другу?"),
            "answer", "Владелец отвечает за все действия с аккаунтом. Владение и использование твинков, а также передача аккаунта другим запрещены. Альтернативные аккаунты блокируют бессрочно. (п. 1.2)"
        )
    );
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

    static Loaded load(String content, String bundled, YamlConfiguration previousDefaults) {
        var defaults = PluginConfig.readYaml(bundled, "faq.yml");
        String checksum = PluginConfig.fingerprint(content);
        if (content.equals(bundled) || OLD_FAQS.contains(checksum)
            || previousDefaults != null && checksum.equals(previousDefaults.getString("faq-sha256"))) {
            return new Loaded(read(defaults), bundled);
        }

        var yaml = PluginConfig.readYaml(content, "faq.yml");
        Faq existing = read(yaml);
        var latest = indexRows(defaults);
        var previous = previousDefaults == null ? PREVIOUS_ACCOUNT_CARDS : indexRows(previousDefaults);
        var activeVariants = new HashMap<String, Map<String, Entry>>();
        existing.byWorld.forEach((world, variants) -> activeVariants.put(world, new HashMap<>(variants)));
        List<Map<?, ?>> rows = yaml.getMapList("entries");
        List<Map<?, ?>> updated = new ArrayList<>(rows.size());
        for (Map<?, ?> row : rows) {
            String id = (String) row.get("id");
            Map<?, ?> merged = mergeCard(row, latest.get(id), previous.get(id));
            var entry = existing.byId.get(id);
            if (!row.equals(merged) && indexCard(readEntry(merged, updated.size() + 1), entry, activeVariants)) {
                updated.add(merged);
            } else {
                updated.add(row);
            }
        }
        for (var entry : latest.entrySet()) {
            String id = entry.getKey();
            boolean newCard = previousDefaults == null ? NEW_CARDS_WITHOUT_SNAPSHOT.contains(id) : !previous.containsKey(id);
            if (newCard && !existing.byId.containsKey(id)) {
                Map<?, ?> row = entry.getValue();
                var card = readEntry(row, updated.size() + 1);
                var used = activeVariants.getOrDefault(card.world(), Map.of());
                List<String> aliases = card.aliases().stream().filter(alias -> !used.containsKey(QuestionText.normalize(alias))).toList();
                if (!aliases.equals(card.aliases())) {
                    Map<Object, Object> withFreeAliases = new LinkedHashMap<>(row);
                    withFreeAliases.put("aliases", aliases);
                    row = withFreeAliases;
                    card = readEntry(row, updated.size() + 1);
                }
                if (indexCard(card, null, activeVariants)) {
                    updated.add(row);
                }
            }
        }
        if (updated.equals(rows)) {
            return new Loaded(existing, content);
        }
        yaml.set("entries", updated);
        return new Loaded(read(yaml), yaml.saveToString());
    }

    private static Map<String, Map<?, ?>> indexRows(YamlConfiguration yaml) {
        Map<String, Map<?, ?>> rows = new LinkedHashMap<>();
        for (var row : yaml.getMapList("entries")) {
            rows.put((String) row.get("id"), row);
        }
        return rows;
    }

    private static Map<?, ?> mergeCard(Map<?, ?> row, Map<?, ?> standard, Map<?, ?> previous) {
        if (standard == null) {
            return row;
        }
        Map<Object, Object> updated = new LinkedHashMap<>(row);
        if (previous != null && Objects.equals(row.get("answer"), previous.get("answer"))) {
            standard.forEach((key, value) -> {
                if (Objects.equals(row.get(key), previous.get(key))) {
                    updated.put(key, value);
                }
            });
            if (row.get("aliases") instanceof List<?> customAliases && previous.get("aliases") instanceof List<?> oldAliases
                && standard.get("aliases") instanceof List<?> latestAliases && !customAliases.equals(oldAliases)) {
                List<Object> aliases = new ArrayList<>(customAliases);
                aliases.removeIf(alias -> oldAliases.contains(alias) && !latestAliases.contains(alias));
                latestAliases.stream().filter(alias -> !oldAliases.contains(alias) && !aliases.contains(alias)).forEach(aliases::add);
                updated.put("aliases", aliases);
            }
        }
        for (String field : List.of("topic", "follow-ups")) {
            if (standard.containsKey(field)) {
                updated.putIfAbsent(field, standard.get(field));
            }
        }
        if (Objects.equals(updated.get("answer"), standard.get("answer"))) {
            for (String field : List.of("case-answers", "answer-variants")) {
                if (standard.containsKey(field)) {
                    updated.putIfAbsent(field, standard.get(field));
                }
            }
        }
        return updated;
    }

    // Сохранённая формулировка администратора имеет приоритет при совпадении в том же мире.
    private static boolean indexCard(Entry entry, Entry replaced, Map<String, Map<String, Entry>> variants) {
        var inWorld = variants.computeIfAbsent(entry.world(), world -> new HashMap<>());
        if (entry.variants().stream().anyMatch(question -> inWorld.containsKey(question) && inWorld.get(question) != replaced)) {
            return false;
        }
        if (replaced != null) {
            var oldWorld = variants.get(replaced.world());
            replaced.variants().forEach(oldWorld::remove);
        }
        entry.variants().forEach(question -> inWorld.put(question, entry));
        return true;
    }

    private static Faq read(YamlConfiguration yaml) {
        List<?> rows = yaml.getList("entries");
        if (rows == null) {
            throw new IllegalArgumentException("faq.yml: ожидается список entries");
        }
        List<Entry> entries = new ArrayList<>();
        Map<String, Entry> byId = new HashMap<>();
        Map<String, Map<String, Entry>> byWorld = new HashMap<>();
        for (int index = 0; index < rows.size(); index++) {
            if (!(rows.get(index) instanceof Map<?, ?> fields)) {
                throw new IllegalArgumentException("faq.yml: запись №" + (index + 1) + " должна быть объектом");
            }
            Entry entry = readEntry(fields, index + 1);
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

    private static Entry readEntry(Map<?, ?> fields, int index) {
        String id = PluginConfig.line(fields.get("id"), "faq.yml: ID записи №" + index, 64);
        if (!id.matches("[a-z][a-z0-9_]*")) {
            throw new IllegalArgumentException("faq.yml: ID должен состоять из строчных латинских букв, цифр и подчёркиваний");
        }
        String label = "faq.yml: " + id + ".";
        String section = PluginConfig.line(fields.get("section"), label + "section", 60);
        String question = PluginConfig.line(fields.get("question"), label + "question", 240);
        String answer = PluginConfig.line(fields.get("answer"), label + "answer", PluginConfig.ANSWER_LIMIT);
        Set<String> answers = new LinkedHashSet<>();
        answers.add(answer);
        if (fields.containsKey("answer-variants")) {
            answers.addAll(readWordings(fields.get("answer-variants"), label + "answer-variants"));
        }
        List<String> wordings = List.copyOf(answers);
        CaseAnswers caseAnswers = readCaseAnswers(fields.get("case-answers"), label + "case-answers", wordings);
        String world = fields.containsKey("world") ? PluginConfig.line(fields.get("world"), label + "world", 100) : "";
        Object configuredTopic = fields.get("topic");
        String topic = configuredTopic == null ? id : PluginConfig.line(configuredTopic, label + "topic", 64);
        List<String> aliases = questions(fields.get("aliases"), label + "aliases");
        Set<String> followUps = questions(fields.get("follow-ups"), label + "follow-ups").stream()
            .map(QuestionText::normalize).collect(Collectors.toUnmodifiableSet());
        Set<String> variants = new LinkedHashSet<>();
        variants.add(QuestionText.normalize(question));
        aliases.forEach(alias -> variants.add(QuestionText.normalize(alias)));
        if (variants.contains("") || followUps.contains("")) {
            throw new IllegalArgumentException(label + "вопросы должны содержать буквы или цифры");
        }
        Set<String> terms = variants.stream().flatMap(variant -> QuestionText.terms(variant).stream())
            .collect(Collectors.toUnmodifiableSet());
        return new Entry(id, section, question, aliases, wordings, caseAnswers, world, topic, followUps,
            readExpiration(fields.get("expires-at"), label), List.copyOf(variants), terms,
            QuestionText.terms(QuestionText.normalize(answer)));
    }

    private static List<String> readWordings(Object value, String label) {
        if (value instanceof List<?> options) {
            return options.stream().map(option -> PluginConfig.line(option, label, PluginConfig.ANSWER_LIMIT)).distinct().toList();
        }
        return List.of(PluginConfig.line(value, label, PluginConfig.ANSWER_LIMIT));
    }

    private static CaseAnswers readCaseAnswers(Object value, String label, List<String> answers) {
        if (value == null) {
            return null;
        }
        if (!(value instanceof Map<?, ?> fields)) {
            throw new IllegalArgumentException(label + " должен быть объектом");
        }
        Map<CaseQuestion.Intent, List<String>> variants = new EnumMap<>(CaseQuestion.Intent.class);
        for (var intent : CaseQuestion.Intent.values()) {
            if (fields.containsKey(intent.key())) {
                List<String> options = readWordings(fields.get(intent.key()), label + "." + intent.key());
                if (options.isEmpty()) {
                    throw new IllegalArgumentException(label + "." + intent.key() + ": нужен хотя бы один ответ");
                }
                variants.put(intent, options);
            }
        }
        String note = fields.containsKey("amount-note")
            ? PluginConfig.line(fields.get("amount-note"), label + ".amount-note", PluginConfig.ANSWER_LIMIT) : "";
        if (!note.isEmpty() && variants.getOrDefault(CaseQuestion.Intent.PENALTY, answers).stream()
            .anyMatch(answer -> QuestionText.length(answer + " " + note) > PluginConfig.ANSWER_LIMIT)) {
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
        String key = QuestionText.followUpKey(question);
        List<Entry> matches = active(world, time).stream()
            .filter(entry -> entry.topic().equals(dialogue.topic())
                && entry.followUps().stream().anyMatch(alias -> QuestionText.followUpKey(alias).equals(key))).toList();
        // Без нового условия короткое уточнение относится к последней карточке, а не к соседнему правилу.
        return matches.stream().filter(entry -> entry.id().equals(dialogue.last().id())).findFirst()
            .orElseGet(() -> matches.size() == 1 && !QuestionText.genericFollowUp(key) ? matches.getFirst() : null);
    }

    boolean supportsDurationFollowUp(String topic, String world, Instant time) {
        return active(world, time).stream().filter(entry -> entry.topic().equals(topic))
            .flatMap(entry -> entry.followUps().stream()).anyMatch(QuestionText::durationCondition);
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

    record Entry(String id, String section, String question, List<String> aliases, List<String> answers, CaseAnswers caseAnswers,
                 String world, String topic, Set<String> followUps, Instant expiresAt,
                 List<String> variants, Set<String> terms, Set<String> answerTerms) {
        String answer() {
            return answers.getFirst();
        }

        List<String> answersFor(String question) {
            return caseAnswers == null ? answers : answersFor(CaseQuestion.intentFor(question, id), CaseQuestion.hasAmount(question));
        }

        List<String> answersFor(CaseQuestion.Intent intent, boolean amount) {
            if (caseAnswers == null || intent == null) {
                return answers;
            }
            List<String> choices = caseAnswers.variants().getOrDefault(intent, answers);
            return amount && intent == CaseQuestion.Intent.PENALTY && !caseAnswers.amountNote().isEmpty()
                ? choices.stream().map(text -> text + " " + caseAnswers.amountNote()).toList() : choices;
        }

        boolean active(String queryWorld, Instant time) {
            return (world.isEmpty() || world.equals(queryWorld)) && (expiresAt == null || time.isBefore(expiresAt));
        }

        boolean isModRule() {
            return topic.equals("mods") || section.equals("Моды и ресурспаки");
        }
    }

    private record CaseAnswers(Map<CaseQuestion.Intent, List<String>> variants, String amountNote) {
    }

    record Loaded(Faq faq, String text) {
    }

    private record Scored(Entry entry, int score) {
    }
}
