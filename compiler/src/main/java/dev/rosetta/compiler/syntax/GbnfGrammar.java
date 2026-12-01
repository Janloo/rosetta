package dev.rosetta.compiler.syntax;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Loads and validates {@code /grammar/rosetta-v0.1.gbnf} used for constrained LLM decoding
 * (EU AI Act Art. 15 deterministic anti-hallucination syntax gate).
 */
public final class GbnfGrammar {

    public static final String RESOURCE_PATH = "/grammar/rosetta-v0.1.gbnf";

    private static final Pattern RULE_LINE = Pattern.compile("^([a-z][a-z0-9-]*)\\s*::=\\s*(.+)$");
    private static final Pattern NON_TERMINAL_REF = Pattern.compile("(?<![\"A-Za-z0-9_-])([a-z][a-z0-9-]*)(?![\"A-Za-z0-9_-])");

    private final String rawText;
    private final Map<String, String> rules;

    private GbnfGrammar(String rawText, Map<String, String> rules) {
        this.rawText = rawText;
        this.rules = Collections.unmodifiableMap(new LinkedHashMap<>(rules));
    }

    public static GbnfGrammar loadDefault() {
        try (InputStream in = GbnfGrammar.class.getResourceAsStream(RESOURCE_PATH)) {
            if (in == null) {
                throw new IllegalStateException("Missing grammar resource: " + RESOURCE_PATH);
            }
            String text = new String(in.readAllBytes(), StandardCharsets.UTF_8).replace("\r\n", "\n");
            return parse(text);
        } catch (IOException ex) {
            throw new IllegalStateException("Failed reading grammar resource: " + RESOURCE_PATH, ex);
        }
    }

    public static GbnfGrammar parse(String gbnfText) {
        Map<String, String> rules = new LinkedHashMap<>();
        String currentName = null;
        StringBuilder currentBody = new StringBuilder();

        for (String line : gbnfText.split("\n")) {
            String trimmed = line.trim();
            if (trimmed.isEmpty() || trimmed.startsWith("#")) {
                continue;
            }
            Matcher m = RULE_LINE.matcher(trimmed);
            if (m.matches()) {
                if (currentName != null) {
                    rules.put(currentName, currentBody.toString().trim());
                }
                currentName = m.group(1);
                currentBody.setLength(0);
                currentBody.append(m.group(2));
            } else if (currentName != null && trimmed.startsWith("|")) {
                currentBody.append(' ').append(trimmed);
            } else {
                throw new IllegalArgumentException("Malformed GBNF line: " + line);
            }
        }
        if (currentName != null) {
            rules.put(currentName, currentBody.toString().trim());
        }
        if (!rules.containsKey("root")) {
            throw new IllegalArgumentException("GBNF grammar missing mandatory 'root' rule");
        }
        GbnfGrammar grammar = new GbnfGrammar(gbnfText, rules);
        grammar.validateAllReferencesResolved();
        return grammar;
    }

    public String rawText() {
        return rawText;
    }

    public Map<String, String> rules() {
        return rules;
    }

    public boolean hasRule(String name) {
        return rules.containsKey(name);
    }

    public Set<String> validateAllReferencesResolved() {
        Set<String> unresolved = new LinkedHashSet<>();
        for (Map.Entry<String, String> entry : rules.entrySet()) {
            String stripped = stripQuotedAndCharClasses(entry.getValue());
            Matcher m = NON_TERMINAL_REF.matcher(stripped);
            while (m.find()) {
                String ref = m.group(1);
                if (!rules.containsKey(ref)) {
                    unresolved.add(ref);
                }
            }
        }
        if (!unresolved.isEmpty()) {
            throw new IllegalStateException("Unresolved GBNF non-terminals: " + unresolved);
        }
        return rules.keySet();
    }

    private static String stripQuotedAndCharClasses(String rhs) {
        StringBuilder sb = new StringBuilder(rhs.length());
        boolean inQuote = false;
        boolean inBracket = false;
        for (int i = 0; i < rhs.length(); i++) {
            char c = rhs.charAt(i);
            if (c == '\\' && i + 1 < rhs.length()) {
                i++;
                continue;
            }
            if (!inBracket && c == '"') {
                inQuote = !inQuote;
                sb.append(' ');
                continue;
            }
            if (!inQuote && c == '[') {
                inBracket = true;
                sb.append(' ');
                continue;
            }
            if (!inQuote && c == ']') {
                inBracket = false;
                sb.append(' ');
                continue;
            }
            if (!inQuote && !inBracket) {
                sb.append(c);
            }
        }
        return sb.toString();
    }
}
