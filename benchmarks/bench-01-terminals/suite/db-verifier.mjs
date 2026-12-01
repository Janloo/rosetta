import { execFile } from 'node:child_process';
import crypto from 'node:crypto';
import fs from 'node:fs';
import os from 'node:os';
import path from 'node:path';
import { fileURLToPath } from 'node:url';
import { promisify } from 'node:util';

const execFileAsync = promisify(execFile);
const DB_PROBE_PATH = fileURLToPath(new URL('./DbProbe.java', import.meta.url));
const TRANSIENT_LOCK_RE = /Database may be already in use|Timeout trying to lock|Error opening database|Connection is broken/i;

function getHomeDir() {
  return process.env.USERPROFILE || process.env.HOME || os.homedir();
}

function collectJarsRecursively(rootDir, out = []) {
  if (!fs.existsSync(rootDir)) {
    return out;
  }
  const entries = fs.readdirSync(rootDir, { withFileTypes: true });
  for (const entry of entries) {
    const fullPath = path.join(rootDir, entry.name);
    if (entry.isDirectory()) {
      collectJarsRecursively(fullPath, out);
    } else if (
      entry.isFile() &&
      entry.name.endsWith('.jar') &&
      !entry.name.endsWith('-sources.jar') &&
      !entry.name.endsWith('-javadoc.jar') &&
      !entry.name.endsWith('-tests.jar') &&
      !entry.name.endsWith('-plain.jar')
    ) {
      out.push(fullPath);
    }
  }
  return out;
}

function parseVersionTuple(jarPath) {
  const base = path.basename(jarPath, '.jar');
  const match = base.match(/(\d+(?:\.\d+)+)/);
  if (!match) {
    return [0];
  }
  return match[1].split('.').map((n) => Number.parseInt(n, 10) || 0);
}

function compareVersionDesc(a, b) {
  const va = parseVersionTuple(a);
  const vb = parseVersionTuple(b);
  const maxLen = Math.max(va.length, vb.length);
  for (let i = 0; i < maxLen; i += 1) {
    const da = va[i] ?? 0;
    const db = vb[i] ?? 0;
    if (da !== db) {
      return db - da;
    }
  }
  const mtimeA = fs.statSync(a).mtimeMs;
  const mtimeB = fs.statSync(b).mtimeMs;
  return mtimeB - mtimeA;
}

/**
 * Discovers the JDBC driver JAR for H2 or PostgreSQL from BENCH01_JDBC_DRIVER_JAR
 * or standard Gradle/Maven local caches.
 */
export function resolveJdbcDriverJar(dbUrl = process.env.BENCH01_DB_URL || '') {
  const explicitJar = process.env.BENCH01_JDBC_DRIVER_JAR;
  if (explicitJar) {
    const resolved = path.resolve(explicitJar);
    if (!fs.existsSync(resolved)) {
      throw new Error(`BENCH01_JDBC_DRIVER_JAR points to non-existent file: ${resolved}`);
    }
    return resolved;
  }

  const home = getHomeDir();
  const isPostgres = dbUrl.startsWith('jdbc:postgresql:');
  const searchDirs = isPostgres
    ? [
        path.join(home, '.gradle', 'caches', 'modules-2', 'files-2.1', 'org.postgresql', 'postgresql'),
        path.join(home, '.m2', 'repository', 'org', 'postgresql', 'postgresql')
      ]
    : [
        path.join(home, '.gradle', 'caches', 'modules-2', 'files-2.1', 'com.h2database', 'h2'),
        path.join(home, '.m2', 'repository', 'com', 'h2database', 'h2')
      ];

  const candidates = [];
  for (const dir of searchDirs) {
    collectJarsRecursively(dir, candidates);
  }

  if (candidates.length === 0) {
    throw new Error(
      `No JDBC driver JAR found for ${isPostgres ? 'PostgreSQL' : 'H2'}. ` +
      `Searched: ${searchDirs.join(', ')}. Set BENCH01_JDBC_DRIVER_JAR explicitly.`
    );
  }

  candidates.sort(compareVersionDesc);
  return candidates[0];
}

function getDbConfig(overrides = {}) {
  const dbUrl = overrides.dbUrl ?? process.env.BENCH01_DB_URL;
  if (!dbUrl) {
    throw new Error('BENCH01_DB_URL environment variable is required for db-verifier.');
  }
  const user = overrides.user ?? process.env.BENCH01_DB_USER ?? 'sa';
  const password = overrides.password ?? process.env.BENCH01_DB_PASSWORD ?? '';
  const driverJar = overrides.driverJar ?? resolveJdbcDriverJar(dbUrl);
  return { dbUrl, user, password, driverJar };
}

function sleep(ms) {
  return new Promise((resolve) => setTimeout(resolve, ms));
}

async function runProbe(mode, sql, params = [], options = {}) {
  const { dbUrl, user, password, driverJar } = getDbConfig(options);
  const javaBin = process.env.JAVA_HOME
    ? path.join(process.env.JAVA_HOME, 'bin', process.platform === 'win32' ? 'java.exe' : 'java')
    : 'java';
  const args = ['-cp', driverJar, DB_PROBE_PATH, dbUrl, user, password, mode, sql, ...params];
  const maxAttempts = 4;

  for (let attempt = 1; attempt <= maxAttempts; attempt += 1) {
    try {
      const { stdout } = await execFileAsync(javaBin, args, {
        encoding: 'utf8',
        maxBuffer: 16 * 1024 * 1024
      });
      return JSON.parse(stdout.trim());
    } catch (err) {
      const stderr = String(err.stderr ?? err.message ?? '');
      if (attempt < maxAttempts && TRANSIENT_LOCK_RE.test(stderr)) {
        await sleep(120 * attempt);
        continue;
      }
      const error = new Error(
        `DbProbe ${mode} failed (attempt ${attempt}/${maxAttempts}): ${stderr.trim() || err.message}`
      );
      error.stderr = stderr;
      error.cause = err;
      throw error;
    }
  }
}

export async function queryRows(sql, params = [], options = {}) {
  return runProbe('query', sql, params, options);
}

export async function execSql(sql, params = [], options = {}) {
  return runProbe('exec', sql, params, options);
}

export async function getRecordById(id, options = {}) {
  const rows = await queryRows(
    'SELECT id, code, title, amount, status, version, created_at, updated_at FROM records WHERE id = ?',
    [`str:${id}`],
    options
  );
  if (rows.length === 0) {
    return null;
  }
  const row = rows[0];
  return {
    id: row.id,
    code: row.code,
    title: row.title,
    amount: Number(row.amount),
    status: row.status,
    version: Number(row.version),
    createdAt: row.created_at,
    updatedAt: row.updated_at
  };
}

export async function countRecords(status = null, options = {}) {
  const rows = status
    ? await queryRows('SELECT COUNT(*) AS cnt FROM records WHERE status = ?', [`str:${status}`], options)
    : await queryRows('SELECT COUNT(*) AS cnt FROM records', [], options);
  return Number(rows[0]?.cnt ?? 0);
}

export async function clearRecords(options = {}) {
  return execSql('DELETE FROM records', [], options);
}

export async function insertSeedRecord(record = {}, options = {}) {
  const now = new Date().toISOString();
  const seeded = {
    id: record.id ?? crypto.randomUUID(),
    code: record.code ?? `SEED-${crypto.randomUUID().slice(0, 8).toUpperCase()}`,
    title: record.title ?? 'Seeded Benchmark Record',
    amount: Number(record.amount ?? 100.0),
    status: record.status ?? 'DRAFT',
    version: Number(record.version ?? 1),
    createdAt: record.createdAt ?? now,
    updatedAt: record.updatedAt ?? record.createdAt ?? now
  };

  await execSql(
    'INSERT INTO records (id, code, title, amount, status, version, created_at, updated_at) VALUES (?, ?, ?, ?, ?, ?, ?, ?)',
    [
      `str:${seeded.id}`,
      `str:${seeded.code}`,
      `str:${seeded.title}`,
      `num:${seeded.amount}`,
      `str:${seeded.status}`,
      `int:${seeded.version}`,
      `ts:${seeded.createdAt}`,
      `ts:${seeded.updatedAt}`
    ],
    options
  );

  return seeded;
}
