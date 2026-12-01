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
  let record = null;

  return runTestCases('04-update-record', [
    {
      name: 'PUT /records/{id} updates record with matching expectedVersion (1 -> 2) and persists to DB',
      fn: async () => {
        const created = await httpRequest(baseUrl, 'POST', '/records', {
          body: { code: uniqueCode('UPD'), title: 'Initial Title', amount: 100.0 }
        });
        assert.equal(created.status, 201);
        record = created.json;

        const updateRes = await httpRequest(baseUrl, 'PUT', `/records/${record.id}`, {
          body: {
            title: 'Updated Title',
            amount: 250.5,
            status: 'ACTIVE',
            expectedVersion: 1
          }
        });
        assert.equal(updateRes.status, 200, updateRes.rawText);
        assertSchema('RecordResponse', updateRes.json, '04 valid update');
        assert.equal(updateRes.json.version, 2);
        assert.equal(updateRes.json.title, 'Updated Title');
        assert.equal(Number(updateRes.json.amount), 250.5);
        assert.equal(updateRes.json.status, 'ACTIVE');
        assert.ok(Date.parse(updateRes.json.updatedAt) >= Date.parse(updateRes.json.createdAt));

        const dbRow = await getRecordById(record.id);
        assertRecordMatchesDb(updateRes.json, dbRow, '04 update db parity');
        record = updateRes.json;
      }
    },
    {
      name: 'PUT /records/{id} rejects stale expectedVersion with 409 OPTIMISTIC_LOCK_CONFLICT / CONCURRENCY without mutating DB',
      fn: async () => {
        assert.ok(record, 'Precondition: record missing');
        const staleRes = await httpRequest(baseUrl, 'PUT', `/records/${record.id}`, {
          body: {
            title: 'Stale Overwrite',
            amount: 999.0,
            status: 'ARCHIVED',
            expectedVersion: 1
          }
        });
        assertApiError(staleRes, 'ERR-OPTIMISTIC-LOCK', `/records/${record.id}`);

        const dbRow = await getRecordById(record.id);
        assert.equal(dbRow?.version, 2);
        assert.equal(dbRow?.title, 'Updated Title');
        assert.equal(dbRow?.status, 'ACTIVE');
      }
    },
    {
      name: 'PUT /records/{id} allows updating an ARCHIVED record in v0.1 when expectedVersion matches',
      fn: async () => {
        assert.ok(record, 'Precondition: record missing');
        const toArchived = await httpRequest(baseUrl, 'PUT', `/records/${record.id}`, {
          body: {
            title: 'Archived Snapshot',
            amount: 300.0,
            status: 'ARCHIVED',
            expectedVersion: 2
          }
        });
        assert.equal(toArchived.status, 200, toArchived.rawText);
        assert.equal(toArchived.json.status, 'ARCHIVED');
        assert.equal(toArchived.json.version, 3);

        const updateArchived = await httpRequest(baseUrl, 'PUT', `/records/${record.id}`, {
          body: {
            title: 'Archived Amended v0.1',
            amount: 315.75,
            status: 'ARCHIVED',
            expectedVersion: 3
          }
        });
        assert.equal(updateArchived.status, 200, `v0.1 must allow updating ARCHIVED record: ${updateArchived.rawText}`);
        assertSchema('RecordResponse', updateArchived.json, '04 archived update');
        assert.equal(updateArchived.json.version, 4);
        assert.equal(updateArchived.json.title, 'Archived Amended v0.1');

        const dbRow = await getRecordById(record.id);
        assertRecordMatchesDb(updateArchived.json, dbRow, '04 archived update db parity');
        record = updateArchived.json;
      }
    },
    {
      name: 'PUT /records/{id} returns 404 for unknown UUID, 422 for invalid body, and 400 for malformed UUID',
      fn: async () => {
        const missingId = crypto.randomUUID();
        const notFound = await httpRequest(baseUrl, 'PUT', `/records/${missingId}`, {
          body: { title: 'Ghost', amount: 10, status: 'DRAFT', expectedVersion: 1 }
        });
        assertApiError(notFound, 'ERR-NOT-FOUND', `/records/${missingId}`);

        const badAmount = await httpRequest(baseUrl, 'PUT', `/records/${record.id}`, {
          body: { title: 'Bad Amount', amount: 0, status: 'DRAFT', expectedVersion: 4 }
        });
        assertApiError(badAmount, 'ERR-VALIDATION', `/records/${record.id}`, { expectedFields: ['amount'] });

        const badVersion = await httpRequest(baseUrl, 'PUT', `/records/${record.id}`, {
          body: { title: 'Bad Version', amount: 10, status: 'DRAFT', expectedVersion: 0 }
        });
        assertApiError(badVersion, 'ERR-VALIDATION', `/records/${record.id}`, { expectedFields: ['expectedVersion'] });

        const badUuid = await httpRequest(baseUrl, 'PUT', '/records/not-a-uuid', {
          body: { title: 'Bad UUID', amount: 10, status: 'DRAFT', expectedVersion: 1 }
        });
        assertApiError(badUuid, 'ERR-BAD-REQUEST', '/records/not-a-uuid');

        const badJson = await httpRequest(baseUrl, 'PUT', `/records/${record.id}`, {
          rawBody: '{"title": "Broken'
        });
        assertApiError(badJson, 'ERR-BAD-REQUEST', `/records/${record.id}`);
      }
    }
  ]);
}
