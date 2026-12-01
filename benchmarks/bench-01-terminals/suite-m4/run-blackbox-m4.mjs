import fs from 'node:fs';
import path from 'node:path';
import { fileURLToPath } from 'node:url';
import { clearRecords } from './db-verifier-m4.mjs';
import { runSuite as runCreateSuite } from './tests/01-create-record.test.mjs';
import { runSuite as runGetSuite } from './tests/02-get-record.test.mjs';
import { runSuite as runListSuite } from './tests/03-list-records.test.mjs';
import { runSuite as runUpdateSuite } from './tests/04-update-record.test.mjs';
import { runSuite as runDeleteSuite } from './tests/05-delete-record.test.mjs';
import { runSuite as runExportSuite } from './tests/06-export-record.test.mjs';
import { runSuite as runContractSuite } from './tests/07-openapi-contract.test.mjs';

const TERMINALS_ROOT = path.resolve(path.dirname(fileURLToPath(import.meta.url)), '..');
const DEFAULT_REPORT_PATH = path.resolve(TERMINALS_ROOT, '../../bench-out/blackbox-result.json');

const SUITES = [
  runCreateSuite,
  runGetSuite,
  runListSuite,
  runUpdateSuite,
  runDeleteSuite,
  runExportSuite,
  runContractSuite
];

async function main() {
  const baseUrl = (process.env.BENCH01_BASE_URL || 'http://127.0.0.1:8080').replace(/\/+$/, '');
  const dbUrl = process.env.BENCH01_DB_URL;
  const exportDir = process.env.BENCH01_EXPORT_DIR;
  const reportPath = path.resolve(process.env.BENCH01_BLACKBOX_REPORT || DEFAULT_REPORT_PATH);

  if (!dbUrl) {
    throw new Error('BENCH01_DB_URL must be set before running run-blackbox-m4.mjs');
  }
  if (!exportDir) {
    throw new Error('BENCH01_EXPORT_DIR must be set before running run-blackbox-m4.mjs');
  }

  fs.mkdirSync(exportDir, { recursive: true });
  fs.mkdirSync(path.dirname(reportPath), { recursive: true });

  const startMs = performance.now();
  const suiteResults = [];
  let fatalError = null;

  try {
    await clearRecords();

    const ctx = { baseUrl, dbUrl, exportDir };
    for (const runFn of SUITES) {
      const res = await runFn(ctx);
      suiteResults.push(res);
      const statusLabel = res.failed === 0 ? 'PASS' : 'FAIL';
      console.log(
        `[blackbox-m4] ${statusLabel} ${res.suite} (${res.passed}/${res.total} tests, ${res.durationMs} ms)`
      );
      for (const t of res.tests) {
        if (t.status === 'failed') {
          console.error(`  FAIL: ${t.name}\n    -> ${t.error}`);
        }
      }
    }
  } catch (err) {
    fatalError = err instanceof Error ? err.message : String(err);
    console.error(`[blackbox-m4] FATAL: ${fatalError}`);
  } finally {
    const totalTests = suiteResults.reduce((acc, s) => acc + s.total, 0);
    const passedTests = suiteResults.reduce((acc, s) => acc + s.passed, 0);
    const failedTests = suiteResults.reduce((acc, s) => acc + s.failed, 0);
    const passedSuites = suiteResults.filter((s) => s.failed === 0).length;
    const failedSuites = suiteResults.length - passedSuites;
    const passed = fatalError === null && failedTests === 0 && suiteResults.length === SUITES.length;

    const report = {
      benchmark: 'rosetta-bench-01',
      contractVersion: '0.2.0',
      suiteType: 'blackbox-m4',
      timestamp: new Date().toISOString(),
      baseUrl,
      passed,
      durationMs: Math.round(performance.now() - startMs),
      fatalError,
      summary: {
        totalSuites: SUITES.length,
        passedSuites,
        failedSuites,
        totalTests,
        passedTests,
        failedTests
      },
      suites: suiteResults
    };

    fs.writeFileSync(reportPath, `${JSON.stringify(report, null, 2)}\n`, 'utf8');
    console.log(
      `[blackbox-m4] Report written to ${reportPath} | passed=${passed} (${passedTests}/${totalTests} tests in ${report.durationMs} ms)`
    );

    if (!passed) {
      process.exitCode = 1;
    }
  }
}

await main();
