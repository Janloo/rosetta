#!/usr/bin/env node
/**
 * Bench-02 (ExpenseFlow) — Milestone M7 Phase C: Live Fault Injection (FLT-1 & FLT-2)
 * on Java 21 / Spring Boot 4.2 and Python 3.14 / FastAPI.
 *
 * Modes:
 *   --phase before-fix  : Runs live FLT-1 (hot CHECK constraint -> 500 + real log/traceback capture)
 *                         and live FLT-2 (directory obstacle -> 503 VOUCHER_IO_ERROR + 0 .tmp + 200 recovery)
 *   --phase after-fix   : Re-runs live FLT-1 after applying the 422 POLICY_CHECK_VIOLATION patch
 *                         and verifies 422 + zero PII/IBAN leak on both Java and Python.
 */
import fs from 'node:fs';
import os from 'node:os';
import path from 'node:path';
import net from 'node:net';
import { spawn, execFileSync } from 'node:child_process';
import { fileURLToPath } from 'node:url';

const __filename = fileURLToPath(import.meta.url);
const __dirname = path.dirname(__filename);
const REPO_ROOT = path.resolve(__dirname, '../..');

const ALICE_IBAN = 'IT60X0542811101000000123456';
const ALICE_PASS = 'Sup3rS3cret!Alice99';
const BOB_IBAN = 'IT40S0542811101000000654321';
const BOB_PASS = 'Sup3rS3cret!Bob99';
const SECRET_PROBES = [ALICE_IBAN, ALICE_PASS, BOB_IBAN, BOB_PASS];

function parseArgs(argv) {
  let phase = 'before-fix';
  for (let i = 0; i < argv.length; i++) {
    if (argv[i] === '--phase' && argv[i + 1]) {
      phase = argv[++i];
    }
  }
  return { phase };
}

function getFreePort() {
  return new Promise((resolve, reject) => {
    const srv = net.createServer();
    srv.unref();
    srv.on('error', reject);
    srv.listen(0, '127.0.0.1', () => {
      const addr = srv.address();
      srv.close(() => resolve(addr.port));
    });
  });
}

async function waitForHealth(baseUrl, timeoutMs = 45000) {
  const t0 = Date.now();
  while (Date.now() - t0 < timeoutMs) {
    try {
      const res = await fetch(`${baseUrl}/health`);
      if (res.status === 200) return Date.now() - t0;
    } catch {
      // retry
    }
    await new Promise((r) => setTimeout(r, 150));
  }
  throw new Error(`Health check timeout after ${timeoutMs}ms on ${baseUrl}`);
}

async function apiJson(baseUrl, method, urlPath, body, token) {
  const headers = { Accept: 'application/json' };
  if (body !== undefined) headers['Content-Type'] = 'application/json';
  if (token) headers['Authorization'] = `Bearer ${token}`;
  const res = await fetch(`${baseUrl}${urlPath}`, {
    method,
    headers,
    body: body !== undefined ? JSON.stringify(body) : undefined,
  });
  const text = await res.text();
  let json = null;
  try {
    json = JSON.parse(text);
  } catch {
    // non-json
  }
  return { status: res.status, text, json };
}

function assert(cond, msg) {
  if (!cond) throw new Error(`Assertion failed: ${msg}`);
}

function assertNoSecretLeak(text, label) {
  for (const s of SECRET_PROBES) {
    if (text.includes(s)) {
      throw new Error(`GDPR/Secret leak detected in ${label}: leaked ${s}`);
    }
  }
}

function findH2Jar() {
  const gradleCache = path.join(os.homedir(), '.gradle', 'caches', 'modules-2', 'files-2.1', 'com.h2database', 'h2');
  function walk(dir) {
    for (const ent of fs.readdirSync(dir, { withFileTypes: true })) {
      const full = path.join(dir, ent.name);
      if (ent.isDirectory()) {
        const found = walk(full);
        if (found) return found;
      } else if (/^h2-.*\.jar$/.test(ent.name)) {
        return full;
      }
    }
    return null;
  }
  const jar = walk(gradleCache);
  if (!jar) throw new Error('Could not find h2-*.jar in ~/.gradle/caches');
  return jar;
}

function findSpringBootJar() {
  const libsDir = path.join(REPO_ROOT, 'benchmarks', 'baseline-java-spring-expenseflow', 'build', 'libs');
  const jars = fs.readdirSync(libsDir).filter((f) => f.endsWith('.jar') && !f.endsWith('-plain.jar'));
  if (jars.length === 0) throw new Error(`No Spring Boot fat jar in ${libsDir}`);
  return path.join(libsDir, jars[0]);
}

function killProc(child) {
  if (!child || child.killed) return;
  try {
    child.kill('SIGTERM');
  } catch {
    // ignore
  }
  if (process.platform === 'win32' && child.pid) {
    try {
      execFileSync('taskkill', ['/PID', String(child.pid), '/T', '/F'], { stdio: 'ignore' });
    } catch {
      // ignore
    }
  }
}

async function seedActorsAndCostCenter(baseUrl) {
  const rAlice = await apiJson(baseUrl, 'POST', '/api/operators', {
    email: 'alice.flt@expenseflow.io',
    fullName: 'Alice Fault',
    role: 'EMPLOYEE',
    iban: ALICE_IBAN,
    password: ALICE_PASS,
  });
  assert(rAlice.status === 201, `register alice: ${rAlice.status} ${rAlice.text}`);
  const rBob = await apiJson(baseUrl, 'POST', '/api/operators', {
    email: 'bob.flt@expenseflow.io',
    fullName: 'Bob Fault',
    role: 'APPROVER',
    iban: BOB_IBAN,
    password: BOB_PASS,
  });
  assert(rBob.status === 201, `register bob: ${rBob.status} ${rBob.text}`);

  const cc = await apiJson(baseUrl, 'POST', '/api/cost-centers', {
    code: 'TRN-2026',
    name: 'Training Budget',
    maxClaimCents: 300000,
    active: true,
  }, rBob.json.token);
  assert(cc.status === 201, `create cc: ${cc.status} ${cc.text}`);
  return { aliceToken: rAlice.json.token, bobToken: rBob.json.token };
}

async function runTargetFaults(target, phase) {
  const workDir = fs.mkdtempSync(path.join(os.tmpdir(), `m7-flt-${target}-${phase}-`));
  const exportDir = path.join(workDir, 'exports');
  fs.mkdirSync(exportDir, { recursive: true });
  const port = await getFreePort();
  const baseUrl = `http://127.0.0.1:${port}`;
  let logs = '';

  let child;
  let injectCheckSql;

  if (target === 'java-spring') {
    const h2Jar = findH2Jar();
    const bootJar = findSpringBootJar();
    const dbFile = path.join(workDir, 'expenseflow_db').replace(/\\/g, '/');
    const jdbcUrl = `jdbc:h2:file:${dbFile};MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE;AUTO_SERVER=TRUE`;
    const sqlFile = path.join(workDir, 'ck_training_cap.sql');
    fs.writeFileSync(
      sqlFile,
      "ALTER TABLE expense_claims ADD CONSTRAINT ck_training_cap CHECK (category <> 'TRAINING' OR amount_cents <= 200000);\n",
      'utf8'
    );
    injectCheckSql = () => {
      execFileSync('java', ['-cp', h2Jar, 'org.h2.tools.RunScript', '-url', jdbcUrl, '-user', 'sa', '-script', sqlFile], {
        stdio: 'pipe',
      });
    };
    child = spawn('java', [
      '-jar', bootJar,
      `--server.port=${port}`,
      `--spring.datasource.url=${jdbcUrl}`,
      `--app.export.dir=${exportDir}`,
      '--app.jwt.secret=rosetta-expenseflow-m7-jwt-secret-2026-min-32-bytes',
      '--logging.level.org.hibernate.engine.jdbc.spi.SqlExceptionHelper=WARN',
    ], { stdio: ['ignore', 'pipe', 'pipe'] });
  } else {
    const pyExe = path.join(REPO_ROOT, 'benchmarks', 'baseline-python-fastapi-expenseflow', '.venv', 'Scripts', 'python.exe');
    const sqliteFile = path.join(workDir, 'expenseflow.db');
    injectCheckSql = () => {
      const pyCode = [
        'import sqlite3, sys',
        'conn = sqlite3.connect(sys.argv[1])',
        'conn.execute("""',
        'CREATE TRIGGER ck_training_cap BEFORE INSERT ON expense_claims',
        'WHEN NEW.category = \'TRAINING\' AND NEW.amount_cents > 200000',
        'BEGIN',
        '  SELECT RAISE(ABORT, \'CHECK constraint failed: ck_training_cap\');',
        'END;',
        '""")',
        'conn.commit()',
        'conn.close()',
      ].join('\n');
      execFileSync(pyExe, ['-c', pyCode, sqliteFile], { stdio: 'pipe' });
    };
    child = spawn(pyExe, ['-m', 'app.main'], {
      cwd: path.join(REPO_ROOT, 'benchmarks', 'baseline-python-fastapi-expenseflow'),
      env: {
        ...process.env,
        BENCH01_PORT: String(port),
        BENCH01_SQLITE_PATH: sqliteFile,
        BENCH01_EXPORT_DIR: exportDir,
        ROSETTA_JWT_SECRET: 'rosetta-expenseflow-m7-jwt-secret-2026-min-32-bytes',
      },
      stdio: ['ignore', 'pipe', 'pipe'],
    });
  }

  child.stdout.on('data', (d) => { logs += d.toString('utf8'); });
  child.stderr.on('data', (d) => { logs += d.toString('utf8'); });

  try {
    await waitForHealth(baseUrl);
    const { aliceToken, bobToken } = await seedActorsAndCostCenter(baseUrl);

    // --- FLT-1: Hot CHECK constraint injection ---
    injectCheckSql();
    const logOffsetBeforeFlt1 = logs.length;
    const rFlt1 = await apiJson(baseUrl, 'POST', '/api/claims', {
      costCenterCode: 'TRN-2026',
      title: 'Executive AI Summit',
      category: 'TRAINING',
      amountCents: 250000,
    }, aliceToken);
    await new Promise((r) => setTimeout(r, 250));
    const flt1LogDelta = logs.slice(logOffsetBeforeFlt1);

    assertNoSecretLeak(rFlt1.text, `${target} FLT-1 HTTP response`);
    assertNoSecretLeak(flt1LogDelta, `${target} FLT-1 server log`);

    if (phase === 'before-fix') {
      assert(rFlt1.status === 500, `${target} FLT-1 before-fix expected 500, got ${rFlt1.status}: ${rFlt1.text}`);
    } else {
      assert(rFlt1.status === 422, `${target} FLT-1 after-fix expected 422, got ${rFlt1.status}: ${rFlt1.text}`);
      assert(rFlt1.json?.code === 'POLICY_CHECK_VIOLATION', `${target} FLT-1 expected POLICY_CHECK_VIOLATION, got ${rFlt1.text}`);
    }

    // --- FLT-2: Live Filesystem I/O obstacle on voucher write ---
    let flt2Result = null;
    if (phase === 'before-fix') {
      const rClaim = await apiJson(baseUrl, 'POST', '/api/claims', {
        costCenterCode: 'TRN-2026',
        title: 'Hotel Stay',
        category: 'LODGING',
        amountCents: 45000,
      }, aliceToken);
      assert(rClaim.status === 201, `create claim for FLT-2: ${rClaim.status}`);
      const claimId = rClaim.json.id;

      const rSub = await apiJson(baseUrl, 'POST', `/api/claims/${claimId}/submit`, { expectedVersion: 1 }, aliceToken);
      assert(rSub.status === 200, `submit for FLT-2: ${rSub.status}`);
      const rDec = await apiJson(baseUrl, 'POST', `/api/claims/${claimId}/decide`, {
        action: 'APPROVE',
        decisionNote: 'OK',
        expectedVersion: 2,
      }, bobToken);
      assert(rDec.status === 200, `decide for FLT-2: ${rDec.status}`);

      // Create non-empty directory obstacle at voucher-{claimId}.json
      const obstacleDir = path.join(exportDir, `voucher-${claimId}.json`);
      fs.mkdirSync(obstacleDir, { recursive: true });
      fs.writeFileSync(path.join(obstacleDir, 'lock.txt'), 'obstacle', 'utf8');

      const logOffsetBeforeFlt2 = logs.length;
      const rVouchFail = await apiJson(baseUrl, 'POST', `/api/claims/${claimId}/voucher`, { format: 'JSON' }, aliceToken);
      await new Promise((r) => setTimeout(r, 200));
      const flt2LogDelta = logs.slice(logOffsetBeforeFlt2);

      assert(rVouchFail.status === 503, `${target} FLT-2 expected 503, got ${rVouchFail.status}: ${rVouchFail.text}`);
      assert(rVouchFail.json?.code === 'VOUCHER_IO_ERROR', `${target} FLT-2 expected VOUCHER_IO_ERROR, got ${rVouchFail.text}`);
      assertNoSecretLeak(rVouchFail.text, `${target} FLT-2 HTTP response`);
      assertNoSecretLeak(flt2LogDelta, `${target} FLT-2 server log`);

      // Check zero leftover .tmp files
      const entries = fs.readdirSync(exportDir);
      const tmpFiles = entries.filter((f) => f.endsWith('.tmp'));
      assert(tmpFiles.length === 0, `${target} FLT-2 left orphan .tmp files: ${tmpFiles.join(', ')}`);

      // Remove obstacle and verify clean 200 recovery
      fs.rmSync(obstacleDir, { recursive: true, force: true });
      const rVouchOk = await apiJson(baseUrl, 'POST', `/api/claims/${claimId}/voucher`, { format: 'JSON' }, aliceToken);
      assert(rVouchOk.status === 200, `${target} FLT-2 recovery expected 200, got ${rVouchOk.status}: ${rVouchOk.text}`);
      assert(fs.existsSync(path.join(exportDir, `voucher-${claimId}.json`)), `${target} FLT-2 missing recovered voucher`);

      flt2Result = {
        faultStatus: rVouchFail.status,
        faultCode: rVouchFail.json?.code,
        zeroOrphanTmpFiles: true,
        recoveryStatus: rVouchOk.status,
        logDelta: flt2LogDelta.trim(),
      };
    }

    return {
      target,
      phase,
      flt1: {
        httpStatus: rFlt1.status,
        responseBody: rFlt1.json,
        zeroPiiIbanLeakVerified: true,
        logDelta: flt1LogDelta.trim(),
        logBytes: Buffer.byteLength(flt1LogDelta, 'utf8'),
      },
      flt2: flt2Result,
    };
  } finally {
    killProc(child);
    await new Promise((r) => setTimeout(r, 300));
    try {
      fs.rmSync(workDir, { recursive: true, force: true });
    } catch {
      // ignore on Windows
    }
  }
}

async function main() {
  const { phase } = parseArgs(process.argv.slice(2));
  const javaRes = await runTargetFaults('java-spring', phase);
  const pyRes = await runTargetFaults('python-fastapi', phase);

  const outPath = path.join(REPO_ROOT, 'bench-out', `m7-java-python-faults-${phase}.json`);
  fs.mkdirSync(path.dirname(outPath), { recursive: true });
  fs.writeFileSync(outPath, JSON.stringify({ phase, javaSpring: javaRes, pythonFastapi: pyRes }, null, 2), 'utf8');
  console.log(
    `[M7-FAULTS-${phase.toUpperCase()}] java_flt1=${javaRes.flt1.httpStatus} (log=${javaRes.flt1.logBytes}B) ` +
    `py_flt1=${pyRes.flt1.httpStatus} (log=${pyRes.flt1.logBytes}B)` +
    (phase === 'before-fix'
      ? ` java_flt2=${javaRes.flt2.faultStatus}->${javaRes.flt2.recoveryStatus} py_flt2=${pyRes.flt2.faultStatus}->${pyRes.flt2.recoveryStatus}`
      : '')
  );
}

main().catch((err) => {
  console.error('[M7-FAULTS-FAIL]', err);
  process.exit(1);
});
