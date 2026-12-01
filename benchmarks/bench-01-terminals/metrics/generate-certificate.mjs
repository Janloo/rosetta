import fs from 'node:fs';
import path from 'node:path';
import { fileURLToPath } from 'node:url';
import {
  TOKENIZER_IDS,
  TOKENIZER_METADATA,
  computeDiagnosticBloat,
  extractFaultItems,
  loadTokenizers
} from './lib/tokenizers.mjs';
import {
  formatInt,
  parseCliArgs,
  resolveMetricRoots
} from './lib/cli.mjs';

const CATEGORY_ORDER = Object.freeze([
  'production_source',
  'resources_and_sql',
  'build_config',
  'tests',
  'other'
]);

const XML_TOKEN_REGEX = /<!--[\s\S]*?-->|<!\[CDATA\[[\s\S]*?\]\]>|<\?[\s\S]*?\?>|<!DOCTYPE[\s\S]*?>|<\/?[A-Za-z_][\w:.-]*(?:\s+[^<>]*?)?\/?>/g;
const XML_ATTR_REGEX = /([A-Za-z_][\w:.-]*)\s*=\s*(?:"([^"]*)"|'([^']*)')/g;

function printUsage() {
  console.log(`Usage: node metrics/generate-certificate.mjs [options]

Options:
  --target <name>             Target name (default: baseline-java-spring)
  --target-dir <path>         Explicit target project directory (default: benchmarks/<target>)
  --milestone <label>         Milestone label for certificate & filenames (default: M1)
  --blackbox <path>           Black-box verification JSON path (default: <repoRoot>/bench-out/blackbox-result.json)
  --faults <path>             Fault-injection harness JSON path (default: <repoRoot>/bench-out/faults-result.json)
  --tokens <path>             Multi-tokenizer report JSON path (default: <repoRoot>/bench-out/tokens-<target>.json)
  --build-iterations <int>    Convergence iteration count R (integer >= 0; falls back to BENCH01_BUILD_ITERATIONS)
  --out-dir <path>            Certificate output directory (default: metrics/reports)
  --allow-incomplete          Emit partial certificate with warnings instead of failing on missing inputs
  -h, --help                  Show this help message`);
}

function parseXmlAttributes(rawAttrs) {
  const attrs = {};
  XML_ATTR_REGEX.lastIndex = 0;
  let match;
  while ((match = XML_ATTR_REGEX.exec(rawAttrs)) !== null) {
    attrs[match[1]] = match[2] ?? match[3] ?? '';
  }
  return attrs;
}

function roundTo(value, decimals) {
  const factor = 10 ** decimals;
  return Math.round(value * factor) / factor;
}

/**
 * Parses JaCoCo XML and extracts ONLY direct child <counter> nodes under <report>.
 */
export function parseJacocoXml(xmlText) {
  const stack = [];
  const counters = {};
  let reportName = null;

  XML_TOKEN_REGEX.lastIndex = 0;
  let match;
  while ((match = XML_TOKEN_REGEX.exec(xmlText)) !== null) {
    const token = match[0];
    if (
      token.startsWith('<!--') ||
      token.startsWith('<![CDATA[') ||
      token.startsWith('<?') ||
      token.startsWith('<!DOCTYPE')
    ) {
      continue;
    }

    if (token.startsWith('</')) {
      const closeName = token.slice(2, -1).trim();
      for (let i = stack.length - 1; i >= 0; i -= 1) {
        if (stack[i] === closeName) {
          stack.length = i;
          break;
        }
      }
      continue;
    }

    const selfClosing = token.endsWith('/>');
    const inner = token.slice(1, selfClosing ? -2 : -1).trim();
    const firstSpace = inner.search(/\s/);
    const tagName = firstSpace === -1 ? inner : inner.slice(0, firstSpace);
    const rawAttrs = firstSpace === -1 ? '' : inner.slice(firstSpace + 1);
    const attrs = rawAttrs ? parseXmlAttributes(rawAttrs) : {};

    if (tagName === 'report' && stack.length === 0) {
      reportName = attrs.name ?? null;
    }

    const parentTag = stack.length > 0 ? stack[stack.length - 1] : null;
    if (tagName === 'counter' && parentTag === 'report' && attrs.type) {
      const covered = Number.parseInt(attrs.covered ?? '0', 10) || 0;
      const missed = Number.parseInt(attrs.missed ?? '0', 10) || 0;
      const total = covered + missed;
      counters[attrs.type] = {
        covered,
        missed,
        total,
        pct: total > 0 ? roundTo((covered / total) * 100, 2) : 0
      };
    }

    if (!selfClosing) {
      stack.push(tagName);
    }
  }

  return {
    available: Boolean(counters.INSTRUCTION || counters.BRANCH),
    reportName,
    instruction: counters.INSTRUCTION ?? null,
    branch: counters.BRANCH ?? null,
    line: counters.LINE ?? null,
    complexity: counters.COMPLEXITY ?? null,
    method: counters.METHOD ?? null,
    class: counters.CLASS ?? null
  };
}

function emptyJunitBucket() {
  return {
    suites: 0,
    tests: 0,
    passed: 0,
    failures: 0,
    errors: 0,
    skipped: 0,
    timeSeconds: 0
  };
}

function addJunitSuite(bucket, suite) {
  bucket.suites += 1;
  bucket.tests += suite.tests;
  bucket.passed += suite.passed;
  bucket.failures += suite.failures;
  bucket.errors += suite.errors;
  bucket.skipped += suite.skipped;
  bucket.timeSeconds = roundTo(bucket.timeSeconds + suite.timeSeconds, 3);
}

/**
 * Parses Gradle JUnit TEST-*.xml files and separates unit/web suites from *IntegrationTest suites.
 */
export function parseJunitResultsDir(testResultsDir) {
  const xmlFiles = fs.readdirSync(testResultsDir)
    .filter((f) => f.startsWith('TEST-') && f.endsWith('.xml'))
    .sort((a, b) => (a < b ? -1 : a > b ? 1 : 0));

  const unitAndWeb = emptyJunitBucket();
  const integration = emptyJunitBucket();
  const total = emptyJunitBucket();
  const suites = [];

  for (const fileName of xmlFiles) {
    const xmlText = fs.readFileSync(path.join(testResultsDir, fileName), 'utf8');
    XML_TOKEN_REGEX.lastIndex = 0;
    let match;
    while ((match = XML_TOKEN_REGEX.exec(xmlText)) !== null) {
      const token = match[0];
      if (!token.startsWith('<testsuite') || token.startsWith('<testsuites')) {
        continue;
      }
      const selfClosing = token.endsWith('/>');
      const inner = token.slice(1, selfClosing ? -2 : -1).trim();
      const firstSpace = inner.search(/\s/);
      const rawAttrs = firstSpace === -1 ? '' : inner.slice(firstSpace + 1);
      const attrs = parseXmlAttributes(rawAttrs);

      const suiteName = attrs.name ?? fileName.replace(/^TEST-/, '').replace(/\.xml$/, '');
      const tests = Number.parseInt(attrs.tests ?? '0', 10) || 0;
      const failures = Number.parseInt(attrs.failures ?? '0', 10) || 0;
      const errors = Number.parseInt(attrs.errors ?? '0', 10) || 0;
      const skipped = Number.parseInt(attrs.skipped ?? '0', 10) || 0;
      const timeSeconds = roundTo(Number.parseFloat(attrs.time ?? '0') || 0, 3);
      const passed = Math.max(0, tests - failures - errors - skipped);
      const kind = (suiteName.endsWith('IntegrationTest') || fileName.endsWith('IntegrationTest.xml'))
        ? 'integration'
        : 'unit_and_web';

      const suiteRecord = {
        name: suiteName,
        file: fileName,
        kind,
        tests,
        passed,
        failures,
        errors,
        skipped,
        timeSeconds
      };

      suites.push(suiteRecord);
      addJunitSuite(kind === 'integration' ? integration : unitAndWeb, suiteRecord);
      addJunitSuite(total, suiteRecord);
    }
  }

  return {
    available: suites.length > 0,
    unitAndWeb,
    integration,
    total,
    totalSuiteTimeSeconds: total.timeSeconds,
    suites
  };
}

function normalizeBlackbox(raw) {
  if (!raw || typeof raw !== 'object') {
    return null;
  }
  const summary = raw.summary && typeof raw.summary === 'object' ? raw.summary : raw;
  const cases = Array.isArray(raw.cases)
    ? raw.cases
    : Array.isArray(raw.results)
      ? raw.results
      : Array.isArray(raw.tests)
        ? raw.tests
        : Array.isArray(raw.suites)
          ? raw.suites.flatMap((s) => (Array.isArray(s?.tests) ? s.tests : []))
          : [];

  const isCasePassed = (c) => c?.passed === true || c?.ok === true || c?.status === 'PASS' || c?.status === 'PASSED' || c?.status === 'passed';
  const isCaseSkipped = (c) => c?.skipped === true || c?.status === 'SKIPPED' || c?.status === 'skipped';

  const total = typeof summary.totalTests === 'number'
    ? summary.totalTests
    : typeof summary.total === 'number'
      ? summary.total
      : typeof summary.totalCases === 'number'
        ? summary.totalCases
        : cases.length;
  const skipped = typeof summary.skippedTests === 'number'
    ? summary.skippedTests
    : typeof summary.skipped === 'number'
      ? summary.skipped
      : cases.filter(isCaseSkipped).length;
  const passed = typeof summary.passedTests === 'number'
    ? summary.passedTests
    : typeof summary.passed === 'number'
      ? summary.passed
      : cases.filter(isCasePassed).length;
  const failed = typeof summary.failedTests === 'number'
    ? summary.failedTests
    : typeof summary.failed === 'number'
      ? summary.failed
      : Math.max(0, total - passed - skipped);

  let allPassed;
  if (typeof raw.passed === 'boolean') {
    allPassed = raw.passed;
  } else if (typeof raw.ok === 'boolean') {
    allPassed = raw.ok;
  } else if (typeof summary.ok === 'boolean') {
    allPassed = summary.ok;
  } else if (typeof raw.status === 'string') {
    allPassed = raw.status.toUpperCase() === 'PASS' || raw.status.toUpperCase() === 'PASSED';
  } else {
    allPassed = total > 0 && failed === 0;
  }

  const durationMs = raw.durationMs ?? summary.durationMs ?? raw.elapsedMs ?? (
    typeof raw.durationSeconds === 'number' ? Math.round(raw.durationSeconds * 1000) : null
  );

  return {
    status: allPassed ? 'PASS' : 'FAIL',
    allPassed,
    total,
    passed,
    failed,
    skipped,
    passRatePct: total > 0 ? roundTo((passed / total) * 100, 2) : 0,
    durationMs,
    baseUrl: raw.baseUrl ?? null,
    timestamp: raw.timestamp ?? raw.generatedAtUtc ?? null
  };
}

function normalizeFaults(raw, diagnosticBloat) {
  if (!raw || typeof raw !== 'object') {
    return null;
  }
  const rawItems = extractFaultItems(raw);
  const bloatById = new Map(
    (diagnosticBloat?.perFault ?? []).map((entry) => [entry.id, entry])
  );

  const items = rawItems.map((item) => {
    const id = item.id ?? item.faultId ?? item.code ?? 'UNKNOWN';
    const passed = item.passed === true ||
      item.detected === true ||
      item.verified === true ||
      item.caught === true ||
      item.ok === true ||
      item.status === 'PASS' ||
      item.status === 'PASSED' ||
      item.status === 'DETECTED' ||
      item.status === 'VERIFIED' ||
      item.status === 'CAUGHT';
    let rawSnippet = Array.isArray(item.diagnosticSnippet)
      ? item.diagnosticSnippet.join('\n')
      : item.diagnosticSnippet;
    if ((typeof rawSnippet !== 'string' || rawSnippet.trim().length === 0) && item.subcases && typeof item.subcases === 'object') {
      const subParts = Object.values(item.subcases)
        .map((sub) => (Array.isArray(sub?.diagnosticSnippet) ? sub.diagnosticSnippet.join('\n') : sub?.diagnosticSnippet))
        .filter((s) => typeof s === 'string' && s.trim().length > 0);
      rawSnippet = subParts.join('\n');
    }
    const hasSnippet = typeof rawSnippet === 'string' && rawSnippet.trim().length > 0;
    const bloat = bloatById.get(id) ?? null;

    return {
      id,
      title: item.title ?? item.name ?? item.description ?? null,
      passed,
      httpStatus: item.httpStatus ?? item.actualStatus ?? item.statusCode ?? null,
      errorCode: item.errorCode ?? item.actualCode ?? item.code ?? null,
      repairIterations: typeof item.repairIterations === 'number'
        ? item.repairIterations
        : typeof item.rFault === 'number'
          ? item.rFault
          : null,
      hasDiagnosticSnippet: hasSnippet,
      diagnosticBloat: bloat
        ? { bytes: bloat.bytes, lines: bloat.lines, tokens: bloat.tokens }
        : null
    };
  });

  const summary = raw.summary && typeof raw.summary === 'object' ? raw.summary : raw;
  const total = typeof summary.totalFaults === 'number'
    ? summary.totalFaults
    : typeof summary.total === 'number'
      ? summary.total
      : items.length;
  const passedCount = typeof summary.passedFaults === 'number'
    ? summary.passedFaults
    : typeof summary.passed === 'number'
      ? summary.passed
      : items.filter((item) => item.passed).length;
  const failedCount = typeof summary.failedFaults === 'number'
    ? summary.failedFaults
    : typeof summary.failed === 'number'
      ? summary.failed
      : Math.max(0, total - passedCount);

  let allPassed;
  if (typeof raw.passed === 'boolean') {
    allPassed = raw.passed;
  } else if (typeof raw.ok === 'boolean') {
    allPassed = raw.ok;
  } else {
    allPassed = total > 0 && failedCount === 0 && items.every((item) => item.passed);
  }

  return {
    status: allPassed ? 'PASS' : 'FAIL',
    allPassed,
    total,
    passed: passedCount,
    failed: failedCount,
    medianRepairIterations: raw.medianRepairIterations ?? summary.medianRepairIterations ?? raw.rFault ?? null,
    items
  };
}

function parseBuildIterations(rawOption) {
  const candidate = rawOption ?? process.env.BENCH01_BUILD_ITERATIONS;
  if (candidate === undefined || candidate === null || candidate === '') {
    return null;
  }
  const parsed = Number(candidate);
  if (!Number.isInteger(parsed) || parsed < 0) {
    throw new Error(`Invalid --build-iterations value "${candidate}": expected integer >= 0.`);
  }
  return parsed;
}

function formatRatio(val, suffix = '%') {
  return typeof val === 'number' ? `${val.toFixed(2)}${suffix}` : 'N/A';
}

function renderMarkdownCertificate(cert) {
  const lines = [];
  lines.push(`# Rosetta Bench-01 — Correctness & Cost Certificate (${cert.milestone})`);
  lines.push('');
  lines.push(`- **Target**: \`${cert.target.name}\` (\`${cert.target.stack}\`)`);
  lines.push(`- **Overall Status**: **${cert.overallStatus}**`);
  lines.push(`- **Completeness**: ${cert.completeness.complete ? 'COMPLETE' : 'PARTIAL (warnings present)'}`);
  lines.push(`- **Generated (UTC)**: \`${cert.generatedAtUtc}\``);
  lines.push(`- **Build Convergence Iterations ($R$)**: ${cert.kpi2_convergence.buildIterations_R ?? 'N/A (not supplied)'}`);
  lines.push('');

  lines.push('## 1. Multi-Tokenizer Code Footprint (KPI-1)');
  lines.push('');
  if (cert.kpi1_tokens.available) {
    lines.push('| Category | Files | Lines | Bytes | `o200k_base` | `cl100k_base` | `gemma_sentencepiece` |');
    lines.push('|---|---:|---:|---:|---:|---:|---:|');
    for (const cat of CATEGORY_ORDER) {
      const b = cert.kpi1_tokens.byCategory[cat];
      lines.push(
        `| \`${cat}\` | ${formatInt(b.files)} | ${formatInt(b.lines)} | ${formatInt(b.bytes)} | ` +
        `${formatInt(b.tokens.o200k_base)} | ${formatInt(b.tokens.cl100k_base)} | ${formatInt(b.tokens.gemma_sentencepiece)} |`
      );
    }
    const wo = cert.kpi1_tokens.totals.withoutTests;
    const wt = cert.kpi1_tokens.totals.withTests;
    lines.push(
      `| **TOTAL (App without tests)** | **${formatInt(wo.files)}** | **${formatInt(wo.lines)}** | **${formatInt(wo.bytes)}** | ` +
      `**${formatInt(wo.tokens.o200k_base)}** | **${formatInt(wo.tokens.cl100k_base)}** | **${formatInt(wo.tokens.gemma_sentencepiece)}** |`
    );
    lines.push(
      `| **TOTAL (App with tests)** | **${formatInt(wt.files)}** | **${formatInt(wt.lines)}** | **${formatInt(wt.bytes)}** | ` +
      `**${formatInt(wt.tokens.o200k_base)}** | **${formatInt(wt.tokens.cl100k_base)}** | **${formatInt(wt.tokens.gemma_sentencepiece)}** |`
    );
  } else {
    lines.push('_Token count report not available._');
  }
  lines.push('');

  lines.push('## 2. Black-Box Terminal Verification (Parity Harness)');
  lines.push('');
  if (cert.kpi2_convergence.blackbox) {
    const bb = cert.kpi2_convergence.blackbox;
    lines.push('| Status | Total Cases | Passed | Failed | Skipped | Pass Rate | Duration (ms) |');
    lines.push('|---|---:|---:|---:|---:|---:|---:|');
    lines.push(
      `| **${bb.status}** | ${formatInt(bb.total)} | ${formatInt(bb.passed)} | ${formatInt(bb.failed)} | ` +
      `${formatInt(bb.skipped)} | ${formatRatio(bb.passRatePct)} | ${bb.durationMs !== null ? formatInt(bb.durationMs) : 'N/A'} |`
    );
  } else {
    lines.push('_Black-box verification report not available._');
  }
  lines.push('');

  lines.push('## 3. Fault-Injection & Diagnostic Log Bloat (KPI-2)');
  lines.push('');
  if (cert.kpi2_convergence.faults) {
    const flt = cert.kpi2_convergence.faults;
    lines.push(`- **Fault Harness Status**: **${flt.status}** (${flt.passed}/${flt.total} scenarios verified)`);
    if (flt.medianRepairIterations !== null) {
      lines.push(`- **Fault Repair Iterations ($R_{\\text{fault}}$)**: ${flt.medianRepairIterations}`);
    }
    lines.push('');
    lines.push('| Fault ID | Scenario | Status | HTTP | Error Code | Snippet Lines | Snippet Bytes | `o200k_base` | `cl100k_base` | `gemma_sp` |');
    lines.push('|---|---|---|---:|---|---:|---:|---:|---:|---:|');
    for (const item of flt.items) {
      const b = item.diagnosticBloat;
      lines.push(
        `| \`${item.id}\` | ${item.title ?? '-'} | ${item.passed ? 'PASS' : 'FAIL'} | ${item.httpStatus ?? '-'} | ` +
        `${item.errorCode ? `\`${item.errorCode}\`` : '-'} | ` +
        `${b ? formatInt(b.lines) : '0'} | ${b ? formatInt(b.bytes) : '0'} | ` +
        `${b ? formatInt(b.tokens.o200k_base) : '0'} | ${b ? formatInt(b.tokens.cl100k_base) : '0'} | ` +
        `${b ? formatInt(b.tokens.gemma_sentencepiece) : '0'} |`
      );
    }
    if (cert.kpi2_convergence.diagnosticBloat) {
      const tot = cert.kpi2_convergence.diagnosticBloat.total;
      lines.push(
        `| **TOTAL DIAGNOSTIC BLOAT** | _${cert.kpi2_convergence.diagnosticBloat.faultCountWithDiagnostics} snippets_ | - | - | - | ` +
        `**${formatInt(tot.lines)}** | **${formatInt(tot.bytes)}** | ` +
        `**${formatInt(tot.tokens.o200k_base)}** | **${formatInt(tot.tokens.cl100k_base)}** | ` +
        `**${formatInt(tot.tokens.gemma_sentencepiece)}** |`
      );
    }
  } else {
    lines.push('_Fault-injection report not available._');
  }
  lines.push('');

  lines.push('## 4. Test Execution Cost & Code Coverage (KPI-3)');
  lines.push('');
  lines.push('### 4.1 JUnit Suite Timing Breakdown');
  lines.push('');
  if (cert.kpi3_verification_cost.junit.available) {
    const j = cert.kpi3_verification_cost.junit;
    lines.push('| Tier | Suites | Tests | Passed | Failures | Errors | Skipped | Time (s) |');
    lines.push('|---|---:|---:|---:|---:|---:|---:|---:|');
    lines.push(
      `| Unit & Web Tests | ${formatInt(j.unitAndWeb.suites)} | ${formatInt(j.unitAndWeb.tests)} | ${formatInt(j.unitAndWeb.passed)} | ` +
      `${formatInt(j.unitAndWeb.failures)} | ${formatInt(j.unitAndWeb.errors)} | ${formatInt(j.unitAndWeb.skipped)} | ${j.unitAndWeb.timeSeconds.toFixed(3)} |`
    );
    lines.push(
      `| Integration Tests (\`*IntegrationTest\`) | ${formatInt(j.integration.suites)} | ${formatInt(j.integration.tests)} | ${formatInt(j.integration.passed)} | ` +
      `${formatInt(j.integration.failures)} | ${formatInt(j.integration.errors)} | ${formatInt(j.integration.skipped)} | ${j.integration.timeSeconds.toFixed(3)} |`
    );
    lines.push(
      `| **TOTAL SUITE** | **${formatInt(j.total.suites)}** | **${formatInt(j.total.tests)}** | **${formatInt(j.total.passed)}** | ` +
      `**${formatInt(j.total.failures)}** | **${formatInt(j.total.errors)}** | **${formatInt(j.total.skipped)}** | **${j.totalSuiteTimeSeconds.toFixed(3)}** |`
    );
  } else {
    lines.push('_JUnit XML test results not present for this target._');
  }
  lines.push('');

  lines.push('### 4.2 JaCoCo Report-Level Coverage');
  lines.push('');
  if (cert.kpi3_verification_cost.jacoco.available) {
    const jac = cert.kpi3_verification_cost.jacoco;
    lines.push('| Metric | Covered | Missed | Total | Coverage |');
    lines.push('|---|---:|---:|---:|---:|');
    const metricEntries = [
      ['INSTRUCTION', jac.instruction],
      ['BRANCH', jac.branch],
      ['LINE', jac.line],
      ['METHOD', jac.method],
      ['CLASS', jac.class]
    ];
    for (const [label, data] of metricEntries) {
      if (!data) {
        continue;
      }
      lines.push(
        `| \`${label}\` | ${formatInt(data.covered)} | ${formatInt(data.missed)} | ${formatInt(data.total)} | ${formatRatio(data.pct)} |`
      );
    }
  } else {
    lines.push('_JaCoCo XML coverage report not present for this target._');
  }
  lines.push('');

  lines.push('## 5. Methodology & Completeness Checks');
  lines.push('');
  lines.push('- **Tokenizers**: `o200k_base` (`js-tiktoken`), `cl100k_base` (`js-tiktoken`), `gemma_sentencepiece` (`@lenml/tokenizer-gemma`, offline bundled, `add_special_tokens=false`).');
  lines.push(`- **Checks**: tokens=\`${cert.completeness.checks.tokensReport}\`, blackbox=\`${cert.completeness.checks.blackboxReport}\`, faults=\`${cert.completeness.checks.faultsReport}\`, junit=\`${cert.completeness.checks.junitReport}\`, jacoco=\`${cert.completeness.checks.jacocoReport}\`.`);
  if (cert.completeness.warnings.length > 0) {
    lines.push('- **Warnings**:');
    for (const warning of cert.completeness.warnings) {
      lines.push(`  - ${warning}`);
    }
  }

  return `${lines.join('\n')}\n`;
}

function readJsonIfExists(filePath) {
  if (!fs.existsSync(filePath) || !fs.statSync(filePath).isFile()) {
    return null;
  }
  return JSON.parse(fs.readFileSync(filePath, 'utf8'));
}

function validateTokenReport(tokensRaw) {
  if (!tokensRaw || typeof tokensRaw !== 'object') {
    return 'Tokens report is empty or not an object.';
  }
  if (!tokensRaw.totals?.total_app_without_tests || !tokensRaw.totals?.total_app_with_tests) {
    return 'Tokens report is missing totals.total_app_without_tests or totals.total_app_with_tests.';
  }
  for (const id of TOKENIZER_IDS) {
    if (typeof tokensRaw.totals.total_app_with_tests.tokens?.[id] !== 'number') {
      return `Tokens report is missing numeric count for tokenizer "${id}".`;
    }
  }
  return null;
}

function main() {
  const { options } = parseCliArgs(process.argv.slice(2), [
    'target',
    'target-dir',
    'milestone',
    'blackbox',
    'faults',
    'tokens',
    'build-iterations',
    'out-dir'
  ]);

  if (options.help) {
    printUsage();
    process.exit(0);
  }

  const { metricsDir, benchmarksDir, repoRoot } = resolveMetricRoots(import.meta.url);
  const targetName = options.target ? String(options.target) : 'baseline-java-spring';
  const milestone = options.milestone ? String(options.milestone).trim() : 'M1';
  if (!milestone || !/^[A-Za-z0-9._-]+$/.test(milestone)) {
    throw new Error(`Invalid --milestone value "${options.milestone}": expected non-empty alphanumeric/._- label.`);
  }
  const milestoneSlug = milestone.toLowerCase();
  const targetDir = options['target-dir']
    ? path.resolve(process.cwd(), String(options['target-dir']))
    : path.resolve(benchmarksDir, targetName);

  const blackboxPath = options.blackbox
    ? path.resolve(process.cwd(), String(options.blackbox))
    : path.join(repoRoot, 'bench-out', 'blackbox-result.json');
  const faultsPath = options.faults
    ? path.resolve(process.cwd(), String(options.faults))
    : path.join(repoRoot, 'bench-out', 'faults-result.json');
  const tokensPath = options.tokens
    ? path.resolve(process.cwd(), String(options.tokens))
    : path.join(repoRoot, 'bench-out', `tokens-${targetName}.json`);
  const outDir = options['out-dir']
    ? path.resolve(process.cwd(), String(options['out-dir']))
    : path.join(metricsDir, 'reports');

  const allowIncomplete = Boolean(options['allow-incomplete']);
  const buildIterations = parseBuildIterations(options['build-iterations']);

  const isGradleProject = fs.existsSync(path.join(targetDir, 'build.gradle')) ||
    fs.existsSync(path.join(targetDir, 'build.gradle.kts'));
  const jacocoPath = path.join(targetDir, 'build', 'reports', 'jacoco', 'test', 'jacocoTestReport.xml');
  const junitDir = path.join(targetDir, 'build', 'test-results', 'test');

  const tokensRaw = readJsonIfExists(tokensPath);
  const blackboxRaw = readJsonIfExists(blackboxPath);
  const faultsRaw = readJsonIfExists(faultsPath);
  const jacocoExists = fs.existsSync(jacocoPath) && fs.statSync(jacocoPath).isFile();
  const junitXmlFiles = fs.existsSync(junitDir) && fs.statSync(junitDir).isDirectory()
    ? fs.readdirSync(junitDir).filter((f) => f.startsWith('TEST-') && f.endsWith('.xml'))
    : [];
  const junitExists = junitXmlFiles.length > 0;

  const missingErrors = [];
  const warnings = [];

  if (!tokensRaw) {
    missingErrors.push(`Missing tokens report: ${tokensPath}`);
  } else {
    const tokenValidationErr = validateTokenReport(tokensRaw);
    if (tokenValidationErr) {
      missingErrors.push(`${tokenValidationErr} (${tokensPath})`);
    }
  }
  if (!blackboxRaw) {
    missingErrors.push(`Missing black-box verification report: ${blackboxPath}`);
  }
  if (!faultsRaw) {
    missingErrors.push(`Missing fault-injection report: ${faultsPath}`);
  }
  if (isGradleProject && !jacocoExists) {
    missingErrors.push(`Missing JaCoCo XML coverage report: ${jacocoPath}`);
  }
  if (isGradleProject && !junitExists) {
    missingErrors.push(`Missing JUnit XML test results in: ${junitDir}`);
  }

  if (buildIterations === null) {
    warnings.push('Build convergence iteration count R was not supplied via --build-iterations or BENCH01_BUILD_ITERATIONS.');
  }

  if (missingErrors.length > 0 && !allowIncomplete) {
    throw new Error(`Certificate completeness check failed:\n- ${missingErrors.join('\n- ')}`);
  }
  for (const err of missingErrors) {
    warnings.push(err);
  }

  const jacoco = jacocoExists
    ? parseJacocoXml(fs.readFileSync(jacocoPath, 'utf8'))
    : {
        available: false,
        reportName: null,
        instruction: null,
        branch: null,
        line: null,
        complexity: null,
        method: null,
        class: null
      };

  if (jacocoExists && (!jacoco.instruction || !jacoco.branch)) {
    const jacocoMsg = `JaCoCo XML at ${jacocoPath} is missing report-level INSTRUCTION or BRANCH counter.`;
    if (!allowIncomplete) {
      throw new Error(jacocoMsg);
    }
    warnings.push(jacocoMsg);
  }

  const junit = junitExists
    ? parseJunitResultsDir(junitDir)
    : {
        available: false,
        unitAndWeb: emptyJunitBucket(),
        integration: emptyJunitBucket(),
        total: emptyJunitBucket(),
        totalSuiteTimeSeconds: 0,
        suites: []
      };

  // Compute or reuse diagnostic bloat across all 3 tokenizers.
  let diagnosticBloat = tokensRaw?.diagnostic_bloat ?? null;
  if (!diagnosticBloat && faultsRaw) {
    const rawItems = extractFaultItems(faultsRaw);
    const hasSnippets = rawItems.some((item) => {
      const snip = Array.isArray(item?.diagnosticSnippet)
        ? item.diagnosticSnippet.join('\n')
        : item?.diagnosticSnippet;
      return typeof snip === 'string' && snip.trim().length > 0;
    });
    if (hasSnippets) {
      const tokenizerSuite = loadTokenizers();
      diagnosticBloat = computeDiagnosticBloat(faultsRaw, tokenizerSuite, faultsPath);
    }
  }

  const blackbox = normalizeBlackbox(blackboxRaw);
  const faults = normalizeFaults(faultsRaw, diagnosticBloat);

  const junitPassed = !junit.available || (junit.total.failures === 0 && junit.total.errors === 0);
  const overallPass = Boolean(blackbox?.allPassed) && Boolean(faults?.allPassed) && junitPassed;
  const complete = missingErrors.length === 0 && warnings.length === 0;

  const stackLabel = isGradleProject
    ? 'Java / Spring Boot (Gradle)'
    : fs.existsSync(path.join(targetDir, 'rosetta.toml'))
      ? 'Rosetta'
      : 'Generic Target';

  const certificate = {
    certificateVersion: '0.1.0',
    milestone,
    generatedAtUtc: new Date().toISOString(),
    overallStatus: overallPass ? 'PASS' : 'FAIL',
    target: {
      name: targetName,
      directory: targetDir,
      stack: stackLabel
    },
    completeness: {
      complete,
      checks: {
        tokensReport: Boolean(tokensRaw),
        blackboxReport: Boolean(blackboxRaw),
        faultsReport: Boolean(faultsRaw),
        junitReport: junit.available,
        jacocoReport: jacoco.available
      },
      warnings
    },
    kpi1_tokens: {
      available: Boolean(tokensRaw),
      tokenizers: tokensRaw?.tokenizers ?? TOKENIZER_METADATA,
      totals: tokensRaw
        ? {
            withoutTests: tokensRaw.totals.total_app_without_tests,
            withTests: tokensRaw.totals.total_app_with_tests
          }
        : null,
      byCategory: tokensRaw?.categories ?? null
    },
    kpi2_convergence: {
      buildIterations_R: buildIterations,
      faultRepairIterations_R_fault: faults?.medianRepairIterations ?? null,
      blackbox,
      faults,
      diagnosticBloat
    },
    kpi3_verification_cost: {
      junit,
      jacoco,
      blackboxDurationMs: blackbox?.durationMs ?? null
    }
  };

  fs.mkdirSync(outDir, { recursive: true });
  const jsonOutPath = path.join(outDir, `${targetName}-${milestoneSlug}.json`);
  const mdOutPath = path.join(outDir, `${targetName}-${milestoneSlug}.md`);

  fs.writeFileSync(jsonOutPath, `${JSON.stringify(certificate, null, 2)}\n`, 'utf8');
  fs.writeFileSync(mdOutPath, renderMarkdownCertificate(certificate), 'utf8');

  console.log(`Certificate generated for "${targetName}": ${certificate.overallStatus}`);
  console.log(`- JSON: ${jsonOutPath}`);
  console.log(`- Markdown: ${mdOutPath}`);
  if (warnings.length > 0) {
    console.log(`- Warnings (${warnings.length}): ${warnings.join(' | ')}`);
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
