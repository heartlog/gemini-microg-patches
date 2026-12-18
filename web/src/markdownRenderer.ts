export type SpanKind =
  | 'bold'
  | 'italic'
  | 'bold_italic'
  | 'strike'
  | 'code'
  | 'link'
  | 'quote'
  | 'bullet'
  | 'heading_1'
  | 'heading_2'
  | 'heading_3';

export interface SpanRange {
  kind: SpanKind;
  start: number;
  end: number;
  payload?: string;
}

export interface SampleCase {
  id: string;
  label: string;
  description: string;
  text: string;
  spans: SpanRange[];
  rawMarkdown?: string;
}

const PRIORITY: Record<SpanKind, number> = {
  code: 0,
  link: 1,
  strike: 2,
  bold_italic: 3,
  bold: 4,
  italic: 5,
  quote: 10,
  bullet: 10,
  heading_1: 10,
  heading_2: 10,
  heading_3: 10,
};

function isInlineKind(kind: SpanKind): boolean {
  return (
    kind === 'bold' ||
    kind === 'italic' ||
    kind === 'bold_italic' ||
    kind === 'strike' ||
    kind === 'code' ||
    kind === 'link'
  );
}

function longestBacktickRun(s: string): number {
  let best = 0;
  let current = 0;
  for (let i = 0; i < s.length; i++) {
    if (s[i] === '`') {
      current++;
      if (current > best) best = current;
    } else {
      current = 0;
    }
  }
  return best;
}

function wrapInlineCode(code: string): string {
  const delim = '`'.repeat(longestBacktickRun(code) + 1);
  if (code.startsWith('`') || code.endsWith('`')) {
    return `${delim} ${code} ${delim}`;
  }
  return `${delim}${code}${delim}`;
}

function fenceFor(block: string): string {
  return '`'.repeat(Math.max(3, longestBacktickRun(block) + 1));
}

function startsWithHeadingMarker(s: string): boolean {
  let i = 0;
  while (i < s.length && s[i] === '#') i++;
  return i > 0 && i <= 6 && i < s.length && s[i] === ' ';
}

function startsWithBulletMarker(s: string): boolean {
  return s.startsWith('- ') || s.startsWith('* ') || s.startsWith('• ');
}

function normalize(spans: SpanRange[], length: number): SpanRange[] {
  return spans
    .map((s) => ({
      ...s,
      start: Math.max(0, Math.min(s.start, length)),
      end: Math.max(0, Math.min(s.end, length)),
    }))
    .filter((s) => s.end > s.start && (s.kind !== 'link' || Boolean(s.payload)))
    .sort((a, b) => {
      if (a.start !== b.start) return a.start - b.start;
      if (a.end !== b.end) return b.end - a.end;
      return PRIORITY[a.kind] - PRIORITY[b.kind];
    });
}

function findMultilineCode(spans: SpanRange[], lineStart: number, lineEnd: number): SpanRange | null {
  for (const s of spans) {
    if (s.kind === 'code' && s.start <= lineEnd && s.end > lineStart) {
      if (s.start < lineStart || s.end > lineEnd) {
        return s;
      }
    }
  }
  return null;
}

function headingLevelForLine(spans: SpanRange[], lineStart: number, lineEnd: number): number {
  if (lineEnd <= lineStart) return 0;
  let best = 0;
  for (const s of spans) {
    if (s.start <= lineStart && s.end >= lineEnd) {
      const level =
        s.kind === 'heading_1' ? 1 : s.kind === 'heading_2' ? 2 : s.kind === 'heading_3' ? 3 : 0;
      if (level > 0 && (best === 0 || level < best)) {
        best = level;
      }
    }
  }
  return best;
}

function hasBlockSpan(spans: SpanRange[], kind: SpanKind, lineStart: number, lineEnd: number): boolean {
  if (lineEnd <= lineStart) return false;
  return spans.some((s) => s.kind === kind && s.start < lineEnd && s.end > lineStart);
}

function buildLinePrefix(
  lineText: string,
  headingLevel: number,
  isQuote: boolean,
  isBullet: boolean,
): string {
  const trimmedLeft = lineText.replace(/^[ \t]+/, '');
  let prefix = '';
  if (isQuote && !trimmedLeft.startsWith('>')) {
    prefix += '> ';
  }
  if (headingLevel > 0 && !startsWithHeadingMarker(trimmedLeft)) {
    prefix += `${'#'.repeat(headingLevel)} `;
  } else if (isBullet && !startsWithBulletMarker(trimmedLeft)) {
    prefix += '- ';
  }
  return prefix;
}

function wrapInlineSpan(kind: SpanKind, inner: string, payload?: string): string {
  switch (kind) {
    case 'bold':
      return `**${inner}**`;
    case 'italic':
      return `*${inner}*`;
    case 'bold_italic':
      return `***${inner}***`;
    case 'strike':
      return `~~${inner}~~`;
    case 'link':
      if (!payload || inner === payload) return inner;
      return `[${inner}](${payload})`;
    default:
      return inner;
  }
}

function renderRecursive(
  text: string,
  start: number,
  end: number,
  spans: SpanRange[],
  fromIndex: number,
): string {
  if (end <= start) return '';
  for (let i = fromIndex; i < spans.length; i++) {
    const s = spans[i];
    if (s.start < start || s.start >= end) continue;
    const spanEnd = Math.min(s.end, end);
    if (spanEnd <= s.start) continue;

    let innerStart = s.start;
    let innerEnd = spanEnd;
    while (innerStart < innerEnd && /\s/.test(text[innerStart])) innerStart++;
    while (innerEnd > innerStart && /\s/.test(text[innerEnd - 1])) innerEnd--;
    if (innerEnd <= innerStart) continue;

    let out = '';
    if (s.start > start) out += text.slice(start, s.start);
    if (innerStart > s.start) out += text.slice(s.start, innerStart);
    const inner = renderRecursive(text, innerStart, innerEnd, spans, i + 1);
    out += wrapInlineSpan(s.kind, inner, s.payload);
    if (innerEnd < spanEnd) out += text.slice(innerEnd, spanEnd);
    if (spanEnd < end) out += renderRecursive(text, spanEnd, end, spans, i + 1);
    return out;
  }
  return text.slice(start, end);
}

function renderNonCodeSegment(
  text: string,
  segStart: number,
  segEnd: number,
  lineSpans: SpanRange[],
): string {
  const active = lineSpans
    .filter((s) => s.kind !== 'code' && s.end > segStart && s.start < segEnd)
    .map((s) => ({
      ...s,
      start: Math.max(s.start, segStart),
      end: Math.min(s.end, segEnd),
    }));
  if (active.length === 0) return text.slice(segStart, segEnd);
  return renderRecursive(text, segStart, segEnd, active, 0);
}

function formatLineInline(
  text: string,
  lineStart: number,
  lineEnd: number,
  allSpans: SpanRange[],
  isHeading: boolean,
): string {
  if (lineEnd <= lineStart) return '';
  const lineSpans = allSpans
    .filter((s) => isInlineKind(s.kind) && s.end > lineStart && s.start < lineEnd)
    .map((s) => ({
      ...s,
      start: Math.max(s.start, lineStart),
      end: Math.min(s.end, lineEnd),
    }))
    .filter((s) => s.end > s.start)
    .filter((s) => !(isHeading && s.kind === 'bold' && s.start === lineStart && s.end === lineEnd));

  if (lineSpans.length === 0) return text.slice(lineStart, lineEnd);

  let out = '';
  let cursor = lineStart;
  for (const s of lineSpans) {
    if (s.kind !== 'code' || s.start < cursor) continue;
    if (s.start > cursor) {
      out += renderNonCodeSegment(text, cursor, s.start, lineSpans);
    }
    out += wrapInlineCode(text.slice(s.start, s.end));
    cursor = s.end;
  }
  if (cursor < lineEnd) {
    out += renderNonCodeSegment(text, cursor, lineEnd, lineSpans);
  }
  return out;
}

export function renderMarkdown(source: string, spans: SpanRange[]): string {
  if (!source || spans.length === 0) return source;
  const normalized = normalize(spans, source.length);
  if (normalized.length === 0) return source;

  let out = '';
  let lineStart = 0;
  const len = source.length;
  while (lineStart < len) {
    let lineEnd = source.indexOf('\n', lineStart);
    const hasNewline = lineEnd >= 0;
    if (!hasNewline) lineEnd = len;
    let contentEnd = lineEnd;
    const hasCarriage = contentEnd > lineStart && source[contentEnd - 1] === '\r';
    if (hasCarriage) contentEnd--;

    const multilineCode = findMultilineCode(normalized, lineStart, contentEnd);
    if (multilineCode && multilineCode.start >= lineStart && multilineCode.start <= contentEnd) {
      if (multilineCode.start > lineStart) {
        out += source.slice(lineStart, multilineCode.start);
        if (source[multilineCode.start - 1] !== '\n') out += '\n';
      }
      const blockText = source.slice(multilineCode.start, multilineCode.end);
      const fence = fenceFor(blockText);
      out += `${fence}\n${blockText}${blockText.endsWith('\n') ? '' : '\n'}${fence}`;
      lineStart = multilineCode.end;
      if (lineStart < len && source[lineStart] === '\r') {
        out += '\r';
        lineStart++;
      }
      if (lineStart < len && source[lineStart] === '\n') {
        out += '\n';
        lineStart++;
      }
      continue;
    }

    const lineText = source.slice(lineStart, contentEnd);
    const headingLevel = headingLevelForLine(normalized, lineStart, contentEnd);
    const isQuote = hasBlockSpan(normalized, 'quote', lineStart, contentEnd);
    const isBullet = hasBlockSpan(normalized, 'bullet', lineStart, contentEnd);
    const prefix = buildLinePrefix(lineText, headingLevel, isQuote, isBullet);
    const formatted = formatLineInline(source, lineStart, contentEnd, normalized, headingLevel > 0);
    out += prefix + formatted;
    if (hasCarriage) out += '\r';
    if (hasNewline) out += '\n';
    lineStart = hasNewline ? lineEnd + 1 : len;
  }
  return out;
}

export const SAMPLE_CASES: SampleCase[] = [
  {
    id: 'response',
    label: 'Full Gemini Response',
    description: 'Headings, inline styles, code fence, bullets, quote, and link converted from Spanned.',
    text: [
      'Setup Summary',
      'Use Morphe Manager 2.7.1+ with the patched bundle.',
      'Important note: Keep the original Google app installed.',
      'Run scripts/build-mpp.sh',
      'Example:',
      'int x = 1;',
      'int y = 2;',
      'Visit docs for full steps.',
    ].join('\n'),
    spans: [
      { kind: 'heading_1', start: 0, end: 13 },
      { kind: 'bold', start: 0, end: 13 },
      { kind: 'bold', start: 18, end: 39 },
      { kind: 'quote', start: 65, end: 121 },
      { kind: 'italic', start: 65, end: 79 },
      { kind: 'bullet', start: 122, end: 146 },
      { kind: 'code', start: 126, end: 146 },
      { kind: 'heading_2', start: 147, end: 155 },
      { kind: 'code', start: 156, end: 177 },
      { kind: 'link', start: 184, end: 188, payload: 'https://morphe.software' },
      { kind: 'bold', start: 184, end: 188 },
    ],
  },
  {
    id: 'styles',
    label: 'Inline Styles & Escaping',
    description: 'Matches VerifyMarkdownCopy.java bold/italic/strike trimming and backtick escaping.',
    text: 'Hello bold and italic and both and gone\nRun a`b now',
    spans: [
      { kind: 'bold', start: 6, end: 11 },
      { kind: 'italic', start: 15, end: 21 },
      { kind: 'bold_italic', start: 26, end: 30 },
      { kind: 'strike', start: 35, end: 39 },
      { kind: 'code', start: 44, end: 47 },
    ],
  },
  {
    id: 'raw',
    label: 'Raw Server Markdown',
    description: 'Demonstrates copyWithRawPreference preserving tables and code fence languages.',
    text: 'Column A Column B\nValue 1 Value 2',
    spans: [],
    rawMarkdown: '| Column A | Column B |\n| --- | --- |\n| Value 1 | Value 2 |\n\n```kotlin\nval patched = true\n```',
  },
];
