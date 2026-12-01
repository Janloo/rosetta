import fs from 'node:fs';
import path from 'node:path';
import { fileURLToPath } from 'node:url';
import { categorizeFile } from './count-tokens.mjs';
import {
  formatInt,
  parseCliArgs,
  renderAsciiTable,
  resolveMetricRoots
} from './lib/cli.mjs';
import {
  TOKENIZER_IDS,
  addTokenCounts,
  computeDiagnosticBloat,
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
  '.git',
  '.gradle',
  'node_modules',
  'bench-out',
  'capsules-tmp',
  '.idea',
  '.vscode',
  '__pycache__',
  '.venv',
  'venv'
]);

const BUILD_OUTPUT_DIRS = new Set(['build', 'target', 'out', 'dist', 'bin']);

const EXCLUDED_FILENAMES = new Set([
  'gradlew',
  'gradlew.bat',
  'mvnw',
  'mvnw.cmd',
  '.ds_store',
  'thumbs.db',
  'desktop.ini',
  '.gitkeep'
]);

const EXCLUDED_BINARY_EXTENSIONS = new Set([
  '.jar', '.war', '.ear', '.class', '.jmod',
  '.png', '.jpg', '.jpeg', '.gif', '.webp', '.ico', '.bmp', '.tiff',
  '.pdf', '.zip', '.tar', '.gz', '.bz2', '.xz', '.7z', '.rar',
  '.db', '.sqlite', '.sqlite3', '.bin', '.dat', '.exe', '.dll', '.so', '.dylib',
  '.o', '.a', '.lib', '.obj', '.pdb', '.wasm', '.pyc', '.pyo', '.pyd',
  '.woff', '.woff2', '.ttf', '.otf', '.eot',
  '.mp3', '.mp4', '.wav', '.avi', '.mov', '.iml',
  '.p12', '.jks', '.keystore', '.truststore', '.log', '.tmp', '.swp', '.swo'
]);

function printUsage() {
  console.log(`Usage: node metrics/measure-m4-benchmark.mjs [options]

Options:
  --java-v1 <dir>         Baseline v0.1 directory (default: benchmarks/baseline-java-spring)
  --java-v2 <dir>         Baseline v0.2 M4 directory (default: benchmarks/baseline-java-spring-m4)
  --rosetta-v1 <dir>      Rosetta v0.1 directory (default: examples/bench-01-rosetta)
  --rosetta-v2 <dir>      Rosetta v0.2 M4 directory (default: examples/bench-01-rosetta-m4)
  --patches-dir <dir>     Rosetta M4 NDJSON patches directory (default: <rosetta-v2>/patches)
  --java-faults <path>    Java M4 faults-result.json or certificate JSON
  --rosetta-faults <path> Rosetta M4 faults-result.json or certificate JSON
  --out <path>            Output JSON path (default: bench-out/m4-empirical-metrics.json)
  --allow-incomplete      Emit partial report if M4 targets/reports are not yet present
  -h, --help              Show this help message`);
}

function emptyBucket() {
  return {
    files: 0,
    bytes: 0,
    lines: 0,
    tokens: emptyTokenCounts()
  };
}

function addBucket(acc, entry) {
  acc.files += 1;
  acc.bytes += entry.bytes;
  acc.lines += entry.lines;
  addTokenCounts(acc.tokens, entry.tokens);
}

function cloneTokens(tokens) {
  return {
    o200k_base: tokens.o200k_base ?? 0,
    cl100k_base: tokens.cl100k_base ?? 0,
    gemma_sentencepiece: tokens.gemma_sentencepiece ?? 0
  };
}

function roundTo(value, decimals = 2) {
  const factor = 10 ** decimals;
  return Math.round(value * factor) / factor;
}

function computeDeltaSummary(beforeTokens, afterTokens) {
  const delta = emptyTokenCounts();
  const pct = {};
  for (const id of TOKENIZER_IDS) {
    const b = beforeTokens[id] ?? 0;
    const a = afterTokens[id] ?? 0;
    delta[id] = a - b;
    pct[id] = b > 0 ? roundTo(((a - b) / b) * 100, 2) : null;
  }
  return { delta, pct };
}

function computeReductionSummary(referenceTokens, candidateTokens) {
  const saved = emptyTokenCounts();
  const reductionPct = {};
  for (const id of TOKENIZER_IDS) {
    const ref = referenceTokens[id] ?? 0;
    const cand = candidateTokens[id] ?? 0;
    saved[id] = ref - cand;
    reductionPct[id] = ref > 0 ? roundTo(((ref - cand) / ref) * 100, 2) : null;
  }
  return { saved, reductionPct };
}

function isExcludedDir(dirName, relPosix, extraExcludedTopDirs) {
  const lowerName = dirName.toLowerCase();
  if (ALWAYS_EXCLUDED_DIRS.has(lowerName)) {
    return true;
  }
  if (extraExcludedTopDirs.has(relPosix)) {
    return true;
  }
  if (relPosix === 'gradle/wrapper' || relPosix.endsWith('/gradle/wrapper')) {
    return true;
  }
  if (BUILD_OUTPUT_DIRS.has(lowerName)) {
    const insideSrc = relPosix.startsWith('src/') || relPosix.includes('/src/');
    if (!insideSrc) {
      return true;
    }
  }
  return false;
}

function isExcludedFile(fileName, buffer) {
  const lowerName = fileName.toLowerCase();
  if (EXCLUDED_FILENAMES.has(lowerName)) {
    return true;
  }
  const ext = path.posix.extname(lowerName);
  if (EXCLUDED_BINARY_EXTENSIONS.has(ext)) {
    return true;
  }
  const sample = buffer.subarray(0, Math.min(buffer.byteLength, 8192));
  return sample.includes(0);
}

function scanRepoDirectory(rootDir, tokenizerSuite, { excludeSubdirs = [] } = {}) {
  const extraExcluded = new Set(excludeSubdirs.map((d) => d.toLowerCase()));
  const rawFiles = [];

  function walk(currentDir, relPrefix) {
    const entries = fs.readdirSync(currentDir, { withFileTypes: true });
    entries.sort((a, b) => (a.name < b.name ? -1 : a.name > b.name ? 1 : 0));

    for (const entry of entries) {
      if (entry.isSymbolicLink()) {
        continue;
      }
      const relPosix = relPrefix ? `${relPrefix}/${entry.name}` : entry.name;
      const absPath = path.join(currentDir, entry.name);

      if (entry.isDirectory()) {
        if (isExcludedDir(entry.name, relPosix.toLowerCase(), extraExcluded)) {
          continue;
        }
        walk(absPath, relPosix);
        continue;
      }
      if (!entry.isFile()) {
        continue;
      }
      const lowerName = entry.name.toLowerCase();
      if (EXCLUDED_FILENAMES.has(lowerName)) {
        continue;
      }
      const ext = path.posix.extname(lowerName);
      if (EXCLUDED_BINARY_EXTENSIONS.has(ext)) {
        continue;
      }
      const buffer = fs.readFileSync(absPath);
      if (isExcludedFile(entry.name, buffer)) {
        continue;
      }
      rawFiles.push({ relPosix, buffer });
    }
  }

  walk(rootDir, '');
  rawFiles.sort((a, b) => (a.relPosix < b.relPosix ? -1 : a.relPosix > b.relPosix ? 1 : 0));

  const categories = Object.fromEntries(CATEGORIES.map((c) => [c, emptyBucket()]));
  const totalWithoutTests = emptyBucket();
  const totalWithTests = emptyBucket();
  const filesMap = new Map();
  const fileSummaries = [];

  for (const item of rawFiles) {
    const text = item.buffer.toString('utf8');
    const category = categorizeFile(item.relPosix);
    const bytes = item.buffer.byteLength;
    const lines = countLines(text);
    const tokens = tokenizerSuite.countTokens(text);

    const record = {
      path: item.relPosix,
      category,
      bytes,
      lines,
      tokens,
      text
    };
    filesMap.set(item.relPosix, record);
    fileSummaries.push({
      path: item.relPosix,
      category,
      bytes,
      lines,
      tokens
    });

    addBucket(categories[category], record);
    addBucket(totalWithTests, record);
    if (category !== 'tests') {
      addBucket(totalWithoutTests, record);
    }
  }

  return {
    directory: rootDir,
    categories,
    totals: {
      total_app_without_tests: totalWithoutTests,
      total_app_with_tests: totalWithTests
    },
    filesMap,
    files: fileSummaries
  };
}

function splitLinesNormalized(text) {
  if (text === null || text === undefined || text.length === 0) {
    return [];
  }
  const normalized = text.replace(/\r\n/g, '\n');
  const lines = normalized.split('\n');
  if (lines.length > 0 && lines[lines.length - 1] === '') {
    lines.pop();
  }
  return lines;
}

/**
 * Computes line-level Myers/LCS edit script between two line arrays after prefix/suffix trimming.
 */
function computeLineOps(oldLines, newLines) {
  let prefix = 0;
  while (
    prefix < oldLines.length &&
    prefix < newLines.length &&
    oldLines[prefix] === newLines[prefix]
  ) {
    prefix += 1;
  }

  let oldEnd = oldLines.length - 1;
  let newEnd = newLines.length - 1;
  while (
    oldEnd >= prefix &&
    newEnd >= prefix &&
    oldLines[oldEnd] === newLines[newEnd]
  ) {
    oldEnd -= 1;
    newEnd -= 1;
  }

  const ops = [];
  for (let i = 0; i < prefix; i += 1) {
    ops.push({ type: 'equal', line: oldLines[i], oldLine: i + 1, newLine: i + 1 });
  }

  const midOld = oldLines.slice(prefix, oldEnd + 1);
  const midNew = newLines.slice(prefix, newEnd + 1);
  const m = midOld.length;
  const n = midNew.length;

  if (m === 0 && n === 0) {
    // Identical
  } else if (m === 0) {
    for (let j = 0; j < n; j += 1) {
      ops.push({ type: 'insert', line: midNew[j], oldLine: null, newLine: prefix + j + 1 });
    }
  } else if (n === 0) {
    for (let i = 0; i < m; i += 1) {
      ops.push({ type: 'delete', line: midOld[i], oldLine: prefix + i + 1, newLine: null });
    }
  } else if (m * n <= 4_000_000) {
    // Standard LCS DP table using flat Int32Array for deterministic hunk alignment
    const cols = n + 1;
    const dp = new Int32Array((m + 1) * cols);
    for (let i = m - 1; i >= 0; i -= 1) {
      const rowOffset = i * cols;
      const nextOffset = (i + 1) * cols;
      for (let j = n - 1; j >= 0; j -= 1) {
        if (midOld[i] === midNew[j]) {
          dp[rowOffset + j] = dp[nextOffset + j + 1] + 1;
        } else {
          const down = dp[nextOffset + j];
          const right = dp[rowOffset + j + 1];
          dp[rowOffset + j] = down >= right ? down : right;
        }
      }
    }

    let i = 0;
    let j = 0;
    while (i < m && j < n) {
      if (midOld[i] === midNew[j]) {
        ops.push({ type: 'equal', line: midOld[i], oldLine: prefix + i + 1, newLine: prefix + j + 1 });
        i += 1;
        j += 1;
      } else if (dp[(i + 1) * cols + j] >= dp[i * cols + (j + 1)]) {
        ops.push({ type: 'delete', line: midOld[i], oldLine: prefix + i + 1, newLine: null });
        i += 1;
      } else {
        ops.push({ type: 'insert', line: midNew[j], oldLine: null, newLine: prefix + j + 1 });
        j += 1;
      }
    }
    while (i < m) {
      ops.push({ type: 'delete', line: midOld[i], oldLine: prefix + i + 1, newLine: null });
      i += 1;
    }
    while (j < n) {
      ops.push({ type: 'insert', line: midNew[j], oldLine: null, newLine: prefix + j + 1 });
      j += 1;
    }
  } else {
    for (let i = 0; i < m; i += 1) {
      ops.push({ type: 'delete', line: midOld[i], oldLine: prefix + i + 1, newLine: null });
    }
    for (let j = 0; j < n; j += 1) {
      ops.push({ type: 'insert', line: midNew[j], oldLine: null, newLine: prefix + j + 1 });
    }
  }

  for (let k = oldEnd + 1; k < oldLines.length; k += 1) {
    const newLineNo = newEnd + 1 + (k - (oldEnd + 1)) + 1;
    ops.push({ type: 'equal', line: oldLines[k], oldLine: k + 1, newLine: newLineNo });
  }

  return ops;
}

/**
 * Generates standard unified diff text with 3-line context hunks and hunk/line statistics.
 */
export function computeUnifiedDiff(relPosix, oldText, newText, contextLines = 3) {
  const isAdd = oldText === null;
  const isDel = newText === null;
  const oldLines = splitLinesNormalized(oldText);
  const newLines = splitLinesNormalized(newText);
  const ops = computeLineOps(oldLines, newLines);

  const changeIndices = [];
  for (let i = 0; i < ops.length; i += 1) {
    if (ops[i].type !== 'equal') {
      changeIndices.push(i);
    }
  }

  if (changeIndices.length === 0) {
    return {
      changed: false,
      diffText: '',
      hunkCount: 0,
      addedLines: 0,
      removedLines: 0
    };
  }

  const groups = [];
  let start = Math.max(0, changeIndices[0] - contextLines);
  let end = Math.min(ops.length - 1, changeIndices[0] + contextLines);
  for (let idx = 1; idx < changeIndices.length; idx += 1) {
    const c = changeIndices[idx];
    const nextStart = Math.max(0, c - contextLines);
    const nextEnd = Math.min(ops.length - 1, c + contextLines);
    if (nextStart <= end + 1) {
      end = nextEnd;
    } else {
      groups.push([start, end]);
      start = nextStart;
      end = nextEnd;
    }
  }
  groups.push([start, end]);

  const out = [];
  out.push(`--- ${isAdd ? '/dev/null' : `a/${relPosix}`}`);
  out.push(`+++ ${isDel ? '/dev/null' : `b/${relPosix}`}`);

  let addedLines = 0;
  let removedLines = 0;

  for (const [gStart, gEnd] of groups) {
    const slice = ops.slice(gStart, gEnd + 1);
    let oldCount = 0;
    let newCount = 0;
    let firstOld = null;
    let firstNew = null;

    for (const op of slice) {
      if (op.type === 'equal' || op.type === 'delete') {
        oldCount += 1;
        if (firstOld === null) {
          firstOld = op.oldLine;
        }
      }
      if (op.type === 'equal' || op.type === 'insert') {
        newCount += 1;
        if (firstNew === null) {
          firstNew = op.newLine;
        }
      }
    }

    if (firstOld === null) {
      let prevOld = 0;
      for (let k = gStart - 1; k >= 0; k -= 1) {
        if (ops[k].oldLine !== null) {
          prevOld = ops[k].oldLine;
          break;
        }
      }
      firstOld = prevOld;
    }
    if (firstNew === null) {
      let prevNew = 0;
      for (let k = gStart - 1; k >= 0; k -= 1) {
        if (ops[k].newLine !== null) {
          prevNew = ops[k].newLine;
          break;
        }
      }
      firstNew = prevNew;
    }

    const oldHeader = oldCount === 1 ? `${firstOld}` : `${firstOld},${oldCount}`;
    const newHeader = newCount === 1 ? `${firstNew}` : `${firstNew},${newCount}`;
    out.push(`@@ -${oldHeader} +${newHeader} @@`);

    for (const op of slice) {
      if (op.type === 'equal') {
        out.push(` ${op.line}`);
      } else if (op.type === 'delete') {
        out.push(`-${op.line}`);
        removedLines += 1;
      } else {
        out.push(`+${op.line}`);
        addedLines += 1;
      }
    }
  }

  return {
    changed: true,
    diffText: `${out.join('\n')}\n`,
    hunkCount: groups.length,
    addedLines,
    removedLines
  };
}

function classifyJavaTaskHeuristic(relPath, diffText) {
  const combined = `${relPath}\n${diffText}`;
  const hasMnt1 = /\b(?:currency|Currency|ck_records_currency)\b/.test(combined);
  const hasMnt2 = /\b(?:ARCHIVED_RECORD_IMMUTABLE|ArchivedRecordImmutable|Immutable|archived)\b/.test(combined) &&
    !/RecordExport|Csv|CSV|checksumSha256/.test(relPath);
  const hasMnt3 = /\b(?:CSV|Csv|checksumSha256|ExportFormat|RecordExport|sha256|SHA-256|RFC-4180)\b/.test(combined);
  const hits = [hasMnt1 && 'MNT-1', hasMnt2 && 'MNT-2', hasMnt3 && 'MNT-3'].filter(Boolean);
  if (hits.length === 1) {
    return hits[0];
  }
  if (hits.length > 1) {
    return `SHARED(${hits.join('+')})`;
  }
  return 'OTHER';
}

function analyzeJavaEvolution(javaV1Scan, javaV2Scan, tokenizerSuite) {
  const allPaths = Array.from(
    new Set([...javaV1Scan.filesMap.keys(), ...javaV2Scan.filesMap.keys()])
  ).sort((a, b) => (a < b ? -1 : a > b ? 1 : 0));

  const createAcc = () => ({
    changedFiles: 0,
    addedFiles: 0,
    modifiedFiles: 0,
    deletedFiles: 0,
    hunkCount: 0,
    addedLines: 0,
    removedLines: 0,
    tContextRead_changedFilesV1: emptyTokenCounts(),
    tEditOutput_unifiedDiff: emptyTokenCounts(),
    tEditOutput_fullChangedFilesV2: emptyTokenCounts(),
    v2ChangedFilesDelta: emptyTokenCounts()
  });

  const appOnly = createAcc();
  const withTests = createAcc();
  const changedFiles = [];
  const heuristicBreakdown = {
    'MNT-1': emptyTokenCounts(),
    'MNT-2': emptyTokenCounts(),
    'MNT-3': emptyTokenCounts(),
    'SHARED_OR_OTHER': emptyTokenCounts()
  };

  for (const relPosix of allPaths) {
    const f1 = javaV1Scan.filesMap.get(relPosix) ?? null;
    const f2 = javaV2Scan.filesMap.get(relPosix) ?? null;
    if (f1 && f2 && f1.text === f2.text) {
      continue;
    }

    const changeType = !f1 ? 'added' : !f2 ? 'deleted' : 'modified';
    const category = f2?.category ?? f1.category;
    const isTest = category === 'tests';

    const diff = computeUnifiedDiff(relPosix, f1 ? f1.text : null, f2 ? f2.text : null);
    const diffTokens = tokenizerSuite.countTokens(diff.diffText);
    const v1Tokens = f1 ? f1.tokens : emptyTokenCounts();
    const v2Tokens = f2 ? f2.tokens : emptyTokenCounts();
    const deltaTokens = Object.fromEntries(
      TOKENIZER_IDS.map((id) => [id, v2Tokens[id] - v1Tokens[id]])
    );

    const record = {
      path: relPosix,
      changeType,
      category,
      hunkCount: diff.hunkCount,
      addedLines: diff.addedLines,
      removedLines: diff.removedLines,
      v1Tokens,
      v2Tokens,
      deltaTokens,
      unifiedDiffTokens: diffTokens,
      heuristicTask: classifyJavaTaskHeuristic(relPosix, diff.diffText)
    };
    changedFiles.push(record);

    const applyTo = (acc) => {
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
      addTokenCounts(acc.v2ChangedFilesDelta, deltaTokens);
    };

    applyTo(withTests);
    if (!isTest) {
      applyTo(appOnly);
      const bucketKey = ['MNT-1', 'MNT-2', 'MNT-3'].includes(record.heuristicTask)
        ? record.heuristicTask
        : 'SHARED_OR_OTHER';
      addTokenCounts(heuristicBreakdown[bucketKey], diffTokens);
    }
  }

  return {
    appOnly,
    withTests,
    heuristicUnifiedDiffByTask_appOnly: heuristicBreakdown,
    changedFiles
  };
}

/**
 * Parses a canonical Rosetta .ros module into top-level declaration blocks preserving annotations.
 */
function parseRosettaDeclarations(sourceText) {
  const lines = sourceText.replace(/\r\n/g, '\n').split('\n');
  const declarations = [];
  let moduleHeader = '';
  let pendingAnnotations = [];
  let i = 0;

  while (i < lines.length) {
    const line = lines[i];
    const trimmed = line.trim();
    if (trimmed.length === 0 || trimmed.startsWith('//')) {
      i += 1;
      continue;
    }
    if (trimmed.startsWith('module ')) {
      moduleHeader = line;
      i += 1;
      continue;
    }
    if (trimmed.startsWith('@')) {
      pendingAnnotations.push(line);
      i += 1;
      continue;
    }

    const match = trimmed.match(/^(schema|port|artifact|topology)\s+([A-Za-z_][A-Za-z0-9_.]*)/);
    if (!match) {
      i += 1;
      continue;
    }

    const kind = match[1];
    const name = match[2];
    const blockLines = [...pendingAnnotations, line];
    pendingAnnotations = [];

    // Count braces on the first line (ignoring string literals and // line comments)
    let depth = countBraceDelta(line);
    while (depth > 0 && i + 1 < lines.length) {
      i += 1;
      blockLines.push(lines[i]);
      depth += countBraceDelta(lines[i]);
    }

    declarations.push({
      kind,
      name,
      text: blockLines.join('\n')
    });
    i += 1;
  }

  return { moduleHeader, declarations };
}

function countBraceDelta(line) {
  let delta = 0;
  let inString = false;
  for (let idx = 0; idx < line.length; idx += 1) {
    const ch = line[idx];
    if (inString) {
      if (ch === '\\') {
        idx += 1;
      } else if (ch === '"') {
        inString = false;
      }
      continue;
    }
    if (ch === '/' && line[idx + 1] === '/') {
      break;
    }
    if (ch === '"') {
      inString = true;
    } else if (ch === '{') {
      delta += 1;
    } else if (ch === '}') {
      delta -= 1;
    }
  }
  return delta;
}

/**
 * Applies supported NDJSON patch ops at declaration-block granularity so sequential
 * MNT-1 -> MNT-2 -> MNT-3 vertical slices reflect pre-task state accurately.
 */
function applyPatchLineToState(declMap, opObj) {
  const op = opObj?.op;
  if (!op) {
    return;
  }

  if (op === 'add_schema' && opObj.schema && opObj.source) {
    declMap.set(`schema:${opObj.schema}`, { kind: 'schema', name: opObj.schema, text: opObj.source });
    return;
  }

  if ((op === 'replace_schema' || op === 'update_schema') && opObj.schema) {
    const key = `schema:${opObj.schema}`;
    if (opObj.source) {
      declMap.set(key, { kind: 'schema', name: opObj.schema, text: opObj.source });
    } else if (opObj.type) {
      declMap.set(key, { kind: 'schema', name: opObj.schema, text: `schema ${opObj.schema} = ${opObj.type}` });
    }
    return;
  }

  if (op === 'add_schema_field' && opObj.schema && opObj.field && opObj.type) {
    const cur = declMap.get(`schema:${opObj.schema}`);
    if (!cur) return;
    const defPart = opObj.default !== undefined && opObj.default !== null ? ` = ${opObj.default}` : '';
    const annPart = Array.isArray(opObj.annotations) && opObj.annotations.length > 0
      ? `${opObj.annotations.map((a) => `@${a}`).join(' ')} `
      : '';
    const fieldLine = `  ${annPart}${opObj.field}: ${opObj.type}${defPart}`;
    const lines = cur.text.split('\n');
    const closeIdx = lines.lastIndexOf('}');
    if (closeIdx > 0) {
      lines[closeIdx - 1] = `${lines[closeIdx - 1]},`;
      lines.splice(closeIdx, 0, fieldLine);
      declMap.set(`schema:${opObj.schema}`, { ...cur, text: lines.join('\n') });
    }
    return;
  }

  if (op === 'update_schema_field' && opObj.schema && opObj.field) {
    const cur = declMap.get(`schema:${opObj.schema}`);
    if (!cur) return;
    const lines = cur.text.split('\n');
    const fieldRe = new RegExp(`^(\\s*(?:@[^\\s]+\\s+)*${escapeRegExp(opObj.field)}\\s*:\\s*)([^,=]+)(.*)$`);
    const nextLines = lines.map((l) => {
      const m = l.match(fieldRe);
      if (!m) return l;
      const comma = l.trimEnd().endsWith(',') ? ',' : '';
      const nextType = opObj.type ?? m[2].trim();
      const nextDef = Object.hasOwn(opObj, 'default')
        ? (opObj.default === null ? '' : ` = ${opObj.default}`)
        : m[3].replace(/,\s*$/, '');
      return `${m[1]}${nextType}${nextDef}${comma}`;
    });
    declMap.set(`schema:${opObj.schema}`, { ...cur, text: nextLines.join('\n') });
    return;
  }

  if (op === 'remove_schema_field' && opObj.schema && opObj.field) {
    const cur = declMap.get(`schema:${opObj.schema}`);
    if (!cur) return;
    const lines = cur.text.split('\n');
    const fieldRe = new RegExp(`^\\s*(?:@[^\\s]+\\s+)*${escapeRegExp(opObj.field)}\\s*:`);
    const nextLines = lines.filter((l) => !fieldRe.test(l));
    declMap.set(`schema:${opObj.schema}`, { ...cur, text: nextLines.join('\n') });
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
    if (op === 'set_guard' && opObj.handler) {
      newLines.push(`    | ${opObj.elseError ?? 'GuardFailed'} -> ${opObj.handler}`);
    }

    const existingRe = new RegExp(`^\\s*${escapeRegExp(opObj.node)}\\s*=`);
    const existingIdx = lines.findIndex((l) => existingRe.test(l));
    if (op === 'set_guard' && existingIdx !== -1) {
      let endIdx = existingIdx + 1;
      while (endIdx < lines.length && lines[endIdx].trim().startsWith('|')) {
        endIdx += 1;
      }
      lines.splice(existingIdx, endIdx - existingIdx, ...newLines);
      declMap.set(`artifact:${opObj.artifact}`, { ...cur, text: lines.join('\n') });
      return;
    }

    let insertIdx = lines.findIndex((l) => l.trim().startsWith('emit '));
    if (opObj.after) {
      const anchorIdx = lines.findIndex((l) => new RegExp(`^\\s*${escapeRegExp(opObj.after)}\\s*=`).test(l));
      if (anchorIdx !== -1) {
        insertIdx = anchorIdx + 1;
        while (insertIdx < lines.length && lines[insertIdx].trim().startsWith('|')) {
          insertIdx += 1;
        }
      }
    } else if (opObj.before) {
      const anchorIdx = lines.findIndex((l) => new RegExp(`^\\s*${escapeRegExp(opObj.before)}\\s*=`).test(l));
      if (anchorIdx !== -1) {
        insertIdx = anchorIdx;
      }
    }
    if (insertIdx === -1) {
      insertIdx = Math.max(1, lines.length - 1);
    }
    lines.splice(insertIdx, 0, ...newLines);
    declMap.set(`artifact:${opObj.artifact}`, { ...cur, text: lines.join('\n') });
    return;
  }

  if (op === 'replace_node' && opObj.artifact && opObj.node && opObj.expr) {
    const cur = declMap.get(`artifact:${opObj.artifact}`);
    if (!cur) return;
    const lines = cur.text.split('\n');
    const nodeRe = new RegExp(`^\\s*${escapeRegExp(opObj.node)}\\s*=`);
    const nextLines = lines.map((l) => (nodeRe.test(l) ? `  ${opObj.node} = ${opObj.expr}` : l));
    declMap.set(`artifact:${opObj.artifact}`, { ...cur, text: nextLines.join('\n') });
    return;
  }

  if (op === 'delete_node' && opObj.artifact && opObj.node) {
    const cur = declMap.get(`artifact:${opObj.artifact}`);
    if (!cur) return;
    const lines = cur.text.split('\n');
    const nodeRe = new RegExp(`^\\s*${escapeRegExp(opObj.node)}\\s*=`);
    const idx = lines.findIndex((l) => nodeRe.test(l));
    if (idx !== -1) {
      let endIdx = idx + 1;
      while (endIdx < lines.length && lines[endIdx].trim().startsWith('|')) {
        endIdx += 1;
      }
      lines.splice(idx, endIdx - idx);
      declMap.set(`artifact:${opObj.artifact}`, { ...cur, text: lines.join('\n') });
    }
    return;
  }

  if (op === 'wire_error' && opObj.artifact && opObj.node && opObj.pattern && opObj.handler) {
    const cur = declMap.get(`artifact:${opObj.artifact}`);
    if (!cur) return;
    const lines = cur.text.split('\n');
    const nodeRe = new RegExp(`^\\s*${escapeRegExp(opObj.node)}\\s*=`);
    const nodeIdx = lines.findIndex((l) => nodeRe.test(l));
    if (nodeIdx !== -1) {
      let insertIdx = nodeIdx + 1;
      while (insertIdx < lines.length && lines[insertIdx].trim().startsWith('|')) {
        insertIdx += 1;
      }
      lines.splice(insertIdx, 0, `    | ${opObj.pattern} -> ${opObj.handler}`);
      declMap.set(`artifact:${opObj.artifact}`, { ...cur, text: lines.join('\n') });
    }
    return;
  }

  if (op === 'add_capability' && opObj.artifact && opObj.port) {
    const cur = declMap.get(`artifact:${opObj.artifact}`);
    if (!cur) return;
    const lines = cur.text.split('\n');
    lines[0] = lines[0].replace(/\[([^\]]*)\]/, (m, inner) => {
      const parts = inner.split(',').map((s) => s.trim()).filter(Boolean);
      if (!parts.includes(opObj.port)) {
        parts.push(opObj.port);
      }
      return `[${parts.join(', ')}]`;
    });
    declMap.set(`artifact:${opObj.artifact}`, { ...cur, text: lines.join('\n') });
    return;
  }

  if (op === 'update_topology' && opObj.topology && opObj.port && opObj.provider) {
    const cur = declMap.get(`topology:${opObj.topology}`);
    if (!cur) return;
    const lines = cur.text.split('\n');
    const bindRe = new RegExp(`^\\s*bind\\s+${escapeRegExp(opObj.port)}\\s*=`);
    const idx = lines.findIndex((l) => bindRe.test(l));
    const bindLine = `  bind ${opObj.port} = ${opObj.provider}`;
    if (idx !== -1) {
      lines[idx] = bindLine;
    } else {
      const closeIdx = lines.lastIndexOf('}');
      if (closeIdx > 0) {
        lines.splice(closeIdx, 0, bindLine);
      }
    }
    declMap.set(`topology:${opObj.topology}`, { ...cur, text: lines.join('\n') });
  }
}

function escapeRegExp(str) {
  return str.replace(/[.*+?^${}()|[\]\\]/g, '\\$&');
}

function extractVerticalSliceForTask(taskId, patchOps, stateDeclMap, v1SqlText, v2SqlText) {
  const allSchemaNames = [];
  const allPortNames = [];
  for (const decl of stateDeclMap.values()) {
    if (decl.kind === 'schema') allSchemaNames.push(decl.name);
    if (decl.kind === 'port') allPortNames.push(decl.name);
  }

  const selectedKeys = new Set();
  const queue = [];
  const enqueue = (key) => {
    if (!selectedKeys.has(key) && stateDeclMap.has(key)) {
      selectedKeys.add(key);
      queue.push(key);
    }
  };

  for (const opObj of patchOps) {
    if (opObj.schema) {
      enqueue(`schema:${opObj.schema}`);
    }
    if (opObj.artifact) {
      enqueue(`artifact:${opObj.artifact}`);
    }
    if (opObj.topology) {
      enqueue(`topology:${opObj.topology}`);
    }
    if (opObj.port) {
      enqueue(`port:${opObj.port}`);
    }
    const serialized = JSON.stringify(opObj);
    for (const sName of allSchemaNames) {
      if (new RegExp(`\\b${escapeRegExp(sName)}\\b`).test(serialized)) {
        enqueue(`schema:${sName}`);
      }
    }
    for (const pName of allPortNames) {
      if (new RegExp(`\\b${escapeRegExp(pName)}\\b`).test(serialized)) {
        enqueue(`port:${pName}`);
      }
    }
  }

  // Expand 1-hop dependencies from selected schemas/artifacts to referenced schemas & ports
  while (queue.length > 0) {
    const key = queue.shift();
    const decl = stateDeclMap.get(key);
    if (!decl) continue;
    for (const sName of allSchemaNames) {
      if (sName !== decl.name && new RegExp(`\\b${escapeRegExp(sName)}\\b`).test(decl.text)) {
        enqueue(`schema:${sName}`);
      }
    }
    for (const pName of allPortNames) {
      if (pName !== decl.name && new RegExp(`\\b${escapeRegExp(pName)}\\b`).test(decl.text)) {
        enqueue(`port:${pName}`);
      }
    }
  }

  const orderedDecls = [];
  for (const decl of stateDeclMap.values()) {
    const key = `${decl.kind}:${decl.name}`;
    if (selectedKeys.has(key)) {
      orderedDecls.push(decl);
    }
  }

  const sliceParts = orderedDecls.map((d) => d.text);
  const includesSchemaSql = taskId === 'MNT-1' && Boolean(v1SqlText) && v1SqlText !== v2SqlText;
  if (includesSchemaSql) {
    sliceParts.push(v1SqlText.trimEnd());
  }

  const sliceText = sliceParts.join('\n\n');
  const sliceNames = orderedDecls.map((d) => `${d.kind} ${d.name}`);
  if (includesSchemaSql) {
    sliceNames.push('sql schema.sql');
  }

  return {
    sliceText,
    sliceNames,
    includesSchemaSql
  };
}

function discoverPatchFiles(patchesDir) {
  if (!patchesDir || !fs.existsSync(patchesDir) || !fs.statSync(patchesDir).isDirectory()) {
    return new Map();
  }
  const files = fs.readdirSync(patchesDir)
    .filter((f) => f.toLowerCase().endsWith('.ndjson'))
    .sort((a, b) => (a < b ? -1 : a > b ? 1 : 0));

  const byTask = new Map();
  for (const file of files) {
    const match = file.match(/^mnt-(1|2|3)\b/i);
    if (!match) {
      continue;
    }
    const taskId = `MNT-${match[1]}`;
    const list = byTask.get(taskId) ?? [];
    list.push(path.join(patchesDir, file));
    byTask.set(taskId, list);
  }
  return byTask;
}

function analyzeRosettaEvolution({ rosettaV1Dir, rosettaV2Dir, patchesDir, tokenizerSuite, allowIncomplete }) {
  const v1RosPath = path.join(rosettaV1Dir, 'src', 'bench01.ros');
  const v2RosPath = path.join(rosettaV2Dir, 'src', 'bench01.ros');
  const v1SqlPath = path.join(rosettaV1Dir, 'schema.sql');
  const v2SqlPath = path.join(rosettaV2Dir, 'schema.sql');

  const v1RosText = fs.existsSync(v1RosPath) ? fs.readFileSync(v1RosPath, 'utf8') : '';
  const v2RosText = fs.existsSync(v2RosPath) ? fs.readFileSync(v2RosPath, 'utf8') : '';
  const v1SqlText = fs.existsSync(v1SqlPath) ? fs.readFileSync(v1SqlPath, 'utf8') : '';
  const v2SqlText = fs.existsSync(v2SqlPath) ? fs.readFileSync(v2SqlPath, 'utf8') : '';

  const parsedV1 = parseRosettaDeclarations(v1RosText);
  const stateDeclMap = new Map(parsedV1.declarations.map((d) => [`${d.kind}:${d.name}`, { ...d }]));

  const patchFilesByTask = discoverPatchFiles(patchesDir);
  const missingTasks = ['MNT-1', 'MNT-2', 'MNT-3'].filter((id) => !patchFilesByTask.has(id));
  if (missingTasks.length > 0 && !allowIncomplete) {
    throw new Error(
      `Missing Rosetta M4 NDJSON patch files for [${missingTasks.join(', ')}] in '${patchesDir}'`
    );
  }

  const sqlDiff = computeUnifiedDiff('schema.sql', v1SqlText, v2SqlText);
  const sqlDiffTokens = sqlDiff.changed ? tokenizerSuite.countTokens(sqlDiff.diffText) : emptyTokenCounts();

  const tasks = [];
  const cumulative = {
    opCount: 0,
    lines: 0,
    bytes: 0,
    patchNdjsonTokens: emptyTokenCounts(),
    schemaSqlDiffTokens: cloneTokens(sqlDiffTokens),
    totalEditOutputTokens: emptyTokenCounts(),
    verticalSliceContextTokens: emptyTokenCounts()
  };

  for (const taskId of ['MNT-1', 'MNT-2', 'MNT-3']) {
    const filePaths = patchFilesByTask.get(taskId) ?? [];
    if (filePaths.length === 0) {
      tasks.push({
        taskId,
        available: false,
        files: [],
        opCount: 0,
        opTypes: {},
        lines: 0,
        bytes: 0,
        patchNdjsonTokens: emptyTokenCounts(),
        schemaSqlDiffTokens: emptyTokenCounts(),
        totalEditOutputTokens: emptyTokenCounts(),
        verticalSliceContextTokens: emptyTokenCounts(),
        verticalSliceDeclarations: []
      });
      continue;
    }

    const combinedRaw = filePaths.length === 1
      ? fs.readFileSync(filePaths[0], 'utf8')
      : filePaths.map((p) => {
          const s = fs.readFileSync(p, 'utf8');
          return s.endsWith('\n') ? s : `${s}\n`;
        }).join('');
    const nonEmptyLines = combinedRaw.replace(/\r\n/g, '\n').split('\n').filter((l) => l.trim().length > 0);
    const opTypes = {};
    const parsedOps = [];

    for (const line of nonEmptyLines) {
      const trimmed = line.trim();
      if (trimmed.startsWith('//') || trimmed.startsWith('#')) {
        continue;
      }
      const parsed = JSON.parse(trimmed);
      parsedOps.push(parsed);
      const opName = parsed.op ?? 'unknown';
      opTypes[opName] = (opTypes[opName] ?? 0) + 1;
    }

    const slice = extractVerticalSliceForTask(taskId, parsedOps, stateDeclMap, v1SqlText, v2SqlText);
    const sliceTokens = tokenizerSuite.countTokens(slice.sliceText);
    const ndjsonTokens = tokenizerSuite.countTokens(combinedRaw);
    const taskSqlDiffTokens = taskId === 'MNT-1' ? cloneTokens(sqlDiffTokens) : emptyTokenCounts();
    const totalEditTokens = emptyTokenCounts();
    addTokenCounts(totalEditTokens, ndjsonTokens);
    addTokenCounts(totalEditTokens, taskSqlDiffTokens);

    // Advance state declarations for next sequential task
    for (const opObj of parsedOps) {
      applyPatchLineToState(stateDeclMap, opObj);
    }

    const bytes = Buffer.byteLength(combinedRaw, 'utf8');
    const lines = countLines(combinedRaw);

    tasks.push({
      taskId,
      available: true,
      files: filePaths.map((p) => path.relative(rosettaV2Dir, p).replaceAll('\\', '/')),
      opCount: parsedOps.length,
      opTypes,
      lines,
      bytes,
      patchNdjsonTokens: ndjsonTokens,
      schemaSqlDiffTokens: taskSqlDiffTokens,
      totalEditOutputTokens: totalEditTokens,
      verticalSliceContextTokens: sliceTokens,
      verticalSliceDeclarations: slice.sliceNames
    });

    cumulative.opCount += parsedOps.length;
    cumulative.lines += lines;
    cumulative.bytes += bytes;
    addTokenCounts(cumulative.patchNdjsonTokens, ndjsonTokens);
    addTokenCounts(cumulative.totalEditOutputTokens, totalEditTokens);
    addTokenCounts(cumulative.verticalSliceContextTokens, sliceTokens);
  }

  return {
    available: missingTasks.length === 0,
    patchesDir,
    fullRosettaV1FileTokens: tokenizerSuite.countTokens(v1RosText),
    fullRosettaV2FileTokens: tokenizerSuite.countTokens(v2RosText),
    schemaSqlChanged: sqlDiff.changed,
    schemaSqlDiffTokens: sqlDiffTokens,
    tasks,
    cumulative
  };
}

function loadDiagnosticBloatFromSource(filePath, tokenizerSuite) {
  const raw = JSON.parse(fs.readFileSync(filePath, 'utf8'));
  // Certificate JSON shape
  if (raw?.kpi2_convergence?.diagnosticBloat) {
    const bloat = raw.kpi2_convergence.diagnosticBloat;
    return {
      sourcePath: filePath,
      sourceFormat: 'certificate',
      milestone: raw.milestone ?? null,
      target: raw.target?.name ?? null,
      faultCountWithDiagnostics: bloat.faultCountWithDiagnostics ?? (bloat.perFault?.length ?? 0),
      perFault: bloat.perFault ?? [],
      total: bloat.total ?? { bytes: 0, lines: 0, tokens: emptyTokenCounts() }
    };
  }
  // Fault-harness JSON shape
  const computed = computeDiagnosticBloat(raw, tokenizerSuite, filePath);
  return {
    sourcePath: filePath,
    sourceFormat: 'fault-harness',
    milestone: raw.catalogVersion ?? null,
    target: null,
    ...computed
  };
}

function resolveFirstExisting(candidates) {
  for (const candidate of candidates) {
    if (candidate && fs.existsSync(candidate) && fs.statSync(candidate).isFile()) {
      return candidate;
    }
  }
  return null;
}

function printSummary(report) {
  console.log('\nRosetta Bench-01 M4 Empirical Multi-Tokenizer Audit');
  console.log(`Generated (UTC): ${report.generatedAtUtc}`);
  console.log(`Status: ${report.completeness.complete ? 'COMPLETE' : 'PARTIAL (warnings present)'}\n`);

  if (report.repoFootprint.available) {
    console.log('1. Full Repo Token Footprint (v0.1 vs v0.2, app without tests / with tests)');
    const headers = ['Stack / Version', 'Files', 'Lines', 'Bytes', 'o200k_base', 'cl100k_base', 'gemma_sp'];
    const fp = report.repoFootprint;
    const rows = [
      [
        'Java/Spring v0.1 (app)',
        formatInt(fp.java.v1.totals.total_app_without_tests.files),
        formatInt(fp.java.v1.totals.total_app_without_tests.lines),
        formatInt(fp.java.v1.totals.total_app_without_tests.bytes),
        formatInt(fp.java.v1.totals.total_app_without_tests.tokens.o200k_base),
        formatInt(fp.java.v1.totals.total_app_without_tests.tokens.cl100k_base),
        formatInt(fp.java.v1.totals.total_app_without_tests.tokens.gemma_sentencepiece)
      ],
      [
        'Java/Spring v0.2 M4 (app)',
        formatInt(fp.java.v2.totals.total_app_without_tests.files),
        formatInt(fp.java.v2.totals.total_app_without_tests.lines),
        formatInt(fp.java.v2.totals.total_app_without_tests.bytes),
        formatInt(fp.java.v2.totals.total_app_without_tests.tokens.o200k_base),
        formatInt(fp.java.v2.totals.total_app_without_tests.tokens.cl100k_base),
        formatInt(fp.java.v2.totals.total_app_without_tests.tokens.gemma_sentencepiece)
      ],
      [
        'Rosetta v0.1 (app)',
        formatInt(fp.rosetta.v1.totals.total_app_without_tests.files),
        formatInt(fp.rosetta.v1.totals.total_app_without_tests.lines),
        formatInt(fp.rosetta.v1.totals.total_app_without_tests.bytes),
        formatInt(fp.rosetta.v1.totals.total_app_without_tests.tokens.o200k_base),
        formatInt(fp.rosetta.v1.totals.total_app_without_tests.tokens.cl100k_base),
        formatInt(fp.rosetta.v1.totals.total_app_without_tests.tokens.gemma_sentencepiece)
      ],
      [
        'Rosetta v0.2 M4 (app)',
        formatInt(fp.rosetta.v2.totals.total_app_without_tests.files),
        formatInt(fp.rosetta.v2.totals.total_app_without_tests.lines),
        formatInt(fp.rosetta.v2.totals.total_app_without_tests.bytes),
        formatInt(fp.rosetta.v2.totals.total_app_without_tests.tokens.o200k_base),
        formatInt(fp.rosetta.v2.totals.total_app_without_tests.tokens.cl100k_base),
        formatInt(fp.rosetta.v2.totals.total_app_without_tests.tokens.gemma_sentencepiece)
      ]
    ];
    console.log(renderAsciiTable(headers, rows, new Set([1, 2, 3, 4, 5, 6])));
    console.log('');
  }

  if (report.evolutionComparison.rosetta) {
    console.log('2. MNT-1..3 Evolution Token Cost (Vertical Slice + NDJSON Patch vs Java Unified Diff + Changed Files)');
    const evoHeaders = ['Task / Metric', 'Ops/Files', 'o200k_base', 'cl100k_base', 'gemma_sp'];
    const evoRows = [];
    for (const t of report.evolutionComparison.rosetta.tasks) {
      evoRows.push([
        `Rosetta ${t.taskId} Context (Vertical Slice)`,
        formatInt(t.verticalSliceDeclarations.length),
        formatInt(t.verticalSliceContextTokens.o200k_base),
        formatInt(t.verticalSliceContextTokens.cl100k_base),
        formatInt(t.verticalSliceContextTokens.gemma_sentencepiece)
      ]);
      evoRows.push([
        `Rosetta ${t.taskId} Edit (NDJSON + SQL diff)`,
        formatInt(t.opCount),
        formatInt(t.totalEditOutputTokens.o200k_base),
        formatInt(t.totalEditOutputTokens.cl100k_base),
        formatInt(t.totalEditOutputTokens.gemma_sentencepiece)
      ]);
    }
    const rCum = report.evolutionComparison.rosetta.cumulative;
    evoRows.push([
      'Rosetta CUMULATIVE T_context_read',
      '-',
      formatInt(rCum.verticalSliceContextTokens.o200k_base),
      formatInt(rCum.verticalSliceContextTokens.cl100k_base),
      formatInt(rCum.verticalSliceContextTokens.gemma_sentencepiece)
    ]);
    evoRows.push([
      'Rosetta CUMULATIVE T_edit_output',
      formatInt(rCum.opCount),
      formatInt(rCum.totalEditOutputTokens.o200k_base),
      formatInt(rCum.totalEditOutputTokens.cl100k_base),
      formatInt(rCum.totalEditOutputTokens.gemma_sentencepiece)
    ]);
    if (report.evolutionComparison.java) {
      const jApp = report.evolutionComparison.java.appOnly;
      evoRows.push([
        'Java/Spring CUMULATIVE T_context_read (app)',
        formatInt(jApp.changedFiles),
        formatInt(jApp.tContextRead_changedFilesV1.o200k_base),
        formatInt(jApp.tContextRead_changedFilesV1.cl100k_base),
        formatInt(jApp.tContextRead_changedFilesV1.gemma_sentencepiece)
      ]);
      evoRows.push([
        'Java/Spring CUMULATIVE T_edit_output (unified diff)',
        formatInt(jApp.hunkCount),
        formatInt(jApp.tEditOutput_unifiedDiff.o200k_base),
        formatInt(jApp.tEditOutput_unifiedDiff.cl100k_base),
        formatInt(jApp.tEditOutput_unifiedDiff.gemma_sentencepiece)
      ]);
    }
    console.log(renderAsciiTable(evoHeaders, evoRows, new Set([1, 2, 3, 4])));
    console.log('');
  }

  if (report.diagnosticBloatComparison.java || report.diagnosticBloatComparison.rosetta) {
    console.log('3. Diagnostic Token Bloat (FLT-1 + FLT-2)');
    const dHeaders = ['Target', 'Lines', 'Bytes', 'o200k_base', 'cl100k_base', 'gemma_sp'];
    const dRows = [];
    if (report.diagnosticBloatComparison.java) {
      const j = report.diagnosticBloatComparison.java.total;
      dRows.push([
        `Java/Spring (${report.diagnosticBloatComparison.javaKind})`,
        formatInt(j.lines),
        formatInt(j.bytes),
        formatInt(j.tokens.o200k_base),
        formatInt(j.tokens.cl100k_base),
        formatInt(j.tokens.gemma_sentencepiece)
      ]);
    }
    if (report.diagnosticBloatComparison.rosetta) {
      const r = report.diagnosticBloatComparison.rosetta.total;
      dRows.push([
        'Rosetta M4 Live Envelopes',
        formatInt(r.lines),
        formatInt(r.bytes),
        formatInt(r.tokens.o200k_base),
        formatInt(r.tokens.cl100k_base),
        formatInt(r.tokens.gemma_sentencepiece)
      ]);
    }
    console.log(renderAsciiTable(dHeaders, dRows, new Set([1, 2, 3, 4, 5])));
  }
}

function main() {
  const { options } = parseCliArgs(process.argv.slice(2), [
    'java-v1',
    'java-v2',
    'rosetta-v1',
    'rosetta-v2',
    'patches-dir',
    'java-faults',
    'rosetta-faults',
    'out'
  ]);

  if (options.help) {
    printUsage();
    process.exit(0);
  }

  const { metricsDir, benchmarksDir, repoRoot } = resolveMetricRoots(import.meta.url);
  const allowIncomplete = Boolean(options['allow-incomplete']);

  const javaV1Dir = options['java-v1']
    ? path.resolve(process.cwd(), String(options['java-v1']))
    : path.join(benchmarksDir, 'baseline-java-spring');
  const javaV2Dir = options['java-v2']
    ? path.resolve(process.cwd(), String(options['java-v2']))
    : path.join(benchmarksDir, 'baseline-java-spring-m4');
  const rosettaV1Dir = options['rosetta-v1']
    ? path.resolve(process.cwd(), String(options['rosetta-v1']))
    : path.join(repoRoot, 'examples', 'bench-01-rosetta');
  const rosettaV2Dir = options['rosetta-v2']
    ? path.resolve(process.cwd(), String(options['rosetta-v2']))
    : path.join(repoRoot, 'examples', 'bench-01-rosetta-m4');
  const patchesDir = options['patches-dir']
    ? path.resolve(process.cwd(), String(options['patches-dir']))
    : path.join(rosettaV2Dir, 'patches');
  const outPath = options.out
    ? path.resolve(process.cwd(), String(options.out))
    : path.join(repoRoot, 'bench-out', 'm4-empirical-metrics.json');

  const javaFaultsPath = options['java-faults']
    ? path.resolve(process.cwd(), String(options['java-faults']))
    : resolveFirstExisting([
        path.join(repoRoot, 'bench-out', 'faults-java-m4.json'),
        path.join(metricsDir, 'reports', 'baseline-java-spring-m4.json'),
        path.join(metricsDir, 'reports', 'baseline-java-spring-m1.json')
      ]);

  const rosettaFaultsPath = options['rosetta-faults']
    ? path.resolve(process.cwd(), String(options['rosetta-faults']))
    : resolveFirstExisting([
        path.join(repoRoot, 'bench-out', 'faults-rosetta-m4.json'),
        path.join(metricsDir, 'reports', 'bench-01-rosetta-m4.json')
      ]);

  const warnings = [];
  const missingDirs = [];
  for (const [label, dirPath] of [
    ['java-v1', javaV1Dir],
    ['java-v2', javaV2Dir],
    ['rosetta-v1', rosettaV1Dir],
    ['rosetta-v2', rosettaV2Dir]
  ]) {
    if (!fs.existsSync(dirPath) || !fs.statSync(dirPath).isDirectory()) {
      missingDirs.push(`${label}: ${dirPath}`);
    }
  }

  if (missingDirs.length > 0) {
    const msg = `Missing target directories:\n- ${missingDirs.join('\n- ')}`;
    if (!allowIncomplete) {
      throw new Error(msg);
    }
    warnings.push(...missingDirs.map((d) => `Missing directory (${d})`));
  }

  const tokenizerSuite = loadTokenizers();

  const javaV1Exists = fs.existsSync(javaV1Dir) && fs.statSync(javaV1Dir).isDirectory();
  const javaV2Exists = fs.existsSync(javaV2Dir) && fs.statSync(javaV2Dir).isDirectory();
  const rosettaV1Exists = fs.existsSync(rosettaV1Dir) && fs.statSync(rosettaV1Dir).isDirectory();
  const rosettaV2Exists = fs.existsSync(rosettaV2Dir) && fs.statSync(rosettaV2Dir).isDirectory();

  const javaV1Scan = javaV1Exists ? scanRepoDirectory(javaV1Dir, tokenizerSuite) : null;
  const javaV2Scan = javaV2Exists ? scanRepoDirectory(javaV2Dir, tokenizerSuite) : null;
  const rosettaV1Scan = rosettaV1Exists ? scanRepoDirectory(rosettaV1Dir, tokenizerSuite) : null;
  const rosettaV2Scan = rosettaV2Exists
    ? scanRepoDirectory(rosettaV2Dir, tokenizerSuite, { excludeSubdirs: ['patches'] })
    : null;

  const repoFootprintAvailable = Boolean(javaV1Scan && javaV2Scan && rosettaV1Scan && rosettaV2Scan);

  let javaEvolution = null;
  if (javaV1Scan && javaV2Scan) {
    javaEvolution = analyzeJavaEvolution(javaV1Scan, javaV2Scan, tokenizerSuite);
  }

  let rosettaEvolution = null;
  if (rosettaV1Exists && rosettaV2Exists) {
    rosettaEvolution = analyzeRosettaEvolution({
      rosettaV1Dir,
      rosettaV2Dir,
      patchesDir,
      tokenizerSuite,
      allowIncomplete
    });
    if (!rosettaEvolution.available) {
      warnings.push(`Missing some MNT-*.ndjson patch files in ${patchesDir}`);
    }
  }

  let evolutionComparisonSavings = null;
  if (javaEvolution && rosettaEvolution?.available) {
    const jCtx = javaEvolution.appOnly.tContextRead_changedFilesV1;
    const jEditDiff = javaEvolution.appOnly.tEditOutput_unifiedDiff;
    const jEditFull = javaEvolution.appOnly.tEditOutput_fullChangedFilesV2;
    const rCtx = rosettaEvolution.cumulative.verticalSliceContextTokens;
    const rEdit = rosettaEvolution.cumulative.totalEditOutputTokens;
    const jTotalDiff = emptyTokenCounts();
    addTokenCounts(jTotalDiff, jCtx);
    addTokenCounts(jTotalDiff, jEditDiff);
    const rTotal = emptyTokenCounts();
    addTokenCounts(rTotal, rCtx);
    addTokenCounts(rTotal, rEdit);

    evolutionComparisonSavings = {
      tContextRead_rosettaSlice_vs_javaChangedAppFiles: computeReductionSummary(jCtx, rCtx),
      tEditOutput_rosettaPatch_vs_javaUnifiedDiff: computeReductionSummary(jEditDiff, rEdit),
      tEditOutput_rosettaPatch_vs_javaFullChangedFiles: computeReductionSummary(jEditFull, rEdit),
      combinedContextPlusEdit_vs_javaDiff: computeReductionSummary(jTotalDiff, rTotal)
    };
  }

  const javaDiag = javaFaultsPath && fs.existsSync(javaFaultsPath)
    ? loadDiagnosticBloatFromSource(javaFaultsPath, tokenizerSuite)
    : null;
  const rosettaDiag = rosettaFaultsPath && fs.existsSync(rosettaFaultsPath)
    ? loadDiagnosticBloatFromSource(rosettaFaultsPath, tokenizerSuite)
    : null;

  if (!javaDiag) {
    warnings.push('Java diagnostic bloat report not found (--java-faults).');
  }
  if (!rosettaDiag) {
    warnings.push('Rosetta M4 diagnostic bloat report not found (--rosetta-faults).');
  }

  const javaKind = javaDiag
    ? (javaDiag.sourcePath.endsWith('baseline-java-spring-m1.json') ? 'm1_reference_fallback' : 'm4_live')
    : null;

  const diagReduction = javaDiag && rosettaDiag
    ? computeReductionSummary(javaDiag.total.tokens, rosettaDiag.total.tokens)
    : null;

  const stripText = (scan) =>
    scan
      ? {
          directory: scan.directory,
          categories: scan.categories,
          totals: scan.totals,
          files: scan.files
        }
      : null;

  const report = {
    schemaVersion: '0.2.0',
    generatedAtUtc: new Date().toISOString(),
    tokenizers: tokenizerSuite.metadata,
    completeness: {
      complete: repoFootprintAvailable && Boolean(rosettaEvolution?.available) && Boolean(javaDiag) && Boolean(rosettaDiag),
      warnings
    },
    repoFootprint: {
      available: repoFootprintAvailable,
      java: {
        v1: stripText(javaV1Scan),
        v2: stripText(javaV2Scan),
        deltaWithoutTests: javaV1Scan && javaV2Scan
          ? computeDeltaSummary(
              javaV1Scan.totals.total_app_without_tests.tokens,
              javaV2Scan.totals.total_app_without_tests.tokens
            )
          : null,
        deltaWithTests: javaV1Scan && javaV2Scan
          ? computeDeltaSummary(
              javaV1Scan.totals.total_app_with_tests.tokens,
              javaV2Scan.totals.total_app_with_tests.tokens
            )
          : null
      },
      rosetta: {
        v1: stripText(rosettaV1Scan),
        v2: stripText(rosettaV2Scan),
        deltaWithoutTests: rosettaV1Scan && rosettaV2Scan
          ? computeDeltaSummary(
              rosettaV1Scan.totals.total_app_without_tests.tokens,
              rosettaV2Scan.totals.total_app_without_tests.tokens
            )
          : null,
        deltaWithTests: rosettaV1Scan && rosettaV2Scan
          ? computeDeltaSummary(
              rosettaV1Scan.totals.total_app_with_tests.tokens,
              rosettaV2Scan.totals.total_app_with_tests.tokens
            )
          : null
      },
      v2RosettaVsJavaReduction: javaV2Scan && rosettaV2Scan
        ? {
            withoutTests: computeReductionSummary(
              javaV2Scan.totals.total_app_without_tests.tokens,
              rosettaV2Scan.totals.total_app_without_tests.tokens
            ),
            withTests: computeReductionSummary(
              javaV2Scan.totals.total_app_with_tests.tokens,
              rosettaV2Scan.totals.total_app_with_tests.tokens
            )
          }
        : null
    },
    evolutionComparison: {
      java: javaEvolution,
      rosetta: rosettaEvolution,
      savings: evolutionComparisonSavings
    },
    diagnosticBloatComparison: {
      javaKind,
      java: javaDiag,
      rosetta: rosettaDiag,
      rosettaVsJavaReduction: diagReduction
    }
  };

  fs.mkdirSync(path.dirname(outPath), { recursive: true });
  fs.writeFileSync(outPath, `${JSON.stringify(report, null, 2)}\n`, 'utf8');

  printSummary(report);
  console.log(`\nM4 metrics report written to: ${outPath}`);
  if (warnings.length > 0) {
    console.log(`Warnings (${warnings.length}): ${warnings.join(' | ')}`);
  }
}

const isEntrypoint = process.argv[1] && path.resolve(process.argv[1]) === path.resolve(fileURLToPath(import.meta.url));
if (isEntrypoint) {
  try {
    main();
  } catch (err) {
    console.error(`Error: ${err.message}`);
    process.exit(1);
  }
}
