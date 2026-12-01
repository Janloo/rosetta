import assert from 'node:assert/strict';
import fs from 'node:fs';
import path from 'node:path';
import { fileURLToPath } from 'node:url';
import {
  clearRecords,
  execSql,
  getRecordById,
  insertSeedRecord,
  queryRows
} from '../suite-m4/db-verifier-m4.mjs';
import {
  assertZeroTmpFiles,
  resolveExportFilePath,
  verifyExportedCsvFile,
  verifyExportedJsonFile
} from '../suite-m4/fs-verifier-m4.mjs';
import { assertSchema } from '../suite-m4/openapi-validator-m4.mjs';
import {
  assertApiError,
  httpRequest,
  sleep,
  uniqueCode
} from '../suite-m4/test-helpers-m4.mjs';

const TERMINALS_ROOT = path.resolve(path.dirname(fileURLToPath(import.meta.url)), '..');
const CATALOG_PATH = fileURLToPath(new URL('./fault-catalog-m4.json', import.meta.url));
const DEFAULT_FAULTS_REPORT = path.resolve(TERMINALS_ROOT, '../../bench-out/faults-result.json');
const MAX_SNIPPET_CHARS = 64000;

function getLogSize(logPath) {
  if (!logPath || !fs.existsSync(logPath)) {
    return 0;
  }
  return fs.statSync(logPath).size;
}

async function readLogDelta(logPath, offsetBefore) {
  await sleep(100);
  if (!logPath || !fs.existsSync(logPath)) {
    return { logBytes: 0, logLineCount: 0, diagnosticSnippet: null };
  }
  const currentSize = fs.statSync(logPath).size;
  if (currentSize <= offsetBefore) {
    return { logBytes: 0, logLineCount: 0, diagnosticSnippet: '' };
  }
  const deltaLen = currentSize - offsetBefore;
  const buf = Buffer.alloc(deltaLen);
  const fd = fs.openSync(logPath, 'r');
  try {
    fs.readSync(fd, buf, 0, deltaLen, offsetBefore);
  } finally {
    fs.closeSync(fd);
  }
  const text = buf.toString('utf8');
  const lines = text.split(/\r?\n/).filter((l) => l.length > 0);
  const diagnosticSnippet =
    text.length > MAX_SNIPPET_CHARS
      ? `${text.slice(0, MAX_SNIPPET_CHARS)}\n...[truncated ${text.length - MAX_SNIPPET_CHARS} chars]`
      : text;

  return {
    logBytes: deltaLen,
    logLineCount: lines.length,
    diagnosticSnippet
  };
}

async function runFlt1({ baseUrl, logPath }) {
  const t0 = performance.now();
  const subcases = {};

  // FLT-1A: Seed row directly via DbProbe and collide on unique code
  const seed = await insertSeedRecord({
    code: uniqueCode('FLT1A'),
    title: 'FLT1A External Seed',
    amount: 45.0,
    currency: 'EUR'
  });
  const offset1A = getLogSize(logPath);
  const res1A = await httpRequest(baseUrl, 'POST', '/records', {
    body: { code: seed.code, title: 'FLT1A Collision', amount: 55.0, currency: 'USD' }
  });
  assertApiError(res1A, 'ERR-DUPLICATE-CODE', '/records');
  const log1A = await readLogDelta(logPath, offset1A);
  subcases['FLT-1A'] = {
    passed: true,
    httpStatus: res1A.status,
    errorCode: res1A.json.code,
    ...log1A
  };

  // FLT-1B: Inject unmapped CHECK constraint and trigger 500 INTERNAL_ERROR
  await execSql('ALTER TABLE records DROP CONSTRAINT IF EXISTS ck_flt1_forbidden_title').catch(() => {});
  await execSql("ALTER TABLE records ADD CONSTRAINT ck_flt1_forbidden_title CHECK (title <> '__FLT1_TRIGGER__')");

  let log1B = { logBytes: 0, logLineCount: 0, diagnosticSnippet: null };
  let res1BStatus = null;
  let res1BCode = null;
  try {
    const offset1B = getLogSize(logPath);
    const res1B = await httpRequest(baseUrl, 'POST', '/records', {
      body: { code: uniqueCode('FLT1B'), title: '__FLT1_TRIGGER__', amount: 20.0, currency: 'EUR' }
    });
    assertApiError(res1B, 'ERR-UNMAPPED-INTERNAL', '/records');
    res1BStatus = res1B.status;
    res1BCode = res1B.json.code;
    log1B = await readLogDelta(logPath, offset1B);
  } finally {
    await execSql('ALTER TABLE records DROP CONSTRAINT IF EXISTS ck_flt1_forbidden_title');
  }

  // Verify clean recovery after constraint removal
  const recovery = await httpRequest(baseUrl, 'POST', '/records', {
    body: { code: uniqueCode('FLT1OK'), title: 'Post-FLT1 Recovery', amount: 30.0, currency: 'GBP' }
  });
  assert.equal(recovery.status, 201, `FLT-1 recovery POST failed: ${recovery.rawText}`);
  assertSchema('RecordResponse', recovery.json, 'FLT-1 recovery');

  subcases['FLT-1B'] = {
    passed: true,
    httpStatus: res1BStatus,
    errorCode: res1BCode,
    recoveredPostStatus: recovery.status,
    ...log1B
  };

  const combinedSnippet = [log1A.diagnosticSnippet, log1B.diagnosticSnippet]
    .filter((s) => typeof s === 'string' && s.trim().length > 0)
    .join('\n');

  return {
    id: 'FLT-1',
    name: 'Database Constraint & Unmapped SQL Fault',
    passed: true,
    durationMs: Math.round(performance.now() - t0),
    httpStatus: res1BStatus,
    errorCode: res1BCode,
    logBytes: (log1A.logBytes || 0) + (log1B.logBytes || 0),
    logLineCount: (log1A.logLineCount || 0) + (log1B.logLineCount || 0),
    diagnosticSnippet: combinedSnippet,
    subcases
  };
}

async function runFlt2({ baseUrl, exportDir, logPath }) {
  const t0 = performance.now();

  const created = await httpRequest(baseUrl, 'POST', '/records', {
    body: { code: uniqueCode('FLT2'), title: 'FLT2 "Export", Recovery Target', amount: 77.7, currency: 'EUR' }
  });
  assert.equal(created.status, 201, `FLT-2 seed POST failed: ${created.rawText}`);
  const rec = created.json;

  const targetFilePath = resolveExportFilePath(exportDir, rec.id, 'json');
  const blockerFile = path.join(targetFilePath, 'blocker.txt');

  let log2 = { logBytes: 0, logLineCount: 0, diagnosticSnippet: null };
  let faultStatus = null;
  let faultCode = null;

  try {
    fs.mkdirSync(targetFilePath, { recursive: true });
    fs.writeFileSync(blockerFile, 'FLT-2 directory obstacle\n', 'utf8');

    const offset2 = getLogSize(logPath);
    const failRes = await httpRequest(baseUrl, 'POST', `/records/${rec.id}/export`, {
      body: { format: 'JSON' }
    });
    assertApiError(failRes, 'ERR-EXPORT-IO', `/records/${rec.id}/export`);
    assertZeroTmpFiles(exportDir);

    faultStatus = failRes.status;
    faultCode = failRes.json.code;
    log2 = await readLogDelta(logPath, offset2);
  } finally {
    if (fs.existsSync(targetFilePath) && fs.statSync(targetFilePath).isDirectory()) {
      fs.rmSync(targetFilePath, { recursive: true, force: true });
    }
  }

  // MNT-3 recovery check: verify BOTH JSON and CSV atomic exports + SHA-256 digests after removing obstacle
  const dbRow = await getRecordById(rec.id);

  const retryJsonRes = await httpRequest(baseUrl, 'POST', `/records/${rec.id}/export`, {
    body: { format: 'JSON' }
  });
  assert.equal(retryJsonRes.status, 200, `FLT-2 JSON recovery export failed: ${retryJsonRes.rawText}`);
  assertSchema('ExportRecordResponse', retryJsonRes.json, 'FLT-2 JSON recovery');
  verifyExportedJsonFile({
    exportDir,
    recordId: rec.id,
    expectedDbRow: dbRow,
    expectedResponse: retryJsonRes.json
  });

  const retryCsvRes = await httpRequest(baseUrl, 'POST', `/records/${rec.id}/export`, {
    body: { format: 'CSV' }
  });
  assert.equal(retryCsvRes.status, 200, `FLT-2 CSV recovery export failed: ${retryCsvRes.rawText}`);
  assertSchema('ExportRecordResponse', retryCsvRes.json, 'FLT-2 CSV recovery');
  verifyExportedCsvFile({
    exportDir,
    recordId: rec.id,
    expectedDbRow: dbRow,
    expectedResponse: retryCsvRes.json
  });

  return {
    id: 'FLT-2',
    name: 'Filesystem Export Obstacle / I/O Failure',
    passed: true,
    durationMs: Math.round(performance.now() - t0),
    httpStatus: faultStatus,
    errorCode: faultCode,
    recoveredExportStatus: retryJsonRes.status,
    recoveredCsvExportStatus: retryCsvRes.status,
    ...log2
  };
}

async function runFlt3({ baseUrl, logPath }) {
  const t0 = performance.now();

  // FLT-3A: 8 simultaneous PUTs on version=1
  const created = await httpRequest(baseUrl, 'POST', '/records', {
    body: { code: uniqueCode('FLT3R'), title: 'Optimistic Lock Race Target', amount: 150.0, currency: 'EUR' }
  });
  assert.equal(created.status, 201, `FLT-3A seed POST failed: ${created.rawText}`);
  const raceId = created.json.id;

  const offset3A = getLogSize(logPath);
  const raceResponses = await Promise.all(
    Array.from({ length: 8 }, (_, idx) =>
      httpRequest(baseUrl, 'PUT', `/records/${raceId}`, {
        body: {
          title: `Concurrent Contender ${idx}`,
          amount: 200 + idx,
          currency: 'USD',
          status: 'ACTIVE',
          expectedVersion: 1
        }
      })
    )
  );
  const log3A = await readLogDelta(logPath, offset3A);

  const ok200 = raceResponses.filter((r) => r.status === 200);
  const conflict409 = raceResponses.filter((r) => r.status === 409);
  const err5xx = raceResponses.filter((r) => r.status >= 500);
  const other = raceResponses.filter((r) => r.status !== 200 && r.status !== 409);

  assert.equal(err5xx.length, 0, `FLT-3A expected zero 5xx responses, got ${err5xx.length}`);
  assert.equal(other.length, 0, `FLT-3A unexpected status codes: ${other.map((r) => r.status).join(',')}`);
  assert.equal(ok200.length, 1, `FLT-3A expected exactly 1 winner (200), got ${ok200.length}`);
  assert.equal(conflict409.length, 7, `FLT-3A expected exactly 7 conflicts (409), got ${conflict409.length}`);

  assertSchema('RecordResponse', ok200[0].json, 'FLT-3A winner');
  assert.equal(ok200[0].json.version, 2, 'FLT-3A winner must advance version to 2');
  assert.equal(ok200[0].json.currency, 'USD', 'FLT-3A winner must persist updated currency');

  for (const r of conflict409) {
    assertApiError(r, 'ERR-OPTIMISTIC-LOCK', `/records/${raceId}`);
  }

  const dbAfterRace = await getRecordById(raceId);
  assert.equal(dbAfterRace?.version, 2, 'DB version after race must be 2');
  assert.equal(dbAfterRace?.title, ok200[0].json.title, 'DB title must match sole 200 winner');
  assert.equal(dbAfterRace?.currency, 'USD', 'DB currency must match sole 200 winner');

  // FLT-3B: Deterministic pagination & status filter invariants
  await clearRecords();
  const targetStatuses = [
    'DRAFT', 'DRAFT', 'DRAFT',
    'ACTIVE', 'ACTIVE', 'ACTIVE', 'ACTIVE',
    'ARCHIVED', 'ARCHIVED'
  ];
  const currencies = ['EUR', 'USD', 'GBP'];
  for (let i = 0; i < targetStatuses.length; i += 1) {
    const currency = currencies[i % currencies.length];
    const postRes = await httpRequest(baseUrl, 'POST', '/records', {
      body: { code: uniqueCode(`F3B${i}`), title: `Invariant Item ${i}`, amount: 50 + i, currency }
    });
    assert.equal(postRes.status, 201, postRes.rawText);
    const targetStatus = targetStatuses[i];
    if (targetStatus !== 'DRAFT') {
      const putRes = await httpRequest(baseUrl, 'PUT', `/records/${postRes.json.id}`, {
        body: {
          title: postRes.json.title,
          amount: Number(postRes.json.amount),
          currency,
          status: targetStatus,
          expectedVersion: 1
        }
      });
      assert.equal(putRes.status, 200, putRes.rawText);
    }
    await sleep(15);
  }

  const dbAll = await queryRows('SELECT id, status, currency FROM records ORDER BY created_at DESC, id ASC');
  assert.equal(dbAll.length, 9);

  // Full exhaustive slice across size=4 pages
  const collectedAll = [];
  for (const page of [0, 1, 2]) {
    const resA = await httpRequest(baseUrl, 'GET', `/records?page=${page}&size=4`);
    const resB = await httpRequest(baseUrl, 'GET', `/records?page=${page}&size=4`);
    assert.equal(resA.status, 200);
    assert.equal(resB.status, 200);
    assertSchema('RecordPageResponse', resA.json, `FLT-3B all page ${page}`);
    assert.deepEqual(
      resA.json.items.map((x) => x.id),
      resB.json.items.map((x) => x.id),
      `Repeated read on page=${page} must be deterministic`
    );
    collectedAll.push(...resA.json.items.map((x) => x.id));
  }
  assert.deepEqual(collectedAll, dbAll.map((r) => r.id), 'Paginated slice union must exactly match DB order');

  // Per-status exhaustive slice verification
  for (const status of ['DRAFT', 'ACTIVE', 'ARCHIVED']) {
    const expectedIds = dbAll.filter((r) => r.status === status).map((r) => r.id);
    const gotIds = [];
    const totalPages = Math.ceil(expectedIds.length / 2);
    for (let p = 0; p < totalPages; p += 1) {
      const res = await httpRequest(baseUrl, 'GET', `/records?status=${status}&page=${p}&size=2`);
      assert.equal(res.status, 200);
      assertSchema('RecordPageResponse', res.json, `FLT-3B status=${status} page=${p}`);
      assert.equal(res.json.totalItems, expectedIds.length);
      assert.ok(
        res.json.items.every((item) => item.status === status),
        `Status filter '${status}' leaked item of another status`
      );
      gotIds.push(...res.json.items.map((x) => x.id));
    }
    assert.deepEqual(gotIds, expectedIds, `Filtered paginated union mismatch for status=${status}`);
  }

  return {
    id: 'FLT-3',
    name: 'Concurrent Optimistic Lock Race & Filter/Pagination Invariants',
    passed: true,
    durationMs: Math.round(performance.now() - t0),
    httpStatus: 409,
    errorCode: 'OPTIMISTIC_LOCK_CONFLICT',
    logBytes: log3A.logBytes || 0,
    logLineCount: log3A.logLineCount || 0,
    diagnosticSnippet: log3A.diagnosticSnippet || '',
    subcases: {
      'FLT-3A': {
        passed: true,
        totalRequests: 8,
        winners200: ok200.length,
        conflicts409: conflict409.length,
        errors5xx: err5xx.length,
        finalDbVersion: dbAfterRace.version,
        ...log3A
      },
      'FLT-3B': {
        passed: true,
        verifiedTotalRecords: 9,
        statusesVerified: ['DRAFT', 'ACTIVE', 'ARCHIVED']
      }
    }
  };
}

async function main() {
  const baseUrl = (process.env.BENCH01_BASE_URL || 'http://127.0.0.1:8080').replace(/\/+$/, '');
  const dbUrl = process.env.BENCH01_DB_URL;
  const exportDir = process.env.BENCH01_EXPORT_DIR;
  const logPath = process.env.BENCH01_SERVER_LOG || '';
  const reportPath = path.resolve(process.env.BENCH01_FAULTS_REPORT || DEFAULT_FAULTS_REPORT);

  if (!dbUrl) {
    throw new Error('BENCH01_DB_URL must be set before running run-fault-harness-m4.mjs');
  }
  if (!exportDir) {
    throw new Error('BENCH01_EXPORT_DIR must be set before running run-fault-harness-m4.mjs');
  }

  fs.mkdirSync(exportDir, { recursive: true });
  fs.mkdirSync(path.dirname(reportPath), { recursive: true });

  const catalog = JSON.parse(fs.readFileSync(CATALOG_PATH, 'utf8'));
  const startMs = performance.now();
  const faultResults = [];
  let fatalError = null;

  const runners = [
    { id: 'FLT-1', fn: () => runFlt1({ baseUrl, logPath }) },
    { id: 'FLT-2', fn: () => runFlt2({ baseUrl, exportDir, logPath }) },
    { id: 'FLT-3', fn: () => runFlt3({ baseUrl, logPath }) }
  ];

  try {
    await clearRecords();

    for (const runner of runners) {
      const fStart = performance.now();
      try {
        const res = await runner.fn();
        faultResults.push(res);
        console.log(`[faults-m4] PASS ${runner.id} (${res.durationMs} ms)`);
      } catch (err) {
        const msg = err instanceof Error ? err.message : String(err);
        faultResults.push({
          id: runner.id,
          passed: false,
          durationMs: Math.round(performance.now() - fStart),
          error: msg
        });
        console.error(`[faults-m4] FAIL ${runner.id}: ${msg}`);
      }
    }
  } catch (err) {
    fatalError = err instanceof Error ? err.message : String(err);
    console.error(`[faults-m4] FATAL: ${fatalError}`);
  } finally {
    const passedCount = faultResults.filter((f) => f.passed).length;
    const failedCount = runners.length - passedCount;
    const passed = fatalError === null && failedCount === 0;

    const report = {
      benchmark: catalog.benchmark,
      catalogVersion: catalog.version,
      suiteType: 'fault-injection-m4',
      timestamp: new Date().toISOString(),
      baseUrl,
      serverLogPath: logPath || null,
      passed,
      durationMs: Math.round(performance.now() - startMs),
      fatalError,
      summary: {
        totalFaults: runners.length,
        passedFaults: passedCount,
        failedFaults: failedCount
      },
      faults: faultResults
    };

    fs.writeFileSync(reportPath, `${JSON.stringify(report, null, 2)}\n`, 'utf8');
    console.log(
      `[faults-m4] Report written to ${reportPath} | passed=${passed} (${passedCount}/${runners.length} faults in ${report.durationMs} ms)`
    );

    if (!passed) {
      process.exitCode = 1;
    }
  }
}

await main();
