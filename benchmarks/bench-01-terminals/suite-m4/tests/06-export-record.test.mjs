import assert from 'node:assert/strict';
import crypto from 'node:crypto';
import fs from 'node:fs';
import { getRecordById } from '../db-verifier-m4.mjs';
import {
  resolveExportFilePath,
  verifyExportedCsvFile,
  verifyExportedJsonFile
} from '../fs-verifier-m4.mjs';
import { assertSchema } from '../openapi-validator-m4.mjs';
import {
  assertApiError,
  httpRequest,
  runTestCases,
  uniqueCode
} from '../test-helpers-m4.mjs';

export async function runSuite(ctx) {
  const { baseUrl, exportDir } = ctx;
  let record = null;

  return runTestCases('06-export-record-m4', [
    {
      name: 'MNT-1 & MNT-3: POST /records/{id}/export JSON (empty body, {}, {"format":"JSON"}) writes record-<id>.json with currency & exact checksumSha256',
      fn: async () => {
        const created = await httpRequest(baseUrl, 'POST', '/records', {
          body: { code: uniqueCode('EXP'), title: 'Exportable Invoice', amount: 88.45, currency: 'EUR' }
        });
        assert.equal(created.status, 201, created.rawText);
        record = created.json;

        // Variant 1: no request body (EUR)
        const resNoBody = await httpRequest(baseUrl, 'POST', `/records/${record.id}/export`);
        assert.equal(resNoBody.status, 200, resNoBody.rawText);
        assertSchema('ExportRecordResponse', resNoBody.json, '06 export no-body');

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

        // Variant 3: update record currency to USD, then export explicit {"format":"JSON"}
        const updatedUsd = await httpRequest(baseUrl, 'PUT', `/records/${record.id}`, {
          body: {
            title: 'Exportable Invoice USD',
            amount: 120.75,
            currency: 'USD',
            status: 'ACTIVE',
            expectedVersion: 1
          }
        });
        assert.equal(updatedUsd.status, 200, updatedUsd.rawText);
        record = updatedUsd.json;

        const resExplicit = await httpRequest(baseUrl, 'POST', `/records/${record.id}/export`, {
          body: { format: 'JSON' }
        });
        assert.equal(resExplicit.status, 200, resExplicit.rawText);
        assertSchema('ExportRecordResponse', resExplicit.json, '06 export explicit JSON USD');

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
      name: 'MNT-1 & MNT-3: POST /records/{id}/export with {"format":"CSV"} produces exact 2-line RFC-4180 CSV with escaped title, GBP currency, DB parity, and exact SHA-256 digest',
      fn: async () => {
        assert.ok(record, 'Precondition: record missing');
        const rfcTitle = 'Invoice "Alpha", Q4';
        const updatedGbp = await httpRequest(baseUrl, 'PUT', `/records/${record.id}`, {
          body: {
            title: rfcTitle,
            amount: 245.5,
            currency: 'GBP',
            status: 'ACTIVE',
            expectedVersion: record.version
          }
        });
        assert.equal(updatedGbp.status, 200, updatedGbp.rawText);
        record = updatedGbp.json;

        const dbRow = await getRecordById(record.id);
        assert.equal(dbRow?.title, rfcTitle);
        assert.equal(dbRow?.currency, 'GBP');

        // Export CSV and verify RFC-4180 escaping, 2 non-empty lines, DB parity, checksumSha256, zero .tmp
        const csvRes = await httpRequest(baseUrl, 'POST', `/records/${record.id}/export`, {
          body: { format: 'CSV' }
        });
        assert.equal(csvRes.status, 200, csvRes.rawText);
        const csvVerified = verifyExportedCsvFile({
          exportDir,
          recordId: record.id,
          expectedDbRow: dbRow,
          expectedResponse: csvRes.json
        });

        // Also export JSON for GBP so all 3 currencies (EUR, USD, GBP) round-trip through JSON export too
        const jsonGbpRes = await httpRequest(baseUrl, 'POST', `/records/${record.id}/export`, {
          body: { format: 'JSON' }
        });
        assert.equal(jsonGbpRes.status, 200, jsonGbpRes.rawText);
        verifyExportedJsonFile({
          exportDir,
          recordId: record.id,
          expectedDbRow: dbRow,
          expectedResponse: jsonGbpRes.json
        });

        return {
          csvFileName: csvRes.json.fileName,
          csvBytes: csvVerified.bytes,
          csvChecksumSha256: csvVerified.checksumSha256
        };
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
      name: 'POST /records/{id}/export returns 404 for unknown UUID without creating JSON/CSV files, and 400 for malformed UUID/JSON',
      fn: async () => {
        const missingId = crypto.randomUUID();
        const notFoundJson = await httpRequest(baseUrl, 'POST', `/records/${missingId}/export`, {
          body: { format: 'JSON' }
        });
        assertApiError(notFoundJson, 'ERR-NOT-FOUND', `/records/${missingId}/export`);
        assert.equal(
          fs.existsSync(resolveExportFilePath(exportDir, missingId, 'json')),
          false,
          'Must not write JSON export file for non-existent record'
        );

        const notFoundCsv = await httpRequest(baseUrl, 'POST', `/records/${missingId}/export`, {
          body: { format: 'CSV' }
        });
        assertApiError(notFoundCsv, 'ERR-NOT-FOUND', `/records/${missingId}/export`);
        assert.equal(
          fs.existsSync(resolveExportFilePath(exportDir, missingId, 'csv')),
          false,
          'Must not write CSV export file for non-existent record'
        );

        const badUuid = await httpRequest(baseUrl, 'POST', '/records/bad-uuid/export', {
          body: { format: 'CSV' }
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
