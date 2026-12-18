package app.geminipatch.extension;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;

/**
 * Pure Java 8 renderer that converts positioned formatting spans back into clean Markdown.
 * Kept free of Android SDK imports so it can be unit-tested on a standard JVM.
 */
public final class MarkdownRenderer {
    public static final int KIND_BOLD = 1;
    public static final int KIND_ITALIC = 2;
    public static final int KIND_BOLD_ITALIC = 3;
    public static final int KIND_STRIKE = 4;
    public static final int KIND_CODE = 5;
    public static final int KIND_LINK = 6;
    public static final int KIND_QUOTE = 7;
    public static final int KIND_BULLET = 8;
    public static final int KIND_HEADING_1 = 9;
    public static final int KIND_HEADING_2 = 10;
    public static final int KIND_HEADING_3 = 11;

    private MarkdownRenderer() {}

    public static final class SpanRange {
        public final int kind;
        public final int start;
        public final int end;
        public final String payload;

        public SpanRange(int kind, int start, int end, String payload) {
            this.kind = kind;
            this.start = start;
            this.end = end;
            this.payload = payload;
        }
    }

    /** Returns rawMarkdown when non-empty, otherwise renders fallback with spans. */
    public static String preferRawMarkdown(String rawMarkdown, CharSequence fallback, List<SpanRange> spans) {
        if (rawMarkdown != null && rawMarkdown.length() > 0) {
            return rawMarkdown;
        }
        return render(fallback, spans);
    }

    /** Converts text + extracted spans into Markdown, preserving non-spanned text verbatim. */
    public static String render(CharSequence source, List<SpanRange> spans) {
        if (source == null) {
            return "";
        }
        String text = source.toString();
        if (text.length() == 0 || spans == null || spans.isEmpty()) {
            return text;
        }

        List<SpanRange> normalized = normalize(spans, text.length());
        if (normalized.isEmpty()) {
            return text;
        }

        // Preserve exact line endings while formatting each line independently for block prefixes.
        StringBuilder out = new StringBuilder(text.length() + 64);
        int lineStart = 0;
        int len = text.length();
        while (lineStart < len) {
            int lineEnd = text.indexOf('\n', lineStart);
            boolean hasNewline = lineEnd >= 0;
            if (!hasNewline) {
                lineEnd = len;
            }
            int contentEnd = lineEnd;
            boolean hasCarriage = contentEnd > lineStart && text.charAt(contentEnd - 1) == '\r';
            if (hasCarriage) {
                contentEnd--;
            }

            SpanRange multilineCode = findMultilineCode(normalized, lineStart, contentEnd);
            if (multilineCode != null) {
                if (multilineCode.start >= lineStart && multilineCode.start <= contentEnd) {
                    if (multilineCode.start > lineStart) {
                        out.append(text.substring(lineStart, multilineCode.start));
                        if (text.charAt(multilineCode.start - 1) != '\n') {
                            out.append('\n');
                        }
                    }
                    int blockEnd = multilineCode.end;
                    String blockText = text.substring(multilineCode.start, blockEnd);
                    String fence = fenceFor(blockText);
                    out.append(fence).append('\n');
                    out.append(blockText);
                    if (!blockText.endsWith("\n")) {
                        out.append('\n');
                    }
                    out.append(fence);
                    lineStart = blockEnd;
                    if (lineStart < len && text.charAt(lineStart) == '\r') {
                        out.append('\r');
                        lineStart++;
                    }
                    if (lineStart < len && text.charAt(lineStart) == '\n') {
                        out.append('\n');
                        lineStart++;
                    }
                    continue;
                }
            }

            String lineText = text.substring(lineStart, contentEnd);
            int headingLevel = headingLevelForLine(normalized, lineStart, contentEnd);
            boolean isQuote = hasBlockSpan(normalized, KIND_QUOTE, lineStart, contentEnd);
            boolean isBullet = hasBlockSpan(normalized, KIND_BULLET, lineStart, contentEnd);

            String prefix = buildLinePrefix(lineText, headingLevel, isQuote, isBullet);
            String formatted = formatLineInline(
                    text,
                    lineStart,
                    contentEnd,
                    normalized,
                    headingLevel > 0
            );
            out.append(prefix).append(formatted);
            if (hasCarriage) {
                out.append('\r');
            }
            if (hasNewline) {
                out.append('\n');
            }
            lineStart = hasNewline ? lineEnd + 1 : len;
        }
        return out.toString();
    }

    private static List<SpanRange> normalize(List<SpanRange> spans, int length) {
        List<SpanRange> clean = new ArrayList<SpanRange>(spans.size());
        for (int i = 0; i < spans.size(); i++) {
            SpanRange s = spans.get(i);
            if (s == null) continue;
            int start = Math.max(0, Math.min(s.start, length));
            int end = Math.max(0, Math.min(s.end, length));
            if (end <= start) continue;
            if (s.kind == KIND_LINK && (s.payload == null || s.payload.length() == 0)) continue;
            clean.add(new SpanRange(s.kind, start, end, s.payload));
        }
        Collections.sort(clean, new Comparator<SpanRange>() {
            @Override
            public int compare(SpanRange a, SpanRange b) {
                if (a.start != b.start) return a.start - b.start;
                if (a.end != b.end) return b.end - a.end;
                return priority(a.kind) - priority(b.kind);
            }
        });
        return clean;
    }

    private static int priority(int kind) {
        switch (kind) {
            case KIND_CODE: return 0;
            case KIND_LINK: return 1;
            case KIND_STRIKE: return 2;
            case KIND_BOLD_ITALIC: return 3;
            case KIND_BOLD: return 4;
            case KIND_ITALIC: return 5;
            default: return 10;
        }
    }

    private static SpanRange findMultilineCode(List<SpanRange> spans, int lineStart, int lineEnd) {
        for (int i = 0; i < spans.size(); i++) {
            SpanRange s = spans.get(i);
            if (s.kind == KIND_CODE && s.start <= lineEnd && s.end > lineStart) {
                if (s.start < lineStart || s.end > lineEnd) {
                    return s;
                }
            }
        }
        return null;
    }

    private static int headingLevelForLine(List<SpanRange> spans, int lineStart, int lineEnd) {
        if (lineEnd <= lineStart) return 0;
        int best = 0;
        for (int i = 0; i < spans.size(); i++) {
            SpanRange s = spans.get(i);
            if (s.start <= lineStart && s.end >= lineEnd) {
                int level = 0;
                if (s.kind == KIND_HEADING_1) level = 1;
                else if (s.kind == KIND_HEADING_2) level = 2;
                else if (s.kind == KIND_HEADING_3) level = 3;
                if (level > 0 && (best == 0 || level < best)) {
                    best = level;
                }
            }
        }
        return best;
    }

    private static boolean hasBlockSpan(List<SpanRange> spans, int kind, int lineStart, int lineEnd) {
        if (lineEnd <= lineStart) return false;
        for (int i = 0; i < spans.size(); i++) {
            SpanRange s = spans.get(i);
            if (s.kind == kind && s.start < lineEnd && s.end > lineStart) {
                return true;
            }
        }
        return false;
    }

    private static String buildLinePrefix(String lineText, int headingLevel, boolean isQuote, boolean isBullet) {
        String trimmedLeft = trimLeft(lineText);
        StringBuilder prefix = new StringBuilder();
        if (isQuote && !trimmedLeft.startsWith(">")) {
            prefix.append("> ");
        }
        if (headingLevel > 0 && !startsWithHeadingMarker(trimmedLeft)) {
            for (int i = 0; i < headingLevel; i++) {
                prefix.append('#');
            }
            prefix.append(' ');
        } else if (isBullet && !startsWithBulletMarker(trimmedLeft)) {
            prefix.append("- ");
        }
        return prefix.toString();
    }

    private static String trimLeft(String s) {
        int i = 0;
        while (i < s.length() && (s.charAt(i) == ' ' || s.charAt(i) == '\t')) {
            i++;
        }
        return s.substring(i);
    }

    private static boolean startsWithHeadingMarker(String s) {
        int i = 0;
        while (i < s.length() && s.charAt(i) == '#') i++;
        return i > 0 && i <= 6 && i < s.length() && s.charAt(i) == ' ';
    }

    private static boolean startsWithBulletMarker(String s) {
        return s.startsWith("- ") || s.startsWith("* ") || s.startsWith("\u2022 ")
                || s.startsWith("• ");
    }

    private static String formatLineInline(
            String text,
            int lineStart,
            int lineEnd,
            List<SpanRange> allSpans,
            boolean isHeading
    ) {
        if (lineEnd <= lineStart) {
            return "";
        }
        // Clip relevant inline spans to this line.
        List<SpanRange> lineSpans = new ArrayList<SpanRange>();
        for (int i = 0; i < allSpans.size(); i++) {
            SpanRange s = allSpans.get(i);
            if (!isInlineKind(s.kind)) continue;
            if (s.end <= lineStart || s.start >= lineEnd) continue;
            int clippedStart = Math.max(s.start, lineStart);
            int clippedEnd = Math.min(s.end, lineEnd);
            if (clippedEnd <= clippedStart) continue;
            // Headings are already emphasized in Markdown; avoid redundant "# **Title**".
            if (isHeading && s.kind == KIND_BOLD && clippedStart == lineStart && clippedEnd == lineEnd) {
                continue;
            }
            lineSpans.add(new SpanRange(s.kind, clippedStart, clippedEnd, s.payload));
        }
        if (lineSpans.isEmpty()) {
            return text.substring(lineStart, lineEnd);
        }

        // First handle code spans as atomic tokens so markdown syntax inside code is never escaped/doubled.
        StringBuilder out = new StringBuilder(lineEnd - lineStart + 16);
        int cursor = lineStart;
        for (int i = 0; i < lineSpans.size(); i++) {
            SpanRange s = lineSpans.get(i);
            if (s.kind != KIND_CODE) continue;
            if (s.start < cursor) continue;
            if (s.start > cursor) {
                out.append(renderNonCodeSegment(text, cursor, s.start, lineSpans));
            }
            String code = text.substring(s.start, s.end);
            out.append(wrapInlineCode(code));
            cursor = s.end;
        }
        if (cursor < lineEnd) {
            out.append(renderNonCodeSegment(text, cursor, lineEnd, lineSpans));
        }
        return out.toString();
    }

    private static String renderNonCodeSegment(String text, int segStart, int segEnd, List<SpanRange> lineSpans) {
        if (segEnd <= segStart) return "";
        // Collect non-code spans overlapping this segment, sorted outer-to-inner.
        List<SpanRange> active = new ArrayList<SpanRange>();
        for (int i = 0; i < lineSpans.size(); i++) {
            SpanRange s = lineSpans.get(i);
            if (s.kind == KIND_CODE) continue;
            if (s.end <= segStart || s.start >= segEnd) continue;
            active.add(new SpanRange(s.kind, Math.max(s.start, segStart), Math.min(s.end, segEnd), s.payload));
        }
        if (active.isEmpty()) {
            return text.substring(segStart, segEnd);
        }
        return renderRecursive(text, segStart, segEnd, active, 0);
    }

    private static String renderRecursive(String text, int start, int end, List<SpanRange> spans, int fromIndex) {
        if (end <= start) return "";
        // Find the first non-overlapping span starting at or after `start` to wrap cleanly.
        for (int i = fromIndex; i < spans.size(); i++) {
            SpanRange s = spans.get(i);
            if (s.start < start || s.start >= end) continue;
            int spanEnd = Math.min(s.end, end);
            if (spanEnd <= s.start) continue;

            // Trim whitespace outside emphasis/link markers for valid CommonMark output.
            int innerStart = s.start;
            int innerEnd = spanEnd;
            while (innerStart < innerEnd && Character.isWhitespace(text.charAt(innerStart))) {
                innerStart++;
            }
            while (innerEnd > innerStart && Character.isWhitespace(text.charAt(innerEnd - 1))) {
                innerEnd--;
            }
            if (innerEnd <= innerStart) {
                continue;
            }

            StringBuilder out = new StringBuilder();
            if (s.start > start) {
                out.append(text.substring(start, s.start));
            }
            if (innerStart > s.start) {
                out.append(text.substring(s.start, innerStart));
            }

            String inner = renderRecursive(text, innerStart, innerEnd, spans, i + 1);
            out.append(wrapInlineSpan(s.kind, inner, s.payload));

            if (innerEnd < spanEnd) {
                out.append(text.substring(innerEnd, spanEnd));
            }
            if (spanEnd < end) {
                out.append(renderRecursive(text, spanEnd, end, spans, i + 1));
            }
            return out.toString();
        }
        return text.substring(start, end);
    }

    private static String wrapInlineSpan(int kind, String inner, String payload) {
        switch (kind) {
            case KIND_BOLD:
                return "**" + inner + "**";
            case KIND_ITALIC:
                return "*" + inner + "*";
            case KIND_BOLD_ITALIC:
                return "***" + inner + "***";
            case KIND_STRIKE:
                return "~~" + inner + "~~";
            case KIND_LINK:
                if (payload == null || payload.length() == 0 || inner.equals(payload)) {
                    return inner;
                }
                return "[" + inner + "](" + payload + ")";
            default:
                return inner;
        }
    }

    private static String wrapInlineCode(String code) {
        int longest = longestBacktickRun(code);
        int ticks = longest + 1;
        StringBuilder delim = new StringBuilder(ticks);
        for (int i = 0; i < ticks; i++) delim.append('`');
        String d = delim.toString();
        boolean needsPad = code.startsWith("`") || code.endsWith("`");
        if (needsPad) {
            return d + " " + code + " " + d;
        }
        return d + code + d;
    }

    private static String fenceFor(String block) {
        int longest = longestBacktickRun(block);
        int count = Math.max(3, longest + 1);
        StringBuilder fence = new StringBuilder(count);
        for (int i = 0; i < count; i++) fence.append('`');
        return fence.toString();
    }

    private static int longestBacktickRun(String s) {
        int best = 0;
        int current = 0;
        for (int i = 0; i < s.length(); i++) {
            if (s.charAt(i) == '`') {
                current++;
                if (current > best) best = current;
            } else {
                current = 0;
            }
        }
        return best;
    }

    private static boolean isInlineKind(int kind) {
        return kind == KIND_BOLD
                || kind == KIND_ITALIC
                || kind == KIND_BOLD_ITALIC
                || kind == KIND_STRIKE
                || kind == KIND_CODE
                || kind == KIND_LINK;
    }
}
