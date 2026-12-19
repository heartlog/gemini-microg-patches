package app.geminipatch.extension;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * Pure Java 8 HTML-to-Markdown converter tailored for Gemini clipboard HTML payloads.
 * Preserves headings, GFM pipe tables, fenced code blocks with language tags, nested
 * ordered/unordered lists, blockquotes, links, images, emphasis, strikethrough, and entities.
 * Kept free of Android SDK imports so it can be unit-tested on a standard JVM.
 */
public final class HtmlToMarkdown {
    private static final Set<String> VOID_TAGS = new HashSet<String>();
    private static final Map<String, String> NAMED_ENTITIES = new HashMap<String, String>();

    static {
        String[] voids = {
            "area", "base", "br", "col", "embed", "hr", "img", "input",
            "link", "meta", "param", "source", "track", "wbr"
        };
        for (int i = 0; i < voids.length; i++) {
            VOID_TAGS.add(voids[i]);
        }

        NAMED_ENTITIES.put("amp", "&");
        NAMED_ENTITIES.put("lt", "<");
        NAMED_ENTITIES.put("gt", ">");
        NAMED_ENTITIES.put("quot", "\"");
        NAMED_ENTITIES.put("apos", "'");
        NAMED_ENTITIES.put("nbsp", " ");
        NAMED_ENTITIES.put("ensp", " ");
        NAMED_ENTITIES.put("emsp", " ");
        NAMED_ENTITIES.put("thinsp", " ");
        NAMED_ENTITIES.put("ndash", "\u2013");
        NAMED_ENTITIES.put("mdash", "\u2014");
        NAMED_ENTITIES.put("hellip", "\u2026");
        NAMED_ENTITIES.put("lsquo", "\u2018");
        NAMED_ENTITIES.put("rsquo", "\u2019");
        NAMED_ENTITIES.put("ldquo", "\u201C");
        NAMED_ENTITIES.put("rdquo", "\u201D");
        NAMED_ENTITIES.put("bull", "\u2022");
        NAMED_ENTITIES.put("middot", "\u00B7");
        NAMED_ENTITIES.put("copy", "\u00A9");
        NAMED_ENTITIES.put("reg", "\u00AE");
        NAMED_ENTITIES.put("trade", "\u2122");
        NAMED_ENTITIES.put("times", "\u00D7");
        NAMED_ENTITIES.put("divide", "\u00F7");
        NAMED_ENTITIES.put("minus", "\u2212");
        NAMED_ENTITIES.put("plusmn", "\u00B1");
        NAMED_ENTITIES.put("le", "\u2264");
        NAMED_ENTITIES.put("ge", "\u2265");
        NAMED_ENTITIES.put("ne", "\u2260");
        NAMED_ENTITIES.put("larr", "\u2190");
        NAMED_ENTITIES.put("rarr", "\u2192");
        NAMED_ENTITIES.put("uarr", "\u2191");
        NAMED_ENTITIES.put("darr", "\u2193");
    }

    private HtmlToMarkdown() {}

    /** Converts HTML clipboard text to clean GitHub-Flavored Markdown. */
    public static String convert(String html) {
        if (html == null || html.length() == 0) {
            return "";
        }
        Node root = parse(html);
        StringBuilder out = new StringBuilder(html.length());
        renderChildren(root, out, new RenderState());
        return cleanupOutput(out.toString());
    }

    private static final class Node {
        final String tag; // null for text node, "#root" for document root
        final String text;
        final Map<String, String> attrs;
        final List<Node> children;
        final Node parent;

        Node(String tag, String text, Map<String, String> attrs, Node parent) {
            this.tag = tag;
            this.text = text;
            this.attrs = attrs;
            this.children = tag == null ? null : new ArrayList<Node>();
            this.parent = parent;
        }

        String attr(String name) {
            if (attrs == null) return "";
            String v = attrs.get(name);
            return v == null ? "" : v;
        }
    }

    private static final class RenderState {
        int listDepth = 0;
        boolean inPre = false;
        boolean inTableCell = false;
        boolean inHeading = false;
    }

    // ---- Lightweight HTML tokenizer/tree builder ----

    private static Node parse(String html) {
        Node root = new Node("#root", null, null, null);
        Node current = root;
        int len = html.length();
        int i = 0;
        boolean rawSkip = false;
        String rawSkipTag = null;

        while (i < len) {
            int lt = html.indexOf('<', i);
            if (lt < 0) {
                if (!rawSkip) {
                    String tail = html.substring(i);
                    if (tail.length() > 0) {
                        current.children.add(new Node(null, decodeEntities(tail), null, current));
                    }
                }
                break;
            }
            if (lt > i && !rawSkip) {
                String chunk = html.substring(i, lt);
                current.children.add(new Node(null, decodeEntities(chunk), null, current));
            }

            // HTML comment
            if (html.startsWith("<!--", lt)) {
                int end = html.indexOf("-->", lt + 4);
                i = end < 0 ? len : end + 3;
                continue;
            }
            // Doctype / declaration / processing instruction
            if (lt + 1 < len && (html.charAt(lt + 1) == '!' || html.charAt(lt + 1) == '?')) {
                int end = html.indexOf('>', lt + 2);
                i = end < 0 ? len : end + 1;
                continue;
            }

            int gt = findTagEnd(html, lt + 1);
            if (gt < 0) {
                if (!rawSkip) {
                    current.children.add(new Node(null, decodeEntities(html.substring(lt)), null, current));
                }
                break;
            }

            String inside = html.substring(lt + 1, gt).trim();
            i = gt + 1;
            if (inside.length() == 0) continue;

            if (inside.charAt(0) == '/') {
                String closeTag = readTagName(inside, 1);
                if (rawSkip) {
                    if (closeTag.equals(rawSkipTag)) {
                        rawSkip = false;
                        rawSkipTag = null;
                    }
                    continue;
                }
                Node match = findOpenAncestor(current, closeTag);
                if (match != null && match.parent != null) {
                    current = match.parent;
                }
                continue;
            }

            if (rawSkip) {
                continue;
            }

            boolean selfClosing = inside.endsWith("/");
            if (selfClosing) {
                inside = inside.substring(0, inside.length() - 1).trim();
            }
            String tagName = readTagName(inside, 0);
            if (tagName.length() == 0) {
                continue;
            }
            if ("script".equals(tagName) || "style".equals(tagName) || "noscript".equals(tagName)) {
                if (!selfClosing) {
                    rawSkip = true;
                    rawSkipTag = tagName;
                }
                continue;
            }

            Map<String, String> attrs = parseAttributes(inside, tagName.length());

            // Auto-close sibling list items and table cells/rows for slightly malformed HTML.
            if ("li".equals(tagName) && "li".equals(current.tag) && current.parent != null) {
                current = current.parent;
            } else if (("td".equals(tagName) || "th".equals(tagName))
                    && ("td".equals(current.tag) || "th".equals(current.tag))
                    && current.parent != null) {
                current = current.parent;
            } else if ("tr".equals(tagName) && "tr".equals(current.tag) && current.parent != null) {
                current = current.parent;
            } else if ("p".equals(tagName) && "p".equals(current.tag) && current.parent != null) {
                current = current.parent;
            }

            Node node = new Node(tagName, null, attrs, current);
            current.children.add(node);
            if (!selfClosing && !VOID_TAGS.contains(tagName)) {
                current = node;
            }
        }
        return root;
    }

    private static int findTagEnd(String html, int start) {
        int len = html.length();
        char quote = 0;
        for (int i = start; i < len; i++) {
            char c = html.charAt(i);
            if (quote != 0) {
                if (c == quote) quote = 0;
            } else if (c == '"' || c == '\'') {
                quote = c;
            } else if (c == '>') {
                return i;
            }
        }
        return -1;
    }

    private static String readTagName(String s, int start) {
        int i = start;
        int len = s.length();
        while (i < len && Character.isWhitespace(s.charAt(i))) i++;
        int nameStart = i;
        while (i < len) {
            char c = s.charAt(i);
            if (Character.isWhitespace(c) || c == '/' || c == '>') break;
            i++;
        }
        return s.substring(nameStart, i).toLowerCase(Locale.ROOT);
    }

    private static Map<String, String> parseAttributes(String inside, int start) {
        Map<String, String> attrs = new HashMap<String, String>();
        int len = inside.length();
        int i = start;
        while (i < len) {
            while (i < len && Character.isWhitespace(inside.charAt(i))) i++;
            if (i >= len) break;
            int keyStart = i;
            while (i < len) {
                char c = inside.charAt(i);
                if (c == '=' || Character.isWhitespace(c)) break;
                i++;
            }
            String key = inside.substring(keyStart, i).toLowerCase(Locale.ROOT);
            while (i < len && Character.isWhitespace(inside.charAt(i))) i++;
            String value = "";
            if (i < len && inside.charAt(i) == '=') {
                i++;
                while (i < len && Character.isWhitespace(inside.charAt(i))) i++;
                if (i < len && (inside.charAt(i) == '"' || inside.charAt(i) == '\'')) {
                    char q = inside.charAt(i++);
                    int valStart = i;
                    while (i < len && inside.charAt(i) != q) i++;
                    value = decodeEntities(inside.substring(valStart, i));
                    if (i < len) i++;
                } else {
                    int valStart = i;
                    while (i < len && !Character.isWhitespace(inside.charAt(i))) i++;
                    value = decodeEntities(inside.substring(valStart, i));
                }
            }
            if (key.length() > 0) {
                attrs.put(key, value);
            }
        }
        return attrs;
    }

    private static Node findOpenAncestor(Node node, String tag) {
        Node cur = node;
        while (cur != null && !"#root".equals(cur.tag)) {
            if (tag.equals(cur.tag)) return cur;
            cur = cur.parent;
        }
        return null;
    }

    // ---- Markdown renderer ----

    private static void renderChildren(Node parent, StringBuilder out, RenderState state) {
        if (parent.children == null) return;
        for (int i = 0; i < parent.children.size(); i++) {
            renderNode(parent.children.get(i), out, state);
        }
    }

    private static void renderNode(Node node, StringBuilder out, RenderState state) {
        if (node.tag == null) {
            if (state.inPre) {
                out.append(node.text);
            } else {
                out.append(collapseWhitespace(node.text));
            }
            return;
        }

        String tag = node.tag;
        if ("h1".equals(tag) || "h2".equals(tag) || "h3".equals(tag)
                || "h4".equals(tag) || "h5".equals(tag) || "h6".equals(tag)) {
            int level = tag.charAt(1) - '0';
            ensureBlankLine(out);
            for (int i = 0; i < level; i++) out.append('#');
            out.append(' ');
            boolean prev = state.inHeading;
            state.inHeading = true;
            StringBuilder inner = new StringBuilder();
            renderChildren(node, inner, state);
            state.inHeading = prev;
            out.append(inner.toString().trim());
            out.append("\n\n");
            return;
        }

        if ("p".equals(tag)) {
            if (state.inTableCell) {
                StringBuilder inner = new StringBuilder();
                renderChildren(node, inner, state);
                if (out.length() > 0 && !out.toString().endsWith("<br>")) out.append("<br>");
                out.append(inner.toString().trim());
                return;
            }
            StringBuilder inner = new StringBuilder();
            renderChildren(node, inner, state);
            String trimmed = inner.toString().trim();
            if (trimmed.length() > 0) {
                if (state.listDepth == 0) {
                    ensureBlankLine(out);
                } else if (out.length() > 0 && out.charAt(out.length() - 1) != '\n'
                        && !endsWithListMarker(out)) {
                    out.append('\n');
                }
                out.append(trimmed);
                out.append(state.listDepth == 0 ? "\n\n" : "\n");
            }
            return;
        }

        if ("br".equals(tag)) {
            if (state.inTableCell) {
                out.append("<br>");
            } else if (state.inPre) {
                out.append('\n');
            } else {
                out.append('\n');
            }
            return;
        }

        if ("hr".equals(tag)) {
            ensureBlankLine(out);
            out.append("---\n\n");
            return;
        }

        if ("pre".equals(tag)) {
            renderCodeBlock(node, out);
            return;
        }

        if ("code".equals(tag) || "tt".equals(tag)) {
            if (state.inPre) {
                renderChildren(node, out, state);
                return;
            }
            String code = collectRawText(node);
            if (code.length() == 0) return;
            if (code.indexOf('\n') >= 0) {
                String lang = detectLanguage(node);
                String fence = fenceFor(code);
                ensureBlankLine(out);
                out.append(fence).append(lang).append('\n');
                out.append(code);
                if (!code.endsWith("\n")) out.append('\n');
                out.append(fence).append("\n\n");
            } else {
                out.append(wrapInlineCode(code));
            }
            return;
        }

        if ("strong".equals(tag) || "b".equals(tag)) {
            if (state.inHeading) {
                renderChildren(node, out, state);
                return;
            }
            wrapWithTrimmedSpaces(node, out, state, "**", "**");
            return;
        }

        if ("em".equals(tag) || "i".equals(tag)) {
            wrapWithTrimmedSpaces(node, out, state, "*", "*");
            return;
        }

        if ("del".equals(tag) || "s".equals(tag) || "strike".equals(tag)) {
            wrapWithTrimmedSpaces(node, out, state, "~~", "~~");
            return;
        }

        if ("a".equals(tag)) {
            String href = node.attr("href").trim();
            StringBuilder inner = new StringBuilder();
            renderChildren(node, inner, state);
            String label = inner.toString().trim();
            if (href.length() == 0 || href.toLowerCase(Locale.ROOT).startsWith("javascript:")) {
                out.append(label);
            } else if (label.length() == 0) {
                out.append(href);
            } else if (label.equals(href)) {
                out.append(href);
            } else {
                out.append('[').append(label).append("](").append(href).append(')');
            }
            return;
        }

        if ("img".equals(tag)) {
            String src = node.attr("src").trim();
            String alt = node.attr("alt").trim();
            if (src.length() > 0) {
                out.append("![").append(alt).append("](").append(src).append(')');
            } else if (alt.length() > 0) {
                out.append(alt);
            }
            return;
        }

        if ("blockquote".equals(tag)) {
            StringBuilder inner = new StringBuilder();
            renderChildren(node, inner, state);
            String content = cleanupOutput(inner.toString());
            if (content.length() == 0) return;
            ensureBlankLine(out);
            String[] lines = content.split("\n", -1);
            for (int i = 0; i < lines.length; i++) {
                out.append("> ").append(lines[i]).append('\n');
            }
            out.append('\n');
            return;
        }

        if ("ul".equals(tag) || "ol".equals(tag)) {
            renderList(node, out, state, "ol".equals(tag));
            return;
        }

        if ("table".equals(tag)) {
            renderTable(node, out, state);
            return;
        }

        if ("div".equals(tag) || "section".equals(tag) || "article".equals(tag)
                || "header".equals(tag) || "footer".equals(tag) || "main".equals(tag)) {
            StringBuilder inner = new StringBuilder();
            renderChildren(node, inner, state);
            String text = inner.toString();
            if (text.trim().length() == 0) return;
            if (out.length() > 0 && out.charAt(out.length() - 1) != '\n') {
                out.append('\n');
            }
            out.append(text);
            if (text.charAt(text.length() - 1) != '\n') {
                out.append('\n');
            }
            return;
        }

        // Default: pass through children (span, font, mark, body, html, etc.)
        renderChildren(node, out, state);
    }

    private static void renderCodeBlock(Node preNode, StringBuilder out) {
        String lang = detectLanguage(preNode);
        if (lang.length() == 0 && preNode.children != null) {
            for (int i = 0; i < preNode.children.size(); i++) {
                Node child = preNode.children.get(i);
                if ("code".equals(child.tag)) {
                    lang = detectLanguage(child);
                    if (lang.length() > 0) break;
                }
            }
        }
        String code = collectRawText(preNode);
        // Drop a single trailing newline if present because we append one before the closing fence.
        if (code.endsWith("\r\n")) {
            code = code.substring(0, code.length() - 2);
        } else if (code.endsWith("\n")) {
            code = code.substring(0, code.length() - 1);
        }
        String fence = fenceFor(code);
        ensureBlankLine(out);
        out.append(fence).append(lang).append('\n');
        out.append(code).append('\n');
        out.append(fence).append("\n\n");
    }

    private static String detectLanguage(Node node) {
        String[] directAttrs = { "data-lang", "data-language", "language" };
        for (int i = 0; i < directAttrs.length; i++) {
            String val = sanitizeLang(node.attr(directAttrs[i]));
            if (val.length() > 0) return val;
        }
        String cls = node.attr("class");
        if (cls.length() > 0) {
            String[] parts = cls.split("\\s+");
            for (int i = 0; i < parts.length; i++) {
                String p = parts[i];
                if (p.startsWith("language-")) {
                    return sanitizeLang(p.substring("language-".length()));
                }
                if (p.startsWith("lang-")) {
                    return sanitizeLang(p.substring("lang-".length()));
                }
            }
        }
        return "";
    }

    private static String sanitizeLang(String lang) {
        if (lang == null) return "";
        String trimmed = lang.trim();
        StringBuilder out = new StringBuilder();
        for (int i = 0; i < trimmed.length(); i++) {
            char c = trimmed.charAt(i);
            if ((c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z')
                    || (c >= '0' && c <= '9') || c == '+' || c == '#' || c == '-' || c == '_' || c == '.') {
                out.append(c);
            } else {
                break;
            }
        }
        return out.toString();
    }

    private static void renderList(Node listNode, StringBuilder out, RenderState state, boolean ordered) {
        if (listNode.children == null) return;
        int index = 1;
        if (ordered) {
            String startAttr = listNode.attr("start").trim();
            if (startAttr.length() > 0) {
                try {
                    index = Math.max(1, Integer.parseInt(startAttr));
                } catch (NumberFormatException ignored) {
                    index = 1;
                }
            }
        }
        if (state.listDepth == 0) {
            ensureBlankLine(out);
        } else if (out.length() > 0 && out.charAt(out.length() - 1) != '\n') {
            out.append('\n');
        }
        int depth = state.listDepth;
        state.listDepth++;
        for (int i = 0; i < listNode.children.size(); i++) {
            Node child = listNode.children.get(i);
            if (!"li".equals(child.tag)) continue;
            for (int s = 0; s < depth; s++) out.append("  ");
            if (ordered) {
                out.append(index++).append(". ");
            } else {
                out.append("- ");
            }
            StringBuilder itemBuf = new StringBuilder();
            renderChildren(child, itemBuf, state);
            String itemText = itemBuf.toString();
            // Trim leading spaces right after marker and collapse trailing blank lines inside item.
            while (itemText.startsWith(" ") || itemText.startsWith("\t")) {
                itemText = itemText.substring(1);
            }
            while (itemText.endsWith("\n")) {
                itemText = itemText.substring(0, itemText.length() - 1);
            }
            out.append(itemText).append('\n');
        }
        state.listDepth = depth;
        if (depth == 0) {
            out.append('\n');
        }
    }

    private static void renderTable(Node tableNode, StringBuilder out, RenderState state) {
        List<Node> rows = new ArrayList<Node>();
        collectTableRows(tableNode, rows);
        if (rows.isEmpty()) return;

        List<List<String>> data = new ArrayList<List<String>>();
        List<String> alignments = new ArrayList<String>();
        int maxCols = 0;
        for (int r = 0; r < rows.size(); r++) {
            Node tr = rows.get(r);
            List<String> rowCells = new ArrayList<String>();
            if (tr.children != null) {
                for (int c = 0; c < tr.children.size(); c++) {
                    Node cell = tr.children.get(c);
                    if (!"th".equals(cell.tag) && !"td".equals(cell.tag)) continue;
                    boolean prevCell = state.inTableCell;
                    state.inTableCell = true;
                    StringBuilder cellBuf = new StringBuilder();
                    renderChildren(cell, cellBuf, state);
                    state.inTableCell = prevCell;
                    String cellText = cellBuf.toString().trim()
                            .replace("\r\n", "<br>")
                            .replace("\n", "<br>")
                            .replace("|", "\\|");
                    rowCells.add(cellText);
                    if (r == 0) {
                        alignments.add(detectAlignment(cell));
                    }
                }
            }
            if (!rowCells.isEmpty()) {
                data.add(rowCells);
                if (rowCells.size() > maxCols) maxCols = rowCells.size();
            }
        }
        if (data.isEmpty() || maxCols == 0) return;

        ensureBlankLine(out);
        appendTableRow(out, data.get(0), maxCols);
        out.append('|');
        for (int c = 0; c < maxCols; c++) {
            String align = c < alignments.size() ? alignments.get(c) : "";
            if ("center".equals(align)) out.append(" :---: |");
            else if ("right".equals(align)) out.append(" ---: |");
            else if ("left".equals(align)) out.append(" :--- |");
            else out.append(" --- |");
        }
        out.append('\n');
        for (int r = 1; r < data.size(); r++) {
            appendTableRow(out, data.get(r), maxCols);
        }
        out.append('\n');
    }

    private static void collectTableRows(Node node, List<Node> out) {
        if (node.children == null) return;
        for (int i = 0; i < node.children.size(); i++) {
            Node child = node.children.get(i);
            if ("tr".equals(child.tag)) {
                out.add(child);
            } else if ("thead".equals(child.tag) || "tbody".equals(child.tag) || "tfoot".equals(child.tag)) {
                collectTableRows(child, out);
            }
        }
    }

    private static void appendTableRow(StringBuilder out, List<String> cells, int cols) {
        out.append('|');
        for (int c = 0; c < cols; c++) {
            String text = c < cells.size() ? cells.get(c) : "";
            out.append(' ').append(text).append(" |");
        }
        out.append('\n');
    }

    private static String detectAlignment(Node cell) {
        String align = cell.attr("align").toLowerCase(Locale.ROOT).trim();
        if ("center".equals(align) || "right".equals(align) || "left".equals(align)) {
            return align;
        }
        String style = cell.attr("style").toLowerCase(Locale.ROOT);
        if (style.contains("text-align:center") || style.contains("text-align: center")) return "center";
        if (style.contains("text-align:right") || style.contains("text-align: right")) return "right";
        if (style.contains("text-align:left") || style.contains("text-align: left")) return "left";
        return "";
    }

    private static void wrapWithTrimmedSpaces(Node node, StringBuilder out, RenderState state,
                                              String open, String close) {
        StringBuilder inner = new StringBuilder();
        renderChildren(node, inner, state);
        String raw = inner.toString();
        if (raw.length() == 0) return;
        int start = 0;
        int end = raw.length();
        while (start < end && Character.isWhitespace(raw.charAt(start))) start++;
        while (end > start && Character.isWhitespace(raw.charAt(end - 1))) end--;
        if (end <= start) {
            out.append(raw);
            return;
        }
        out.append(raw.substring(0, start));
        out.append(open);
        out.append(raw.substring(start, end));
        out.append(close);
        out.append(raw.substring(end));
    }

    private static String collectRawText(Node node) {
        StringBuilder sb = new StringBuilder();
        collectRawTextInto(node, sb);
        return sb.toString();
    }

    private static void collectRawTextInto(Node node, StringBuilder sb) {
        if (node.tag == null) {
            sb.append(node.text);
            return;
        }
        if ("br".equals(node.tag)) {
            sb.append('\n');
            return;
        }
        if (node.children != null) {
            for (int i = 0; i < node.children.size(); i++) {
                collectRawTextInto(node.children.get(i), sb);
            }
        }
    }

    private static String collapseWhitespace(String s) {
        StringBuilder out = new StringBuilder(s.length());
        boolean prevSpace = false;
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c == '\r' || c == '\n' || c == '\t' || c == ' ') {
                if (!prevSpace) {
                    out.append(' ');
                    prevSpace = true;
                }
            } else {
                out.append(c);
                prevSpace = false;
            }
        }
        return out.toString();
    }

    private static boolean endsWithListMarker(StringBuilder sb) {
        int len = sb.length();
        return len >= 2 && sb.charAt(len - 1) == ' ' && (sb.charAt(len - 2) == '-' || sb.charAt(len - 2) == '.');
    }

    private static void ensureBlankLine(StringBuilder out) {
        int len = out.length();
        if (len == 0) return;
        int newlines = 0;
        for (int i = len - 1; i >= 0 && out.charAt(i) == '\n'; i--) {
            newlines++;
        }
        if (newlines == 0) out.append("\n\n");
        else if (newlines == 1) out.append('\n');
    }

    private static String wrapInlineCode(String code) {
        int ticks = longestBacktickRun(code) + 1;
        StringBuilder d = new StringBuilder(ticks);
        for (int i = 0; i < ticks; i++) d.append('`');
        String delim = d.toString();
        if (code.startsWith("`") || code.endsWith("`")) {
            return delim + " " + code + " " + delim;
        }
        return delim + code + delim;
    }

    private static String fenceFor(String code) {
        int count = Math.max(3, longestBacktickRun(code) + 1);
        StringBuilder f = new StringBuilder(count);
        for (int i = 0; i < count; i++) f.append('`');
        return f.toString();
    }

    private static int longestBacktickRun(String s) {
        int best = 0;
        int cur = 0;
        for (int i = 0; i < s.length(); i++) {
            if (s.charAt(i) == '`') {
                cur++;
                if (cur > best) best = cur;
            } else {
                cur = 0;
            }
        }
        return best;
    }

    private static String cleanupOutput(String raw) {
        String normalized = raw.replace("\r\n", "\n").replace('\r', '\n');
        // Collapse 3+ consecutive newlines down to 2 (preserve blank line between blocks).
        StringBuilder out = new StringBuilder(normalized.length());
        int newlines = 0;
        for (int i = 0; i < normalized.length(); i++) {
            char c = normalized.charAt(i);
            if (c == '\n') {
                newlines++;
                if (newlines <= 2) {
                    out.append(c);
                }
            } else {
                newlines = 0;
                out.append(c);
            }
        }
        String s = out.toString();
        int start = 0;
        int end = s.length();
        while (start < end && s.charAt(start) == '\n') start++;
        while (end > start && (s.charAt(end - 1) == '\n' || s.charAt(end - 1) == ' ')) end--;
        return s.substring(start, end);
    }

    private static String decodeEntities(String input) {
        if (input.indexOf('&') < 0) return input;
        int len = input.length();
        StringBuilder out = new StringBuilder(len);
        int i = 0;
        while (i < len) {
            int amp = input.indexOf('&', i);
            if (amp < 0) {
                out.append(input.substring(i));
                break;
            }
            out.append(input.substring(i, amp));
            int semi = input.indexOf(';', amp + 1);
            if (semi < 0 || semi - amp > 12) {
                out.append('&');
                i = amp + 1;
                continue;
            }
            String entity = input.substring(amp + 1, semi);
            String decoded = resolveEntity(entity);
            if (decoded != null) {
                out.append(decoded);
                i = semi + 1;
            } else {
                out.append('&');
                i = amp + 1;
            }
        }
        return out.toString();
    }

    private static String resolveEntity(String entity) {
        if (entity.length() == 0) return null;
        if (entity.charAt(0) == '#') {
            try {
                int cp;
                if (entity.length() > 2 && (entity.charAt(1) == 'x' || entity.charAt(1) == 'X')) {
                    cp = Integer.parseInt(entity.substring(2), 16);
                } else {
                    cp = Integer.parseInt(entity.substring(1), 10);
                }
                if (Character.isValidCodePoint(cp)) {
                    return new String(Character.toChars(cp));
                }
            } catch (NumberFormatException ignored) {
                return null;
            }
            return null;
        }
        return NAMED_ENTITIES.get(entity.toLowerCase(Locale.ROOT));
    }
}
