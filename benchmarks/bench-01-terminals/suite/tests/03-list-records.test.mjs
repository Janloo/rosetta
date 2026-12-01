import assert from 'node:assert/strict';
import {
  clearRecords,
  countRecords,
  insertSeedRecord,
  queryRows
} from '../db-verifier.mjs';
import { assertSchema } from '../openapi-validator.mjs';
import {
  assertApiError,
  httpRequest,
  runTestCases,
  sleep,
  uniqueCode
} from '../test-helpers.mjs';

export async function runSuite(ctx) {
  const { baseUrl } = ctx;

  return runTestCases('03-list-records', [
    {
      name: 'GET /records paginates deterministically (created_at DESC, id ASC), filters by status, and matches DB counts',
      fn: async () => {
        await clearRecords();

        const created = [];
        for (let i = 0; i < 4; i += 1) {
          const res = await httpRequest(baseUrl, 'POST', '/records', {
            body: { code: uniqueCode(`LST${i}`), title: `List Item ${i}`, amount: 10 + i }
          });
          assert.equal(res.status, 201, `Seed POST failed: ${res.rawText}`);
          created.push(res.json);
          await sleep(15);
        }

        // Transition items 1 & 2 to ACTIVE, item 3 to ARCHIVED, leaving item 0 as DRAFT
        for (const [idx, targetStatus] of [[1, 'ACTIVE'], [2, 'ACTIVE'], [3, 'ARCHIVED']]) {
          const rec = created[idx];
          const putRes = await httpRequest(baseUrl, 'PUT', `/records/${rec.id}`, {
            body: {
              title: rec.title,
              amount: Number(rec.amount),
              status: targetStatus,
              expectedVersion: rec.version
            }
          });
          assert.equal(putRes.status, 200, `Seed PUT failed: ${putRes.rawText}`);
        }

        // Insert two tie-break records with identical created_at to verify secondary id ASC ordering
        const tieTs = '2020-01-01T00:00:00Z';
        await insertSeedRecord({
          id: '00000000-0000-4000-8000-000000000002',
          code: uniqueCode('TIEB'),
          title: 'Tie Break B',
          amount: 25,
          status: 'DRAFT',
          version: 1,
          createdAt: tieTs,
          updatedAt: tieTs
        });
        await insertSeedRecord({
          id: '00000000-0000-4000-8000-000000000001',
          code: uniqueCode('TIEA'),
          title: 'Tie Break A',
          amount: 25,
          status: 'DRAFT',
          version: 1,
          createdAt: tieTs,
          updatedAt: tieTs
        });

        const totalDb = await countRecords();
        assert.equal(totalDb, 6);

        const dbOrdered = await queryRows(
          'SELECT id, status FROM records ORDER BY created_at DESC, id ASC'
        );
        const expectedIds = dbOrdered.map((r) => r.id);

        // Page 0, size 2
        const page0 = await httpRequest(baseUrl, 'GET', '/records?page=0&size=2');
        assert.equal(page0.status, 200, page0.rawText);
        assertSchema('RecordPageResponse', page0.json, '03 page 0');
        assert.equal(page0.json.page, 0);
        assert.equal(page0.json.size, 2);
        assert.equal(page0.json.totalItems, 6);
        assert.equal(page0.json.totalPages, 3);
        assert.deepEqual(page0.json.items.map((x) => x.id), expectedIds.slice(0, 2));

        // Page 2, size 2 (verifies tie-break id ASC on identical created_at)
        const page2 = await httpRequest(baseUrl, 'GET', '/records?page=2&size=2');
        assert.equal(page2.status, 200, page2.rawText);
        assertSchema('RecordPageResponse', page2.json, '03 page 2');
        assert.deepEqual(
          page2.json.items.map((x) => x.id),
          ['00000000-0000-4000-8000-000000000001', '00000000-0000-4000-8000-000000000002']
        );

        // Status filter ACTIVE
        const activeCount = await countRecords('ACTIVE');
        const activePage = await httpRequest(baseUrl, 'GET', '/records?status=ACTIVE&page=0&size=10');
        assert.equal(activePage.status, 200, activePage.rawText);
        assertSchema('RecordPageResponse', activePage.json, '03 status=ACTIVE');
        assert.equal(activePage.json.totalItems, activeCount);
        assert.equal(activePage.json.items.length, activeCount);
        assert.ok(activePage.json.items.every((item) => item.status === 'ACTIVE'));
        assert.deepEqual(
          activePage.json.items.map((x) => x.id),
          dbOrdered.filter((r) => r.status === 'ACTIVE').map((r) => r.id)
        );

        // Empty out-of-range page
        const emptyPage = await httpRequest(baseUrl, 'GET', '/records?page=99&size=20');
        assert.equal(emptyPage.status, 200, emptyPage.rawText);
        assertSchema('RecordPageResponse', emptyPage.json, '03 out-of-range page');
        assert.equal(emptyPage.json.items.length, 0);
        assert.equal(emptyPage.json.totalItems, 6);
        assert.equal(emptyPage.json.totalPages, 1);
      }
    },
    {
      name: 'GET /records rejects out-of-range pagination bounds (page=-1, size=0, size=101) with 422 VALIDATION_ERROR',
      fn: async () => {
        for (const [query, field] of [
          ['page=-1&size=10', 'page'],
          ['page=0&size=0', 'size'],
          ['page=0&size=101', 'size']
        ]) {
          const res = await httpRequest(baseUrl, 'GET', `/records?${query}`);
          assertApiError(res, 'ERR-VALIDATION', '/records', { expectedFields: [field] });
        }
      }
    },
    {
      name: 'GET /records rejects invalid enum or non-integer query params with 400 BAD_REQUEST',
      fn: async () => {
        for (const query of ['status=BOGUS', 'page=abc', 'size=xyz']) {
          const res = await httpRequest(baseUrl, 'GET', `/records?${query}`);
          assertApiError(res, 'ERR-BAD-REQUEST', '/records');
        }
      }
    }
  ]);
}
