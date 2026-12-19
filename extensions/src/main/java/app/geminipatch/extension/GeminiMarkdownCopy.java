package app.geminipatch.extension;

import android.content.ClipData;
import android.content.ClipboardManager;
import android.graphics.Typeface;
import android.text.Spanned;
import android.text.style.BulletSpan;
import android.text.style.QuoteSpan;
import android.text.style.RelativeSizeSpan;
import android.text.style.StrikethroughSpan;
import android.text.style.StyleSpan;
import android.text.style.TypefaceSpan;
import android.text.style.URLSpan;
import android.util.Log;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * Android clipboard bridge for GeminiMarkdownCopyPatch.
 *
 * Conversion priority:
 *  1. ClipData HTML payload (newHtmlText / item.getHtmlText()) -> full GFM Markdown via HtmlToMarkdown
 *     (keeps original htmlText intact so rich-text apps still receive HTML while plain-text/Markdown
 *     apps paste full Markdown including tables, fenced code blocks with languages, lists, and links).
 *  2. Android Spanned payload -> Markdown via MarkdownRenderer.
 *  3. Plain String without HTML -> untouched.
 *
 * Logs metadata only (never user content) under tag "GeminiMarkdownCopy" to help identify
 * the exact copy handler if a version strips Markdown before touching ClipboardManager.
 */
public final class GeminiMarkdownCopy {
    private static final String TAG = "GeminiMarkdownCopy";

    private GeminiMarkdownCopy() {}

    /** Drop-in replacement for ClipData.newPlainText(CharSequence, CharSequence). */
    public static ClipData newPlainText(CharSequence label, CharSequence text) {
        logClipboardMetadata("newPlainText", text, null);
        return ClipData.newPlainText(label, toMarkdown(text));
    }

    /** Drop-in replacement for ClipData.newHtmlText(CharSequence, CharSequence, String). */
    public static ClipData newHtmlText(CharSequence label, CharSequence text, String htmlText) {
        logClipboardMetadata("newHtmlText", text, htmlText);
        if (htmlText != null && htmlText.length() > 0) {
            try {
                String md = HtmlToMarkdown.convert(htmlText);
                if (md != null && md.length() > 0) {
                    return ClipData.newHtmlText(label, md, htmlText);
                }
            } catch (RuntimeException ignored) {
                // Fall back to Spanned conversion or original plain text.
            }
        }
        return ClipData.newHtmlText(label, toMarkdown(text), htmlText);
    }

    /** Drop-in replacement for ClipboardManager.setPrimaryClip(ClipData). */
    public static void setPrimaryClip(ClipboardManager manager, ClipData clip) {
        if (manager == null) return;
        manager.setPrimaryClip(convertClip(clip));
    }

    /**
     * Helper for APK-verified response copy hooks that hold the original server Markdown string.
     * Falls back to Spanned-to-Markdown conversion when rawMarkdown is absent or empty.
     */
    public static void copyWithRawPreference(
            ClipboardManager manager,
            CharSequence label,
            CharSequence fallback,
            String rawMarkdown
    ) {
        if (manager == null) return;
        String text = MarkdownRenderer.preferRawMarkdown(rawMarkdown, fallback, extractSpans(fallback));
        manager.setPrimaryClip(ClipData.newPlainText(label, text));
    }

    public static CharSequence toMarkdown(CharSequence source) {
        if (!(source instanceof Spanned)) {
            return source;
        }
        try {
            List<MarkdownRenderer.SpanRange> spans = extractSpans(source);
            if (spans.isEmpty()) {
                return source;
            }
            return MarkdownRenderer.render(source, spans);
        } catch (RuntimeException ignored) {
            return source;
        }
    }

    private static ClipData convertClip(ClipData clip) {
        if (clip == null || clip.getItemCount() == 0) {
            return clip;
        }
        try {
            ClipData.Item item = clip.getItemAt(0);
            if (item == null || item.getUri() != null || item.getIntent() != null) {
                return clip;
            }
            CharSequence text = item.getText();
            String html = item.getHtmlText();
            logClipboardMetadata("setPrimaryClip", text, html);
            CharSequence label = clip.getDescription() != null ? clip.getDescription().getLabel() : "";

            // Priority 1: Convert HTML payload into full GFM Markdown plain text.
            if (html != null && html.length() > 0) {
                String md = HtmlToMarkdown.convert(html);
                if (md != null && md.length() > 0) {
                    return ClipData.newHtmlText(label, md, html);
                }
            }

            // Priority 2: Convert Android Spanned rich text into Markdown.
            if (text instanceof Spanned) {
                CharSequence converted = toMarkdown(text);
                if (converted != text) {
                    return ClipData.newPlainText(label, converted);
                }
            }
            return clip;
        } catch (RuntimeException ignored) {
            return clip;
        }
    }

    private static void logClipboardMetadata(String api, CharSequence text, String html) {
        try {
            String textClass = text == null ? "null" : text.getClass().getName();
            int textLen = text == null ? 0 : text.length();
            int htmlLen = html == null ? 0 : html.length();
            String spansSummary = "";
            if (text instanceof Spanned) {
                Spanned sp = (Spanned) text;
                Object[] raw = sp.getSpans(0, sp.length(), Object.class);
                if (raw != null && raw.length > 0) {
                    Set<String> names = new LinkedHashSet<String>();
                    for (int i = 0; i < raw.length && names.size() < 12; i++) {
                        if (raw[i] != null) names.add(raw[i].getClass().getSimpleName());
                    }
                    spansSummary = " spans=" + names.toString();
                }
            }
            String caller = firstExternalCaller();
            Log.i(TAG, "api=" + api + " textClass=" + textClass + " textLen=" + textLen
                    + " htmlLen=" + htmlLen + spansSummary + " caller=" + caller);
        } catch (RuntimeException ignored) {
            // Never disrupt copying for diagnostics.
        }
    }

    private static String firstExternalCaller() {
        StackTraceElement[] trace = Thread.currentThread().getStackTrace();
        for (int i = 0; i < trace.length; i++) {
            String cls = trace[i].getClassName();
            if (cls.startsWith("java.lang.Thread")
                    || cls.startsWith("dalvik.system.")
                    || cls.startsWith("app.geminipatch.extension.")) {
                continue;
            }
            return cls + "." + trace[i].getMethodName() + ":" + trace[i].getLineNumber();
        }
        return "unknown";
    }

    private static List<MarkdownRenderer.SpanRange> extractSpans(CharSequence source) {
        if (!(source instanceof Spanned)) {
            return new ArrayList<MarkdownRenderer.SpanRange>(0);
        }
        Spanned spanned = (Spanned) source;
        Object[] raw = spanned.getSpans(0, spanned.length(), Object.class);
        List<MarkdownRenderer.SpanRange> result = new ArrayList<MarkdownRenderer.SpanRange>();
        if (raw == null) {
            return result;
        }
        for (int i = 0; i < raw.length; i++) {
            Object span = raw[i];
            if (span == null) continue;
            int start = spanned.getSpanStart(span);
            int end = spanned.getSpanEnd(span);
            if (start < 0 || end <= start) continue;

            if (span instanceof StyleSpan) {
                int style = ((StyleSpan) span).getStyle();
                if (style == Typeface.BOLD_ITALIC) {
                    result.add(new MarkdownRenderer.SpanRange(MarkdownRenderer.KIND_BOLD_ITALIC, start, end, null));
                } else if (style == Typeface.BOLD) {
                    result.add(new MarkdownRenderer.SpanRange(MarkdownRenderer.KIND_BOLD, start, end, null));
                } else if (style == Typeface.ITALIC) {
                    result.add(new MarkdownRenderer.SpanRange(MarkdownRenderer.KIND_ITALIC, start, end, null));
                }
            } else if (span instanceof StrikethroughSpan) {
                result.add(new MarkdownRenderer.SpanRange(MarkdownRenderer.KIND_STRIKE, start, end, null));
            } else if (span instanceof URLSpan) {
                String url = ((URLSpan) span).getURL();
                if (url != null && url.length() > 0) {
                    result.add(new MarkdownRenderer.SpanRange(MarkdownRenderer.KIND_LINK, start, end, url));
                }
            } else if (span instanceof TypefaceSpan) {
                String family = ((TypefaceSpan) span).getFamily();
                if (family != null && family.toLowerCase(Locale.ROOT).contains("mono")) {
                    result.add(new MarkdownRenderer.SpanRange(MarkdownRenderer.KIND_CODE, start, end, null));
                }
            } else if (span instanceof RelativeSizeSpan) {
                float size = ((RelativeSizeSpan) span).getSizeChange();
                if (size >= 1.50f) {
                    result.add(new MarkdownRenderer.SpanRange(MarkdownRenderer.KIND_HEADING_1, start, end, null));
                } else if (size >= 1.28f) {
                    result.add(new MarkdownRenderer.SpanRange(MarkdownRenderer.KIND_HEADING_2, start, end, null));
                } else if (size >= 1.12f) {
                    result.add(new MarkdownRenderer.SpanRange(MarkdownRenderer.KIND_HEADING_3, start, end, null));
                }
            } else if (span instanceof QuoteSpan) {
                result.add(new MarkdownRenderer.SpanRange(MarkdownRenderer.KIND_QUOTE, start, end, null));
            } else if (span instanceof BulletSpan) {
                result.add(new MarkdownRenderer.SpanRange(MarkdownRenderer.KIND_BULLET, start, end, null));
            }
        }
        return result;
    }
}
