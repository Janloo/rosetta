import path from 'node:path';
import { fileURLToPath } from 'node:url';

/**
 * Resolves standard directories relative to the metrics module location.
 */
export function resolveMetricRoots(moduleUrl) {
  const filePath = fileURLToPath(moduleUrl);
  const currentDir = path.dirname(filePath);
  const metricsDir = path.basename(currentDir) === 'lib'
    ? path.resolve(currentDir, '..')
    : currentDir;
  const terminalsDir = path.resolve(metricsDir, '..');
  const benchmarksDir = path.resolve(terminalsDir, '..');
  const repoRoot = path.resolve(benchmarksDir, '..');

  return {
    metricsDir,
    terminalsDir,
    benchmarksDir,
    repoRoot
  };
}

/**
 * Parses CLI flags supporting both `--key value` and `--key=value`, plus boolean flags.
 */
export function parseCliArgs(argv, valueFlags = []) {
  const valueFlagSet = new Set(valueFlags);
  const options = {};
  const positional = [];

  for (let i = 0; i < argv.length; i += 1) {
    const arg = argv[i];
    if (arg === '--help' || arg === '-h') {
      options.help = true;
      continue;
    }
    if (!arg.startsWith('--')) {
      positional.push(arg);
      continue;
    }
    const eqIndex = arg.indexOf('=');
    if (eqIndex !== -1) {
      const key = arg.slice(2, eqIndex);
      options[key] = arg.slice(eqIndex + 1);
      continue;
    }
    const key = arg.slice(2);
    if (valueFlagSet.has(key)) {
      const next = argv[i + 1];
      if (next === undefined || next.startsWith('--')) {
        throw new Error(`Missing value for CLI flag --${key}`);
      }
      options[key] = next;
      i += 1;
    } else {
      options[key] = true;
    }
  }

  return { options, positional };
}

/**
 * Formats integers with thousands separators for readable CLI tables.
 */
export function formatInt(value) {
  if (typeof value !== 'number' || Number.isNaN(value)) {
    return 'N/A';
  }
  return value.toLocaleString('en-US');
}

/**
 * Renders an aligned fixed-width ASCII table for terminal summaries.
 */
export function renderAsciiTable(headers, rows, rightAlignCols = new Set()) {
  const widths = headers.map((h, idx) => {
    let max = String(h).length;
    for (const row of rows) {
      max = Math.max(max, String(row[idx] ?? '').length);
    }
    return max;
  });

  const formatRow = (cols) => cols
    .map((val, idx) => {
      const str = String(val ?? '');
      return rightAlignCols.has(idx) ? str.padStart(widths[idx]) : str.padEnd(widths[idx]);
    })
    .join(' | ');

  const divider = widths.map((w) => '-'.repeat(w)).join('-+-');
  return [
    formatRow(headers),
    divider,
    ...rows.map((r) => formatRow(r))
  ].join('\n');
}
