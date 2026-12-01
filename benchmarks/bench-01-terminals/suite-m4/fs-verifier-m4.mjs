import assert from 'node:assert/strict';
import crypto from 'node:crypto';
import fs from 'node:fs';
import {
  assertIsoTimestampClose,
  assertZeroTmpFiles,
  resolveExportFilePath
} from '../suite/fs-verifier.mjs';
import { assertSchema } from './openapi-validator-m4.mjs';

export { assertIsoTimestampClose, assertZeroTmpFiles, resolveExportFilePath };

export const EXPECTED_CSV_HEADER = 'id,code,title,amount,currency,status,version,createdAt,updatedAt,exportedAt';
export const EXPECTED_CSV_COLUMNS = Object.freeze(EXPECTED_CSV_HEADER.split(','));

export function computeSha256Hex(buffer) {
  return crypto.createHash('sha256').update(buffer).digest('hex');
}

function assertDiskExportEnvelope(exportDir, recordId, expectedFormat, expectedExt, expectedResponse) {
  assertSchema('ExportRecordResponse', expectedResponse, `fs-verifier-m4 ${expectedFormat}`);
  assert.equal(expectedResponse.recordId, recordId, 'ExportRecordResponse.recordId mismatch');
  assert.equal(expectedResponse.format, expectedFormat, `ExportRecordResponse.format must equal '${expectedFormat}'`);

  const expectedFileName = `record-${recordId}.${expectedExt}`;
  assert.equal(
    expectedResponse.fileName,
    expectedFileName,
    `ExportRecordResponse.fileName must equal '${expectedFileName}'`
  );

  const filePath = resolveExportFilePath(exportDir, recordId, expectedExt);
  assert.ok(fs.existsSync(filePath), `Expected exported file to exist at: ${filePath}`);
  const stat = fs.statSync(filePath);
  assert.ok(stat.isFile(), `Expected exported path to be a regular file: ${filePath}`);

  const rawBuf = fs.readFileSync(filePath);
  assert.equal(
    rawBuf.byteLength,
    expectedResponse.bytesWritten,
    `Exported file byte size (${rawBuf.byteLength}) must equal response bytesWritten (${expectedResponse.bytesWritten})`
  );

  assert.match(
    expectedResponse.checksumSha256,
    /^[0-9a-f]{64}$/,
    `checksumSha256 must be lowercase 64-char hex, got '${expectedResponse.checksumSha256}'`
  );
  const actualSha256 = computeSha256Hex(rawBuf);
  assert.equal(
    expectedResponse.checksumSha256,
    actualSha256,
    `checksumSha256 mismatch: response='${expectedResponse.checksumSha256}' vs disk='${actualSha256}'`
  );

  return { filePath, rawBuf, actualSha256 };
}

export function verifyExportedJsonFile({ exportDir, recordId, expectedDbRow, expectedResponse }) {
  const { filePath, rawBuf, actualSha256 } = assertDiskExportEnvelope(
    exportDir,
    recordId,
    'JSON',
    'json',
    expectedResponse
  );

  const parsed = JSON.parse(rawBuf.toString('utf8'));
  assertSchema('ExportedRecordFile', parsed, `fs-verifier-m4 ${expectedResponse.fileName}`);

  assert.equal(parsed.id, expectedDbRow.id, 'Exported id must match DB');
  assert.equal(parsed.code, expectedDbRow.code, 'Exported code must match DB');
  assert.equal(parsed.title, expectedDbRow.title, 'Exported title must match DB');
  assert.equal(Number(parsed.amount), Number(expectedDbRow.amount), 'Exported amount must match DB');
  assert.equal(parsed.currency, expectedDbRow.currency, 'Exported currency must match DB');
  assert.equal(parsed.status, expectedDbRow.status, 'Exported status must match DB');
  assert.equal(Number(parsed.version), Number(expectedDbRow.version), 'Exported version must match DB');
  assertIsoTimestampClose(parsed.createdAt, expectedDbRow.createdAt, 'ExportedRecordFile.createdAt');
  assertIsoTimestampClose(parsed.updatedAt, expectedDbRow.updatedAt, 'ExportedRecordFile.updatedAt');
  assertIsoTimestampClose(parsed.exportedAt, expectedResponse.exportedAt, 'ExportedRecordFile.exportedAt');

  assertZeroTmpFiles(exportDir);

  return {
    filePath,
    bytes: rawBuf.byteLength,
    checksumSha256: actualSha256,
    parsed
  };
}

/**
 * Strict RFC-4180 CSV parser handling quoted fields, embedded commas/newlines, and "" quote escapes.
 */
export function parseRfc4180Csv(rawText) {
  if (rawText.startsWith('\uFEFF')) {
    throw new Error('Unexpected UTF-8 BOM at start of CSV export');
  }

  const rows = [];
  let currentRow = [];
  let field = '';
  let inQuotes = false;
  let justClosedQuote = false;

  for (let i = 0; i < rawText.length; i += 1) {
    const ch = rawText[i];
    if (inQuotes) {
      if (ch === '"') {
        if (rawText[i + 1] === '"') {
          field += '"';
          i += 1;
        } else {
          inQuotes = false;
          justClosedQuote = true;
        }
      } else {
        field += ch;
      }
      continue;
    }

    if (justClosedQuote) {
      if (ch === ',') {
        currentRow.push(field);
        field = '';
        justClosedQuote = false;
        continue;
      }
      if (ch === '\r' || ch === '\n') {
        if (ch === '\r' && rawText[i + 1] === '\n') {
          i += 1;
        }
        currentRow.push(field);
        rows.push(currentRow);
        currentRow = [];
        field = '';
        justClosedQuote = false;
        continue;
      }
      throw new Error(`Invalid character ${JSON.stringify(ch)} after closing CSV quote at index ${i}`);
    }

    if (ch === '"') {
      if (field.length > 0) {
        throw new Error(`Unexpected quote inside unquoted CSV field at index ${i}`);
      }
      inQuotes = true;
    } else if (ch === ',') {
      currentRow.push(field);
      field = '';
    } else if (ch === '\r' || ch === '\n') {
      if (ch === '\r' && rawText[i + 1] === '\n') {
        i += 1;
      }
      currentRow.push(field);
      rows.push(currentRow);
      currentRow = [];
      field = '';
    } else {
      field += ch;
    }
  }

  if (inQuotes) {
    throw new Error('Unterminated quoted field in CSV export');
  }
  if (field.length > 0 || currentRow.length > 0 || justClosedQuote) {
    currentRow.push(field);
    rows.push(currentRow);
  }

  return rows;
}

export function verifyExportedCsvFile({ exportDir, recordId, expectedDbRow, expectedResponse }) {
  const { filePath, rawBuf, actualSha256 } = assertDiskExportEnvelope(
    exportDir,
    recordId,
    'CSV',
    'csv',
    expectedResponse
  );

  const rawText = rawBuf.toString('utf8');
  const nonEmptyLines = rawText.split(/\r?\n/).filter((line) => line.length > 0);
  assert.equal(
    nonEmptyLines.length,
    2,
    `Expected exactly 2 non-empty CSV lines (header + 1 row), got ${nonEmptyLines.length}. Content:\n${rawText}`
  );
  assert.equal(
    nonEmptyLines[0],
    EXPECTED_CSV_HEADER,
    `CSV header mismatch: got '${nonEmptyLines[0]}'`
  );

  const parsedRows = parseRfc4180Csv(rawText);
  assert.equal(parsedRows.length, 2, `Expected 2 RFC-4180 parsed rows, got ${parsedRows.length}`);
  assert.deepEqual(parsedRows[0], EXPECTED_CSV_COLUMNS, 'Parsed CSV header columns mismatch');
  assert.equal(
    parsedRows[1].length,
    EXPECTED_CSV_COLUMNS.length,
    `Expected ${EXPECTED_CSV_COLUMNS.length} CSV data columns, got ${parsedRows[1].length}`
  );

  if (expectedDbRow.title.includes(',') || expectedDbRow.title.includes('"')) {
    const expectedEscapedTitle = `"${expectedDbRow.title.replaceAll('"', '""')}"`;
    assert.ok(
      nonEmptyLines[1].includes(expectedEscapedTitle),
      `Expected RFC-4180 escaped title ${expectedEscapedTitle} in CSV row, got: ${nonEmptyLines[1]}`
    );
  }

  const row = Object.fromEntries(EXPECTED_CSV_COLUMNS.map((col, idx) => [col, parsedRows[1][idx]]));

  assert.equal(row.id, expectedDbRow.id, 'CSV id must match DB');
  assert.equal(row.code, expectedDbRow.code, 'CSV code must match DB');
  assert.equal(row.title, expectedDbRow.title, 'CSV title must match DB');
  assert.match(row.amount, /^-?\d+(?:\.\d+)?$/, `CSV amount is not numeric: '${row.amount}'`);
  assert.equal(Number(row.amount), Number(expectedDbRow.amount), 'CSV amount must match DB');
  assert.equal(row.currency, expectedDbRow.currency, 'CSV currency must match DB');
  assert.equal(row.status, expectedDbRow.status, 'CSV status must match DB');
  assert.match(row.version, /^\d+$/, `CSV version is not integer: '${row.version}'`);
  assert.equal(Number(row.version), Number(expectedDbRow.version), 'CSV version must match DB');
  assertIsoTimestampClose(row.createdAt, expectedDbRow.createdAt, 'ExportedCsv.createdAt');
  assertIsoTimestampClose(row.updatedAt, expectedDbRow.updatedAt, 'ExportedCsv.updatedAt');
  assertIsoTimestampClose(row.exportedAt, expectedResponse.exportedAt, 'ExportedCsv.exportedAt');

  assertZeroTmpFiles(exportDir);

  return {
    filePath,
    bytes: rawBuf.byteLength,
    checksumSha256: actualSha256,
    row
  };
}
