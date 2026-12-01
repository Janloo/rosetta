import assert from 'node:assert/strict';
import crypto from 'node:crypto';
import fs from 'node:fs';
import { fileURLToPath } from 'node:url';
import { assertIsoTimestampClose } from './fs-verifier.mjs';
import { assertSchema } from './openapi-validator.mjs';

const FAILURE_MATRIX_PATH = fileURLToPath(new URL('../spec/failure-matrix.json', import.meta.url));
let cachedMatrixById = null;

export function getFailureMatrixCase(id) {
  if (!cachedMatrixById) {
    const raw = JSON.parse(fs.readFileSync(FAILURE_MATRIX_PATH, 'utf8'));
    cachedMatrixById = new Map(raw.cases.map((c) => [c.id, c]));
  }
  const entry = cachedMatrixById.get(id);
  if (!entry) {
    throw new Error(`Unknown failure matrix case '${id}'`);
  }
  return entry;
}

export function uniqueCode(prefix = 'REC') {
  const token = crypto.randomUUID().replaceAll('-', '').slice(0, 10).toUpperCase();
  return `${prefix}-${token}`.slice(0, 32);
}

export function sleep(ms) {
  return new Promise((resolve) => setTimeout(resolve, ms));
}

export async function httpRequest(baseUrl, method, reqPath, options = {}) {
  const url = `${baseUrl.replace(/\/+$/, '')}${reqPath}`;
  const headers = { ...(options.headers ?? {}) };
  let bodyPayload;

  if (options.rawBody !== undefined) {
    bodyPayload = options.rawBody;
    if (!Object.keys(headers).some((k) => k.toLowerCase() === 'content-type')) {
      headers['Content-Type'] = 'application/json';
    }
  } else if (options.body !== undefined) {
    bodyPayload = JSON.stringify(options.body);
    if (!Object.keys(headers).some((k) => k.toLowerCase() === 'content-type')) {
      headers['Content-Type'] = 'application/json';
    }
  }

  const response = await fetch(url, {
    method,
    headers,
    body: bodyPayload
  });

  const rawText = await response.text();
  let json = null;
  if (rawText.trim().length > 0) {
    try {
      json = JSON.parse(rawText);
    } catch {
      json = null;
    }
  }

  return {
    status: response.status,
    headers: response.headers,
    rawText,
    json
  };
}

const LEAK_PATTERNS = [
  /\bat\s+[A-Za-z0-9_.$]+\([^)]*:\d+\)/,
  /\b(?:java\.lang|java\.sql|jakarta\.|javax\.|org\.springframework|org\.hibernate|org\.h2|com\.zaxxer|sun\.reflect|jdk\.internal)\./i,
  /\b(?:SQLException|JdbcSQL[A-Za-z]*Exception|NullPointerException|RuntimeException|DataIntegrityViolationException|MethodArgumentNotValidException|HttpMessageNotReadableException|StackTrace|Caused by:)\b/,
  /\bck_flt1_forbidden_title\b/i,
  /\b(?:SELECT|INSERT\s+INTO|UPDATE\s+\w+\s+SET|DELETE\s+FROM|ALTER\s+TABLE)\b/i
];

export function assertNoStackTraceLeak(rawText, context = '') {
  for (const pattern of LEAK_PATTERNS) {
    assert.ok(
      !pattern.test(rawText),
      `${context ? `[${context}] ` : ''}Error response leaked internal stack/SQL detail matching ${pattern}: ${rawText.slice(0, 300)}`
    );
  }
}

export function assertApiError(res, matrixId, expectedPathPart = '', { expectedFields = [] } = {}) {
  const entry = getFailureMatrixCase(matrixId);
  const label = `${matrixId} (${expectedPathPart || 'error'})`;

  assert.equal(
    res.status,
    entry.httpStatus,
    `[${label}] Expected HTTP ${entry.httpStatus}, got ${res.status}. Body: ${res.rawText}`
  );
  assert.ok(res.json !== null, `[${label}] Expected JSON ApiErrorResponse body, got: ${res.rawText}`);
  assertSchema('ApiErrorResponse', res.json, label);

  assert.equal(res.json.code, entry.code, `[${label}] Expected error code '${entry.code}', got '${res.json.code}'`);
  assert.equal(
    res.json.category,
    entry.category,
    `[${label}] Expected category '${entry.category}', got '${res.json.category}'`
  );
  assert.ok(!Number.isNaN(Date.parse(res.json.timestamp)), `[${label}] Invalid error timestamp '${res.json.timestamp}'`);

  if (expectedPathPart) {
    assert.ok(
      res.json.path.startsWith('/') && res.json.path.includes(expectedPathPart),
      `[${label}] Expected error path to include '${expectedPathPart}', got '${res.json.path}'`
    );
  }

  if (entry.requireFieldErrors) {
    assert.ok(
      Array.isArray(res.json.fieldErrors) && res.json.fieldErrors.length > 0,
      `[${label}] Expected non-empty fieldErrors array, got ${JSON.stringify(res.json.fieldErrors)}`
    );
    if (expectedFields.length > 0) {
      const reported = res.json.fieldErrors.map((f) => f.field);
      const matched = expectedFields.some((target) =>
        reported.some((r) => r === target || r.endsWith(`.${target}`) || r.includes(target))
      );
      assert.ok(
        matched,
        `[${label}] Expected fieldErrors to reference one of [${expectedFields.join(', ')}], got [${reported.join(', ')}]`
      );
    }
  }

  if (entry.mustNotLeakStackTrace) {
    assertNoStackTraceLeak(res.rawText, label);
  }
}

export function assertRecordMatchesDb(apiRecord, dbRow, label = 'record') {
  assert.ok(dbRow !== null, `[${label}] Record ${apiRecord?.id} not found in DB`);
  assert.equal(apiRecord.id, dbRow.id, `[${label}] id mismatch`);
  assert.equal(apiRecord.code, dbRow.code, `[${label}] code mismatch`);
  assert.equal(apiRecord.title, dbRow.title, `[${label}] title mismatch`);
  assert.equal(Number(apiRecord.amount), Number(dbRow.amount), `[${label}] amount mismatch`);
  assert.equal(apiRecord.status, dbRow.status, `[${label}] status mismatch`);
  assert.equal(Number(apiRecord.version), Number(dbRow.version), `[${label}] version mismatch`);
  assertIsoTimestampClose(apiRecord.createdAt, dbRow.createdAt, `[${label}] createdAt`);
  assertIsoTimestampClose(apiRecord.updatedAt, dbRow.updatedAt, `[${label}] updatedAt`);
}

export async function runTestCases(suiteName, cases) {
  const results = [];
  const suiteStart = performance.now();

  for (const testCase of cases) {
    const t0 = performance.now();
    try {
      const details = await testCase.fn();
      results.push({
        suite: suiteName,
        name: testCase.name,
        status: 'passed',
        durationMs: Math.round(performance.now() - t0),
        details: details ?? null
      });
    } catch (err) {
      results.push({
        suite: suiteName,
        name: testCase.name,
        status: 'failed',
        durationMs: Math.round(performance.now() - t0),
        error: err instanceof Error ? err.message : String(err)
      });
    }
  }

  const passedCount = results.filter((r) => r.status === 'passed').length;
  const failedCount = results.length - passedCount;
  return {
    suite: suiteName,
    total: results.length,
    passed: passedCount,
    failed: failedCount,
    durationMs: Math.round(performance.now() - suiteStart),
    tests: results
  };
}
