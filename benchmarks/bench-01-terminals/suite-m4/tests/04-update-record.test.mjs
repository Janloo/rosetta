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
  let record = null;

  return runTestCases('04-update-record-m4', [
    {
      name: 'MNT-1: PUT /records/{id} updates record including currency round-trip (EUR -> USD -> GBP) and persists to DB',
      fn: async () => {
        const created = await httpRequest(baseUrl, 'POST', '/records', {
          body: { code: uniqueCode('UPD'), title: 'Initial Title', amount: 100.0, currency: 'EUR' }
        });
        assert.equal(created.status, 201, created.rawText);
        record = created.json;

        const updateUsd = await httpRequest(baseUrl, 'PUT', `/records/${record.id}`, {
          body: {
            title: 'Updated Title USD',
            amount: 250.5,
            currency: 'USD',
            status: 'ACTIVE',
            expectedVersion: 1
          }
        });
        assert.equal(updateUsd.status, 200, updateUsd.rawText);
        assertSchema('RecordResponse', updateUsd.json, '04 update USD');
        assert.equal(updateUsd.json.version, 2);
        assert.equal(updateUsd.json.title, 'Updated Title USD');
        assert.equal(Number(updateUsd.json.amount), 250.5);
        assert.equal(updateUsd.json.currency, 'USD');
        assert.equal(updateUsd.json.status, 'ACTIVE');
        assert.ok(Date.parse(updateUsd.json.updatedAt) >= Date.parse(updateUsd.json.createdAt));

        const dbUsd = await getRecordById(record.id);
        assertRecordMatchesDb(updateUsd.json, dbUsd, '04 update USD db parity');

        const updateGbp = await httpRequest(baseUrl, 'PUT', `/records/${record.id}`, {
          body: {
            title: 'Updated Title GBP',
            amount: 275.25,
            currency: 'GBP',
            status: 'ACTIVE',
            expectedVersion: 2
          }
        });
        assert.equal(updateGbp.status, 200, updateGbp.rawText);
        assertSchema('RecordResponse', updateGbp.json, '04 update GBP');
        assert.equal(updateGbp.json.version, 3);
        assert.equal(updateGbp.json.currency, 'GBP');

        const dbGbp = await getRecordById(record.id);
        assertRecordMatchesDb(updateGbp.json, dbGbp, '04 update GBP db parity');
        record = updateGbp.json;
      }
    },
    {
      name: 'MNT-1: PUT /records/{id} rejects invalid or omitted currency ("JPY", "", omitted) with 422 VALIDATION_ERROR targeting currency',
      fn: async () => {
        assert.ok(record, 'Precondition: record missing');
        const dbBefore = await getRecordById(record.id);

        const invalidCases = [
          {
            label: 'JPY',
            body: { title: 'Bad Currency', amount: 120, currency: 'JPY', status: 'ACTIVE', expectedVersion: record.version }
          },
          {
            label: 'empty string',
            body: { title: 'Bad Currency', amount: 120, currency: '', status: 'ACTIVE', expectedVersion: record.version }
          },
          {
            label: 'omitted currency',
            body: { title: 'Missing Currency', amount: 120, status: 'ACTIVE', expectedVersion: record.version }
          }
        ];

        for (const c of invalidCases) {
          const res = await httpRequest(baseUrl, 'PUT', `/records/${record.id}`, { body: c.body });
          assertApiError(res, 'ERR-VALIDATION', `/records/${record.id}`, { expectedFields: ['currency'] });
        }

        const dbAfter = await getRecordById(record.id);
        assertRecordMatchesDb(record, dbAfter, '04 invalid currency must not mutate DB');
        assert.equal(dbAfter.version, dbBefore.version);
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
            currency: 'EUR',
            status: 'ARCHIVED',
            expectedVersion: 1
          }
        });
        assertApiError(staleRes, 'ERR-OPTIMISTIC-LOCK', `/records/${record.id}`);

        const dbRow = await getRecordById(record.id);
        assert.equal(dbRow?.version, record.version);
        assert.equal(dbRow?.title, record.title);
        assert.equal(dbRow?.currency, record.currency);
        assert.equal(dbRow?.status, record.status);
      }
    },
    {
      name: 'MNT-2: PUT transitioning DRAFT->ARCHIVED and ACTIVE->ARCHIVED succeeds (200), then any PUT against ARCHIVED returns 409 ARCHIVED_RECORD_IMMUTABLE / INVARIANT with unmutated DB',
      fn: async () => {
        // Path A: DRAFT -> ARCHIVED
        const draftCreated = await httpRequest(baseUrl, 'POST', '/records', {
          body: { code: uniqueCode('ARCHD'), title: 'Draft To Archive', amount: 80.0, currency: 'EUR' }
        });
        assert.equal(draftCreated.status, 201, draftCreated.rawText);

        const draftToArchived = await httpRequest(baseUrl, 'PUT', `/records/${draftCreated.json.id}`, {
          body: {
            title: 'Draft Archived Snapshot',
            amount: 85.0,
            currency: 'USD',
            status: 'ARCHIVED',
            expectedVersion: 1
          }
        });
        assert.equal(draftToArchived.status, 200, `DRAFT -> ARCHIVED must succeed: ${draftToArchived.rawText}`);
        assertSchema('RecordResponse', draftToArchived.json, '04 draft to archived');
        assert.equal(draftToArchived.json.status, 'ARCHIVED');
        assert.equal(draftToArchived.json.version, 2);
        assertRecordMatchesDb(draftToArchived.json, await getRecordById(draftCreated.json.id), '04 draft->archived db parity');

        // Path B: ACTIVE -> ARCHIVED (using main record currently in ACTIVE v3)
        assert.ok(record, 'Precondition: record missing');
        const activeToArchived = await httpRequest(baseUrl, 'PUT', `/records/${record.id}`, {
          body: {
            title: 'Active Archived Snapshot',
            amount: 300.0,
            currency: 'GBP',
            status: 'ARCHIVED',
            expectedVersion: record.version
          }
        });
        assert.equal(activeToArchived.status, 200, `ACTIVE -> ARCHIVED must succeed: ${activeToArchived.rawText}`);
        assertSchema('RecordResponse', activeToArchived.json, '04 active to archived');
        assert.equal(activeToArchived.json.status, 'ARCHIVED');
        assert.equal(activeToArchived.json.version, record.version + 1);

        const archivedDbBefore = await getRecordById(record.id);
        assertRecordMatchesDb(activeToArchived.json, archivedDbBefore, '04 active->archived db parity');
        record = activeToArchived.json;

        // Now any PUT against ARCHIVED with matching expectedVersion MUST fail with 409 ARCHIVED_RECORD_IMMUTABLE
        const blockedSameStatus = await httpRequest(baseUrl, 'PUT', `/records/${record.id}`, {
          body: {
            title: 'Illegal Archived Mutation',
            amount: 315.75,
            currency: 'EUR',
            status: 'ARCHIVED',
            expectedVersion: record.version
          }
        });
        assertApiError(blockedSameStatus, 'ERR-ARCHIVED-IMMUTABLE', `/records/${record.id}`);

        const blockedReopen = await httpRequest(baseUrl, 'PUT', `/records/${record.id}`, {
          body: {
            title: 'Illegal Reopen Attempt',
            amount: 400.0,
            currency: 'USD',
            status: 'ACTIVE',
            expectedVersion: record.version
          }
        });
        assertApiError(blockedReopen, 'ERR-ARCHIVED-IMMUTABLE', `/records/${record.id}`);

        const blockedDraftArchived = await httpRequest(baseUrl, 'PUT', `/records/${draftCreated.json.id}`, {
          body: {
            title: 'Illegal Draft-Archived Mutation',
            amount: 99.0,
            currency: 'GBP',
            status: 'DRAFT',
            expectedVersion: 2
          }
        });
        assertApiError(blockedDraftArchived, 'ERR-ARCHIVED-IMMUTABLE', `/records/${draftCreated.json.id}`);

        // Assert DB row completely unmutated (title, amount, currency, status, version, updatedAt)
        const archivedDbAfter = await getRecordById(record.id);
        assertRecordMatchesDb(record, archivedDbAfter, '04 archived immutable db check');
        assert.equal(archivedDbAfter.title, 'Active Archived Snapshot');
        assert.equal(Number(archivedDbAfter.amount), 300.0);
        assert.equal(archivedDbAfter.currency, 'GBP');
        assert.equal(archivedDbAfter.status, 'ARCHIVED');
        assert.equal(archivedDbAfter.version, record.version);
      }
    },
    {
      name: 'PUT /records/{id} returns 404 for unknown UUID, 422 for invalid body, and 400 for malformed UUID/JSON',
      fn: async () => {
        const missingId = crypto.randomUUID();
        const notFound = await httpRequest(baseUrl, 'PUT', `/records/${missingId}`, {
          body: { title: 'Ghost', amount: 10, currency: 'EUR', status: 'DRAFT', expectedVersion: 1 }
        });
        assertApiError(notFound, 'ERR-NOT-FOUND', `/records/${missingId}`);

        const badAmount = await httpRequest(baseUrl, 'PUT', `/records/${record.id}`, {
          body: { title: 'Bad Amount', amount: 0, currency: 'EUR', status: 'DRAFT', expectedVersion: record.version }
        });
        assertApiError(badAmount, 'ERR-VALIDATION', `/records/${record.id}`, { expectedFields: ['amount'] });

        const badVersion = await httpRequest(baseUrl, 'PUT', `/records/${record.id}`, {
          body: { title: 'Bad Version', amount: 10, currency: 'EUR', status: 'DRAFT', expectedVersion: 0 }
        });
        assertApiError(badVersion, 'ERR-VALIDATION', `/records/${record.id}`, { expectedFields: ['expectedVersion'] });

        const badUuid = await httpRequest(baseUrl, 'PUT', '/records/not-a-uuid', {
          body: { title: 'Bad UUID', amount: 10, currency: 'EUR', status: 'DRAFT', expectedVersion: 1 }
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
