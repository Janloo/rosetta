import assert from 'node:assert/strict';
import { countRecords, getRecordById } from '../db-verifier-m4.mjs';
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
  const createdCode = uniqueCode('CRT');
  let createdRecord = null;

  return runTestCases('01-create-record-m4', [
    {
      name: 'POST /records happy path round-trips EUR, USD, GBP with 201, Location header, M4 schema, and DB parity',
      fn: async () => {
        const createdIds = [];
        for (const [idx, currency] of ['EUR', 'USD', 'GBP'].entries()) {
          const payload = {
            code: idx === 0 ? createdCode : uniqueCode(`CRT${currency}`),
            title: `Primary Invoice Record (${currency})`,
            amount: 149.95 + idx * 10,
            currency
          };
          const res = await httpRequest(baseUrl, 'POST', '/records', { body: payload });

          assert.equal(res.status, 201, `Expected 201 Created (${currency}), got ${res.status}: ${res.rawText}`);
          assertSchema('RecordResponse', res.json, `01 happy path ${currency}`);

          const location = res.headers.get('location');
          assert.ok(location, `Expected Location header on 201 Created (${currency})`);
          const locPath = new URL(location, baseUrl).pathname;
          assert.equal(locPath, `/records/${res.json.id}`, `Unexpected Location header: ${location}`);

          assert.equal(res.json.code, payload.code);
          assert.equal(res.json.title, payload.title);
          assert.equal(Number(res.json.amount), payload.amount);
          assert.equal(res.json.currency, currency);
          assert.equal(res.json.status, 'DRAFT');
          assert.equal(res.json.version, 1);

          const dbRow = await getRecordById(res.json.id);
          assertRecordMatchesDb(res.json, dbRow, `01 create db parity ${currency}`);
          if (idx === 0) {
            createdRecord = res.json;
          }
          createdIds.push(res.json.id);
        }
        return { createdIds, currencies: ['EUR', 'USD', 'GBP'] };
      }
    },
    {
      name: 'MNT-1: POST /records rejects invalid or omitted currency ("JPY", "", omitted) with 422 VALIDATION_ERROR targeting currency',
      fn: async () => {
        const countBefore = await countRecords();
        const invalidCurrencies = [
          { label: 'unsupported currency JPY', body: { code: uniqueCode('CJPY'), title: 'Bad Currency JPY', amount: 25.0, currency: 'JPY' } },
          { label: 'blank currency ""', body: { code: uniqueCode('CBLK'), title: 'Blank Currency', amount: 25.0, currency: '' } },
          { label: 'omitted currency', body: { code: uniqueCode('COMT'), title: 'Omitted Currency', amount: 25.0 } }
        ];

        for (const c of invalidCurrencies) {
          const res = await httpRequest(baseUrl, 'POST', '/records', { body: c.body });
          assertApiError(res, 'ERR-VALIDATION', '/records', { expectedFields: ['currency'] });
        }

        const countAfter = await countRecords();
        assert.equal(countAfter, countBefore, 'DB row count must not change on invalid currency 422');
        return { invalidCurrencyCases: invalidCurrencies.length };
      }
    },
    {
      name: 'POST /records rejects invalid core payloads and unknown fields with 422 VALIDATION_ERROR',
      fn: async () => {
        const invalidCases = [
          { label: 'blank code', body: { code: '   ', title: 'Valid Title', amount: 10, currency: 'EUR' }, fields: ['code'] },
          { label: 'bad code pattern', body: { code: 'BAD CODE!', title: 'Valid Title', amount: 10, currency: 'EUR' }, fields: ['code'] },
          { label: 'blank title', body: { code: uniqueCode('BT'), title: '   ', amount: 10, currency: 'EUR' }, fields: ['title'] },
          { label: 'oversized title > 120', body: { code: uniqueCode('OT'), title: 'T'.repeat(121), amount: 10, currency: 'EUR' }, fields: ['title'] },
          { label: 'amount == 0', body: { code: uniqueCode('A0'), title: 'Zero Amount', amount: 0, currency: 'EUR' }, fields: ['amount'] },
          { label: 'amount < 0', body: { code: uniqueCode('AN'), title: 'Negative Amount', amount: -5, currency: 'EUR' }, fields: ['amount'] },
          { label: 'missing required fields', body: { code: uniqueCode('MS') }, fields: ['title', 'amount', 'currency'] },
          { label: 'unknown property', body: { code: uniqueCode('UNK'), title: 'Extra', amount: 10, currency: 'EUR', unknownProp: true }, fields: ['unknownProp'] }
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
      name: 'POST /records rejects duplicate code with 409 DUPLICATE_CODE / DB_CONSTRAINT and leaves DB unchanged',
      fn: async () => {
        assert.ok(createdRecord, 'Precondition: createdRecord missing');
        const countBefore = await countRecords();

        const res = await httpRequest(baseUrl, 'POST', '/records', {
          body: { code: createdRecord.code, title: 'Duplicate Attempt', amount: 99.9, currency: 'USD' }
        });
        assertApiError(res, 'ERR-DUPLICATE-CODE', '/records');

        const countAfter = await countRecords();
        assert.equal(countAfter, countBefore, 'DB row count must not change on duplicate code 409');
        const dbRow = await getRecordById(createdRecord.id);
        assert.equal(dbRow?.title, createdRecord.title, 'Existing record title must remain unmodified');
        assert.equal(dbRow?.currency, createdRecord.currency, 'Existing record currency must remain unmodified');
      }
    }
  ]);
}
