import assert from 'node:assert/strict';
import fs from 'node:fs';
import path from 'node:path';
import { assertSchema } from './openapi-validator.mjs';

export function resolveExportFilePath(exportDir, recordId, ext = 'json') {
  return path.join(exportDir, `record-${recordId}.${ext}`);
}

function findTmpFiles(dir, found = []) {
  if (!fs.existsSync(dir)) {
    return found;
  }
  const entries = fs.readdirSync(dir, { withFileTypes: true });
  for (const entry of entries) {
    const full = path.join(dir, entry.name);
    if (entry.isDirectory()) {
      findTmpFiles(full, found);
    } else if (entry.isFile() && entry.name.toLowerCase().endsWith('.tmp')) {
      found.push(full);
    }
  }
  return found;
}

export function assertZeroTmpFiles(exportDir) {
  const tmpFiles = findTmpFiles(exportDir);
  assert.equal(
    tmpFiles.length,
    0,
    `Expected zero *.tmp files in exportDir '${exportDir}', found: ${tmpFiles.join(', ')}`
  );
}

export function assertIsoTimestampClose(actualIso, expectedIso, fieldLabel) {
  const actualMs = Date.parse(actualIso);
  const expectedMs = Date.parse(expectedIso);
  assert.ok(!Number.isNaN(actualMs), `${fieldLabel}: actual '${actualIso}' is not a valid ISO timestamp`);
  assert.ok(!Number.isNaN(expectedMs), `${fieldLabel}: expected '${expectedIso}' is not a valid ISO timestamp`);
  assert.ok(
    Math.abs(actualMs - expectedMs) <= 1,
    `${fieldLabel} mismatch: actual='${actualIso}' (${actualMs}ms) vs expected='${expectedIso}' (${expectedMs}ms)`
  );
}

export function verifyExportedJsonFile({ exportDir, recordId, expectedDbRow, expectedResponse }) {
  const expectedFileName = `record-${recordId}.json`;
  const filePath = resolveExportFilePath(exportDir, recordId, 'json');

  assert.ok(fs.existsSync(filePath), `Expected exported file to exist at: ${filePath}`);
  const stat = fs.statSync(filePath);
  assert.ok(stat.isFile(), `Expected exported path to be a regular file: ${filePath}`);

  const rawBuf = fs.readFileSync(filePath);
  assert.equal(
    rawBuf.byteLength,
    expectedResponse.bytesWritten,
    `Exported file byte size (${rawBuf.byteLength}) must equal response bytesWritten (${expectedResponse.bytesWritten})`
  );
  assert.equal(
    expectedResponse.fileName,
    expectedFileName,
    `ExportRecordResponse.fileName must equal '${expectedFileName}'`
  );

  const parsed = JSON.parse(rawBuf.toString('utf8'));
  assertSchema('ExportedRecordFile', parsed, `fs-verifier ${expectedFileName}`);

  assert.equal(parsed.id, expectedDbRow.id, 'Exported id must match DB');
  assert.equal(parsed.code, expectedDbRow.code, 'Exported code must match DB');
  assert.equal(parsed.title, expectedDbRow.title, 'Exported title must match DB');
  assert.equal(Number(parsed.amount), Number(expectedDbRow.amount), 'Exported amount must match DB');
  assert.equal(parsed.status, expectedDbRow.status, 'Exported status must match DB');
  assert.equal(Number(parsed.version), Number(expectedDbRow.version), 'Exported version must match DB');
  assertIsoTimestampClose(parsed.createdAt, expectedDbRow.createdAt, 'ExportedRecordFile.createdAt');
  assertIsoTimestampClose(parsed.updatedAt, expectedDbRow.updatedAt, 'ExportedRecordFile.updatedAt');
  assertIsoTimestampClose(parsed.exportedAt, expectedResponse.exportedAt, 'ExportedRecordFile.exportedAt');

  assertZeroTmpFiles(exportDir);

  return {
    filePath,
    bytes: rawBuf.byteLength,
    parsed
  };
}
