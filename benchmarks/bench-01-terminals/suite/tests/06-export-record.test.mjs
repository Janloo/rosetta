import assert from 'node:assert/strict';
import crypto from 'node:crypto';
import fs from 'node:fs';
import { getRecordById } from '../db-verifier.mjs';
import {
  resolveExportFilePath,
  verifyExportedJsonFile
} from '../fs-verifier.mjs';
import { assertSchema } from '../openapi-validator.mjs';
import {
  assertApiError,
  httpRequest,
  runTestCases,
  uniqueCode
} from '../test-helpers.mjs';

export async function runSuite(ctx) {
  const { baseUrl, exportDir } = ctx;
  let record = null;

  return runTestCases('06-export-record', [
    {
      name: 'POST /records/{id}/export succeeds with empty body, {}, and {"format":"JSON"}, producing atomic file matching DB',
      fn: async () => {
        const created = await httpRequest(baseUrl, 'POST', '/records', {
          body: { code: uniqueCode('EXP'), title: 'Exportable Invoice', amount: 88.45 }
        });
        assert.equal(created.status, 201);
        record = created.json;

        // Variant 1: no request body
        const resNoBody = await httpRequest(baseUrl, 'POST', `/records/${record.id}/export`);
        assert.equal(resNoBody.status, 200, resNoBody.rawText);
        assertSchema('ExportRecordResponse', resNoBody.json, '06 export no-body');
        assert.equal(resNoBody.json.recordId, record.id);
        assert.equal(resNoBody.json.format, 'JSON');

        const dbRowV1 = await getRecordById(record.id);
        verifyExportedJsonFile({
          exportDir,
          recordId: record.id,
          expectedDbRow: dbRowV1,
          expectedResponse: resNoBody.json
        });

        // Variant 2: explicit empty JSON {}
        const resEmptyObj = await httpRequest(baseUrl, 'POST', `/records/${record.id}/export`, { body: {} });
        assert.equal(resEmptyObj.status, 200, resEmptyObj.rawText);
        assertSchema('ExportRecordResponse', resEmptyObj.json, '06 export {}');
        verifyExportedJsonFile({
          exportDir,
          recordId: record.id,
          expectedDbRow: dbRowV1,
          expectedResponse: resEmptyObj.json
        });

        // Variant 3: update record then export with explicit {"format":"JSON"}
        const updated = await httpRequest(baseUrl, 'PUT', `/records/${record.id}`, {
          body: {
            title: 'Exportable Invoice v2',
            amount: 120.75,
            status: 'ACTIVE',
            expectedVersion: 1
          }
        });
        assert.equal(updated.status, 200);
        record = updated.json;

        const resExplicit = await httpRequest(baseUrl, 'POST', `/records/${record.id}/export`, {
          body: { format: 'JSON' }
        });
        assert.equal(resExplicit.status, 200, resExplicit.rawText);
        assertSchema('ExportRecordResponse', resExplicit.json, '06 export explicit JSON');

        const dbRowV2 = await getRecordById(record.id);
        verifyExportedJsonFile({
          exportDir,
          recordId: record.id,
          expectedDbRow: dbRowV2,
          expectedResponse: resExplicit.json
        });
      }
    },
    {
      name: 'POST /records/{id}/export rejects {"format":"XML"} with 422 VALIDATION_ERROR',
      fn: async () => {
        assert.ok(record, 'Precondition: record missing');
        const res = await httpRequest(baseUrl, 'POST', `/records/${record.id}/export`, {
          body: { format: 'XML' }
        });
        assertApiError(res, 'ERR-VALIDATION', `/records/${record.id}/export`, { expectedFields: ['format'] });
      }
    },
    {
      name: 'POST /records/{id}/export returns 404 for unknown UUID without creating any file, and 400 for malformed UUID',
      fn: async () => {
        const missingId = crypto.randomUUID();
        const notFound = await httpRequest(baseUrl, 'POST', `/records/${missingId}/export`, {
          body: { format: 'JSON' }
        });
        assertApiError(notFound, 'ERR-NOT-FOUND', `/records/${missingId}/export`);
        assert.equal(
          fs.existsSync(resolveExportFilePath(exportDir, missingId, 'json')),
          false,
          'Must not write export file for non-existent record'
        );

        const badUuid = await httpRequest(baseUrl, 'POST', '/records/bad-uuid/export', {
          body: { format: 'JSON' }
        });
        assertApiError(badUuid, 'ERR-BAD-REQUEST', '/records/bad-uuid/export');

        const badJson = await httpRequest(baseUrl, 'POST', `/records/${record.id}/export`, {
          rawBody: '{"format":'
        });
        assertApiError(badJson, 'ERR-BAD-REQUEST', `/records/${record.id}/export`);
      }
    }
  ]);
}
