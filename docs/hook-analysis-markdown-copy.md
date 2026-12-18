# Copy Gemini Responses as Markdown

This patch adds opt-in Markdown preservation when copying Gemini responses from the patched Google App (`com.google.android.googlequicksearchbox`).

## What is included

- `src/main/kotlin/app/morphe/patches/google/clipboard/GeminiMarkdownCopyPatch.kt`
  - Morphe patch: **Copy Gemini responses as Markdown** (`default = false`).
  - Rewrites `ClipData.newPlainText(CharSequence, CharSequence)` and `ClipboardManager.setPrimaryClip(ClipData)` call sites (skipping `Lapp/geminipatch/extension/`) to route through `GeminiMarkdownCopy`.
- `extensions/src/main/java/app/geminipatch/extension/GeminiMarkdownCopy.java`
  - Thin Android bridge that leaves plain `String` payloads untouched and extracts formatting spans from `Spanned` clipboard payloads (`StyleSpan`, `StrikethroughSpan`, `URLSpan`, monospace `TypefaceSpan`, `RelativeSizeSpan`, `QuoteSpan`, `BulletSpan`).
  - Includes `copyWithRawPreference(ClipboardManager, CharSequence, CharSequence, String)` for wiring an APK-verified hook that holds the server's raw Markdown string directly.
- `extensions/src/main/java/app/geminipatch/extension/MarkdownRenderer.java`
  - Pure Java 8 span-to-Markdown renderer (zero Android SDK dependencies).
  - Handles headings (`#`, `##`, `###`), bold (`**`), italic (`*`), bold-italic (`***`), strikethrough (`~~`), inline code (with dynamic backtick escaping), multiline fenced code blocks, links (`[label](url)`), quotes (`> `), bullet lists (`- `), and CommonMark whitespace trimming outside emphasis markers.
- `scripts/java/VerifyMarkdownCopy.java`
  - Standalone JVM unit test executed automatically by `scripts/compile-patches.sh`.

## Important limitation for exact web-app parity

Converting `Spanned` text recovers formatting **only when Gemini puts a `Spanned` object onto the clipboard**. If Gemini's Copy button strips Markdown into a plain `String` *before* calling `ClipData.newPlainText`, syntax that was already dropped (such as Markdown tables `| a | b |`, code fence language tags like ```` ```python ````, or LaTeX `$...$`) cannot be reconstructed from the clipboard alone.

To get **exact web-app raw Markdown** from a specific Google App APK:

1. Run discovery or search against your local original `google-base.apk` (never commit APKs):
   ```sh
   scripts/inspect-hooks.sh inputs/google-base.apk search 'newPlainText'
   scripts/inspect-hooks.sh inputs/google-base.apk search 'Copied to clipboard'
   scripts/discover-hooks.sh inputs/google-base.apk
   ```
2. Inspect the Copy button handler to locate the response model / protobuf field containing the unrendered Markdown string.
3. Add the verified class, method, and field to the matching version file under `src/main/kotlin/app/morphe/patches/google/common/versions/` and call `GeminiMarkdownCopy.copyWithRawPreference(clipboard, label, fallback, rawMarkdown)`.
4. Build and verify:
   ```sh
   scripts/compile-patches.sh
   scripts/build-mpp.sh
   scripts/check-hook-profiles.sh
   ```
