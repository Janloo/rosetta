import assert from 'node:assert/strict';
import crypto from 'node:crypto';
import { getRecordById } from '../db-verifier.mjs';
import { assertSchema } from '../openapi-validator.mjs';
import {
  assertApiError,
  assertRecordMatchesDb,
  httpRequest,
  runTestCases,
  uniqueCode
} from '../test-helpers.mjs';

export async function runSuite(ctx) {
  const { baseUrl } = ctx;
  let existing = null;

  return runTestCases('02-get-record', [
    {
      name: 'GET /records/{id} returns 200 matching DB row',
      fn: async () => {
        const created = await httpRequest(baseUrl, 'POST', '/records', {
          body: { code: uniqueCode('GET'), title: 'Lookup Target', amount: 42.25 }
        });
        assert.equal(created.status, 201);
        existing = created.json;

        const res = await httpRequest(baseUrl, 'GET', `/records/${existing.id}`);
        assert.equal(res.status, 200, `Expected 200, got ${res.status}: ${res.rawText}`);
        assertSchema('RecordResponse', res.json, '02 get existing');

        const dbRow = await getRecordById(existing.id);
        assertRecordMatchesDb(res.json, dbRow, '02 get db parity');
      }
    },
    {
      name: 'GET /records/{id} returns 404 RECORD_NOT_FOUND / NOT_FOUND for random UUID',
      fn: async () => {
        const missingId = crypto.randomUUID();
        const res = await httpRequest(baseUrl, 'GET', `/records/${missingId}`);
        assertApiError(res, 'ERR-NOT-FOUND', `/records/${missingId}`);
      }
    },
    {
      name: 'GET /records/{id} returns 400 BAD_REQUEST / CONTRACT for malformed UUID',
      fn: async () => {
        const res = await httpRequest(baseUrl, 'GET', '/records/not-a-valid-uuid');
        assertApiError(res, 'ERR-BAD-REQUEST', '/records/not-a-valid-uuid');
      }
    }
  ]);
}
