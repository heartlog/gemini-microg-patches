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
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * Android clipboard bridge for GeminiMarkdownCopyPatch.
 * Preserves plain strings untouched and converts Android Spanned text back into Markdown.
 */
public final class GeminiMarkdownCopy {
    private GeminiMarkdownCopy() {}

    /** Drop-in replacement for ClipData.newPlainText(CharSequence, CharSequence). */
    public static ClipData newPlainText(CharSequence label, CharSequence text) {
        return ClipData.newPlainText(label, toMarkdown(text));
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
            if (!(text instanceof Spanned)) {
                return clip;
            }
            CharSequence converted = toMarkdown(text);
            if (converted == text) {
                return clip;
            }
            CharSequence label = clip.getDescription() != null ? clip.getDescription().getLabel() : "";
            return ClipData.newPlainText(label, converted);
        } catch (RuntimeException ignored) {
            return clip;
        }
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
