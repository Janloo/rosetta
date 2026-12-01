import fs from 'node:fs';
import path from 'node:path';
import { fileURLToPath } from 'node:url';
import {
  TOKENIZER_IDS,
  addTokenCounts,
  computeDiagnosticBloat,
  countLines,
  emptyTokenCounts,
  loadTokenizers
} from './lib/tokenizers.mjs';
import {
  formatInt,
  parseCliArgs,
  renderAsciiTable,
  resolveMetricRoots
} from './lib/cli.mjs';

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
  'patches',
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
  '.jar',
  '.war',
  '.ear',
  '.class',
  '.jmod',
  '.png',
  '.jpg',
  '.jpeg',
  '.gif',
  '.webp',
  '.ico',
  '.bmp',
  '.tiff',
  '.pdf',
  '.zip',
  '.tar',
  '.gz',
  '.bz2',
  '.xz',
  '.7z',
  '.rar',
  '.db',
  '.sqlite',
  '.sqlite3',
  '.bin',
  '.dat',
  '.exe',
  '.dll',
  '.so',
  '.dylib',
  '.o',
  '.a',
  '.lib',
  '.obj',
  '.pdb',
  '.wasm',
  '.pyc',
  '.pyo',
  '.pyd',
  '.woff',
  '.woff2',
  '.ttf',
  '.otf',
  '.eot',
  '.mp3',
  '.mp4',
  '.wav',
  '.avi',
  '.mov',
  '.iml',
  '.p12',
  '.jks',
  '.keystore',
  '.truststore',
  '.log',
  '.tmp',
  '.swp',
  '.swo'
]);

const BUILD_CONFIG_FILENAMES = new Set([
  'build.gradle',
  'build.gradle.kts',
  'settings.gradle',
  'settings.gradle.kts',
  'gradle.properties',
  'libs.versions.toml',
  'pom.xml',
  'rosetta.toml',
  'rosetta.json',
  'package.json',
  'tsconfig.json',
  'cargo.toml',
  'pyproject.toml',
  'go.mod',
  'go.sum',
  'makefile',
  'dockerfile',
  'compose.yaml',
  'compose.yml',
  'docker-compose.yaml',
  'docker-compose.yml'
]);

const PRODUCTION_SOURCE_EXTENSIONS = new Set([
  '.ros',
  '.rosetta',
  '.java',
  '.kt',
  '.kts',
  '.scala',
  '.rs',
  '.go',
  '.py',
  '.ts',
  '.tsx',
  '.js',
  '.jsx',
  '.mjs',
  '.cjs'
]);

function printUsage() {
  console.log(`Usage: node metrics/count-tokens.mjs [options]

Options:
  --target <name>          Target directory name under benchmarks/ (default: baseline-java-spring)
  --dir <path>             Explicit target directory path (overrides --target directory lookup)
  --faults-report <path>   Optional faults-result.json path to compute diagnostic_bloat
  --out <path>             Output JSON path (default: BENCH01_TOKENS_REPORT or <repoRoot>/bench-out/tokens-<target>.json)
  -h, --help               Show this help message`);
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

function isExcludedDir(dirName, relPosix) {
  const lowerName = dirName.toLowerCase();
  if (ALWAYS_EXCLUDED_DIRS.has(lowerName)) {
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
  // Defense-in-depth binary sniff on first 8KB for null bytes.
  const sample = buffer.subarray(0, Math.min(buffer.byteLength, 8192));
  return sample.includes(0);
}

/**
 * Categorizes each file deterministically across Java/Spring, Rosetta, or polyglot projects.
 */
export function categorizeFile(relPosixPath) {
  const lower = relPosixPath.toLowerCase();
  const base = path.posix.basename(lower);
  const ext = path.posix.extname(lower);

  if (
    lower.startsWith('src/test/') ||
    lower.includes('/src/test/') ||
    lower.startsWith('test/') ||
    lower.startsWith('tests/') ||
    lower.startsWith('__tests__/') ||
    /\.(test|spec)\.[^/]+$/i.test(base) ||
    /_test\.go$/i.test(base) ||
    /^test_.*\.py$/i.test(base)
  ) {
    return 'tests';
  }

  if (BUILD_CONFIG_FILENAMES.has(base)) {
    return 'build_config';
  }

  if (
    lower.startsWith('src/main/resources/') ||
    lower.includes('/src/main/resources/') ||
    lower.startsWith('resources/') ||
    lower.startsWith('db/migration/') ||
    lower.startsWith('sql/') ||
    ext === '.sql'
  ) {
    return 'resources_and_sql';
  }

  if (
    lower.startsWith('src/main/') ||
    lower.includes('/src/main/') ||
    PRODUCTION_SOURCE_EXTENSIONS.has(ext)
  ) {
    return 'production_source';
  }

  return 'other';
}

function collectFiles(rootDir) {
  const collected = [];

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
        if (isExcludedDir(entry.name, relPosix.toLowerCase())) {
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

      collected.push({
        relPosix,
        buffer
      });
    }
  }

  walk(rootDir, '');
  collected.sort((a, b) => (a.relPosix < b.relPosix ? -1 : a.relPosix > b.relPosix ? 1 : 0));
  return collected;
}

function printSummary(report) {
  console.log(`\nRosetta Bench-01 Multi-Tokenizer Count`);
  console.log(`Target: ${report.target.name} (${report.target.directory})`);
  console.log(`Tokenizers: ${TOKENIZER_IDS.join(', ')}\n`);

  const headers = ['Category', 'Files', 'Lines', 'Bytes', 'o200k_base', 'cl100k_base', 'gemma_sp'];
  const rows = CATEGORIES.map((cat) => {
    const b = report.categories[cat];
    return [
      cat,
      formatInt(b.files),
      formatInt(b.lines),
      formatInt(b.bytes),
      formatInt(b.tokens.o200k_base),
      formatInt(b.tokens.cl100k_base),
      formatInt(b.tokens.gemma_sentencepiece)
    ];
  });

  const withoutTests = report.totals.total_app_without_tests;
  const withTests = report.totals.total_app_with_tests;
  rows.push([
    'TOTAL_WITHOUT_TESTS',
    formatInt(withoutTests.files),
    formatInt(withoutTests.lines),
    formatInt(withoutTests.bytes),
    formatInt(withoutTests.tokens.o200k_base),
    formatInt(withoutTests.tokens.cl100k_base),
    formatInt(withoutTests.tokens.gemma_sentencepiece)
  ]);
  rows.push([
    'TOTAL_WITH_TESTS',
    formatInt(withTests.files),
    formatInt(withTests.lines),
    formatInt(withTests.bytes),
    formatInt(withTests.tokens.o200k_base),
    formatInt(withTests.tokens.cl100k_base),
    formatInt(withTests.tokens.gemma_sentencepiece)
  ]);

  console.log(renderAsciiTable(headers, rows, new Set([1, 2, 3, 4, 5, 6])));

  if (report.diagnostic_bloat) {
    console.log(`\nDiagnostic Log Bloat (${report.diagnostic_bloat.faultCountWithDiagnostics} faults with snippets):`);
    const diagHeaders = ['Fault', 'Lines', 'Bytes', 'o200k_base', 'cl100k_base', 'gemma_sp'];
    const diagRows = report.diagnostic_bloat.perFault.map((f) => [
      f.id,
      formatInt(f.lines),
      formatInt(f.bytes),
      formatInt(f.tokens.o200k_base),
      formatInt(f.tokens.cl100k_base),
      formatInt(f.tokens.gemma_sentencepiece)
    ]);
    diagRows.push([
      'TOTAL_DIAGNOSTIC_BLOAT',
      formatInt(report.diagnostic_bloat.total.lines),
      formatInt(report.diagnostic_bloat.total.bytes),
      formatInt(report.diagnostic_bloat.total.tokens.o200k_base),
      formatInt(report.diagnostic_bloat.total.tokens.cl100k_base),
      formatInt(report.diagnostic_bloat.total.tokens.gemma_sentencepiece)
    ]);
    console.log(renderAsciiTable(diagHeaders, diagRows, new Set([1, 2, 3, 4, 5])));
  }
}

function main() {
  const { options } = parseCliArgs(process.argv.slice(2), [
    'target',
    'dir',
    'faults-report',
    'out'
  ]);

  if (options.help) {
    printUsage();
    process.exit(0);
  }

  const { benchmarksDir, repoRoot } = resolveMetricRoots(import.meta.url);

  let targetDir;
  let targetName;
  if (options.dir) {
    targetDir = path.resolve(process.cwd(), String(options.dir));
    targetName = options.target ? String(options.target) : path.basename(targetDir);
  } else {
    targetName = options.target ? String(options.target) : 'baseline-java-spring';
    targetDir = path.resolve(benchmarksDir, targetName);
  }

  if (!fs.existsSync(targetDir) || !fs.statSync(targetDir).isDirectory()) {
    throw new Error(`Target directory does not exist or is not a directory: ${targetDir}`);
  }

  const outPath = options.out
    ? path.resolve(process.cwd(), String(options.out))
    : process.env.BENCH01_TOKENS_REPORT
      ? path.resolve(process.cwd(), process.env.BENCH01_TOKENS_REPORT)
      : path.join(repoRoot, 'bench-out', `tokens-${targetName}.json`);

  const tokenizerSuite = loadTokenizers();
  const rawFiles = collectFiles(targetDir);

  const categories = Object.fromEntries(CATEGORIES.map((c) => [c, emptyBucket()]));
  const totalWithoutTests = emptyBucket();
  const totalWithTests = emptyBucket();
  const files = [];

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
      tokens
    };
    files.push(record);

    addBucket(categories[category], record);
    addBucket(totalWithTests, record);
    if (category !== 'tests') {
      addBucket(totalWithoutTests, record);
    }
  }

  let diagnosticBloat = null;
  if (options['faults-report']) {
    const faultsReportPath = path.resolve(process.cwd(), String(options['faults-report']));
    if (fs.existsSync(faultsReportPath) && fs.statSync(faultsReportPath).isFile()) {
      const parsedFaults = JSON.parse(fs.readFileSync(faultsReportPath, 'utf8'));
      diagnosticBloat = computeDiagnosticBloat(parsedFaults, tokenizerSuite, faultsReportPath);
    } else {
      console.warn(`Warning: --faults-report file not found, skipping diagnostic_bloat: ${faultsReportPath}`);
    }
  }

  const report = {
    schemaVersion: '0.1.0',
    generatedAtUtc: new Date().toISOString(),
    target: {
      name: targetName,
      directory: targetDir
    },
    tokenizers: tokenizerSuite.metadata,
    categories,
    totals: {
      total_app_without_tests: totalWithoutTests,
      total_app_with_tests: totalWithTests
    },
    diagnostic_bloat: diagnosticBloat,
    files
  };

  fs.mkdirSync(path.dirname(outPath), { recursive: true });
  fs.writeFileSync(outPath, `${JSON.stringify(report, null, 2)}\n`, 'utf8');

  printSummary(report);
  console.log(`\nReport written to: ${outPath}`);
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
