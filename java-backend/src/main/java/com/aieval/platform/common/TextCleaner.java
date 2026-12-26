package com.aieval.platform.common;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * PDF text cleaning and structure-aware chunking utilities ported from the Python RAG generator.
 */
public final class TextCleaner {

    public static final int DEFAULT_CHUNK_SIZE = 900;
    public static final int DEFAULT_OVERLAP = 120;
    public static final double LOW_INFORMATION_THRESHOLD = 0.35;

    private static final Pattern PAGE_LINE_PATTERN =
            Pattern.compile("^\\s*第?\\s*\\d+\\s*页(?:\\s*/\\s*共?\\s*\\d+\\s*页)?\\s*$");
    private static final Pattern DATE_PATTERN =
            Pattern.compile("\\d{4}\\s*年\\s*\\d{1,2}\\s*月\\s*\\d{1,2}\\s*日");
    private static final Pattern SECTION_NUMBER_PATTERN = Pattern.compile("^\\d+(?:\\.\\d+){1,4}$");
    private static final Pattern OCR_GARBLED_PATTERN = Pattern.compile("[A-Za-z]{2,}\\s*[A-Za-z]{2,}");
    private static final Pattern STRUCTURED_HEADING_PATTERN =
            Pattern.compile("^\\s*(\\d+(?:\\.\\d+){1,5})(?:[.、．])?\\s*(.+?)\\s*$");
    private static final Pattern STRUCTURED_HEADING_NUMBER_PATTERN =
            Pattern.compile("^\\s*(\\d+(?:\\.\\d+){1,5})\\s*$");
    private static final Pattern CJK_CHAR_PATTERN = Pattern.compile("[\\u4e00-\\u9fff]");
    private static final Pattern ASCII_CHAR_PATTERN = Pattern.compile("[A-Za-z]");
    private static final Pattern DIGIT_PATTERN = Pattern.compile("\\d");
    private static final Pattern PUNCTUATION_PATTERN = Pattern.compile("[^A-Za-z0-9\\u4e00-\\u9fff]");
    private static final Pattern CJK_OR_ASCII_4_PATTERN = Pattern.compile("[\\u4e00-\\u9fffA-Za-z]{4,}");
    private static final Pattern CJK_OR_ASCII_2_PATTERN = Pattern.compile("[\\u4e00-\\u9fffA-Za-z]{2,}");
    private static final Pattern SENTENCE_MARKER_PATTERN = Pattern.compile("[。！？.!?；;:：]");
    private static final Pattern HALF_SENTENCE_TAIL_PATTERN = Pattern.compile("(因|为|及|等|并|或|由|按)$");
    private static final Pattern RULE_KEYWORD_PATTERN =
            Pattern.compile("(步骤|流程|注意事项|条件|规则|要求|说明|如下|适用|负责|应当|可以|不得)");
    private static final Pattern STRUCTURE_HINT_PATTERN =
            Pattern.compile("(步骤|流程|注意事项|条件|规则|要求|说明|例如)");
    private static final Pattern WHITESPACE_PATTERN = Pattern.compile("\\s+");

    private static final List<String> REVISION_META_KEYWORDS = List.of(
            "编制", "文件编号", "版本号", "更改页码", "更改条款号",
            "新建/修订", "审核人", "批准", "修订日期", "备注");
    private static final List<String> FORM_SECTION_MARKERS = List.of(
            "回执", "回条", "家长签名", "学生姓名", "签字", "签名", "报名缴费",
            "由此进入", "班主任", "不需要据下", "我已认真阅读", "我的孩子将参加",
            "原因不能参加", "在家学习", "到校学习", "安全管理");
    private static final List<String> LENGTH_CUT_SEPARATORS = List.of("\n", "。", "；", ".", ";", "，", ",", " ");
    private static final Set<String> QUESTION_SENTENCE_MARKERS = Set.of("。", "！", "？", ".", "!", "?", ";", "\n");

    private TextCleaner() {
    }

    public static String normalizeLine(String line) {
        return WHITESPACE_PATTERN.matcher(line == null ? "" : line.strip()).replaceAll(" ");
    }

    public static boolean isLowInformationText(String text) {
        return qualityScore(text) < LOW_INFORMATION_THRESHOLD;
    }

    public static Map<String, Object> evaluateChunkQuality(String text) {
        String normalizedText = normalizeLine(text);
        String compact = WHITESPACE_PATTERN.matcher(normalizedText).replaceAll("");
        int cjkChars = countMatches(CJK_CHAR_PATTERN, compact);
        int wordChars = countMatches(ASCII_CHAR_PATTERN, compact);
        int digits = countMatches(DIGIT_PATTERN, compact);
        int sentenceMarkers = countMatches(SENTENCE_MARKER_PATTERN, text == null ? "" : text);
        List<String> reasons = new ArrayList<>();
        double score = 1.0;

        if (looksLikeHeaderFooter(normalizedText)) {
            return qualityResult(0.0, "filtered", List.of("页眉页脚/页码噪声"));
        }
        if (looksLikeRevisionMetadata(normalizedText)) {
            return qualityResult(0.05, "filtered", List.of("制度修订记录或版本元信息"));
        }
        if (looksLikeFormMarker(normalizedText)) {
            return qualityResult(0.05, "filtered", List.of("表单/回执字段"));
        }
        if (looksLikeOcrGarbled(normalizedText)) {
            return qualityResult(0.15, "filtered", List.of("OCR 乱码或低可读文本"));
        }

        if (compact.length() < 40) {
            score -= 0.45;
            reasons.add("文本过短");
        } else if (compact.length() < 90) {
            score -= 0.15;
            reasons.add("信息量偏少");
        }

        if (cjkChars < 12 && wordChars < 24) {
            score -= 0.25;
            reasons.add("正文特征较弱");
        }

        if (digits >= Math.max(8, (int) (compact.length() * 0.28)) && sentenceMarkers == 0) {
            score -= 0.2;
            reasons.add("编号/数字占比偏高");
        }

        if (sentenceMarkers == 0 && compact.length() < 140) {
            score -= 0.15;
            reasons.add("缺少完整句子");
        }

        if (compact.length() < 220 && find(HALF_SENTENCE_TAIL_PATTERN, compact)) {
            score -= 0.2;
            reasons.add("疑似半句尾段");
        }

        if (find(RULE_KEYWORD_PATTERN, normalizedText)) {
            score += 0.12;
            reasons.add("包含规则/流程型正文");
        }

        if (compact.length() >= 220) {
            score += 0.08;
            reasons.add("正文信息较充足");
        }

        score = Math.max(0.0, Math.min(1.0, Math.round(score * 100) / 100.0));
        String label;
        if (score >= 0.75) {
            label = "good";
        } else if (score >= 0.45) {
            label = "medium";
        } else if (score >= 0.2) {
            label = "low";
        } else {
            label = "filtered";
        }
        return qualityResult(score, label, reasons.isEmpty() ? List.of("普通正文") : reasons);
    }

    public static double qualityScore(String text) {
        Number score = (Number) evaluateChunkQuality(text).get("score");
        return score == null ? 0.0 : score.doubleValue();
    }

    public static int suggestQuestionCountForChunk(String content) {
        String text = content == null ? "" : content.strip();
        if (text.isEmpty()) {
            return 0;
        }
        if (qualityScore(text) < LOW_INFORMATION_THRESHOLD) {
            return 0;
        }
        double lengthScore = Math.min(2.2, text.length() / 550.0);
        int sentenceCount = Math.max(1, countQuestionSentenceMarkers(text));
        double structureBonus = find(STRUCTURE_HINT_PATTERN, text) ? 0.35 : 0.0;
        double density = lengthScore
                + Math.min(0.8, sentenceCount / 12.0)
                + structureBonus
                + qualityScore(text) * 0.35;
        return density >= 2.1 ? 2 : 1;
    }

    public static List<String> splitIntoChunks(String text) {
        return splitIntoChunks(text, DEFAULT_CHUNK_SIZE, DEFAULT_OVERLAP);
    }

    public static List<String> splitIntoChunks(String text, int chunkSize, int overlap) {
        String cleaned = (text == null ? "" : text.replace("\r\n", "\n")).strip();
        if (cleaned.isEmpty()) {
            return List.of();
        }
        List<String> structuredChunks = splitStructuredChunks(cleaned, chunkSize, overlap);
        if (!structuredChunks.isEmpty()) {
            return structuredChunks;
        }
        if (cleaned.length() <= chunkSize) {
            return List.of(cleaned);
        }
        return lengthChunkText(cleaned, chunkSize, overlap);
    }

    public static String cleanPdfText(List<String> pageTexts) {
        if (pageTexts == null || pageTexts.isEmpty()) {
            return "";
        }
        List<List<String>> perPageLines = new ArrayList<>();
        Map<String, Integer> frequency = new HashMap<>();
        for (String pageText : pageTexts) {
            List<String> lines = new ArrayList<>();
            for (String rawLine : (pageText == null ? "" : pageText).split("\\R", -1)) {
                String line = normalizeLine(rawLine);
                if (!line.isEmpty()) {
                    lines.add(line);
                }
            }
            perPageLines.add(lines);
            for (String line : Set.copyOf(lines)) {
                frequency.merge(line, 1, Integer::sum);
            }
        }
        Set<String> repeatedLines = new java.util.HashSet<>();
        for (Map.Entry<String, Integer> entry : frequency.entrySet()) {
            if (entry.getValue() >= 2 && entry.getValue() / (double) Math.max(1, pageTexts.size()) >= 0.5) {
                repeatedLines.add(entry.getKey());
            }
        }

        List<String> cleanedPages = new ArrayList<>();
        for (List<String> lines : perPageLines) {
            List<String> filtered = new ArrayList<>();
            for (String line : lines) {
                if (!isPdfNoiseLine(line, repeatedLines)
                        && !looksLikeFormMarker(line)
                        && !looksLikeOcrGarbled(line)) {
                    filtered.add(line);
                }
            }
            String pageText = String.join("\n", pruneFormTail(filtered)).strip();
            if (!pageText.isEmpty()) {
                cleanedPages.add(pageText);
            }
        }
        return String.join("\n\n", cleanedPages).strip();
    }

    private static boolean looksLikeHeaderFooter(String text) {
        String normalized = normalizeLine(text);
        String compact = WHITESPACE_PATTERN.matcher(normalized).replaceAll("");
        if (normalized.isEmpty()) {
            return true;
        }
        if (PAGE_LINE_PATTERN.matcher(normalized).matches()) {
            return true;
        }
        if (normalized.contains("第") && normalized.contains("页") && find(DATE_PATTERN, normalized)) {
            return true;
        }
        if (SECTION_NUMBER_PATTERN.matcher(compact).matches()) {
            return true;
        }
        if (find(DATE_PATTERN, normalized) && normalized.length() <= 40) {
            return true;
        }
        return compact.length() <= 12 && !find(CJK_OR_ASCII_4_PATTERN, compact);
    }

    private static boolean looksLikeRevisionMetadata(String text) {
        String normalized = normalizeLine(text);
        int keywordHits = 0;
        for (String keyword : REVISION_META_KEYWORDS) {
            if (normalized.contains(keyword)) {
                keywordHits++;
            }
        }
        if (normalized.length() <= 180 && keywordHits >= 2) {
            return true;
        }
        if (normalized.length() <= 180 && normalized.startsWith("注：1.") && normalized.contains("修订")) {
            return true;
        }
        if (normalized.length() <= 180 && normalized.startsWith("注：")
                && (normalized.contains("修订") || normalized.contains("审核") || normalized.contains("批准"))) {
            return true;
        }
        return normalized.length() <= 180 && normalized.matches("^\\d+\\..*")
                && (normalized.contains("修订") || normalized.contains("审核") || normalized.contains("批准"));
    }

    private static boolean looksLikeFormMarker(String text) {
        String normalized = normalizeLine(text);
        for (String marker : FORM_SECTION_MARKERS) {
            if (normalized.contains(marker)) {
                return true;
            }
        }
        return false;
    }

    private static boolean looksLikeOcrGarbled(String text) {
        String normalized = normalizeLine(text);
        if (normalized.isEmpty()) {
            return true;
        }
        String compact = WHITESPACE_PATTERN.matcher(normalized).replaceAll("");
        int cjkChars = countMatches(CJK_CHAR_PATTERN, compact);
        int asciiChars = countMatches(ASCII_CHAR_PATTERN, compact);
        int digits = countMatches(DIGIT_PATTERN, compact);
        int punctuation = countMatches(PUNCTUATION_PATTERN, compact);
        if (asciiChars >= 6 && cjkChars <= 4 && digits <= 2) {
            return true;
        }
        if (find(OCR_GARBLED_PATTERN, normalized) && cjkChars <= 6) {
            return true;
        }
        return punctuation >= Math.max(4, compact.length() * 0.25) && cjkChars <= 6;
    }

    private static List<String> pruneFormTail(List<String> lines) {
        if (lines.isEmpty()) {
            return lines;
        }
        Integer markerIndex = null;
        int skipUntil = Math.max(3, (int) (lines.size() * 0.4));
        for (int index = 0; index < lines.size(); index++) {
            if (index < skipUntil) {
                continue;
            }
            if (looksLikeFormMarker(lines.get(index))) {
                markerIndex = index;
                break;
            }
        }
        return markerIndex == null ? lines : new ArrayList<>(lines.subList(0, markerIndex));
    }

    private static boolean isPdfNoiseLine(String line, Set<String> repeatedLines) {
        String normalized = normalizeLine(line);
        if (normalized.isEmpty()) {
            return true;
        }
        if (looksLikeHeaderFooter(normalized) || looksLikeRevisionMetadata(normalized)) {
            return true;
        }
        if (repeatedLines.contains(normalized) && normalized.length() <= 120) {
            return true;
        }
        String compact = WHITESPACE_PATTERN.matcher(normalized).replaceAll("");
        return compact.length() <= 8 && !find(CJK_OR_ASCII_4_PATTERN, compact);
    }

    private static Map<String, Object> qualityResult(double score, String label, List<String> reasons) {
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("score", score);
        result.put("label", label);
        result.put("reasons", reasons);
        return result;
    }

    private static boolean find(Pattern pattern, String text) {
        return pattern.matcher(text == null ? "" : text).find();
    }

    private static int countMatches(Pattern pattern, String text) {
        Matcher matcher = pattern.matcher(text == null ? "" : text);
        int count = 0;
        while (matcher.find()) {
            count++;
        }
        return count;
    }

    private static int countQuestionSentenceMarkers(String text) {
        int count = 0;
        for (int index = 0; index < text.length(); index++) {
            if (QUESTION_SENTENCE_MARKERS.contains(String.valueOf(text.charAt(index)))) {
                count++;
            }
        }
        return count;
    }

    private static Map<String, Object> makeSectionNode(String number, String headingLine) {
        Map<String, Object> node = new LinkedHashMap<>();
        node.put("number", number);
        node.put("heading_line", headingLine == null ? "" : headingLine.strip());
        node.put("body_lines", new ArrayList<String>());
        node.put("children", new ArrayList<Map<String, Object>>());
        return node;
    }

    @SuppressWarnings("unchecked")
    private static String nodeText(Map<String, Object> node) {
        List<String> lines = new ArrayList<>();
        Object heading = node.get("heading_line");
        if (heading != null && !String.valueOf(heading).isBlank()) {
            lines.add(String.valueOf(heading));
        }
        Object bodyLines = node.get("body_lines");
        if (bodyLines instanceof List<?> list) {
            for (Object line : list) {
                lines.add(String.valueOf(line));
            }
        }
        return String.join("\n", lines.stream().filter(line -> !line.isBlank()).toList()).strip();
    }

    private static boolean isValidStructuredHeading(String number, String title) {
        String titleText = normalizeLine(title);
        String compact = WHITESPACE_PATTERN.matcher(titleText).replaceAll("");
        if (compact.isEmpty()) {
            return false;
        }
        if (looksLikeRevisionMetadata(number + " " + titleText)) {
            return false;
        }
        if (looksLikeFormMarker(titleText)) {
            return false;
        }
        return compact.length() > 2 || find(CJK_OR_ASCII_2_PATTERN, compact);
    }

    private static Map<String, Object> parseStructuredSections(String text) {
        Map<String, Object> root = makeSectionNode("", "");
        Map<String, Object> current = root;
        List<LevelNode> stack = new ArrayList<>();
        stack.add(new LevelNode(0, root));
        String pendingHeadingNumber = null;

        for (String rawLine : text.split("\\R", -1)) {
            String line = normalizeLine(rawLine);
            if (line.isEmpty()) {
                continue;
            }

            Matcher onlyNumber = STRUCTURED_HEADING_NUMBER_PATTERN.matcher(line);
            if (onlyNumber.matches()) {
                pendingHeadingNumber = onlyNumber.group(1);
                continue;
            }

            if (pendingHeadingNumber != null) {
                if (isValidStructuredHeading(pendingHeadingNumber, line)) {
                    String number = pendingHeadingNumber;
                    int level = levelOf(number);
                    Map<String, Object> node = makeSectionNode(number, number + " " + line);
                    while (!stack.isEmpty() && stack.get(stack.size() - 1).level() >= level) {
                        stack.remove(stack.size() - 1);
                    }
                    Map<String, Object> parent = stack.isEmpty() ? root : stack.get(stack.size() - 1).node();
                    addChild(parent, node);
                    stack.add(new LevelNode(level, node));
                    current = node;
                    pendingHeadingNumber = null;
                    continue;
                }
                addBodyLine(current, pendingHeadingNumber);
                pendingHeadingNumber = null;
            }

            Matcher matched = STRUCTURED_HEADING_PATTERN.matcher(line);
            if (matched.matches() && isValidStructuredHeading(matched.group(1), matched.group(2))) {
                String number = matched.group(1);
                String title = matched.group(2).strip();
                int level = levelOf(number);
                Map<String, Object> node = makeSectionNode(number, number + " " + title);
                while (!stack.isEmpty() && stack.get(stack.size() - 1).level() >= level) {
                    stack.remove(stack.size() - 1);
                }
                Map<String, Object> parent = stack.isEmpty() ? root : stack.get(stack.size() - 1).node();
                addChild(parent, node);
                stack.add(new LevelNode(level, node));
                current = node;
                continue;
            }

            addBodyLine(current, line);
        }

        if (pendingHeadingNumber != null) {
            addBodyLine(current, pendingHeadingNumber);
        }
        return root;
    }

    private static int levelOf(String number) {
        return number.split("\\.", -1).length;
    }

    @SuppressWarnings("unchecked")
    private static void addChild(Map<String, Object> parent, Map<String, Object> child) {
        ((List<Map<String, Object>>) parent.get("children")).add(child);
    }

    @SuppressWarnings("unchecked")
    private static void addBodyLine(Map<String, Object> node, String line) {
        ((List<String>) node.get("body_lines")).add(line);
    }

    private static boolean nodeIsSubstantive(Map<String, Object> node) {
        String text = nodeText(node);
        String compact = WHITESPACE_PATTERN.matcher(text).replaceAll("");
        return !text.isEmpty() && compact.length() >= 24 && !isLowInformationText(text);
    }

    @SuppressWarnings("unchecked")
    private static void collectStructuredSectionEntries(
            Map<String, Object> node,
            List<String> contextHeadings,
            List<Map<String, Object>> entries) {
        String nodeText = nodeText(node);
        Object numberValue = node.get("number");
        String number = numberValue == null ? "" : String.valueOf(numberValue);
        String parentKey;
        if (!number.isEmpty()) {
            int lastDot = number.lastIndexOf('.');
            parentKey = lastDot >= 0 ? number.substring(0, lastDot) : number;
        } else {
            parentKey = "intro";
        }

        Object headingValue = node.get("heading_line");
        String heading = headingValue == null ? "" : String.valueOf(headingValue);
        List<?> children = (List<?>) node.get("children");
        if (!heading.isBlank() && children.isEmpty()) {
            addEntry(entries, number.isEmpty() ? "intro" : number, parentKey, joinWithContext(contextHeadings, nodeText));
            return;
        }

        List<String> nextContext = new ArrayList<>(contextHeadings);
        if (!heading.isBlank()) {
            nextContext.add(heading);
            if (nodeIsSubstantive(node)) {
                addEntry(entries, number.isEmpty() ? "intro" : number, parentKey, joinWithContext(contextHeadings, nodeText));
            }
        }
        for (Object child : children) {
            collectStructuredSectionEntries((Map<String, Object>) child, nextContext, entries);
        }
    }

    private static String joinWithContext(List<String> contextHeadings, String nodeText) {
        int fromIndex = Math.max(0, contextHeadings.size() - 2);
        List<String> lines = new ArrayList<>(contextHeadings.subList(fromIndex, contextHeadings.size()));
        lines.add(nodeText);
        return String.join("\n", lines.stream().filter(line -> !line.isBlank()).toList()).strip();
    }

    private static void addEntry(
            List<Map<String, Object>> entries,
            String number,
            String parentKey,
            String text) {
        Map<String, Object> entry = new LinkedHashMap<>();
        entry.put("number", number);
        entry.put("parent_key", parentKey);
        entry.put("text", text);
        entries.add(entry);
    }

    @SuppressWarnings("unchecked")
    private static List<String> splitStructuredChunks(String text, int chunkSize, int overlap) {
        Map<String, Object> root = parseStructuredSections(text);
        List<Map<String, Object>> entries = new ArrayList<>();

        Object bodyLines = root.get("body_lines");
        String introText = bodyLines instanceof List<?> list
                ? String.join("\n", list.stream().map(String::valueOf).toList()).strip()
                : "";
        if (!introText.isEmpty() && !isLowInformationText(introText)) {
            addEntry(entries, "intro", "intro", introText);
        }
        for (Object child : (List<?>) root.get("children")) {
            collectStructuredSectionEntries((Map<String, Object>) child, List.of(), entries);
        }

        entries.removeIf(entry -> entry.get("text") == null || String.valueOf(entry.get("text")).isBlank());
        if (entries.size() < 2) {
            return List.of();
        }

        String firstNumber = String.valueOf(entries.get(0).get("number"));
        String firstText = String.valueOf(entries.get(0).get("text"));
        if (entries.size() >= 2 && "intro".equals(firstNumber)
                && WHITESPACE_PATTERN.matcher(firstText).replaceAll("").length()
                < Math.max(80, (int) (chunkSize * 0.18))) {
            String secondText = String.valueOf(entries.get(1).get("text"));
            entries.get(1).put("text", (firstText.stripTrailing() + "\n" + secondText.stripLeading()).strip());
            entries.remove(0);
        }

        List<String> merged = new ArrayList<>();
        Map<String, Object> current = new LinkedHashMap<>(entries.get(0));
        for (int index = 1; index < entries.size(); index++) {
            Map<String, Object> entry = entries.get(index);
            int currentLength = String.valueOf(current.get("text")).length();
            int nextLength = String.valueOf(entry.get("text")).length();
            boolean sameParent = java.util.Objects.equals(current.get("parent_key"), entry.get("parent_key"));
            boolean shouldMerge = sameParent
                    && (currentLength < Math.max(320, (int) (chunkSize * 0.38))
                    || nextLength < Math.max(180, (int) (chunkSize * 0.22)))
                    && currentLength + nextLength <= (int) (chunkSize * 1.35);
            if (shouldMerge) {
                current.put("text", mergeStructuredEntryText(String.valueOf(current.get("text")), String.valueOf(entry.get("text"))));
            } else {
                merged.add(String.valueOf(current.get("text")));
                current = new LinkedHashMap<>(entry);
            }
        }
        merged.add(String.valueOf(current.get("text")));

        List<String> finalChunks = new ArrayList<>();
        for (String entryText : merged) {
            if (entryText.length() <= (int) (chunkSize * 1.2)) {
                finalChunks.add(entryText.strip());
            } else {
                finalChunks.addAll(lengthChunkText(entryText, chunkSize, overlap));
            }
        }
        return finalChunks.stream().filter(chunk -> !chunk.isBlank()).toList();
    }

    private static String mergeStructuredEntryText(String currentText, String nextText) {
        List<String> currentLines = nonBlankLines(currentText);
        List<String> nextLines = nonBlankLines(nextText);
        if (currentLines.isEmpty()) {
            return String.join("\n", nextLines).strip();
        }
        if (nextLines.isEmpty()) {
            return String.join("\n", currentLines).strip();
        }

        List<String> mergedLines = new ArrayList<>(currentLines);
        int startIndex = 0;
        if (STRUCTURED_HEADING_PATTERN.matcher(nextLines.get(0)).matches() && mergedLines.contains(nextLines.get(0))) {
            startIndex = 1;
        }
        while (startIndex < nextLines.size()
                && startIndex < currentLines.size()
                && nextLines.get(startIndex).equals(currentLines.get(startIndex))) {
            startIndex++;
        }
        mergedLines.addAll(nextLines.subList(startIndex, nextLines.size()));
        return String.join("\n", mergedLines).strip();
    }

    private static List<String> nonBlankLines(String text) {
        return java.util.Arrays.stream((text == null ? "" : text).split("\\R", -1))
                .map(String::strip)
                .filter(line -> !line.isEmpty())
                .toList();
    }

    private static List<String> lengthChunkText(String text, int chunkSize, int overlap) {
        String cleaned = (text == null ? "" : text.replace("\r\n", "\n")).strip();
        if (cleaned.isEmpty()) {
            return List.of();
        }
        if (cleaned.length() <= chunkSize) {
            return List.of(cleaned);
        }

        List<String> paragraphs = java.util.Arrays.stream(cleaned.split("\n"))
                .map(String::strip)
                .filter(paragraph -> !paragraph.isEmpty())
                .toList();
        List<String> chunks = new ArrayList<>();
        String current = "";

        for (String paragraph : paragraphs) {
            String candidate = current.isEmpty() ? paragraph : current + "\n" + paragraph;
            if (candidate.length() <= chunkSize) {
                current = candidate;
                continue;
            }
            if (!current.isBlank()) {
                chunks.add(current.strip());
                current = "";
            }

            String remaining = paragraph;
            while (remaining.length() > chunkSize) {
                int cut = chunkSize;
                for (String separator : LENGTH_CUT_SEPARATORS) {
                    int position = remaining.substring(0, chunkSize).lastIndexOf(separator);
                    if (position > chunkSize * 0.45) {
                        cut = position + 1;
                        break;
                    }
                }
                String piece = remaining.substring(0, cut).strip();
                if (!piece.isEmpty()) {
                    chunks.add(piece);
                }
                remaining = remaining.substring(Math.max(0, cut - overlap)).strip();
            }
            current = remaining;
        }
        if (!current.isBlank()) {
            chunks.add(current.strip());
        }
        return chunks.stream().filter(chunk -> !chunk.isBlank()).toList();
    }

    private record LevelNode(int level, Map<String, Object> node) {
    }
}
