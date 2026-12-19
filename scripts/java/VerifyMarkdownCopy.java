package app.geminipatch.extension;

import java.util.Arrays;
import java.util.Collections;
import java.util.List;

/** Standalone JVM verification for MarkdownRenderer (no Android SDK required). */
public final class VerifyMarkdownCopy {
    public static void main(String[] args) {
        // Plain string passthrough
        assertEq("plain text", MarkdownRenderer.render("plain text", Collections.<MarkdownRenderer.SpanRange>emptyList()));
        assertEq("", MarkdownRenderer.render(null, null));

        // Raw Markdown preference
        assertEq(
                "| A | B |\n| - | - |",
                MarkdownRenderer.preferRawMarkdown("| A | B |\n| - | - |", "A B", Collections.<MarkdownRenderer.SpanRange>emptyList())
        );

        // Bold, italic, bold-italic, strikethrough with trailing space trimming
        String styles = "Hello bold and italic and both and gone";
        List<MarkdownRenderer.SpanRange> styleSpans = Arrays.asList(
                new MarkdownRenderer.SpanRange(MarkdownRenderer.KIND_BOLD, 6, 11, null),
                new MarkdownRenderer.SpanRange(MarkdownRenderer.KIND_ITALIC, 15, 21, null),
                new MarkdownRenderer.SpanRange(MarkdownRenderer.KIND_BOLD_ITALIC, 26, 30, null),
                new MarkdownRenderer.SpanRange(MarkdownRenderer.KIND_STRIKE, 35, 39, null)
        );
        assertEq(
                "Hello **bold** and *italic* and ***both*** and ~~gone~~",
                MarkdownRenderer.render(styles, styleSpans)
        );

        // Inline code with embedded backtick
        String codeLine = "Run a`b now";
        assertEq(
                "Run ``a`b`` now",
                MarkdownRenderer.render(codeLine, Collections.singletonList(
                        new MarkdownRenderer.SpanRange(MarkdownRenderer.KIND_CODE, 4, 7, null)
                ))
        );

        // Multiline fenced code block
        String multi = "Example:\nint x = 1;\nint y = 2;\nDone";
        assertEq(
                "Example:\n```\nint x = 1;\nint y = 2;\n```\nDone",
                MarkdownRenderer.render(multi, Collections.singletonList(
                        new MarkdownRenderer.SpanRange(MarkdownRenderer.KIND_CODE, 9, 30, null)
                ))
        );

        // Link span
        String linkText = "Visit Morphe today";
        assertEq(
                "Visit [Morphe](https://morphe.software) today",
                MarkdownRenderer.render(linkText, Collections.singletonList(
                        new MarkdownRenderer.SpanRange(MarkdownRenderer.KIND_LINK, 6, 12, "https://morphe.software")
                ))
        );

        // Heading strips redundant whole-line bold; quote & bullet prefixes apply once
        String blocks = "Title\nSub\nPoint\nQuote";
        List<MarkdownRenderer.SpanRange> blockSpans = Arrays.asList(
                new MarkdownRenderer.SpanRange(MarkdownRenderer.KIND_HEADING_1, 0, 5, null),
                new MarkdownRenderer.SpanRange(MarkdownRenderer.KIND_BOLD, 0, 5, null),
                new MarkdownRenderer.SpanRange(MarkdownRenderer.KIND_HEADING_2, 6, 9, null),
                new MarkdownRenderer.SpanRange(MarkdownRenderer.KIND_BULLET, 10, 15, null),
                new MarkdownRenderer.SpanRange(MarkdownRenderer.KIND_QUOTE, 16, 21, null)
        );
        assertEq(
                "# Title\n## Sub\n- Point\n> Quote",
                MarkdownRenderer.render(blocks, blockSpans)
        );

        // Nested link + bold (link wraps bold per renderer priority)
        String nested = "Read docs here";
        assertEq(
                "Read [**docs**](https://example.com) here",
                MarkdownRenderer.render(nested, Arrays.asList(
                        new MarkdownRenderer.SpanRange(MarkdownRenderer.KIND_BOLD, 5, 9, null),
                        new MarkdownRenderer.SpanRange(MarkdownRenderer.KIND_LINK, 5, 9, "https://example.com")
                ))
        );

        // HtmlToMarkdown: headings, inline styles, code fence w/ language, table, nested list, quote, link, entities
        String html = "<h1>Summary</h1>"
                + "<p>Read <strong>bold</strong>, <em>italic</em>, <del>old</del>, and "
                + "<a href=\"https://morphe.software\">Morphe</a> &amp; <code>a`b</code>.</p>"
                + "<blockquote><p>Keep original app.</p></blockquote>"
                + "<ul><li>Parent<ul><li>Child</li></ul></li></ul>"
                + "<pre><code class=\"language-python\">def add(a, b):\n    return a &lt; b\n</code></pre>"
                + "<table><thead><tr><th>Name</th><th align=\"right\">Count</th></tr></thead>"
                + "<tbody><tr><td>Patches</td><td>26</td></tr></tbody></table>";
        String expectedMd = "# Summary\n\n"
                + "Read **bold**, *italic*, ~~old~~, and [Morphe](https://morphe.software) & ``a`b``.\n\n"
                + "> Keep original app.\n\n"
                + "- Parent\n  - Child\n\n"
                + "```python\ndef add(a, b):\n    return a < b\n```\n\n"
                + "| Name | Count |\n| --- | ---: |\n| Patches | 26 |";
        assertEq(expectedMd, HtmlToMarkdown.convert(html));

        System.out.println("VerifyMarkdownCopy passed");
    }

    private static void assertEq(String expected, String actual) {
        if (!expected.equals(actual)) {
            throw new AssertionError("Expected:\n" + expected + "\nActual:\n" + actual);
        }
    }
}
