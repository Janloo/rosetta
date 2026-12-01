import crypto from 'node:crypto';
import fs from 'node:fs';
import path from 'node:path';
import { fileURLToPath } from 'node:url';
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
  const filesMap = new Map();
  const files = [];

  for (const item of rawFiles) {
    const text = item.buffer.toString('utf8');
    const category = categorizeFile(item.relPosix);
    const record = {
      path: item.relPosix,
      category,
      bytes: item.buffer.byteLength,
      lines: countLines(text),
      tokens: tokenizerSuite.countTokens(text),
      text
    };
    filesMap.set(item.relPosix, record);
    files.push({ path: record.path, category, bytes: record.bytes, lines: record.lines, tokens: record.tokens });
    addBucket(categories[category], record);
    addBucket(totalWithTests, record);
    if (category !== 'tests') addBucket(totalWithoutTests, record);
  }

  return {
    directory: rootDir,
    categories,
    totals: { total_app_without_tests: totalWithoutTests, total_app_with_tests: totalWithTests },
    filesMap,
    files
  };
}

function analyzeJavaEvolution(javaV1Scan, javaV2Scan, tokenizerSuite) {
  const allPaths = Array.from(new Set([...javaV1Scan.filesMap.keys(), ...javaV2Scan.filesMap.keys()])).sort();
  const createAcc = () => ({
    changedFiles: 0, addedFiles: 0, modifiedFiles: 0, deletedFiles: 0,
    hunkCount: 0, addedLines: 0, removedLines: 0,
    tContextRead_changedFilesV1: emptyTokenCounts(),
    tEditOutput_unifiedDiff: emptyTokenCounts(),
    tEditOutput_fullChangedFilesV2: emptyTokenCounts()
  });
  const appOnly = createAcc();
  const withTests = createAcc();
  const changedFiles = [];

  for (const relPosix of allPaths) {
    const f1 = javaV1Scan.filesMap.get(relPosix) ?? null;
    const f2 = javaV2Scan.filesMap.get(relPosix) ?? null;
    if (f1 && f2 && f1.text === f2.text) continue;
    const changeType = !f1 ? 'added' : !f2 ? 'deleted' : 'modified';
    const category = f2?.category ?? f1.category;
    const diff = computeUnifiedDiff(relPosix, f1 ? f1.text : null, f2 ? f2.text : null);
    const diffTokens = tokenizerSuite.countTokens(diff.diffText);
    const v1Tokens = f1 ? f1.tokens : emptyTokenCounts();
    const v2Tokens = f2 ? f2.tokens : emptyTokenCounts();
    changedFiles.push({
      path: relPosix, changeType, category,
      hunkCount: diff.hunkCount, addedLines: diff.addedLines, removedLines: diff.removedLines,
      v1Tokens, v2Tokens, unifiedDiffTokens: diffTokens
    });
    const apply = (acc) => {
      acc.changedFiles += 1;
      if (changeType === 'added') acc.addedFiles += 1;
      if (changeType === 'modified') acc.modifiedFiles += 1;
      if (changeType === 'deleted') acc.deletedFiles += 1;
      acc.hunkCount += diff.hunkCount;
      acc.addedLines += diff.addedLines;
      acc.removedLines += diff.removedLines;
      addTokenCounts(acc.tContextRead_changedFilesV1, v1Tokens);
      addTokenCounts(acc.tEditOutput_unifiedDiff, diffTokens);
      addTokenCounts(acc.tEditOutput_fullChangedFilesV2, v2Tokens);
    };
    apply(withTests);
    if (category !== 'tests') apply(appOnly);
  }
  return { appOnly, withTests, changedFiles };
}

function escapeRegExp(s) {
  return s.replace(/[.*+?^${}()|[\]\\]/g, '\\$&');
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

function parseRosettaDeclarations(sourceText) {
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
    const m = trimmed.match(/^(schema|port|artifact|topology)\s+([A-Za-z_][A-Za-z0-9_.]*)/);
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

function buildTier0RouteIndex(parsed) {
  const modHash = crypto.createHash('sha256').update(parsed.moduleName).digest('hex').slice(0, 8);
  const out = [`module ${parsed.moduleName} h:${modHash}`];
  for (const d of parsed.declarations) {
    if (d.kind !== 'artifact') continue;
    const capMatch = d.text.match(/\[([^\]]*)\]/);
    const caps = capMatch ? capMatch[1].split(',').map((s) => s.trim()).filter(Boolean).join(',') : '';
    const httpMatch = d.text.match(/on\s+http\s+(GET|POST|PUT|DELETE|PATCH)\s+"([^"]+)"/);
    const trigger = httpMatch ? `${httpMatch[1]} ${httpMatch[2]}` : 'call';
    const artHash = crypto.createHash('sha256').update(d.text).digest('hex').slice(0, 8);
    out.push(`${trigger} -> ${d.name} [${caps}] h:${artHash}`);
  }
  return `${out.join('\n')}\n`;
}

function applyPatchOp(declMap, opObj) {
  const op = opObj?.op;
  if (!op) return;
  if (op === 'add_schema_field' && opObj.schema && opObj.field && opObj.type) {
    const cur = declMap.get(`schema:${opObj.schema}`);
    if (!cur) return;
    const defPart = opObj.default !== undefined && opObj.default !== null ? ` = ${opObj.default}` : '';
    const fieldLine = `  ${opObj.field}: ${opObj.type}${defPart}`;
    const lines = cur.text.split('\n');
    const closeIdx = lines.lastIndexOf('}');
    if (closeIdx > 0) {
      lines[closeIdx - 1] = `${lines[closeIdx - 1]},`;
      lines.splice(closeIdx, 0, fieldLine);
      declMap.set(`schema:${opObj.schema}`, { ...cur, text: lines.join('\n') });
    }
    return;
  }
  if ((op === 'replace_schema' || op === 'update_schema') && opObj.schema) {
    const key = `schema:${opObj.schema}`;
    if (opObj.source) declMap.set(key, { kind: 'schema', name: opObj.schema, text: opObj.source });
    else if (opObj.type) declMap.set(key, { kind: 'schema', name: opObj.schema, text: `schema ${opObj.schema} = ${opObj.type}` });
    return;
  }
  if ((op === 'add_node' || op === 'set_guard') && opObj.artifact && opObj.node) {
    const cur = declMap.get(`artifact:${opObj.artifact}`);
    if (!cur) return;
    const lines = cur.text.split('\n');
    const exprText = op === 'set_guard'
      ? `guard ${opObj.condition} else ${opObj.elseError ?? 'GuardFailed'}`
      : opObj.expr;
    const newLines = [`  ${opObj.node} = ${exprText}`];
    if (op === 'set_guard' && opObj.handler) newLines.push(`    | ${opObj.elseError ?? 'GuardFailed'} -> ${opObj.handler}`);
    let insertIdx = lines.findIndex((l) => l.trim().startsWith('emit '));
    if (opObj.after) {
      const aIdx = lines.findIndex((l) => new RegExp(`^\\s*${escapeRegExp(opObj.after)}\\s*=`).test(l));
      if (aIdx !== -1) {
        insertIdx = aIdx + 1;
        while (insertIdx < lines.length && lines[insertIdx].trim().startsWith('|')) insertIdx += 1;
      }
    } else if (opObj.before) {
      const bIdx = lines.findIndex((l) => new RegExp(`^\\s*${escapeRegExp(opObj.before)}\\s*=`).test(l));
      if (bIdx !== -1) insertIdx = bIdx;
    }
    if (insertIdx === -1) insertIdx = Math.max(1, lines.length - 1);
    lines.splice(insertIdx, 0, ...newLines);
    declMap.set(`artifact:${opObj.artifact}`, { ...cur, text: lines.join('\n') });
    return;
  }
  if (op === 'replace_node' && opObj.artifact && opObj.node && opObj.expr) {
    const cur = declMap.get(`artifact:${opObj.artifact}`);
    if (!cur) return;
    const nodeRe = new RegExp(`^\\s*${escapeRegExp(opObj.node)}\\s*=`);
    const nextLines = cur.text.split('\n').map((l) => (nodeRe.test(l) ? `  ${opObj.node} = ${opObj.expr}` : l));
    declMap.set(`artifact:${opObj.artifact}`, { ...cur, text: nextLines.join('\n') });
    return;
  }
  if (op === 'add_capability' && opObj.artifact && opObj.port) {
    const cur = declMap.get(`artifact:${opObj.artifact}`);
    if (!cur) return;
    const lines = cur.text.split('\n');
    lines[0] = lines[0].replace(/\[([^\]]*)\]/, (m, inner) => {
      const parts = inner.split(',').map((s) => s.trim()).filter(Boolean);
      if (!parts.includes(opObj.port)) parts.push(opObj.port);
      return `[${parts.join(', ')}]`;
    });
    declMap.set(`artifact:${opObj.artifact}`, { ...cur, text: lines.join('\n') });
  }
}

function extractVerticalSlice(taskId, patchOps, stateDeclMap, v1SqlText, v2SqlText) {
  const allSchemas = [];
  const allPorts = [];
  for (const d of stateDeclMap.values()) {
    if (d.kind === 'schema') allSchemas.push(d.name);
    if (d.kind === 'port') allPorts.push(d.name);
  }
  const selected = new Set();
  const queue = [];
  const enqueue = (k) => {
    if (!selected.has(k) && stateDeclMap.has(k)) {
      selected.add(k);
      queue.push(k);
    }
  };
  for (const op of patchOps) {
    if (op.schema) enqueue(`schema:${op.schema}`);
    if (op.artifact) enqueue(`artifact:${op.artifact}`);
    if (op.port) enqueue(`port:${op.port}`);
    const ser = JSON.stringify(op);
    for (const s of allSchemas) if (new RegExp(`\\b${escapeRegExp(s)}\\b`).test(ser)) enqueue(`schema:${s}`);
    for (const p of allPorts) if (new RegExp(`\\b${escapeRegExp(p)}\\b`).test(ser)) enqueue(`port:${p}`);
  }
  while (queue.length > 0) {
    const k = queue.shift();
    const d = stateDeclMap.get(k);
    if (!d) continue;
    for (const s of allSchemas) if (s !== d.name && new RegExp(`\\b${escapeRegExp(s)}\\b`).test(d.text)) enqueue(`schema:${s}`);
    for (const p of allPorts) if (p !== d.name && new RegExp(`\\b${escapeRegExp(p)}\\b`).test(d.text)) enqueue(`port:${p}`);
  }
  const ordered = [];
  for (const d of stateDeclMap.values()) {
    if (selected.has(`${d.kind}:${d.name}`)) ordered.push(d);
  }
  const parts = ordered.map((d) => d.text);
  const includesSchemaSql = taskId === 'RW-MNT-1' && Boolean(v1SqlText) && v1SqlText !== v2SqlText;
  if (includesSchemaSql) parts.push(v1SqlText.trimEnd());
  return {
    sliceText: parts.join('\n\n'),
    sliceNames: [...ordered.map((d) => `${d.kind} ${d.name}`), ...(includesSchemaSql ? ['sql schema.sql'] : [])]
  };
}

function analyzeRosettaEvolution(rosettaV1Dir, rosettaV2Dir, tokenizerSuite) {
  const v1RosText = fs.readFileSync(path.join(rosettaV1Dir, 'src', 'realworld.ros'), 'utf8');
  const v1SqlText = fs.readFileSync(path.join(rosettaV1Dir, 'schema.sql'), 'utf8');
  const v2SqlText = fs.readFileSync(path.join(rosettaV2Dir, 'schema.sql'), 'utf8');

  const parsedV1 = parseRosettaDeclarations(v1RosText);
  const tier0IndexText = buildTier0RouteIndex(parsedV1);
  const tier0IndexTokens = tokenizerSuite.countTokens(tier0IndexText);
  const stateDeclMap = new Map(parsedV1.declarations.map((d) => [`${d.kind}:${d.name}`, { ...d }]));

  const patchesDir = path.join(rosettaV2Dir, 'patches');
  const taskSpecs = [
    { taskId: 'RW-MNT-1', file: 'rw-mnt-1-reading-time.ndjson', ownsSqlDiff: true },
    { taskId: 'RW-MNT-2', file: 'rw-mnt-2-locked-guard.ndjson', ownsSqlDiff: false },
    { taskId: 'RW-MNT-3', file: 'rw-mnt-3-markdown-sha256.ndjson', ownsSqlDiff: false }
  ];

  const sqlDiff = computeUnifiedDiff('schema.sql', v1SqlText, v2SqlText);
  const sqlDiffTokens = sqlDiff.changed ? tokenizerSuite.countTokens(sqlDiff.diffText) : emptyTokenCounts();

  const tasks = [];
  const cumulative = {
    opCount: 0,
    patchNdjsonTokens: emptyTokenCounts(),
    schemaSqlDiffTokens: cloneTokens(sqlDiffTokens),
    totalEditOutputTokens: emptyTokenCounts(),
    verticalSliceContextTokens: emptyTokenCounts(),
    tier0IndexPlusSliceTokens: emptyTokenCounts()
  };

  for (const spec of taskSpecs) {
    const raw = fs.readFileSync(path.join(patchesDir, spec.file), 'utf8');
    const ops = raw.replace(/\r\n/g, '\n').split('\n').map((l) => l.trim()).filter((l) => l.length > 0 && !l.startsWith('//')).map((l) => JSON.parse(l));
    const slice = extractVerticalSlice(spec.taskId, ops, stateDeclMap, v1SqlText, v2SqlText);
    const sliceTokens = tokenizerSuite.countTokens(slice.sliceText);
    const indexPlusSlice = emptyTokenCounts();
    addTokenCounts(indexPlusSlice, tier0IndexTokens);
    addTokenCounts(indexPlusSlice, sliceTokens);

    const ndjsonTokens = tokenizerSuite.countTokens(raw);
    const taskSqlTokens = spec.ownsSqlDiff ? cloneTokens(sqlDiffTokens) : emptyTokenCounts();
    const editTokens = emptyTokenCounts();
    addTokenCounts(editTokens, ndjsonTokens);
    addTokenCounts(editTokens, taskSqlTokens);

    for (const op of ops) applyPatchOp(stateDeclMap, op);

    tasks.push({
      taskId: spec.taskId,
      file: `patches/${spec.file}`,
      opCount: ops.length,
      verticalSliceDeclarations: slice.sliceNames,
      verticalSliceContextTokens: sliceTokens,
      tier0IndexPlusSliceTokens: indexPlusSlice,
      patchNdjsonTokens: ndjsonTokens,
      schemaSqlDiffTokens: taskSqlTokens,
      totalEditOutputTokens: editTokens
    });

    cumulative.opCount += ops.length;
    addTokenCounts(cumulative.patchNdjsonTokens, ndjsonTokens);
    addTokenCounts(cumulative.totalEditOutputTokens, editTokens);
    addTokenCounts(cumulative.verticalSliceContextTokens, sliceTokens);
    addTokenCounts(cumulative.tier0IndexPlusSliceTokens, indexPlusSlice);
  }

  return {
    tier0RouteIndex: {
      lines: countLines(tier0IndexText),
      bytes: Buffer.byteLength(tier0IndexText, 'utf8'),
      tokens: tier0IndexTokens
    },
    tasks,
    cumulative
  };
}

function computeScalingMetric(tokensN7, tokensN21) {
  const ratio = {};
  const elasticityAlpha = {};
  const log3 = Math.log(3); // N=21 / N=7 = 3.0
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

function computeLocalizationRatio(cumCtxTokens, repoV1Tokens, taskCount = 3) {
  const out = {};
  for (const id of TOKENIZER_IDS) {
    const avgTaskCtx = (cumCtxTokens[id] ?? 0) / taskCount;
    const repo = repoV1Tokens[id] ?? 0;
    out[id] = repo > 0 ? roundTo((avgTaskCtx / repo) * 100, 2) : null;
  }
  return out;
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

  const javaV1Dir = path.join(benchmarksDir, 'baseline-java-spring-realworld');
  const javaV2Dir = path.join(benchmarksDir, 'baseline-java-spring-realworld-m5');
  const rosettaV1Dir = path.join(repoRoot, 'examples', 'realworld-rosetta');
  const rosettaV2Dir = path.join(repoRoot, 'examples', 'realworld-rosetta-m5');

  const javaV1Scan = scanRepoDirectory(javaV1Dir, tokenizerSuite);
  const javaV2Scan = scanRepoDirectory(javaV2Dir, tokenizerSuite);
  const rosettaV1Scan = scanRepoDirectory(rosettaV1Dir, tokenizerSuite);
  const rosettaV2Scan = scanRepoDirectory(rosettaV2Dir, tokenizerSuite, { excludeSubdirs: ['patches'] });

  const javaEvolution = analyzeJavaEvolution(javaV1Scan, javaV2Scan, tokenizerSuite);
  const rosettaEvolution = analyzeRosettaEvolution(rosettaV1Dir, rosettaV2Dir, tokenizerSuite);

  const m4Metrics = readJsonIfExists(path.join(repoRoot, 'bench-out', 'm4-empirical-metrics.json'));
  const blackboxRosetta = readJsonIfExists(path.join(repoRoot, 'bench-out', 'blackbox-realworld-rosetta-m5.json'));
  const blackboxJava = readJsonIfExists(path.join(repoRoot, 'bench-out', 'blackbox-baseline-java-spring-realworld-m5.json'));
  const wasmInfo = inspectWasmArtifacts(path.join(repoRoot, 'bench-out', 'realworld-rosetta-m5-wasm'));

  // Sub-linear scaling curve (N=7 Bench-01 vs N=21 RealWorld Conduit)
  let scalingCurve = null;
  if (m4Metrics?.repoFootprint?.available && m4Metrics?.evolutionComparison?.rosetta && m4Metrics?.evolutionComparison?.java) {
    const rRepoV1_7 = m4Metrics.repoFootprint.rosetta.v1.totals.total_app_without_tests.tokens;
    const rRepoV2_7 = m4Metrics.repoFootprint.rosetta.v2.totals.total_app_without_tests.tokens;
    const jRepoV1_7 = m4Metrics.repoFootprint.java.v1.totals.total_app_without_tests.tokens;
    const jRepoV2_7 = m4Metrics.repoFootprint.java.v2.totals.total_app_without_tests.tokens;
    const rCtx_7 = m4Metrics.evolutionComparison.rosetta.cumulative.verticalSliceContextTokens;
    const rEdit_7 = m4Metrics.evolutionComparison.rosetta.cumulative.totalEditOutputTokens;
    const jCtx_7 = m4Metrics.evolutionComparison.java.appOnly.tContextRead_changedFilesV1;
    const jEdit_7 = m4Metrics.evolutionComparison.java.appOnly.tEditOutput_unifiedDiff;

    const rRepoV1_21 = rosettaV1Scan.totals.total_app_without_tests.tokens;
    const rRepoV2_21 = rosettaV2Scan.totals.total_app_without_tests.tokens;
    const jRepoV1_21 = javaV1Scan.totals.total_app_without_tests.tokens;
    const jRepoV2_21 = javaV2Scan.totals.total_app_without_tests.tokens;
    const rCtxPure_21 = rosettaEvolution.cumulative.verticalSliceContextTokens;
    const rCtxWithIndex_21 = rosettaEvolution.cumulative.tier0IndexPlusSliceTokens;
    const rEdit_21 = rosettaEvolution.cumulative.totalEditOutputTokens;
    const jCtx_21 = javaEvolution.appOnly.tContextRead_changedFilesV1;
    const jEdit_21 = javaEvolution.appOnly.tEditOutput_unifiedDiff;

    scalingCurve = {
      endpointsScaleFactor: 3.0,
      n7Benchmark: 'Bench-01 (7 endpoints, MNT-1..3)',
      n21Benchmark: 'RealWorld Conduit + File Export (21 endpoints, RW-MNT-1..3)',
      repoV2AppFootprint: {
        rosetta: computeScalingMetric(rRepoV2_7, rRepoV2_21),
        javaSpring: computeScalingMetric(jRepoV2_7, jRepoV2_21)
      },
      maintenanceContextRead: {
        rosettaPureVerticalSlice: computeScalingMetric(rCtx_7, rCtxPure_21),
        rosettaTier0IndexPlusSlice: computeScalingMetric(rCtx_7, rCtxWithIndex_21),
        javaSpringChangedAppFiles: computeScalingMetric(jCtx_7, jCtx_21)
      },
      maintenanceEditOutput: {
        rosettaNdjsonPlusSql: computeScalingMetric(rEdit_7, rEdit_21),
        javaSpringUnifiedDiff: computeScalingMetric(jEdit_7, jEdit_21)
      },
      avgTaskLocalizationRatioPctOfRepo: {
        rosettaPureSlice_N7: computeLocalizationRatio(rCtx_7, rRepoV1_7),
        rosettaPureSlice_N21: computeLocalizationRatio(rCtxPure_21, rRepoV1_21),
        rosettaTier0PlusSlice_N21: computeLocalizationRatio(rCtxWithIndex_21, rRepoV1_21),
        javaSpring_N7: computeLocalizationRatio(jCtx_7, jRepoV1_7),
        javaSpring_N21: computeLocalizationRatio(jCtx_21, jRepoV1_21)
      }
    };
  }

  const savings = {
    repoV2AppWithoutTests: computeReductionSummary(
      javaV2Scan.totals.total_app_without_tests.tokens,
      rosettaV2Scan.totals.total_app_without_tests.tokens
    ),
    repoV2AppWithTests: computeReductionSummary(
      javaV2Scan.totals.total_app_with_tests.tokens,
      rosettaV2Scan.totals.total_app_with_tests.tokens
    ),
    tContextRead_pureSlice_vs_javaChangedApp: computeReductionSummary(
      javaEvolution.appOnly.tContextRead_changedFilesV1,
      rosettaEvolution.cumulative.verticalSliceContextTokens
    ),
    tContextRead_tier0PlusSlice_vs_javaChangedApp: computeReductionSummary(
      javaEvolution.appOnly.tContextRead_changedFilesV1,
      rosettaEvolution.cumulative.tier0IndexPlusSliceTokens
    ),
    tEditOutput_ndjson_vs_javaUnifiedDiff: computeReductionSummary(
      javaEvolution.appOnly.tEditOutput_unifiedDiff,
      rosettaEvolution.cumulative.totalEditOutputTokens
    ),
    tEditOutput_ndjson_vs_javaFullRewritten: computeReductionSummary(
      javaEvolution.appOnly.tEditOutput_fullChangedFilesV2,
      rosettaEvolution.cumulative.totalEditOutputTokens
    )
  };

  const stripText = (scan) => ({
    directory: scan.directory,
    categories: scan.categories,
    totals: scan.totals,
    files: scan.files
  });

  const report = {
    schemaVersion: '0.3.0',
    milestone: 'M5',
    generatedAtUtc: new Date().toISOString(),
    tokenizers: tokenizerSuite.metadata,
    repoFootprintN21: {
      java: { v1: stripText(javaV1Scan), v2: stripText(javaV2Scan) },
      rosetta: { v1: stripText(rosettaV1Scan), v2: stripText(rosettaV2Scan) }
    },
    evolutionN21: {
      java: javaEvolution,
      rosetta: rosettaEvolution,
      savings
    },
    scalingCurveN7toN21: scalingCurve,
    blackboxParity: {
      rosettaM5: blackboxRosetta,
      javaSpringM5: blackboxJava
    },
    wasmTarget2: wasmInfo
  };

  const outPath = path.join(repoRoot, 'bench-out', 'm5-empirical-metrics.json');
  fs.mkdirSync(path.dirname(outPath), { recursive: true });
  fs.writeFileSync(outPath, `${JSON.stringify(report, null, 2)}\n`, 'utf8');

  console.log('\n=== Rosetta M5 Level-2 Scaling Empirical Audit (N=21 RealWorld Conduit vs N=7 Bench-01) ===\n');
  console.log(renderAsciiTable(
    ['Stack / Version (N=21)', 'Files', 'Lines', 'o200k_base', 'cl100k_base', 'gemma_sp'],
    [
      ['Java/Spring v0.1 (app)', formatInt(javaV1Scan.totals.total_app_without_tests.files), formatInt(javaV1Scan.totals.total_app_without_tests.lines), formatInt(javaV1Scan.totals.total_app_without_tests.tokens.o200k_base), formatInt(javaV1Scan.totals.total_app_without_tests.tokens.cl100k_base), formatInt(javaV1Scan.totals.total_app_without_tests.tokens.gemma_sentencepiece)],
      ['Java/Spring v0.2 M5 (app)', formatInt(javaV2Scan.totals.total_app_without_tests.files), formatInt(javaV2Scan.totals.total_app_without_tests.lines), formatInt(javaV2Scan.totals.total_app_without_tests.tokens.o200k_base), formatInt(javaV2Scan.totals.total_app_without_tests.tokens.cl100k_base), formatInt(javaV2Scan.totals.total_app_without_tests.tokens.gemma_sentencepiece)],
      ['Java/Spring v0.2 M5 (+tests)', formatInt(javaV2Scan.totals.total_app_with_tests.files), formatInt(javaV2Scan.totals.total_app_with_tests.lines), formatInt(javaV2Scan.totals.total_app_with_tests.tokens.o200k_base), formatInt(javaV2Scan.totals.total_app_with_tests.tokens.cl100k_base), formatInt(javaV2Scan.totals.total_app_with_tests.tokens.gemma_sentencepiece)],
      ['Rosetta v0.1 (app)', formatInt(rosettaV1Scan.totals.total_app_without_tests.files), formatInt(rosettaV1Scan.totals.total_app_without_tests.lines), formatInt(rosettaV1Scan.totals.total_app_without_tests.tokens.o200k_base), formatInt(rosettaV1Scan.totals.total_app_without_tests.tokens.cl100k_base), formatInt(rosettaV1Scan.totals.total_app_without_tests.tokens.gemma_sentencepiece)],
      ['Rosetta v0.2 M5 (app)', formatInt(rosettaV2Scan.totals.total_app_without_tests.files), formatInt(rosettaV2Scan.totals.total_app_without_tests.lines), formatInt(rosettaV2Scan.totals.total_app_without_tests.tokens.o200k_base), formatInt(rosettaV2Scan.totals.total_app_without_tests.tokens.cl100k_base), formatInt(rosettaV2Scan.totals.total_app_without_tests.tokens.gemma_sentencepiece)]
    ],
    new Set([1, 2, 3, 4, 5])
  ));
  console.log('');
  console.log(renderAsciiTable(
    ['RW-MNT-1..3 Metric (N=21)', 'o200k_base', 'cl100k_base', 'gemma_sp'],
    [
      ['Rosetta Tier-0 Route Index (21 routes)', formatInt(rosettaEvolution.tier0RouteIndex.tokens.o200k_base), formatInt(rosettaEvolution.tier0RouteIndex.tokens.cl100k_base), formatInt(rosettaEvolution.tier0RouteIndex.tokens.gemma_sentencepiece)],
      ['Rosetta T_context_read (Pure Slices, 3 tasks)', formatInt(rosettaEvolution.cumulative.verticalSliceContextTokens.o200k_base), formatInt(rosettaEvolution.cumulative.verticalSliceContextTokens.cl100k_base), formatInt(rosettaEvolution.cumulative.verticalSliceContextTokens.gemma_sentencepiece)],
      ['Rosetta T_context_read (Tier-0 + Slices)', formatInt(rosettaEvolution.cumulative.tier0IndexPlusSliceTokens.o200k_base), formatInt(rosettaEvolution.cumulative.tier0IndexPlusSliceTokens.cl100k_base), formatInt(rosettaEvolution.cumulative.tier0IndexPlusSliceTokens.gemma_sentencepiece)],
      ['Java/Spring T_context_read (changed app files)', formatInt(javaEvolution.appOnly.tContextRead_changedFilesV1.o200k_base), formatInt(javaEvolution.appOnly.tContextRead_changedFilesV1.cl100k_base), formatInt(javaEvolution.appOnly.tContextRead_changedFilesV1.gemma_sentencepiece)],
      ['Rosetta T_edit_output (18 NDJSON + SQL diff)', formatInt(rosettaEvolution.cumulative.totalEditOutputTokens.o200k_base), formatInt(rosettaEvolution.cumulative.totalEditOutputTokens.cl100k_base), formatInt(rosettaEvolution.cumulative.totalEditOutputTokens.gemma_sentencepiece)],
      ['Java/Spring T_edit_output (unified diff -U3)', formatInt(javaEvolution.appOnly.tEditOutput_unifiedDiff.o200k_base), formatInt(javaEvolution.appOnly.tEditOutput_unifiedDiff.cl100k_base), formatInt(javaEvolution.appOnly.tEditOutput_unifiedDiff.gemma_sentencepiece)]
    ],
    new Set([1, 2, 3])
  ));
  if (scalingCurve) {
    console.log('\nSub-Linear Scaling Law (N=7 Bench-01 -> N=21 RealWorld Conduit, 3x endpoints):');
    const sc = scalingCurve;
    console.log(renderAsciiTable(
      ['Scaling Dimension (o200k_base)', 'N=7', 'N=21', 'Growth (x)', 'Elasticity alpha'],
      [
        ['Rosetta Repo v0.2 (app)', formatInt(sc.repoV2AppFootprint.rosetta.n7.o200k_base), formatInt(sc.repoV2AppFootprint.rosetta.n21.o200k_base), String(sc.repoV2AppFootprint.rosetta.growthRatio_3xEndpoints.o200k_base), String(sc.repoV2AppFootprint.rosetta.elasticityAlpha_log3.o200k_base)],
        ['Java/Spring Repo v0.2 (app)', formatInt(sc.repoV2AppFootprint.javaSpring.n7.o200k_base), formatInt(sc.repoV2AppFootprint.javaSpring.n21.o200k_base), String(sc.repoV2AppFootprint.javaSpring.growthRatio_3xEndpoints.o200k_base), String(sc.repoV2AppFootprint.javaSpring.elasticityAlpha_log3.o200k_base)],
        ['Rosetta T_ctx (Pure Slice)', formatInt(sc.maintenanceContextRead.rosettaPureVerticalSlice.n7.o200k_base), formatInt(sc.maintenanceContextRead.rosettaPureVerticalSlice.n21.o200k_base), String(sc.maintenanceContextRead.rosettaPureVerticalSlice.growthRatio_3xEndpoints.o200k_base), String(sc.maintenanceContextRead.rosettaPureVerticalSlice.elasticityAlpha_log3.o200k_base)],
        ['Rosetta T_ctx (Tier-0 + Slice)', formatInt(sc.maintenanceContextRead.rosettaTier0IndexPlusSlice.n7.o200k_base), formatInt(sc.maintenanceContextRead.rosettaTier0IndexPlusSlice.n21.o200k_base), String(sc.maintenanceContextRead.rosettaTier0IndexPlusSlice.growthRatio_3xEndpoints.o200k_base), String(sc.maintenanceContextRead.rosettaTier0IndexPlusSlice.elasticityAlpha_log3.o200k_base)],
        ['Java/Spring T_ctx (app files)', formatInt(sc.maintenanceContextRead.javaSpringChangedAppFiles.n7.o200k_base), formatInt(sc.maintenanceContextRead.javaSpringChangedAppFiles.n21.o200k_base), String(sc.maintenanceContextRead.javaSpringChangedAppFiles.growthRatio_3xEndpoints.o200k_base), String(sc.maintenanceContextRead.javaSpringChangedAppFiles.elasticityAlpha_log3.o200k_base)]
      ],
      new Set([1, 2, 3, 4])
    ));
    console.log(`Avg per-task context localization (% of v0.1 repo, o200k): Rosetta N=7 ${sc.avgTaskLocalizationRatioPctOfRepo.rosettaPureSlice_N7.o200k_base}% -> N=21 Pure ${sc.avgTaskLocalizationRatioPctOfRepo.rosettaPureSlice_N21.o200k_base}% (Tier-0+Slice ${sc.avgTaskLocalizationRatioPctOfRepo.rosettaTier0PlusSlice_N21.o200k_base}%) | Java N=7 ${sc.avgTaskLocalizationRatioPctOfRepo.javaSpring_N7.o200k_base}% -> N=21 ${sc.avgTaskLocalizationRatioPctOfRepo.javaSpring_N21.o200k_base}%`);
  }
  console.log(`\nM5 metrics written to: ${outPath}`);
}

main();
