import { useMemo, useState } from 'react';
import {
  AlertTriangle,
  Check,
  Code2,
  Copy,
  FileCheck2,
  Layers,
  Search,
  ShieldCheck,
  Terminal,
  Upload,
} from 'lucide-react';
import repoData from './data/repoData.json';
import { SAMPLE_CASES, renderMarkdown } from './markdownRenderer.ts';

type Tab = 'markdown' | 'patches' | 'versions' | 'verifier';

interface PatchEntry {
  id: string;
  name: string;
  kind: string;
  category: string;
  description: string;
  status: string;
  targets: string[];
  sourceFile: string;
}

const CLI_COMMANDS = [
  {
    label: 'Find clipboard newPlainText callers in your local APK',
    cmd: "scripts/inspect-hooks.sh inputs/google-base.apk search 'newPlainText'",
  },
  {
    label: 'Find Gemini copy toast / response handler strings',
    cmd: "scripts/inspect-hooks.sh inputs/google-base.apk search 'Copied to clipboard'",
  },
  {
    label: 'Run DexKit discovery rules (includes new copy rules)',
    cmd: 'scripts/discover-hooks.sh inputs/google-base.apk',
  },
  {
    label: 'Compile extensions, run VerifyMarkdownCopy, and build MPP',
    cmd: 'scripts/compile-patches.sh && scripts/build-mpp.sh',
  },
];

function CopyButton({ value, label = 'Copy' }: { value: string; label?: string }) {
  const [copied, setCopied] = useState(false);

  const handleCopy = async () => {
    try {
      await navigator.clipboard.writeText(value);
      setCopied(true);
      setTimeout(() => setCopied(false), 1600);
    } catch {
      // Ignore clipboard errors in restricted frames
    }
  };

  return (
    <button
      type="button"
      onClick={handleCopy}
      className="inline-flex items-center gap-1.5 rounded-md border border-slate-200 bg-white px-2.5 py-1 text-xs font-medium text-slate-700 transition hover:border-morphe hover:text-morphe cursor-pointer"
    >
      {copied ? <Check className="h-3.5 w-3.5 text-emerald-600" /> : <Copy className="h-3.5 w-3.5" />}
      {copied ? 'Copied' : label}
    </button>
  );
}

export default function App() {
  const [activeTab, setActiveTab] = useState<Tab>('markdown');
  const [selectedSampleId, setSelectedSampleId] = useState(SAMPLE_CASES[0].id);
  const [selectedFileIndex, setSelectedFileIndex] = useState(0);

  // Patch catalog state
  const [patchSearch, setPatchSearch] = useState('');
  const [statusFilter, setStatusFilter] = useState<'all' | 'default' | 'optional' | 'rejected'>('all');

  // Version & discovery state
  const [discoverySearch, setDiscoverySearch] = useState('');

  // APK verifier state
  const [hashInput, setHashInput] = useState('');
  const [fileName, setFileName] = useState('');
  const [hashing, setHashing] = useState(false);
  const [hashError, setHashError] = useState('');

  const selectedSample = useMemo(
    () => SAMPLE_CASES.find((s) => s.id === selectedSampleId) ?? SAMPLE_CASES[0],
    [selectedSampleId],
  );

  const renderedOutput = useMemo(() => {
    if (selectedSample.rawMarkdown) return selectedSample.rawMarkdown;
    return renderMarkdown(selectedSample.text, selectedSample.spans);
  }, [selectedSample]);

  const filteredPatches = useMemo(() => {
    const q = patchSearch.trim().toLowerCase();
    return (repoData.patches as PatchEntry[]).filter((p) => {
      if (statusFilter !== 'all' && p.status !== statusFilter) return false;
      if (!q) return true;
      return (
        p.name.toLowerCase().includes(q) ||
        p.description.toLowerCase().includes(q) ||
        p.category.toLowerCase().includes(q) ||
        p.sourceFile.toLowerCase().includes(q)
      );
    });
  }, [patchSearch, statusFilter]);

  const filteredDiscovery = useMemo(() => {
    const q = discoverySearch.trim().toLowerCase();
    return repoData.discoveryRules.filter((r) => {
      if (!q) return true;
      return (
        r.id.toLowerCase().includes(q) ||
        r.anchors.some((a) => a.toLowerCase().includes(q))
      );
    });
  }, [discoverySearch]);

  const knownHashes = useMemo(() => {
    const list: Array<{ sha256: string; app: string; version: string; versionCode: string; file: string }> = [];
    for (const profile of repoData.versionProfiles) {
      for (const [file, sha256] of Object.entries(profile.inputSha256)) {
        list.push({
          sha256: String(sha256).toLowerCase(),
          app: profile.appName,
          version: profile.versionName,
          versionCode: profile.versionCode,
          file,
        });
      }
    }
    for (const legacy of repoData.legacyInputs) {
      if (!list.some((item) => item.sha256 === legacy.sha256.toLowerCase() && item.file === legacy.file)) {
        list.push({
          sha256: legacy.sha256.toLowerCase(),
          app: 'config/inputs.sha256',
          version: 'Pinned input',
          versionCode: '—',
          file: legacy.file,
        });
      }
    }
    return list;
  }, []);

  const normalizedHash = hashInput.trim().toLowerCase();
  const hashMatches = useMemo(() => {
    if (!/^[0-9a-f]{64}$/.test(normalizedHash)) return [];
    return knownHashes.filter((h) => h.sha256 === normalizedHash);
  }, [normalizedHash, knownHashes]);

  const handleFileChange = async (file: File | undefined) => {
    if (!file) return;
    setHashError('');
    setFileName(file.name);
    setHashing(true);
    try {
      const buffer = await file.arrayBuffer();
      const digest = await crypto.subtle.digest('SHA-256', buffer);
      const hex = Array.from(new Uint8Array(digest))
        .map((b) => b.toString(16).padStart(2, '0'))
        .join('');
      setHashInput(hex);
    } catch {
      setHashError('Unable to compute SHA-256 in this browser.');
    } finally {
      setHashing(false);
    }
  };

  const activeFile = repoData.markdownFiles[selectedFileIndex] ?? repoData.markdownFiles[0];

  const tabs: Array<{ id: Tab; label: string; icon: typeof Code2 }> = [
    { id: 'markdown', label: 'Markdown Copy Patch', icon: Code2 },
    { id: 'patches', label: `Patches (${repoData.patches.length})`, icon: Layers },
    { id: 'versions', label: `Versions & Discovery (${repoData.versionProfiles.length})`, icon: ShieldCheck },
    { id: 'verifier', label: 'APK SHA-256 Verifier', icon: FileCheck2 },
  ];

  return (
    <div className="min-h-screen bg-slate-50 text-slate-900">
      <header className="border-b border-slate-200 bg-white">
        <div className="mx-auto flex max-w-6xl flex-wrap items-center justify-between gap-4 px-4 py-4 sm:px-6">
          <div>
            <div className="flex items-center gap-2.5">
              <h1 className="text-lg font-semibold tracking-tight text-slate-900">
                Gemini microG Patches
              </h1>
              <span className="rounded bg-morphe-soft px-2 py-0.5 text-xs font-medium text-morphe">
                v{repoData.bundle.version}
              </span>
            </div>
            <p className="mt-0.5 text-xs text-slate-600">
              Morphe patch repository workbench — Kotlin &amp; Java patch sources remain untouched under{' '}
              <code className="rounded bg-slate-100 px-1 py-0.5 font-mono text-[11px]">src/main/kotlin</code> and{' '}
              <code className="rounded bg-slate-100 px-1 py-0.5 font-mono text-[11px]">extensions/</code>
            </p>
          </div>
          <a
            href={repoData.morpheAddSourceUrl}
            target="_blank"
            rel="noreferrer"
            className="inline-flex items-center"
            title="Add to Morphe Manager"
          >
            <img src="/add-to-morphe-manager.svg" alt="Add to Morphe Manager" className="h-9" />
          </a>
        </div>

        <nav className="mx-auto flex max-w-6xl gap-1 overflow-x-auto px-4 sm:px-6">
          {tabs.map((tab) => {
            const Icon = tab.icon;
            const active = activeTab === tab.id;
            return (
              <button
                key={tab.id}
                type="button"
                onClick={() => setActiveTab(tab.id)}
                className={`inline-flex shrink-0 items-center gap-2 border-b-2 px-3 py-2.5 text-sm font-medium transition cursor-pointer ${
                  active
                    ? 'border-morphe text-morphe'
                    : 'border-transparent text-slate-600 hover:border-slate-300 hover:text-slate-900'
                }`}
              >
                <Icon className="h-4 w-4" />
                {tab.label}
              </button>
            );
          })}
        </nav>
      </header>

      <main className="mx-auto max-w-6xl space-y-6 px-4 py-6 sm:px-6">
        {activeTab === 'markdown' && (
          <>
            <section className="rounded-lg border border-slate-200 bg-white p-5">
              <div className="flex flex-wrap items-start justify-between gap-3">
                <div>
                  <h2 className="text-base font-semibold text-slate-900">
                    Copy Gemini responses as Markdown
                  </h2>
                  <p className="mt-1 max-w-3xl text-sm text-slate-600">
                    Opt-in Morphe patch (<code className="font-mono text-xs">default = false</code>) that redirects{' '}
                    <code className="font-mono text-xs">ClipData.newPlainText</code> and{' '}
                    <code className="font-mono text-xs">ClipboardManager.setPrimaryClip</code> through{' '}
                    <code className="font-mono text-xs">GeminiMarkdownCopy</code>. Rich Android{' '}
                    <code className="font-mono text-xs">Spanned</code> formatting is converted back to clean Markdown
                    while plain strings pass through untouched.
                  </p>
                </div>
                <span className="rounded border border-amber-200 bg-amber-50 px-2.5 py-1 text-xs font-medium text-amber-800">
                  Needs local JDK 21 + APK to build .mpp
                </span>
              </div>

              <div className="mt-4 rounded-md border border-slate-200 bg-slate-50 px-4 py-3 text-xs text-slate-700">
                <strong className="font-semibold text-slate-900">Environment variables:</strong> None are required to
                run this workbench or build the <code className="font-mono">.mpp</code> patch bundle. The 3 keys in{' '}
                <code className="font-mono">.env.example</code> (<code className="font-mono">KEYSTORE_PATH</code>,{' '}
                <code className="font-mono">KEY_ALIAS</code>, <code className="font-mono">GEMINIPATCH_STORE_PASS</code>)
                are only used locally when signing patched APKs with <code className="font-mono">scripts/sign-apks.sh</code>.
              </div>
            </section>

            <section className="rounded-lg border border-slate-200 bg-white p-5">
              <div className="flex flex-wrap items-center justify-between gap-3">
                <div>
                  <h3 className="text-sm font-semibold text-slate-900">
                    Live Renderer Simulator (mirrors MarkdownRenderer.java)
                  </h3>
                  <p className="text-xs text-slate-500">
                    Compare what plain-text clipboard copy produces vs. what the patch writes to the clipboard.
                  </p>
                </div>
                <div className="flex flex-wrap gap-1.5">
                  {SAMPLE_CASES.map((sample) => (
                    <button
                      key={sample.id}
                      type="button"
                      onClick={() => setSelectedSampleId(sample.id)}
                      className={`rounded-md border px-2.5 py-1 text-xs font-medium transition cursor-pointer ${
                        selectedSampleId === sample.id
                          ? 'border-morphe bg-morphe text-white'
                          : 'border-slate-200 bg-white text-slate-700 hover:border-morphe hover:text-morphe'
                      }`}
                    >
                      {sample.label}
                    </button>
                  ))}
                </div>
              </div>

              <p className="mt-2 text-xs text-slate-600">{selectedSample.description}</p>

              <div className="mt-4 grid gap-4 md:grid-cols-2">
                <div className="rounded-md border border-slate-200 bg-slate-50 p-3">
                  <div className="mb-2 flex items-center justify-between">
                    <span className="text-xs font-semibold uppercase tracking-wide text-slate-500">
                      Before (stripped plain text)
                    </span>
                    <CopyButton value={selectedSample.text} />
                  </div>
                  <pre className="whitespace-pre-wrap break-words font-mono text-xs leading-relaxed text-slate-700">
                    {selectedSample.text}
                  </pre>
                </div>
                <div className="rounded-md border border-morphe/30 bg-morphe-soft/40 p-3">
                  <div className="mb-2 flex items-center justify-between">
                    <span className="text-xs font-semibold uppercase tracking-wide text-morphe">
                      After (Markdown clipboard output)
                    </span>
                    <CopyButton value={renderedOutput} label="Copy Markdown" />
                  </div>
                  <pre className="whitespace-pre-wrap break-words font-mono text-xs leading-relaxed text-slate-900">
                    {renderedOutput}
                  </pre>
                </div>
              </div>
            </section>

            <section className="rounded-lg border border-slate-200 bg-white p-5">
              <div className="flex items-center gap-2">
                <Terminal className="h-4 w-4 text-morphe" />
                <h3 className="text-sm font-semibold text-slate-900">
                  Local Build &amp; Raw-Markdown Hook Discovery Commands
                </h3>
              </div>
              <p className="mt-1 text-xs text-slate-600">
                If Gemini strips Markdown (tables, code fence languages, LaTeX) before calling{' '}
                <code className="font-mono">ClipData.newPlainText</code>, run these against your local{' '}
                <code className="font-mono">google-base.apk</code> and wire the raw string field into{' '}
                <code className="font-mono">GeminiMarkdownCopy.copyWithRawPreference(...)</code>.
              </p>
              <div className="mt-3 space-y-2">
                {CLI_COMMANDS.map((item) => (
                  <div
                    key={item.cmd}
                    className="flex flex-wrap items-center justify-between gap-2 rounded-md border border-slate-200 bg-slate-50 px-3 py-2"
                  >
                    <div className="min-w-0">
                      <div className="text-[11px] font-medium text-slate-500">{item.label}</div>
                      <code className="block truncate font-mono text-xs text-slate-900">{item.cmd}</code>
                    </div>
                    <CopyButton value={item.cmd} />
                  </div>
                ))}
              </div>
            </section>

            <section className="rounded-lg border border-slate-200 bg-white">
              <div className="flex flex-wrap items-center justify-between gap-2 border-b border-slate-200 px-4 py-3">
                <div className="flex flex-wrap gap-1.5">
                  {repoData.markdownFiles.map((file, idx) => (
                    <button
                      key={file.path}
                      type="button"
                      onClick={() => setSelectedFileIndex(idx)}
                      className={`rounded-md px-2.5 py-1 text-xs font-medium transition cursor-pointer ${
                        selectedFileIndex === idx
                          ? 'bg-morphe text-white'
                          : 'bg-slate-100 text-slate-700 hover:bg-slate-200'
                      }`}
                    >
                      {file.name}
                    </button>
                  ))}
                </div>
                <CopyButton value={activeFile.content} label="Copy file" />
              </div>
              <div className="border-b border-slate-100 bg-slate-50 px-4 py-1.5 font-mono text-[11px] text-slate-500">
                {activeFile.path}
              </div>
              <pre className="max-h-[420px] overflow-auto p-4 font-mono text-xs leading-relaxed text-slate-800">
                {activeFile.content}
              </pre>
            </section>
          </>
        )}

        {activeTab === 'patches' && (
          <section className="space-y-4">
            <div className="flex flex-wrap items-center justify-between gap-3 rounded-lg border border-slate-200 bg-white p-4">
              <div className="relative min-w-[240px] flex-1">
                <Search className="pointer-events-none absolute left-3 top-2.5 h-4 w-4 text-slate-400" />
                <input
                  type="text"
                  value={patchSearch}
                  onChange={(e) => setPatchSearch(e.target.value)}
                  placeholder="Search patch name, category, or file..."
                  className="w-full rounded-md border border-slate-200 bg-white py-2 pl-9 pr-3 text-sm outline-none focus:border-morphe"
                />
              </div>
              <div className="flex flex-wrap gap-1.5">
                {(['all', 'default', 'optional', 'rejected'] as const).map((status) => (
                  <button
                    key={status}
                    type="button"
                    onClick={() => setStatusFilter(status)}
                    className={`rounded-md border px-2.5 py-1.5 text-xs font-medium capitalize transition cursor-pointer ${
                      statusFilter === status
                        ? 'border-morphe bg-morphe text-white'
                        : 'border-slate-200 bg-white text-slate-700 hover:border-morphe'
                    }`}
                  >
                    {status}
                  </button>
                ))}
              </div>
            </div>

            <div className="grid gap-3">
              {filteredPatches.map((patch) => {
                const isNew = patch.id === 'geminiMarkdownCopyPatch';
                const isRejected = patch.status === 'rejected';
                return (
                  <div
                    key={patch.id}
                    className={`rounded-lg border p-4 ${
                      isRejected
                        ? 'border-red-200 bg-red-50/40'
                        : isNew
                          ? 'border-morphe/40 bg-morphe-soft/30'
                          : 'border-slate-200 bg-white'
                    }`}
                  >
                    <div className="flex flex-wrap items-start justify-between gap-2">
                      <div className="flex flex-wrap items-center gap-2">
                        <h3 className="text-sm font-semibold text-slate-900">{patch.name}</h3>
                        {isNew && (
                          <span className="rounded bg-morphe px-1.5 py-0.5 text-[10px] font-semibold uppercase text-white">
                            New
                          </span>
                        )}
                        {isRejected && (
                          <span className="inline-flex items-center gap-1 rounded bg-red-100 px-1.5 py-0.5 text-[10px] font-semibold uppercase text-red-700">
                            <AlertTriangle className="h-3 w-3" />
                            Rejected
                          </span>
                        )}
                      </div>
                      <div className="flex flex-wrap gap-1.5 text-[11px] font-medium">
                        <span className="rounded bg-slate-100 px-2 py-0.5 text-slate-700">{patch.category}</span>
                        <span className="rounded bg-slate-100 px-2 py-0.5 font-mono text-slate-600">{patch.kind}</span>
                        <span className="rounded border border-slate-200 bg-white px-2 py-0.5 capitalize text-slate-700">
                          {patch.status}
                        </span>
                      </div>
                    </div>
                    <p className="mt-1.5 text-sm text-slate-600">{patch.description}</p>
                    <div className="mt-2 font-mono text-[11px] text-slate-500">{patch.sourceFile}</div>
                  </div>
                );
              })}
            </div>
          </section>
        )}

        {activeTab === 'versions' && (
          <div className="space-y-6">
            <section className="rounded-lg border border-slate-200 bg-white p-5">
              <h2 className="text-sm font-semibold text-slate-900">
                Supported Version Profiles ({repoData.versionProfiles.length})
              </h2>
              <div className="mt-3 overflow-x-auto">
                <table className="w-full text-left text-xs">
                  <thead className="border-b border-slate-200 text-slate-500">
                    <tr>
                      <th className="py-2 pr-4 font-medium">App</th>
                      <th className="py-2 pr-4 font-medium">Version Name</th>
                      <th className="py-2 pr-4 font-medium">Version Code</th>
                      <th className="py-2 pr-4 font-medium">Hooks</th>
                      <th className="py-2 font-medium">Recorded APKs</th>
                    </tr>
                  </thead>
                  <tbody className="divide-y divide-slate-100">
                    {repoData.versionProfiles.map((p) => (
                      <tr key={`${p.packageName}-${p.versionName}`}>
                        <td className="py-2 pr-4 font-medium text-slate-900">{p.appName}</td>
                        <td className="py-2 pr-4 font-mono text-slate-800">{p.versionName}</td>
                        <td className="py-2 pr-4 font-mono text-slate-600">{p.versionCode}</td>
                        <td className="py-2 pr-4 text-slate-600">{p.hookCount}</td>
                        <td className="py-2 font-mono text-slate-500">
                          {Object.keys(p.inputSha256).join(', ')}
                        </td>
                      </tr>
                    ))}
                  </tbody>
                </table>
              </div>
            </section>

            <section className="rounded-lg border border-slate-200 bg-white p-5">
              <div className="flex flex-wrap items-center justify-between gap-3">
                <h2 className="text-sm font-semibold text-slate-900">
                  DexKit Hook Discovery Rules ({filteredDiscovery.length})
                </h2>
                <input
                  type="text"
                  value={discoverySearch}
                  onChange={(e) => setDiscoverySearch(e.target.value)}
                  placeholder="Filter rules..."
                  className="rounded-md border border-slate-200 px-3 py-1.5 text-xs outline-none focus:border-morphe"
                />
              </div>
              <div className="mt-3 overflow-x-auto">
                <table className="w-full text-left text-xs">
                  <thead className="border-b border-slate-200 text-slate-500">
                    <tr>
                      <th className="py-2 pr-4 font-medium">Rule ID</th>
                      <th className="py-2 pr-4 font-medium">Return</th>
                      <th className="py-2 pr-4 font-medium">Params</th>
                      <th className="py-2 font-medium">Anchors</th>
                    </tr>
                  </thead>
                  <tbody className="divide-y divide-slate-100">
                    {filteredDiscovery.map((r) => (
                      <tr key={r.id}>
                        <td className="py-2 pr-4 font-mono font-medium text-slate-900">{r.id}</td>
                        <td className="py-2 pr-4 font-mono text-slate-600">{r.returnType}</td>
                        <td className="py-2 pr-4 font-mono text-slate-600">{r.parameterCount}</td>
                        <td className="py-2 font-mono text-slate-700">{r.anchors.join(' | ')}</td>
                      </tr>
                    ))}
                  </tbody>
                </table>
              </div>
            </section>
          </div>
        )}

        {activeTab === 'verifier' && (
          <section className="rounded-lg border border-slate-200 bg-white p-5">
            <h2 className="text-base font-semibold text-slate-900">Client-side APK SHA-256 Verifier</h2>
            <p className="mt-1 text-xs text-slate-600">
              Select a local APK file (hashed entirely in your browser — never uploaded) or paste a SHA-256 digest to
              check against all recorded version profiles and <code className="font-mono">config/inputs.sha256</code>.
            </p>

            <div className="mt-4 flex flex-wrap items-center gap-3">
              <label className="inline-flex cursor-pointer items-center gap-2 rounded-md bg-morphe px-4 py-2 text-sm font-medium text-white transition hover:bg-morphe-dark">
                <Upload className="h-4 w-4" />
                {hashing ? 'Hashing...' : 'Select APK file'}
                <input
                  type="file"
                  accept=".apk,.apkm,.apks,.xapk"
                  className="hidden"
                  onChange={(e) => handleFileChange(e.target.files?.[0])}
                />
              </label>
              {fileName && <span className="font-mono text-xs text-slate-600">{fileName}</span>}
            </div>

            <div className="mt-4">
              <label className="block text-xs font-medium text-slate-700">SHA-256 digest</label>
              <input
                type="text"
                value={hashInput}
                onChange={(e) => setHashInput(e.target.value)}
                placeholder="Paste 64-character hex SHA-256 hash..."
                className="mt-1 w-full rounded-md border border-slate-200 px-3 py-2 font-mono text-xs outline-none focus:border-morphe"
              />
            </div>

            {hashError && <p className="mt-2 text-xs text-red-600">{hashError}</p>}

            {/^[0-9a-f]{64}$/.test(normalizedHash) && (
              <div className="mt-4">
                {hashMatches.length > 0 ? (
                  <div className="rounded-md border border-emerald-200 bg-emerald-50 p-4 text-sm text-emerald-900">
                    <div className="font-semibold">Verified match found</div>
                    <ul className="mt-2 space-y-1 text-xs">
                      {hashMatches.map((m) => (
                        <li key={`${m.app}-${m.version}-${m.file}`} className="font-mono">
                          {m.app} — {m.version} (code {m.versionCode}) [{m.file}]
                        </li>
                      ))}
                    </ul>
                  </div>
                ) : (
                  <div className="rounded-md border border-amber-200 bg-amber-50 p-4 text-xs text-amber-900">
                    No exact match in the {repoData.versionProfiles.length} recorded version profiles. Add a new version
                    profile under <code className="font-mono">src/main/kotlin/app/morphe/patches/google/common/versions/</code>{' '}
                    after inspecting it with <code className="font-mono">scripts/inspect-hooks.sh</code>.
                  </div>
                )}
              </div>
            )}
          </section>
        )}
      </main>
    </div>
  );
}
