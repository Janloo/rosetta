import assert from 'node:assert/strict';
import crypto from 'node:crypto';
import { getRecordById } from '../db-verifier-m4.mjs';
import { assertSchema } from '../openapi-validator-m4.mjs';
import {
  assertApiError,
  assertRecordMatchesDb,
  httpRequest,
  runTestCases,
  uniqueCode
} from '../test-helpers-m4.mjs';

export async function runSuite(ctx) {
  const { baseUrl } = ctx;

  return runTestCases('02-get-record-m4', [
    {
      name: 'GET /records/{id} returns 200 with currency (EUR, USD, GBP) matching DB row',
      fn: async () => {
        for (const currency of ['EUR', 'USD', 'GBP']) {
          const created = await httpRequest(baseUrl, 'POST', '/records', {
            body: { code: uniqueCode(`GET${currency}`), title: `Lookup Target ${currency}`, amount: 42.25, currency }
          });
          assert.equal(created.status, 201, created.rawText);

          const res = await httpRequest(baseUrl, 'GET', `/records/${created.json.id}`);
          assert.equal(res.status, 200, `Expected 200, got ${res.status}: ${res.rawText}`);
          assertSchema('RecordResponse', res.json, `02 get existing ${currency}`);
          assert.equal(res.json.currency, currency);

          const dbRow = await getRecordById(created.json.id);
          assertRecordMatchesDb(res.json, dbRow, `02 get db parity ${currency}`);
        }
        return { currenciesVerified: ['EUR', 'USD', 'GBP'] };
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
