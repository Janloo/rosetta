import crypto from 'node:crypto';
import fs from 'node:fs';
import path from 'node:path';
import { categorizeFile } from './count-tokens.mjs';
import { computeUnifiedDiff } from './measure-m4-benchmark.mjs';
import { formatInt, renderAsciiTable, resolveMetricRoots } from './lib/cli.mjs';
import {
  TOKENIZER_IDS,
  addTokenCounts,
  countLines,
  emptyTokenCounts,
  loadTokenizers
} from './lib/tokenizers.mjs';

const CATEGORIES = Object.freeze([
  'production_source',
  'resources_and_sql',
  'build_config',
  'tests',
  'other'
]);

const ALWAYS_EXCLUDED_DIRS = new Set([
  '.git', '.gradle', 'node_modules', 'bench-out', 'capsules-tmp',
  '.idea', '.vscode', '__pycache__', '.venv', 'venv'
]);
const BUILD_OUTPUT_DIRS = new Set(['build', 'target', 'out', 'dist', 'bin']);
const EXCLUDED_FILENAMES = new Set([
  'gradlew', 'gradlew.bat', 'mvnw', 'mvnw.cmd', '.ds_store', 'thumbs.db', 'desktop.ini', '.gitkeep'
]);
const EXCLUDED_BINARY_EXTENSIONS = new Set([
  '.jar', '.war', '.ear', '.class', '.jmod', '.png', '.jpg', '.jpeg', '.gif', '.webp', '.ico',
  '.pdf', '.zip', '.tar', '.gz', '.db', '.sqlite', '.bin', '.dat', '.exe', '.dll', '.so', '.dylib',
  '.wasm', '.pyc', '.log', '.tmp', '.iml'
]);

function roundTo(value, decimals = 3) {
  const f = 10 ** decimals;
  return Math.round(value * f) / f;
}

function emptyBucket() {
  return { files: 0, bytes: 0, lines: 0, tokens: emptyTokenCounts() };
}

function addBucket(acc, entry) {
  acc.files += 1;
  acc.bytes += entry.bytes;
  acc.lines += entry.lines;
  addTokenCounts(acc.tokens, entry.tokens);
}

function cloneTokens(tokens) {
  return {
    o200k_base: tokens?.o200k_base ?? 0,
    cl100k_base: tokens?.cl100k_base ?? 0,
    gemma_sentencepiece: tokens?.gemma_sentencepiece ?? 0
  };
}

function computeReductionSummary(refTokens, candTokens) {
  const saved = emptyTokenCounts();
  const reductionPct = {};
  for (const id of TOKENIZER_IDS) {
    const r = refTokens[id] ?? 0;
    const c = candTokens[id] ?? 0;
    saved[id] = r - c;
    reductionPct[id] = r > 0 ? roundTo(((r - c) / r) * 100, 2) : null;
  }
  return { saved, reductionPct };
}

function isExcludedDir(dirName, relPosix, extraExcluded) {
  const lower = dirName.toLowerCase();
  if (ALWAYS_EXCLUDED_DIRS.has(lower) || extraExcluded.has(relPosix)) return true;
  if (relPosix === 'gradle/wrapper' || relPosix.endsWith('/gradle/wrapper')) return true;
  if (BUILD_OUTPUT_DIRS.has(lower) && !relPosix.startsWith('src/') && !relPosix.includes('/src/')) return true;
  return false;
}

function scanRepoDirectory(rootDir, tokenizerSuite, { excludeSubdirs = [] } = {}) {
  const extraExcluded = new Set(excludeSubdirs.map((d) => d.toLowerCase()));
  const rawFiles = [];

  function walk(curDir, relPrefix) {
    const entries = fs.readdirSync(curDir, { withFileTypes: true }).sort((a, b) => (a.name < b.name ? -1 : 1));
    for (const entry of entries) {
      if (entry.isSymbolicLink()) continue;
      const relPosix = relPrefix ? `${relPrefix}/${entry.name}` : entry.name;
      const absPath = path.join(curDir, entry.name);
      if (entry.isDirectory()) {
        if (!isExcludedDir(entry.name, relPosix.toLowerCase(), extraExcluded)) walk(absPath, relPosix);
        continue;
      }
      if (!entry.isFile()) continue;
      const lower = entry.name.toLowerCase();
      if (EXCLUDED_FILENAMES.has(lower) || EXCLUDED_BINARY_EXTENSIONS.has(path.posix.extname(lower))) continue;
      const buffer = fs.readFileSync(absPath);
      if (buffer.subarray(0, Math.min(buffer.byteLength, 8192)).includes(0)) continue;
      rawFiles.push({ relPosix, buffer });
    }
  }

  walk(rootDir, '');
  rawFiles.sort((a, b) => (a.relPosix < b.relPosix ? -1 : 1));

  const categories = Object.fromEntries(CATEGORIES.map((c) => [c, emptyBucket()]));
  const totalWithoutTests = emptyBucket();
  const totalWithTests = emptyBucket();
  const files = [];

  for (const item of rawFiles) {
    const text = item.buffer.toString('utf8');
    const category = categorizeFile(item.relPosix);
    const record = {
      path: item.relPosix,
      category,
      bytes: item.buffer.byteLength,
      lines: countLines(text),
      tokens: tokenizerSuite.countTokens(text)
    };
    files.push(record);
    addBucket(categories[category], record);
    addBucket(totalWithTests, record);
    if (category !== 'tests') addBucket(totalWithoutTests, record);
  }

  return {
    directory: rootDir,
    categories,
    totals: { total_app_without_tests: totalWithoutTests, total_app_with_tests: totalWithTests },
    files
  };
}

function countBraceDelta(line) {
  let delta = 0;
  let inStr = false;
  for (let i = 0; i < line.length; i += 1) {
    const ch = line[i];
    if (inStr) {
      if (ch === '\\') i += 1;
      else if (ch === '"') inStr = false;
      continue;
    }
    if (ch === '/' && line[i + 1] === '/') break;
    if (ch === '"') inStr = true;
    else if (ch === '{') delta += 1;
    else if (ch === '}') delta -= 1;
  }
  return delta;
}

function parseRosettaV2Declarations(sourceText) {
  const lines = sourceText.replace(/\r\n/g, '\n').split('\n');
  const declarations = [];
  let moduleName = 'module';
  let pendingAnn = [];
  let i = 0;
  while (i < lines.length) {
    const line = lines[i];
    const trimmed = line.trim();
    if (!trimmed || trimmed.startsWith('//')) { i += 1; continue; }
    if (trimmed.startsWith('module ')) {
      moduleName = trimmed.slice('module '.length).trim();
      i += 1;
      continue;
    }
    if (trimmed.startsWith('@')) { pendingAnn.push(line); i += 1; continue; }
    const m = trimmed.match(/^(schema|port|policy|artifact|topology)\s+([A-Za-z_][A-Za-z0-9_.]*)/);
    if (!m) { i += 1; continue; }
    const kind = m[1];
    const name = m[2];
    const block = [...pendingAnn, line];
    pendingAnn = [];
    let depth = countBraceDelta(line);
    while (depth > 0 && i + 1 < lines.length) {
      i += 1;
      block.push(lines[i]);
      depth += countBraceDelta(lines[i]);
    }
    declarations.push({ kind, name, text: block.join('\n') });
    i += 1;
  }
  return { moduleName, declarations };
}

function escapeRegExp(s) {
  return s.replace(/[.*+?^${}()|[\]\\]/g, '\\$&');
}

function extractM6VerticalSlice(taskId, patchOps, declMap, v1SqlText, v2SqlText) {
  const allSchemas = [];
  const allPorts = [];
  const allPolicies = [];
  for (const d of declMap.values()) {
    if (d.kind === 'schema') allSchemas.push(d.name);
    if (d.kind === 'port') allPorts.push(d.name);
    if (d.kind === 'policy') allPolicies.push(d.name);
  }
  const selected = new Set();
  const queue = [];
  const enqueue = (k) => {
    if (!selected.has(k) && declMap.has(k)) {
      selected.add(k);
      queue.push(k);
    }
  };
  for (const op of patchOps) {
    if (op.schema) enqueue(`schema:${op.schema}`);
    if (op.artifact) enqueue(`artifact:${op.artifact}`);
    if (op.policy) enqueue(`policy:${op.policy}`);
    const ser = JSON.stringify(op);
    for (const s of allSchemas) if (new RegExp(`\\b${escapeRegExp(s)}\\b`).test(ser)) enqueue(`schema:${s}`);
    for (const p of allPolicies) if (new RegExp(`\\b${escapeRegExp(p)}\\b`).test(ser)) enqueue(`policy:${p}`);
  }
  while (queue.length > 0) {
    const k = queue.shift();
    const d = declMap.get(k);
    if (!d) continue;
    for (const s of allSchemas) if (s !== d.name && new RegExp(`\\b${escapeRegExp(s)}\\b`).test(d.text)) enqueue(`schema:${s}`);
    for (const p of allPorts) if (p !== d.name && new RegExp(`\\b${escapeRegExp(p)}\\b`).test(d.text)) enqueue(`port:${p}`);
    for (const pol of allPolicies) if (pol !== d.name && new RegExp(`\\b${escapeRegExp(pol)}\\b`).test(d.text)) enqueue(`policy:${pol}`);
  }
  const ordered = [];
  for (const d of declMap.values()) {
    if (selected.has(`${d.kind}:${d.name}`)) ordered.push(d);
  }
  const parts = ordered.map((d) => d.text);
  const includesSql = taskId === 'RW-MNT-1' && Boolean(v1SqlText) && v1SqlText !== v2SqlText;
  if (includesSql) parts.push(v1SqlText.trimEnd());
  return {
    sliceText: parts.join('\n\n'),
    sliceNames: [...ordered.map((d) => `${d.kind} ${d.name}`), ...(includesSql ? ['sql schema.sql'] : [])]
  };
}

function computeScalingMetric(tokensN7, tokensN21) {
  const ratio = {};
  const elasticityAlpha = {};
  const log3 = Math.log(3);
  for (const id of TOKENIZER_IDS) {
    const v7 = tokensN7[id] ?? 0;
    const v21 = tokensN21[id] ?? 0;
    if (v7 > 0 && v21 > 0) {
      const r = v21 / v7;
      ratio[id] = roundTo(r, 3);
      elasticityAlpha[id] = roundTo(Math.log(r) / log3, 3);
    } else {
      ratio[id] = null;
      elasticityAlpha[id] = null;
    }
  }
  return { n7: cloneTokens(tokensN7), n21: cloneTokens(tokensN21), growthRatio_3xEndpoints: ratio, elasticityAlpha_log3: elasticityAlpha };
}

function readJsonIfExists(filePath) {
  return fs.existsSync(filePath) ? JSON.parse(fs.readFileSync(filePath, 'utf8')) : null;
}

function inspectWasmArtifacts(wasmDir) {
  if (!fs.existsSync(wasmDir)) return null;
  const files = {};
  for (const name of fs.readdirSync(wasmDir).sort()) {
    const full = path.join(wasmDir, name);
    if (fs.statSync(full).isFile()) {
      const buf = fs.readFileSync(full);
      files[name] = {
        bytes: buf.byteLength,
        sha256: crypto.createHash('sha256').update(buf).digest('hex')
      };
    }
  }
  return { directory: wasmDir, files };
}

function main() {
  const { benchmarksDir, repoRoot } = resolveMetricRoots(import.meta.url);
  const tokenizerSuite = loadTokenizers();

  const javaV2Dir = path.join(benchmarksDir, 'baseline-java-spring-realworld-m5');
  const rosettaM5Dir = path.join(repoRoot, 'examples', 'realworld-rosetta-m5');
  const rosettaM6Dir = path.join(repoRoot, 'examples', 'realworld-rosetta-m6');
  const bench01M4Dir = path.join(repoRoot, 'examples', 'bench-01-rosetta-m4');

  const javaV2Scan = scanRepoDirectory(javaV2Dir, tokenizerSuite);
  const rosettaM5Scan = scanRepoDirectory(rosettaM5Dir, tokenizerSuite, { excludeSubdirs: ['patches'] });
  const rosettaM6Scan = scanRepoDirectory(rosettaM6Dir, tokenizerSuite, { excludeSubdirs: ['patches'] });
  const bench01M4Scan = scanRepoDirectory(bench01M4Dir, tokenizerSuite, { excludeSubdirs: ['patches'] });

  const m5RosTokens = rosettaM5Scan.categories.production_source.tokens;
  const m6RosTokens = rosettaM6Scan.categories.production_source.tokens;
  const m5AppTokens = rosettaM5Scan.totals.total_app_without_tests.tokens;
  const m6AppTokens = rosettaM6Scan.totals.total_app_without_tests.tokens;
  const javaAppTokens = javaV2Scan.totals.total_app_without_tests.tokens;
  const javaWithTestsTokens = javaV2Scan.totals.total_app_with_tests.tokens;
  const bench01N7Tokens = bench01M4Scan.totals.total_app_without_tests.tokens;

  // Grammar v0.1 vs v0.2 footprint
  const gbnfV1Text = fs.readFileSync(path.join(repoRoot, 'compiler/src/main/resources/grammar/rosetta-v0.1.gbnf'), 'utf8');
  const gbnfV2Text = fs.readFileSync(path.join(repoRoot, 'compiler/src/main/resources/grammar/rosetta-v0.2.gbnf'), 'utf8');
  const gbnfV1Tokens = tokenizerSuite.countTokens(gbnfV1Text);
  const gbnfV2Tokens = tokenizerSuite.countTokens(gbnfV2Text);

  // M6 RW-MNT-1..3 evolution audit
  const v1M6RosText = fs.readFileSync(path.join(rosettaM6Dir, 'patches/realworld-v1.ros'), 'utf8');
  const v1SqlText = fs.readFileSync(path.join(repoRoot, 'examples/realworld-rosetta/schema.sql'), 'utf8');
  const v2SqlText = fs.readFileSync(path.join(rosettaM6Dir, 'schema.sql'), 'utf8');
  const sqlDiff = computeUnifiedDiff('schema.sql', v1SqlText, v2SqlText);
  const sqlDiffTokens = tokenizerSuite.countTokens(sqlDiff.diffText);

  const parsedV1M6 = parseRosettaV2Declarations(v1M6RosText);
  const declMap = new Map(parsedV1M6.declarations.map((d) => [`${d.kind}:${d.name}`, { ...d }]));
  const taskSpecs = [
    { taskId: 'RW-MNT-1', file: 'rw-mnt-1-reading-time.ndjson', ownsSqlDiff: true },
    { taskId: 'RW-MNT-2', file: 'rw-mnt-2-locked-guard.ndjson', ownsSqlDiff: false },
    { taskId: 'RW-MNT-3', file: 'rw-mnt-3-markdown-sha256.ndjson', ownsSqlDiff: false }
  ];
  const m6Tasks = [];
  const m6CumSliceTokens = emptyTokenCounts();
  const m6CumEditTokens = emptyTokenCounts();
  let m6TotalOps = 0;

  for (const spec of taskSpecs) {
    const raw = fs.readFileSync(path.join(rosettaM6Dir, 'patches', spec.file), 'utf8');
    const ops = raw.replace(/\r\n/g, '\n').split('\n').map((l) => l.trim()).filter(Boolean).map((l) => JSON.parse(l));
    const slice = extractM6VerticalSlice(spec.taskId, ops, declMap, v1SqlText, v2SqlText);
    const sTok = tokenizerSuite.countTokens(slice.sliceText);
    const pTok = tokenizerSuite.countTokens(raw);
    const eTok = emptyTokenCounts();
    addTokenCounts(eTok, pTok);
    if (spec.ownsSqlDiff) addTokenCounts(eTok, sqlDiffTokens);

    m6Tasks.push({
      taskId: spec.taskId,
      opCount: ops.length,
      sliceDeclarations: slice.sliceNames,
      verticalSliceTokens: sTok,
      patchNdjsonTokens: pTok,
      totalEditOutputTokens: eTok
    });
    m6TotalOps += ops.length;
    addTokenCounts(m6CumSliceTokens, sTok);
    addTokenCounts(m6CumEditTokens, eTok);
  }

  // SMT Counterexample Envelope Token Audit (< 100 token target) from live compiler-emitted JSONL
  const smtJsonlPath = path.join(repoRoot, 'bench-out', 'm6-smt-envelopes.jsonl');
  const smtGdprPath = path.join(repoRoot, 'bench-out', 'm6-smt-gdpr-envelopes.jsonl');
  const smtLines = fs.existsSync(smtJsonlPath)
    ? fs.readFileSync(smtJsonlPath, 'utf8').trim().split('\n').filter(Boolean)
    : [];
  const smtGdprLines = fs.existsSync(smtGdprPath)
    ? fs.readFileSync(smtGdprPath, 'utf8').trim().split('\n').filter(Boolean)
    : [];

  const smtSamples = {};
  const namedSmt = [
    ['lockedGuardCounterexample', smtLines[0]],
    ['archivedImmutabilityCounterexample', smtLines[1]],
    ['arithmeticRefinementCounterexample', smtLines[2]],
    ['unreachableGuardDiagnostic', smtLines[3]],
    ['gdprScrubbedCounterexample', smtGdprLines[0]],
    ['undecidableFailClosedDiagnostic', smtGdprLines[1]]
  ];
  for (const [key, line] of namedSmt) {
    if (line) {
      smtSamples[key] = {
        jsonLine: line,
        bytes: Buffer.byteLength(line, 'utf8'),
        tokens: tokenizerSuite.countTokens(line)
      };
    }
  }

  const smt2BundlePath = path.join(repoRoot, 'bench-out', 'realworld-rosetta-m6.smt2');
  const smt2BundleText = fs.existsSync(smt2BundlePath) ? fs.readFileSync(smt2BundlePath, 'utf8') : '';
  const smt2BundleInfo = smt2BundleText
    ? {
      bytes: Buffer.byteLength(smt2BundleText, 'utf8'),
      lines: countLines(smt2BundleText),
      obligationsCount: (smt2BundleText.match(/\(check-sat\)/g) || []).length,
      tokens: tokenizerSuite.countTokens(smt2BundleText)
    }
    : null;

  const scalingM5 = computeScalingMetric(bench01N7Tokens, m5AppTokens);
  const scalingM6 = computeScalingMetric(bench01N7Tokens, m6AppTokens);

  const blackboxJvmM6 = readJsonIfExists(path.join(repoRoot, 'bench-out', 'blackbox-realworld-rosetta-m6.json'));
  const blackboxWasmM6 = readJsonIfExists(path.join(repoRoot, 'bench-out', 'blackbox-realworld-rosetta-m6-wasm.json'));
  const blackboxJavaM5 = readJsonIfExists(path.join(repoRoot, 'bench-out', 'blackbox-baseline-java-spring-realworld-m5.json'));
  const wasmM6Artifacts = inspectWasmArtifacts(path.join(repoRoot, 'bench-out', 'realworld-rosetta-m6-wasm'));

  const compactionSavings = {
    realworldRosSource_M6_vs_M5: computeReductionSummary(m5RosTokens, m6RosTokens),
    realworldTotalApp_M6_vs_M5: computeReductionSummary(m5AppTokens, m6AppTokens),
    realworldTotalApp_M6_vs_JavaSpringApp: computeReductionSummary(javaAppTokens, m6AppTokens),
    realworldTotalApp_M6_vs_JavaSpringWithTests: computeReductionSummary(javaWithTestsTokens, m6AppTokens)
  };

  const report = {
    schemaVersion: '0.4.0',
    milestone: 'M6',
    rosettaVersion: '0.2.0',
    generatedAtUtc: new Date().toISOString(),
    tokenizers: tokenizerSuite.metadata,
    grammarFootprint: {
      v0_1: { bytes: Buffer.byteLength(gbnfV1Text, 'utf8'), lines: countLines(gbnfV1Text), tokens: gbnfV1Tokens },
      v0_2: { bytes: Buffer.byteLength(gbnfV2Text, 'utf8'), lines: countLines(gbnfV2Text), tokens: gbnfV2Tokens }
    },
    policyCompactionN21: {
      rosettaM5: {
        rosOnlyTokens: m5RosTokens,
        totalAppWithoutTests: rosettaM5Scan.totals.total_app_without_tests
      },
      rosettaM6: {
        rosOnlyTokens: m6RosTokens,
        totalAppWithoutTests: rosettaM6Scan.totals.total_app_without_tests,
        files: rosettaM6Scan.files
      },
      javaSpringBaselineM5: {
        totalAppWithoutTests: javaV2Scan.totals.total_app_without_tests,
        totalAppWithTests: javaV2Scan.totals.total_app_with_tests
      },
      savings: compactionSavings
    },
    scalingElasticityN7toN21: {
      bench01N7AppTokens: bench01N7Tokens,
      rosettaM5BeforeCompaction: scalingM5,
      rosettaM6AfterPolicyCompaction: scalingM6,
      targetAlphaThreshold: 0.85
    },
    evolutionM6: {
      totalPatchOps: m6TotalOps,
      cumulativeVerticalSliceTokens: m6CumSliceTokens,
      cumulativeEditOutputTokens: m6CumEditTokens,
      tasks: m6Tasks
    },
    smtFormalVerification: {
      smt2Bundle: smt2BundleInfo,
      counterexampleEnvelopes: smtSamples,
      tokenBudgetTarget: 100
    },
    multiTargetBlackboxParity: {
      rosettaM6JvmTarget1: blackboxJvmM6,
      rosettaM6WasmTarget2: blackboxWasmM6,
      javaSpringBaseline: blackboxJavaM5,
      wasmM6Artifacts
    }
  };

  const outPath = path.join(repoRoot, 'bench-out', 'm6-empirical-metrics.json');
  fs.mkdirSync(path.dirname(outPath), { recursive: true });
  fs.writeFileSync(outPath, `${JSON.stringify(report, null, 2)}\n`, 'utf8');

  console.log('\n=== Rosetta M6 (v0.2) Empirical Multi-Tokenizer & Multi-Target Audit ===\n');
  console.log(renderAsciiTable(
    ['Artifact / Stack (N=21 RealWorld)', 'Files', 'Lines', 'o200k_base', 'cl100k_base', 'gemma_sp', 'vs Ref (o200k)'],
    [
      ['Java/Spring 4.2 v0.2 (app)', formatInt(javaV2Scan.totals.total_app_without_tests.files), formatInt(javaV2Scan.totals.total_app_without_tests.lines), formatInt(javaAppTokens.o200k_base), formatInt(javaAppTokens.cl100k_base), formatInt(javaAppTokens.gemma_sentencepiece), 'ref'],
      ['Java/Spring 4.2 v0.2 (app+tests)', formatInt(javaV2Scan.totals.total_app_with_tests.files), formatInt(javaV2Scan.totals.total_app_with_tests.lines), formatInt(javaWithTestsTokens.o200k_base), formatInt(javaWithTestsTokens.cl100k_base), formatInt(javaWithTestsTokens.gemma_sentencepiece), 'ref+test'],
      ['Rosetta v0.1 M5 (realworld.ros only)', '1', formatInt(rosettaM5Scan.categories.production_source.lines), formatInt(m5RosTokens.o200k_base), formatInt(m5RosTokens.cl100k_base), formatInt(m5RosTokens.gemma_sentencepiece), 'M5 .ros'],
      ['Rosetta v0.2 M6 (realworld.ros only)', '1', formatInt(rosettaM6Scan.categories.production_source.lines), formatInt(m6RosTokens.o200k_base), formatInt(m6RosTokens.cl100k_base), formatInt(m6RosTokens.gemma_sentencepiece), `-${compactionSavings.realworldRosSource_M6_vs_M5.reductionPct.o200k_base}% vs M5 .ros`],
      ['Rosetta v0.1 M5 (total app, alpha=1.174)', formatInt(rosettaM5Scan.totals.total_app_without_tests.files), formatInt(rosettaM5Scan.totals.total_app_without_tests.lines), formatInt(m5AppTokens.o200k_base), formatInt(m5AppTokens.cl100k_base), formatInt(m5AppTokens.gemma_sentencepiece), '-67.82% vs Java'],
      [`Rosetta v0.2 M6 (total app, alpha=${scalingM6.elasticityAlpha_log3.o200k_base})`, formatInt(rosettaM6Scan.totals.total_app_without_tests.files), formatInt(rosettaM6Scan.totals.total_app_without_tests.lines), formatInt(m6AppTokens.o200k_base), formatInt(m6AppTokens.cl100k_base), formatInt(m6AppTokens.gemma_sentencepiece), `-${compactionSavings.realworldTotalApp_M6_vs_JavaSpringApp.reductionPct.o200k_base}% vs Java`]
    ],
    new Set([1, 2, 3, 4, 5])
  ));
  console.log(`\nM6 metrics written to: ${outPath}`);
}

main();
