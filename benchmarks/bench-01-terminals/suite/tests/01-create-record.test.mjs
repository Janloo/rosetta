import assert from 'node:assert/strict';
import { countRecords, getRecordById } from '../db-verifier.mjs';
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
  const createdCode = uniqueCode('CRT');
  let createdRecord = null;

  return runTestCases('01-create-record', [
    {
      name: 'POST /records happy path returns 201, Location header, RecordResponse schema, and matches DB',
      fn: async () => {
        const payload = { code: createdCode, title: 'Primary Invoice Record', amount: 149.95 };
        const res = await httpRequest(baseUrl, 'POST', '/records', { body: payload });

        assert.equal(res.status, 201, `Expected 201 Created, got ${res.status}: ${res.rawText}`);
        assertSchema('RecordResponse', res.json, '01 happy path');

        const location = res.headers.get('location');
        assert.ok(location, 'Expected Location header on 201 Created');
        const locPath = new URL(location, baseUrl).pathname;
        assert.equal(locPath, `/records/${res.json.id}`, `Unexpected Location header: ${location}`);

        assert.equal(res.json.code, payload.code);
        assert.equal(res.json.title, payload.title);
        assert.equal(Number(res.json.amount), payload.amount);
        assert.equal(res.json.status, 'DRAFT');
        assert.equal(res.json.version, 1);

        const dbRow = await getRecordById(res.json.id);
        assertRecordMatchesDb(res.json, dbRow, '01 create db parity');
        createdRecord = res.json;
        return { id: res.json.id };
      }
    },
    {
      name: 'POST /records rejects invalid payloads with 422 VALIDATION_ERROR and non-empty fieldErrors',
      fn: async () => {
        const invalidCases = [
          { label: 'blank code', body: { code: '   ', title: 'Valid Title', amount: 10 }, fields: ['code'] },
          { label: 'bad code pattern', body: { code: 'BAD CODE!', title: 'Valid Title', amount: 10 }, fields: ['code'] },
          { label: 'blank title', body: { code: uniqueCode('BT'), title: '   ', amount: 10 }, fields: ['title'] },
          { label: 'oversized title > 120', body: { code: uniqueCode('OT'), title: 'T'.repeat(121), amount: 10 }, fields: ['title'] },
          { label: 'amount == 0', body: { code: uniqueCode('A0'), title: 'Zero Amount', amount: 0 }, fields: ['amount'] },
          { label: 'amount < 0', body: { code: uniqueCode('AN'), title: 'Negative Amount', amount: -5 }, fields: ['amount'] },
          { label: 'missing required fields', body: { code: uniqueCode('MS') }, fields: ['title', 'amount'] }
        ];

        for (const c of invalidCases) {
          const res = await httpRequest(baseUrl, 'POST', '/records', { body: c.body });
          assertApiError(res, 'ERR-VALIDATION', '/records', { expectedFields: c.fields });
        }
        return { invalidCasesChecked: invalidCases.length };
      }
    },
    {
      name: 'POST /records rejects malformed JSON with 400 BAD_REQUEST',
      fn: async () => {
        const res = await httpRequest(baseUrl, 'POST', '/records', {
          rawBody: '{"code": "BAD_JSON", "title": '
        });
        assertApiError(res, 'ERR-BAD-REQUEST', '/records');
      }
    },
    {
      name: 'POST /records rejects duplicate code with 409 DUPLICATE_CODE / DB_CONSTRAINT and leaves DB count unchanged',
      fn: async () => {
        assert.ok(createdRecord, 'Precondition: createdRecord missing');
        const countBefore = await countRecords();

        const res = await httpRequest(baseUrl, 'POST', '/records', {
          body: { code: createdRecord.code, title: 'Duplicate Attempt', amount: 99.9 }
        });
        assertApiError(res, 'ERR-DUPLICATE-CODE', '/records');

        const countAfter = await countRecords();
        assert.equal(countAfter, countBefore, 'DB row count must not change on duplicate code 409');
        const dbRow = await getRecordById(createdRecord.id);
        assert.equal(dbRow?.title, createdRecord.title, 'Existing record must remain unmodified');
      }
    }
  ]);
}
