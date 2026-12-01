import crypto from 'node:crypto';
import {
  clearRecords,
  countRecords,
  execSql,
  queryRows,
  resolveJdbcDriverJar
} from '../suite/db-verifier.mjs';

export { clearRecords, countRecords, execSql, queryRows, resolveJdbcDriverJar };

export async function getRecordById(id, options = {}) {
  const rows = await queryRows(
    'SELECT id, code, title, amount, currency, status, version, created_at, updated_at FROM records WHERE id = ?',
    [`str:${id}`],
    options
  );
  if (rows.length === 0) {
    return null;
  }
  const row = rows[0];
  return {
    id: row.id,
    code: row.code,
    title: row.title,
    amount: Number(row.amount),
    currency: row.currency,
    status: row.status,
    version: Number(row.version),
    createdAt: row.created_at,
    updatedAt: row.updated_at
  };
}

export async function insertSeedRecord(record = {}, options = {}) {
  const now = new Date().toISOString();
  const seeded = {
    id: record.id ?? crypto.randomUUID(),
    code: record.code ?? `SEED-${crypto.randomUUID().slice(0, 8).toUpperCase()}`,
    title: record.title ?? 'Seeded M4 Benchmark Record',
    amount: Number(record.amount ?? 100.0),
    currency: record.currency ?? 'EUR',
    status: record.status ?? 'DRAFT',
    version: Number(record.version ?? 1),
    createdAt: record.createdAt ?? now,
    updatedAt: record.updatedAt ?? record.createdAt ?? now
  };

  await execSql(
    'INSERT INTO records (id, code, title, amount, currency, status, version, created_at, updated_at) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)',
    [
      `str:${seeded.id}`,
      `str:${seeded.code}`,
      `str:${seeded.title}`,
      `num:${seeded.amount}`,
      `str:${seeded.currency}`,
      `str:${seeded.status}`,
      `int:${seeded.version}`,
      `ts:${seeded.createdAt}`,
      `ts:${seeded.updatedAt}`
    ],
    options
  );

  return seeded;
}
