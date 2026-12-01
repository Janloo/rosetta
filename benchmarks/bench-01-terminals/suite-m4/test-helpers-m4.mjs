import assert from 'node:assert/strict';
import fs from 'node:fs';
import { fileURLToPath } from 'node:url';
import {
  assertNoStackTraceLeak,
  httpRequest,
  runTestCases,
  sleep,
  uniqueCode
} from '../suite/test-helpers.mjs';
import { assertIsoTimestampClose } from './fs-verifier-m4.mjs';
import { assertSchema } from './openapi-validator-m4.mjs';

export { assertNoStackTraceLeak, httpRequest, runTestCases, sleep, uniqueCode };

const M4_FAILURE_MATRIX_PATH = fileURLToPath(new URL('../spec/failure-matrix-m4.json', import.meta.url));
let cachedMatrixById = null;

export function getFailureMatrixCase(id) {
  if (!cachedMatrixById) {
    const raw = JSON.parse(fs.readFileSync(M4_FAILURE_MATRIX_PATH, 'utf8'));
    cachedMatrixById = new Map(raw.cases.map((c) => [c.id, c]));
  }
  const entry = cachedMatrixById.get(id);
  if (!entry) {
    throw new Error(`Unknown M4 failure matrix case '${id}'`);
  }
  return entry;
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
  assert.equal(apiRecord.currency, dbRow.currency, `[${label}] currency mismatch`);
  assert.ok(['EUR', 'USD', 'GBP'].includes(dbRow.currency), `[${label}] DB currency unexpected: ${dbRow.currency}`);
  assert.equal(apiRecord.status, dbRow.status, `[${label}] status mismatch`);
  assert.equal(Number(apiRecord.version), Number(dbRow.version), `[${label}] version mismatch`);
  assertIsoTimestampClose(apiRecord.createdAt, dbRow.createdAt, `[${label}] createdAt`);
  assertIsoTimestampClose(apiRecord.updatedAt, dbRow.updatedAt, `[${label}] updatedAt`);
}
