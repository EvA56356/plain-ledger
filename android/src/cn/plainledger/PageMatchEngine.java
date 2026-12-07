package cn.plainledger;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.regex.Pattern;

/** Routes Activity names using the bundled, offline payment page rules. */
public final class PageMatchEngine {
    public static final class MatchResult {
        public final int pageType;
        public final boolean skip;
        public final boolean immediate;
        public final int paySource;
        public final String pkg;
        public final String className;

        private MatchResult(int pageType, boolean skip, int paySource, String pkg, String className) {
            this.pageType = pageType;
            this.skip = skip;
            this.immediate = pageType == 501 || pageType == 253;
            this.paySource = paySource;
            this.pkg = pkg;
            this.className = className;
        }
    }

    private static final String NORMAL_SKIP = "normalSkip";
    private static final String ALIPAY_SKIP = "alipaySkip";
    private final Map<String, PackageRules> packages;
    private final Set<String> supportedPackages;
    private String transitionPackage, transitionClass;
    private int currPageType, pageTypeBeforeTransition, paySource, waitingSkipCount;
    private long lastPageChangeTime, skipIntervalTime;

    private PageMatchEngine(Map<String, PackageRules> packages) {
        this.packages = packages;
        Set<String> names = new LinkedHashSet<>(packages.keySet());
        names.remove(ALIPAY_SKIP);
        names.remove(NORMAL_SKIP);
        supportedPackages = Collections.unmodifiableSet(names);
    }

    public static PageMatchEngine fromJson(String json) {
        Map<String, PackageRules> packages = new LinkedHashMap<>();
        for (Map.Entry<String, Object> entry : object(new Json(json).read()).entrySet()) {
            packages.put(entry.getKey(), new PackageRules(object(entry.getValue())));
        }
        return new PageMatchEngine(packages);
    }

    public static PageMatchEngine empty() {
        return new PageMatchEngine(Collections.emptyMap());
    }

    public Set<String> supportedPackages() { return supportedPackages; }

    public static boolean isConsumablePage(int pageType) { return pageType > 0 && pageType != 207; }

    public synchronized int currentPageType() { return currPageType; }

    public synchronized void reset() {
        transitionPackage = transitionClass = null;
        currPageType = pageTypeBeforeTransition = paySource = waitingSkipCount = 0;
        lastPageChangeTime = skipIntervalTime = 0;
    }

    public synchronized MatchResult match(String pkg, String className, long uptimeMs) {
        boolean samePage = Objects.equals(pkg, transitionPackage) && Objects.equals(className, transitionClass);
        int previous = samePage ? pageTypeBeforeTransition : currPageType;
        PackageRules rules = supportedPackages.contains(pkg) ? packages.get(pkg) : null;
        Rule rule = find(rules, className, previous);
        if (rule == null && ((rules != null && find(packages.get(rules.skipKey), className, previous) != null)
                || find(packages.get(NORMAL_SKIP), className, previous) != null)) {
            return new MatchResult(-1, true, paySource, pkg, className);
        }

        int pageType = rule == null ? 0 : rule.pageTypeFrom(previous);
        if (pageType == -1) return new MatchResult(-1, true, paySource, pkg, className);
        if (!samePage) {
            transitionPackage = pkg;
            transitionClass = className;
            pageTypeBeforeTransition = previous;
            lastPageChangeTime = uptimeMs;
            skipIntervalTime = rule == null ? 0 : rule.diffTime;
            waitingSkipCount = skipIntervalTime > 0 ? rule.skipCount : 0;
        }
        currPageType = pageType;
        if (rule != null && rule.paySource >= 0) paySource = rule.paySource;
        else if (rules == null || rules.resetPaySource) paySource = 0;
        if (waitingSkipCount > 0 && uptimeMs - lastPageChangeTime <= skipIntervalTime) {
            waitingSkipCount--;
            return new MatchResult(pageType, true, paySource, pkg, className);
        }
        waitingSkipCount = 0;
        return new MatchResult(pageType, false, paySource, pkg, className);
    }

    private static Rule find(PackageRules rules, String className, int previous) {
        if (rules == null || className == null || className.isEmpty()) return null;
        Rule exact = rules.exact.get(className);
        if (exact != null) return exact;
        for (Rule rule : rules.prefixes) {
            if (className.startsWith(rule.content) && rule.appliesFrom(previous)) return rule;
        }
        for (Rule rule : rules.patterns) {
            if (rule.appliesFrom(previous) && rule.pattern.matcher(className).matches()) return rule;
        }
        return null;
    }

    private static final class PackageRules {
        final Map<String, Rule> exact = new LinkedHashMap<>();
        final List<Rule> prefixes, patterns;
        final boolean resetPaySource;
        final String skipKey;

        PackageRules(Map<String, Object> data) {
            for (Map.Entry<String, Object> entry : object(data.get("equals")).entrySet()) {
                exact.put(entry.getKey(), new Rule(object(entry.getValue()), false));
            }
            prefixes = ruleList(data.get("startsWith"), false);
            patterns = ruleList(data.get("pattern"), true);
            resetPaySource = Boolean.TRUE.equals(data.get("isResetPaySource"));
            skipKey = (String) data.get("skipKey");
        }

        private static List<Rule> ruleList(Object data, boolean regex) {
            if (data == null) return Collections.emptyList();
            List<Rule> rules = new ArrayList<>();
            for (Object item : (List<?>) data) {
                Rule rule = new Rule(object(item), regex);
                if (!rule.content.isEmpty()) rules.add(rule);
            }
            return rules;
        }
    }

    private static final class Rule {
        final int pageType, fromPageType, varyPageType, paySource, skipCount, diffTime;
        final String content;
        final Pattern pattern;

        Rule(Map<String, Object> data, boolean regex) {
            pageType = number(data, "pageType", 0);
            fromPageType = number(data, "currPageType", 0);
            varyPageType = number(data, "varyPageType", 0);
            paySource = number(data, "paySource", -1);
            skipCount = number(data, "skipCount", 0);
            diffTime = number(data, "diffTime", 0);
            content = (String) data.getOrDefault("content", "");
            pattern = regex ? Pattern.compile(content) : null;
        }

        // Contextual prefixes with a skip/empty fallback leave later rules eligible.
        boolean appliesFrom(int previous) {
            return fromPageType == 0 || varyPageType > 0 || previous == fromPageType;
        }

        int pageTypeFrom(int previous) {
            if (fromPageType == 0) return pageType;
            if (varyPageType > 0) return previous == fromPageType ? varyPageType : pageType;
            return previous == fromPageType ? pageType : varyPageType;
        }
    }

    private static int number(Map<String, Object> data, String key, int fallback) {
        Object value = data.get(key);
        return value == null ? fallback : ((Number) value).intValue();
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> object(Object value) {
        if (value == null) return Collections.emptyMap();
        if (!(value instanceof Map)) throw new IllegalArgumentException("Expected a page rule object");
        return (Map<String, Object>) value;
    }

    /** JSON reader for rule objects, arrays, strings, integers and literals. */
    private static final class Json {
        private final String source;
        private int index;

        Json(String source) { this.source = source; }

        Object read() {
            Object root = value();
            space();
            if (index != source.length()) throw invalid();
            return root;
        }

        private Object value() {
            if (take('{')) {
                Map<String, Object> map = new LinkedHashMap<>();
                if (take('}')) return map;
                do {
                    String key = string();
                    expect(':');
                    map.put(key, value());
                } while (take(','));
                expect('}');
                return map;
            }
            if (take('[')) {
                List<Object> list = new ArrayList<>();
                if (take(']')) return list;
                do list.add(value()); while (take(','));
                expect(']');
                return list;
            }
            if (index < source.length() && source.charAt(index) == '"') return string();
            int start = index;
            while (index < source.length() && ",]} \t\r\n".indexOf(source.charAt(index)) < 0) index++;
            String literal = source.substring(start, index);
            switch (literal) {
                case "null": return null;
                case "true": return true;
                case "false": return false;
                default:
                    try { return Integer.valueOf(literal); }
                    catch (NumberFormatException e) { throw invalid(); }
            }
        }

        private String string() {
            expect('"');
            StringBuilder value = new StringBuilder();
            while (index < source.length()) {
                char ch = source.charAt(index++);
                if (ch == '"') return value.toString();
                if (ch < ' ') throw invalid();
                if (ch != '\\') { value.append(ch); continue; }
                if (index == source.length()) throw invalid();
                char escape = source.charAt(index++);
                if (escape == 'u') {
                    if (index + 4 > source.length()) throw invalid();
                    try { value.append((char) Integer.parseInt(source.substring(index, index + 4), 16)); }
                    catch (NumberFormatException e) { throw invalid(); }
                    index += 4;
                } else {
                    int symbol = "\"\\/bfnrt".indexOf(escape);
                    if (symbol < 0) throw invalid();
                    value.append("\"\\/\b\f\n\r\t".charAt(symbol));
                }
            }
            throw invalid();
        }

        private void space() {
            while (index < source.length() && " \t\r\n".indexOf(source.charAt(index)) >= 0) index++;
        }

        private boolean take(char ch) {
            space();
            if (index == source.length() || source.charAt(index) != ch) return false;
            index++;
            return true;
        }

        private void expect(char ch) { if (!take(ch)) throw invalid(); }
        private IllegalArgumentException invalid() { return new IllegalArgumentException("Invalid page rule JSON at " + index); }
    }
}
