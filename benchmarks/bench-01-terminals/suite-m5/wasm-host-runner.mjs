import crypto from 'node:crypto';
import fs from 'node:fs';
import http from 'node:http';
import path from 'node:path';
import { DatabaseSync } from 'node:sqlite';
import { pathToFileURL } from 'node:url';

/**
 * Capability-Confined Host Runtime for Rosetta Target #2 (wasm:wit / js:esm).
 * Instantiates a V8-validated .wasm binary + generated adapter.mjs, verifies Merkle dag-index.json
 * parity, confines SQLite DB / atomic FS / HMAC-JWT Auth strictly to declared capabilities,
 * and enforces GDPR zero-leak sanitization on all HTTP responses.
 */

const UUID_RE = /^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$/i;
const FORBIDDEN_PUBLIC_LEAK_RE = new RegExp(
  '(\\bat\\s+[A-Za-z0-9_$.<>]+\\s*\\(|Exception\\b|[A-Za-z]+Error\\b|SQLITE_[A-Z_]+|SQLState|jdbc:|'
  + '\\bSELECT\\s+|\\bINSERT\\s+INTO\\b|\\bUPDATE\\s+[a-z0-9_]+\\s+SET\\b|\\bDELETE\\s+FROM\\b|'
  + '\\bALTER\\s+TABLE\\b|\\bCREATE\\s+TABLE\\b|\\b(?:ck|uq|pk|fk)_[a-z0-9_]+\\b|'
  + '[A-Za-z]:\\\\|/(?:tmp|var|etc|home|srv|usr|opt|root)/|\\.rosetta-|'
  + 'eyJ[A-Za-z0-9_-]{6,}\\.[A-Za-z0-9_-]{6,}|pbkdf2\\$|pure-sha256\\$|\\$argon2|'
  + '"causal_slice"|"replay_capsule"|"stage":)',
  'i'
);

function camelToSnake(ident) {
  return String(ident).replace(/[A-Z]/g, (m, off) => (off > 0 ? `_${m.toLowerCase()}` : m.toLowerCase()));
}

function readU32Leb(buf, offset) {
  let result = 0;
  let shift = 0;
  let pos = offset;
  while (pos < buf.length) {
    const b = buf[pos++];
    result |= (b & 0x7f) << shift;
    if ((b & 0x80) === 0) break;
    shift += 7;
  }
  return [result >>> 0, pos];
}

function extractCustomSectionUtf8(wasmBuf, targetName) {
  let pos = 8;
  while (pos < wasmBuf.length) {
    const secId = wasmBuf[pos++];
    const [secLen, nextPos] = readU32Leb(wasmBuf, pos);
    pos = nextPos;
    const secEnd = pos + secLen;
    if (secEnd > wasmBuf.length) return null;
    if (secId === 0) {
      const [nameLen, nameStart] = readU32Leb(wasmBuf, pos);
      if (nameStart + nameLen <= secEnd) {
        const name = Buffer.from(wasmBuf.subarray(nameStart, nameStart + nameLen)).toString('utf8');
        if (name === targetName) {
          return Buffer.from(wasmBuf.subarray(nameStart + nameLen, secEnd)).toString('utf8');
        }
      }
    }
    pos = secEnd;
  }
  return null;
}

function defaultMessageForStatus(status) {
  switch (status) {
    case 400: return 'Malformed or invalid request';
    case 401: return 'Authentication required';
    case 403: return 'Access forbidden';
    case 404: return 'Resource not found';
    case 409: return 'Resource state conflict';
    case 422: return 'Request validation failed';
    case 502: return 'Upstream service error';
    case 503: return 'Service capability temporarily unavailable';
    default: return 'Internal server error';
  }
}

function sanitizePublicMessage(status, msg) {
  if (status >= 500) return defaultMessageForStatus(status);
  if (!msg || !String(msg).trim()) return defaultMessageForStatus(status);
  if (FORBIDDEN_PUBLIC_LEAK_RE.test(String(msg))) return defaultMessageForStatus(status);
  return String(msg);
}

function resolveType(spec, schemaRegistry) {
  if (!spec) return { kind: 'ANY' };
  if (spec.kind === 'REF') return schemaRegistry[spec.name] || { kind: 'ANY' };
  return spec;
}

function validateScalar(val, typeSpec, fieldPath, violations, fromQueryOrPath) {
  const ref = typeSpec.ref || {};
  switch (typeSpec.kind) {
    case 'UUID': {
      const s = String(val);
      if (typeof val !== 'string' || !UUID_RE.test(s)) {
        if (fromQueryOrPath) return { typeErr: 'Invalid UUID parameter' };
        violations.push({ field: fieldPath, message: 'Invalid UUID format' });
        return { value: null };
      }
      return { value: s.toLowerCase() };
    }
    case 'INT': {
      let n;
      if (fromQueryOrPath) {
        if (!/^-?\d+$/.test(String(val))) return { typeErr: 'Invalid integer parameter' };
        n = Number.parseInt(String(val), 10);
      } else {
        if (typeof val !== 'number' || !Number.isInteger(val)) {
          violations.push({ field: fieldPath, message: 'Expected exact 32-bit integer' });
          return { value: null };
        }
        n = val;
      }
      let ok = true;
      if (ref.minInt !== undefined && n < ref.minInt) { violations.push({ field: fieldPath, message: `Must be >= ${ref.minInt}` }); ok = false; }
      if (ref.maxInt !== undefined && n > ref.maxInt) { violations.push({ field: fieldPath, message: `Must be <= ${ref.maxInt}` }); ok = false; }
      return { value: ok ? n : null };
    }
    case 'DEC': {
      const n = fromQueryOrPath ? Number(val) : (typeof val === 'number' ? val : Number.NaN);
      if (!Number.isFinite(n)) {
        if (fromQueryOrPath) return { typeErr: 'Invalid decimal parameter' };
        violations.push({ field: fieldPath, message: 'Expected decimal number' });
        return { value: null };
      }
      let ok = true;
      if (ref.minDec !== undefined && n < Number(ref.minDec)) { violations.push({ field: fieldPath, message: `Must be >= ${ref.minDec}` }); ok = false; }
      if (ref.exMinDec !== undefined && n <= Number(ref.exMinDec)) { violations.push({ field: fieldPath, message: `Must be > ${ref.exMinDec}` }); ok = false; }
      if (ref.maxDec !== undefined && n > Number(ref.maxDec)) { violations.push({ field: fieldPath, message: `Must be <= ${ref.maxDec}` }); ok = false; }
      if (ref.exMaxDec !== undefined && n >= Number(ref.exMaxDec)) { violations.push({ field: fieldPath, message: `Must be < ${ref.exMaxDec}` }); ok = false; }
      return { value: ok ? n : null };
    }
    case 'BOOL': {
      if (fromQueryOrPath) {
        const low = String(val).toLowerCase();
        if (low !== 'true' && low !== 'false') return { typeErr: 'Invalid boolean parameter' };
        return { value: low === 'true' };
      }
      if (typeof val !== 'boolean') {
        violations.push({ field: fieldPath, message: 'Expected boolean value' });
        return { value: null };
      }
      return { value: val };
    }
    case 'ENUM': {
      if (typeof val !== 'string') {
        violations.push({ field: fieldPath, message: 'Expected enum string value' });
        return { value: null };
      }
      if (!(typeSpec.variants || []).includes(val)) {
        if (fromQueryOrPath) return { typeErr: 'Unrecognized enum parameter value' };
        violations.push({ field: fieldPath, message: 'Unsupported enum value' });
        return { value: null };
      }
      return { value: val };
    }
    case 'STR':
    case 'TIME': {
      if (typeof val !== 'string') {
        violations.push({ field: fieldPath, message: 'Expected string value' });
        return { value: null };
      }
      let ok = true;
      if (ref.minLen !== undefined && val.length < ref.minLen) { violations.push({ field: fieldPath, message: `Length must be >= ${ref.minLen}` }); ok = false; }
      if (ref.maxLen !== undefined && val.length > ref.maxLen) { violations.push({ field: fieldPath, message: `Length must be <= ${ref.maxLen}` }); ok = false; }
      if (ref.regex !== undefined) {
        const rx = new RegExp(ref.regex, 's');
        if (!rx.test(val)) { violations.push({ field: fieldPath, message: 'Value does not match required format' }); ok = false; }
      }
      return { value: ok ? val : null };
    }
    default:
      return { value: val };
  }
}

function validateJsonField(rawVal, fieldType, fieldPath, schemaRegistry, violations, optSome, OPT_NONE) {
  const resolved = resolveType(fieldType, schemaRegistry);
  if (resolved.kind === 'OPT') {
    if (rawVal === null || rawVal === undefined) return OPT_NONE;
    const before = violations.length;
    const inner = validateJsonField(rawVal, resolved.elem, fieldPath, schemaRegistry, violations, optSome, OPT_NONE);
    return violations.length === before && inner !== null ? optSome(inner) : null;
  }
  if (resolved.kind === 'LIST') {
    if (!Array.isArray(rawVal)) {
      violations.push({ field: fieldPath, message: 'Expected array' });
      return null;
    }
    const items = [];
    for (let i = 0; i < rawVal.length; i++) {
      const elem = rawVal[i];
      if (elem === null || elem === undefined) {
        violations.push({ field: `${fieldPath}[${i}]`, message: 'Array element must not be null' });
      } else {
        const v = validateJsonField(elem, resolved.elem, `${fieldPath}[${i}]`, schemaRegistry, violations, optSome, OPT_NONE);
        if (v !== null) items.push(v);
      }
    }
    return items;
  }
  if (resolved.kind === 'RECORD') {
    if (!rawVal || typeof rawVal !== 'object' || Array.isArray(rawVal)) {
      violations.push({ field: fieldPath, message: 'Expected nested object' });
      return null;
    }
    return validateRecordObject(rawVal, resolved, fieldPath, schemaRegistry, violations, optSome, OPT_NONE);
  }
  const sc = validateScalar(rawVal, resolved, fieldPath, violations, false);
  return sc.value;
}

function validateRecordObject(obj, recSchema, prefix, schemaRegistry, violations, optSome, OPT_NONE) {
  const fields = recSchema.fields || [];
  const allowedNames = new Set(fields.map((f) => f.name));
  for (const key of Object.keys(obj)) {
    if (!allowedNames.has(key)) {
      violations.push({ field: prefix ? `${prefix}.${key}` : key, message: 'Unknown field' });
    }
  }
  const out = {};
  for (const f of fields) {
    const fPath = prefix ? `${prefix}.${f.name}` : f.name;
    const fType = resolveType(f.type, schemaRegistry);
    const hasKey = Object.prototype.hasOwnProperty.call(obj, f.name);
    const rawVal = obj[f.name];

    if (!hasKey) {
      if (f.default !== undefined) out[f.name] = f.default;
      else if (fType.kind === 'OPT') out[f.name] = OPT_NONE;
      else if (f.required) violations.push({ field: fPath, message: 'Field is required' });
      continue;
    }
    if (rawVal === null) {
      if (fType.kind === 'OPT') out[f.name] = f.default !== undefined ? optSome(f.default) : OPT_NONE;
      else violations.push({ field: fPath, message: 'Field must not be null' });
      continue;
    }
    const v = validateJsonField(rawVal, fType, fPath, schemaRegistry, violations, optSome, OPT_NONE);
    if (v !== null) out[f.name] = v;
  }
  return out;
}

function createAuthPort(jwtSecret, clockFn) {
  return {
    hashPassword({ args }) {
      const raw = String(args[0]);
      const salt = crypto.randomBytes(16);
      const dk = crypto.pbkdf2Sync(raw, salt, 20000, 32, 'sha256');
      return `pbkdf2$sha256$20000$${salt.toString('hex')}$${dk.toString('hex')}`;
    },
    verifyPassword({ args }) {
      const raw = String(args[0]);
      const stored = String(args[1] || '');
      const parts = stored.split('$');
      if (parts.length !== 5 || parts[0] !== 'pbkdf2') return false;
      const iters = Number.parseInt(parts[2], 10);
      const salt = Buffer.from(parts[3], 'hex');
      const expected = Buffer.from(parts[4], 'hex');
      const actual = crypto.pbkdf2Sync(raw, salt, iters, expected.length, 'sha256');
      return expected.length === actual.length && crypto.timingSafeEqual(expected, actual);
    },
    issueToken({ args }) {
      const uid = String(args[0]).toLowerCase();
      const nowSec = Math.floor(Date.parse(clockFn()) / 1000);
      const header = Buffer.from(JSON.stringify({ alg: 'HS256', typ: 'JWT' })).toString('base64url');
      const payload = Buffer.from(JSON.stringify({ sub: uid, iat: nowSec, exp: nowSec + 86400 })).toString('base64url');
      const sig = crypto.createHmac('sha256', jwtSecret).update(`${header}.${payload}`).digest('base64url');
      return `${header}.${payload}.${sig}`;
    },
    verifyToken(tokenStr) {
      try {
        const parts = String(tokenStr || '').split('.');
        if (parts.length !== 3) return { ok: false };
        const expectedSig = crypto.createHmac('sha256', jwtSecret).update(`${parts[0]}.${parts[1]}`).digest('base64url');
        const bExp = Buffer.from(expectedSig);
        const bAct = Buffer.from(parts[2]);
        if (bExp.length !== bAct.length || !crypto.timingSafeEqual(bExp, bAct)) return { ok: false };
        const payload = JSON.parse(Buffer.from(parts[1], 'base64url').toString('utf8'));
        const nowSec = Math.floor(Date.parse(clockFn()) / 1000);
        if (!payload.sub || !UUID_RE.test(payload.sub) || (payload.exp && payload.exp < nowSec)) return { ok: false };
        return { ok: true, userId: String(payload.sub).toLowerCase() };
      } catch {
        return { ok: false };
      }
    }
  };
}

function createConfinedFsPort(exportRootDir) {
  const canonicalRoot = path.resolve(exportRootDir);
  fs.mkdirSync(canonicalRoot, { recursive: true });

  return {
    writeAtomic({ args }) {
      const rawName = String(args[0] || '');
      const dataArg = args[1];
      if (!rawName || rawName.includes('..') || path.isAbsolute(rawName) || rawName.includes('/') || rawName.includes('\\')) {
        return { $outcome: true, ok: false, $errVariant: 'FsIo', fields: { errno: 'EACCES', msg: 'Path escape denied' } };
      }
      const targetPath = path.resolve(canonicalRoot, rawName);
      if (!targetPath.startsWith(canonicalRoot + path.sep)) {
        return { $outcome: true, ok: false, $errVariant: 'FsIo', fields: { errno: 'EACCES', msg: 'Path escape denied' } };
      }
      const bytes = dataArg instanceof Uint8Array
        ? Buffer.from(dataArg)
        : Buffer.isBuffer(dataArg)
          ? dataArg
          : Buffer.from(typeof dataArg === 'string' ? dataArg : JSON.stringify(dataArg), 'utf8');
      const tmpPath = `${targetPath}.${crypto.randomUUID()}.rosetta.tmp`;
      let fd = null;
      try {
        fd = fs.openSync(tmpPath, 'w', 0o600);
        fs.writeFileSync(fd, bytes);
        fs.fsyncSync(fd);
        fs.closeSync(fd);
        fd = null;
        fs.renameSync(tmpPath, targetPath);
        return { $outcome: true, ok: true, value: bytes.byteLength };
      } catch {
        if (fd !== null) { try { fs.closeSync(fd); } catch {} }
        try { if (fs.existsSync(tmpPath)) fs.unlinkSync(tmpPath); } catch {}
        return { $outcome: true, ok: false, $errVariant: 'FsIo', fields: { errno: 'EIO', msg: 'Filesystem write failed' } };
      }
    }
  };
}

function createSqliteDbPort(sqlitePath, ddlSql, schemaRegistry) {
  const db = new DatabaseSync(sqlitePath);
  db.exec('PRAGMA journal_mode = WAL; PRAGMA foreign_keys = ON;');
  if (ddlSql && ddlSql.trim()) {
    db.exec(ddlSql);
  }
  let spCounter = 0;

  function toSqlParam(v) {
    if (v === null || v === undefined) return null;
    if (v && typeof v === 'object' && v.$opt) return v.$opt === 'Some' ? toSqlParam(v.value) : null;
    if (typeof v === 'boolean') return v ? 1 : 0;
    if (Array.isArray(v)) return JSON.stringify(v);
    return v;
  }

  function toDbRow(recordMap, recSchema) {
    const out = {};
    for (const [k, v] of Object.entries(recordMap || {})) {
      out[camelToSnake(k)] = toSqlParam(v);
    }
    if (recSchema && recSchema.fields) {
      for (const fd of recSchema.fields) {
        const col = camelToSnake(fd.name);
        if (!Object.prototype.hasOwnProperty.call(out, col)) {
          const ft = resolveType(fd.type, schemaRegistry);
          if (fd.default !== undefined) out[col] = toSqlParam(fd.default);
          else if (ft.kind === 'OPT') out[col] = null;
        }
      }
    }
    return out;
  }

  function fromDbRow(dbRow, recSchema, optSome, OPT_NONE) {
    if (!recSchema || !recSchema.fields) return dbRow;
    const out = {};
    for (const fd of recSchema.fields) {
      const col = camelToSnake(fd.name);
      const raw = Object.prototype.hasOwnProperty.call(dbRow, col) ? dbRow[col] : dbRow[fd.name];
      const ft = resolveType(fd.type, schemaRegistry);
      if (ft.kind === 'OPT') {
        out[fd.name] = (raw === null || raw === undefined) ? OPT_NONE : optSome(coerceFromSql(raw, resolveType(ft.elem, schemaRegistry)));
      } else if ((raw === null || raw === undefined) && fd.default !== undefined) {
        out[fd.name] = fd.default;
      } else {
        out[fd.name] = coerceFromSql(raw, ft);
      }
    }
    return out;
  }

  function coerceFromSql(raw, ft) {
    if (raw === null || raw === undefined || !ft) return raw;
    switch (ft.kind) {
      case 'BOOL': return raw === true || raw === 1 || raw === '1' || String(raw).toLowerCase() === 'true';
      case 'INT': return Number.parseInt(String(raw), 10);
      case 'DEC': return Number(raw);
      case 'LIST': {
        if (Array.isArray(raw)) return raw;
        const s = String(raw).trim();
        if (s.startsWith('[')) { try { return JSON.parse(s); } catch { return []; } }
        return [];
      }
      default: return String(raw);
    }
  }

  function mapSqlError(err) {
    const msg = String(err?.message || '');
    if (/UNIQUE constraint failed/i.test(msg)) {
      return { $outcome: true, ok: false, $errVariant: 'Unique', fields: { constraint: 'unique_violation' } };
    }
    if (/FOREIGN KEY constraint failed/i.test(msg)) {
      return { $outcome: true, ok: false, $errVariant: 'DbIo', fields: { msg: 'Foreign key constraint conflict' } };
    }
    return { $outcome: true, ok: false, $errVariant: 'DbIo', fields: { msg: 'Database operation failed' } };
  }

  function buildWhere(filterObj, isOpt) {
    const clauses = [];
    const params = [];
    for (const [rawKey, rawVal] of Object.entries(filterObj || {})) {
      const col = camelToSnake(rawKey);
      if (rawVal === null || rawVal === undefined) continue;
      if (isOpt(rawVal)) {
        if (rawVal.$opt === 'None') continue;
        clauses.push(`${col} = ?`);
        params.push(toSqlParam(rawVal.value));
        continue;
      }
      if (rawVal && typeof rawVal === 'object' && rawVal.$dbPred) {
        if (rawVal.$dbPred === 'none') continue;
        if (rawVal.$dbPred === 'containsTag') {
          clauses.push(`${col} LIKE ?`);
          params.push(`%"${String(rawVal.tag).replace(/"/g, '\\"')}"%`);
        } else if (rawVal.$dbPred === 'favoritedBy') {
          clauses.push(`${col} IN (SELECT f.article_id FROM favorites f JOIN users u ON u.id = f.user_id WHERE u.username = ?)`);
          params.push(String(rawVal.username));
        } else if (rawVal.$dbPred === 'followedBy') {
          clauses.push(`${col} IN (SELECT followed_id FROM follows WHERE follower_id = ?)`);
          params.push(String(rawVal.followerId));
        }
        continue;
      }
      clauses.push(`${col} = ?`);
      params.push(toSqlParam(rawVal));
    }
    return { whereSql: clauses.length > 0 ? ` WHERE ${clauses.join(' AND ')}` : '', params };
  }

  return {
    close: () => db.close(),
    containsOpt({ args, isOpt }) {
      const v = args[0];
      if (isOpt(v) && v.$opt === 'Some' && v.value !== null) return { $dbPred: 'containsTag', tag: String(v.value) };
      return { $dbPred: 'none' };
    },
    favoritedByOpt({ args, isOpt }) {
      const v = args[0];
      if (isOpt(v) && v.$opt === 'Some' && v.value !== null) return { $dbPred: 'favoritedBy', username: String(v.value) };
      return { $dbPred: 'none' };
    },
    followedBy({ args }) {
      return { $dbPred: 'followedBy', followerId: String(args[0]) };
    },
    txBegin() {
      const sp = `sp_${++spCounter}`;
      try {
        db.exec(`SAVEPOINT ${sp}`);
        return { $outcome: true, ok: true, value: { $tx: sp, active: true } };
      } catch (err) {
        return mapSqlError(err);
      }
    },
    txCommit({ args }) {
      const tx = args[0];
      if (!tx || !tx.active) return { $outcome: true, ok: false, $errVariant: 'DbIo', fields: { msg: 'Tx inactive' } };
      tx.active = false;
      try {
        db.exec(`RELEASE SAVEPOINT ${tx.$tx}`);
        return { $outcome: true, ok: true, value: true };
      } catch (err) {
        return mapSqlError(err);
      }
    },
    txRollback(tx) {
      if (tx && tx.active) {
        tx.active = false;
        try { db.exec(`ROLLBACK TO SAVEPOINT ${tx.$tx}; RELEASE SAVEPOINT ${tx.$tx};`); } catch {}
      }
    },
    insert({ args, schema, optSome, OPT_NONE }) {
      const hasTx = args.length === 3;
      const table = String(hasTx ? args[1] : args[0]);
      const rowObj = hasTx ? args[2] : args[1];
      try {
        const dbRow = toDbRow(rowObj, schema);
        const cols = Object.keys(dbRow);
        const sql = `INSERT INTO ${table} (${cols.join(', ')}) VALUES (${cols.map(() => '?').join(', ')})`;
        db.prepare(sql).run(...cols.map((c) => dbRow[c]));
        const fetched = dbRow.id ? db.prepare(`SELECT * FROM ${table} WHERE id = ?`).get(dbRow.id) : dbRow;
        return { $outcome: true, ok: true, value: fromDbRow(fetched || dbRow, schema, optSome, OPT_NONE) };
      } catch (err) {
        return mapSqlError(err);
      }
    },
    get({ args, schema, optSome, OPT_NONE }) {
      const hasTx = args.length === 3;
      const table = String(hasTx ? args[1] : args[0]);
      const id = String(hasTx ? args[2] : args[1]);
      try {
        const row = db.prepare(`SELECT * FROM ${table} WHERE id = ?`).get(id);
        if (!row) return { $outcome: true, ok: false, $errVariant: 'NotFound', fields: {} };
        return { $outcome: true, ok: true, value: fromDbRow(row, schema, optSome, OPT_NONE) };
      } catch (err) {
        return mapSqlError(err);
      }
    },
    getBy({ args, schema, optSome, OPT_NONE }) {
      const hasTx = args.length === 4;
      const table = String(hasTx ? args[1] : args[0]);
      const col = camelToSnake(hasTx ? args[2] : args[1]);
      const val = toSqlParam(hasTx ? args[3] : args[2]);
      try {
        const row = db.prepare(`SELECT * FROM ${table} WHERE ${col} = ?`).get(val);
        if (!row) return { $outcome: true, ok: false, $errVariant: 'NotFound', fields: {} };
        return { $outcome: true, ok: true, value: fromDbRow(row, schema, optSome, OPT_NONE) };
      } catch (err) {
        return mapSqlError(err);
      }
    },
    queryPage({ args, schema, optSome, OPT_NONE, isOpt }) {
      const table = String(args[0]);
      const filter = args[1];
      const hasOrder = args.length === 5;
      const orderBy = hasOrder ? String(args[2]) : 'created_at DESC, id ASC';
      const page = Number(hasOrder ? args[3] : args[2]);
      const size = Number(hasOrder ? args[4] : args[3]);
      try {
        const { whereSql, params } = buildWhere(filter, isOpt);
        const cntRow = db.prepare(`SELECT COUNT(*) AS c FROM ${table}${whereSql}`).get(...params);
        const totalItems = Number(cntRow?.c ?? 0);
        const totalPages = totalItems === 0 ? 0 : Math.ceil(totalItems / size);
        const rows = totalItems > 0 && page * size < totalItems
          ? db.prepare(`SELECT * FROM ${table}${whereSql} ORDER BY ${orderBy} LIMIT ? OFFSET ?`).all(...params, size, page * size)
          : [];
        return {
          $outcome: true,
          ok: true,
          value: {
            items: rows.map((r) => fromDbRow(r, schema, optSome, OPT_NONE)),
            page,
            size,
            totalItems,
            totalPages
          }
        };
      } catch (err) {
        return mapSqlError(err);
      }
    },
    queryList({ args, schema, optSome, OPT_NONE, isOpt }) {
      const hasTx = args.length === 4;
      const table = String(hasTx ? args[1] : args[0]);
      const filter = hasTx ? args[2] : args[1];
      const orderBy = String(hasTx ? args[3] : args[2]);
      try {
        const { whereSql, params } = buildWhere(filter, isOpt);
        const rows = db.prepare(`SELECT * FROM ${table}${whereSql} ORDER BY ${orderBy}`).all(...params);
        return { $outcome: true, ok: true, value: rows.map((r) => fromDbRow(r, schema, optSome, OPT_NONE)) };
      } catch (err) {
        return mapSqlError(err);
      }
    },
    updateOptimistic({ args, schema, optSome, OPT_NONE }) {
      const hasTx = args.length === 5;
      const table = String(hasTx ? args[1] : args[0]);
      const id = String(hasTx ? args[2] : args[1]);
      const expectedVer = Number(hasTx ? args[3] : args[2]);
      const patch = toDbRow(hasTx ? args[4] : args[3], null);
      delete patch.id;
      delete patch.version;
      try {
        const cols = Object.keys(patch);
        const setSql = cols.map((c) => `${c} = ?`).concat(['version = version + 1']).join(', ');
        const res = db.prepare(`UPDATE ${table} SET ${setSql} WHERE id = ? AND version = ?`)
          .run(...cols.map((c) => patch[c]), id, expectedVer);
        if (res.changes === 1) {
          const updated = db.prepare(`SELECT * FROM ${table} WHERE id = ?`).get(id);
          return { $outcome: true, ok: true, value: fromDbRow(updated, schema, optSome, OPT_NONE) };
        }
        const cur = db.prepare(`SELECT version FROM ${table} WHERE id = ?`).get(id);
        if (!cur) return { $outcome: true, ok: false, $errVariant: 'NotFound', fields: {} };
        return { $outcome: true, ok: false, $errVariant: 'Conflict', fields: { actualVer: Number(cur.version) } };
      } catch (err) {
        return mapSqlError(err);
      }
    },
    updateBy({ args, schema, optSome, OPT_NONE }) {
      const hasTx = args.length === 4;
      const table = String(hasTx ? args[1] : args[0]);
      const id = String(hasTx ? args[2] : args[1]);
      const patch = toDbRow(hasTx ? args[3] : args[2], null);
      delete patch.id;
      try {
        const cols = Object.keys(patch);
        const res = db.prepare(`UPDATE ${table} SET ${cols.map((c) => `${c} = ?`).join(', ')} WHERE id = ?`)
          .run(...cols.map((c) => patch[c]), id);
        if (res.changes === 0) return { $outcome: true, ok: false, $errVariant: 'NotFound', fields: {} };
        const updated = db.prepare(`SELECT * FROM ${table} WHERE id = ?`).get(id);
        return { $outcome: true, ok: true, value: fromDbRow(updated, schema, optSome, OPT_NONE) };
      } catch (err) {
        return mapSqlError(err);
      }
    },
    deleteById({ args }) {
      const hasTx = args.length === 3;
      const table = String(hasTx ? args[1] : args[0]);
      const id = String(hasTx ? args[2] : args[1]);
      try {
        const res = db.prepare(`DELETE FROM ${table} WHERE id = ?`).run(id);
        if (res.changes === 0) return { $outcome: true, ok: false, $errVariant: 'NotFound', fields: {} };
        return { $outcome: true, ok: true, value: null };
      } catch (err) {
        return mapSqlError(err);
      }
    },
    deleteBy({ args, isOpt }) {
      const hasTx = args.length === 3;
      const table = String(hasTx ? args[1] : args[0]);
      const filter = hasTx ? args[2] : args[1];
      try {
        const { whereSql, params } = buildWhere(filter, isOpt);
        const res = db.prepare(`DELETE FROM ${table}${whereSql}`).run(...params);
        return { $outcome: true, ok: true, value: Number(res.changes) };
      } catch (err) {
        return mapSqlError(err);
      }
    },
    link({ args }) {
      const hasTx = args.length === 6;
      const joinTable = String(hasTx ? args[1] : args[0]);
      const lCol = camelToSnake(hasTx ? args[2] : args[1]);
      const lVal = toSqlParam(hasTx ? args[3] : args[2]);
      const rCol = camelToSnake(hasTx ? args[4] : args[3]);
      const rVal = toSqlParam(hasTx ? args[5] : args[4]);
      try {
        const ex = db.prepare(`SELECT 1 FROM ${joinTable} WHERE ${lCol} = ? AND ${rCol} = ?`).get(lVal, rVal);
        if (ex) return { $outcome: true, ok: true, value: false };
        const hash = crypto.createHash('md5').update(`${joinTable}:${lVal}:${rVal}`).digest('hex');
        const linkId = `${hash.slice(0, 8)}-${hash.slice(8, 12)}-3${hash.slice(13, 16)}-8${hash.slice(17, 20)}-${hash.slice(20, 32)}`;
        db.prepare(`INSERT INTO ${joinTable} (id, ${lCol}, ${rCol}, created_at) VALUES (?, ?, ?, ?)`)
          .run(linkId, lVal, rVal, new Date().toISOString());
        return { $outcome: true, ok: true, value: true };
      } catch (err) {
        if (/UNIQUE constraint failed/i.test(String(err?.message || ''))) return { $outcome: true, ok: true, value: false };
        return mapSqlError(err);
      }
    },
    unlink({ args }) {
      const hasTx = args.length === 6;
      const joinTable = String(hasTx ? args[1] : args[0]);
      const lCol = camelToSnake(hasTx ? args[2] : args[1]);
      const lVal = toSqlParam(hasTx ? args[3] : args[2]);
      const rCol = camelToSnake(hasTx ? args[4] : args[3]);
      const rVal = toSqlParam(hasTx ? args[5] : args[4]);
      try {
        const res = db.prepare(`DELETE FROM ${joinTable} WHERE ${lCol} = ? AND ${rCol} = ?`).run(lVal, rVal);
        return { $outcome: true, ok: true, value: res.changes > 0 };
      } catch (err) {
        return mapSqlError(err);
      }
    },
    exists({ args, isOpt }) {
      const hasTx = args.length === 3;
      const table = String(hasTx ? args[1] : args[0]);
      const filter = hasTx ? args[2] : args[1];
      for (const v of Object.values(filter || {})) {
        if (v === null || v === undefined || (isOpt(v) && v.$opt === 'None')) {
          return { $outcome: true, ok: true, value: false };
        }
      }
      try {
        const { whereSql, params } = buildWhere(filter, isOpt);
        const row = db.prepare(`SELECT 1 FROM ${table}${whereSql} LIMIT 1`).get(...params);
        return { $outcome: true, ok: true, value: Boolean(row) };
      } catch (err) {
        return mapSqlError(err);
      }
    },
    count({ args, isOpt }) {
      const hasTx = args.length === 3;
      const table = String(hasTx ? args[1] : args[0]);
      const filter = hasTx ? args[2] : args[1];
      try {
        const { whereSql, params } = buildWhere(filter, isOpt);
        const row = db.prepare(`SELECT COUNT(*) AS c FROM ${table}${whereSql}`).get(...params);
        return { $outcome: true, ok: true, value: Number(row?.c ?? 0) };
      } catch (err) {
        return mapSqlError(err);
      }
    },
    distinctStrings({ args }) {
      const table = String(args[0]);
      const col = camelToSnake(args[1]);
      try {
        const rows = db.prepare(`SELECT ${col} AS val FROM ${table} WHERE ${col} IS NOT NULL`).all();
        const set = new Set();
        for (const r of rows) {
          const raw = String(r.val || '').trim();
          if (!raw) continue;
          if (raw.startsWith('[') && raw.endsWith(']')) {
            try {
              const arr = JSON.parse(raw);
              if (Array.isArray(arr)) {
                for (const item of arr) if (typeof item === 'string' && item.trim()) set.add(item);
                continue;
              }
            } catch {}
          }
          set.add(raw);
        }
        return { $outcome: true, ok: true, value: Array.from(set).sort() };
      } catch (err) {
        return mapSqlError(err);
      }
    }
  };
}

function renderMarkdownScalar(val) {
  if (val && typeof val === 'object' && val.$opt) {
    return val.$opt === 'Some' ? renderMarkdownScalar(val.value) : '';
  }
  return val === null || val === undefined ? '' : String(val);
}

function createHostPorts({ sqlitePath, ddlSql, exportDir, jwtSecret, schemaRegistry }) {
  const clockFn = () => new Date().toISOString();
  const authPort = createAuthPort(jwtSecret, clockFn);
  const dbPort = createSqliteDbPort(sqlitePath, ddlSql, schemaRegistry);
  const fsPort = createConfinedFsPort(exportDir);

  function extractAuthToken(ingress) {
    const headers = ingress?.headers || {};
    for (const [k, v] of Object.entries(headers)) {
      if (k.toLowerCase() === 'authorization' && typeof v === 'string') {
        const trimmed = v.trim();
        if (/^token\s+/i.test(trimmed)) return trimmed.slice(6).trim();
        if (/^bearer\s+/i.test(trimmed)) return trimmed.slice(7).trim();
      }
    }
    return null;
  }

  function makeHttpPort(reqIngress) {
    const rawPath = reqIngress?.rawPath || '/';
    function bindImpl(args, schema, optional, optSome, OPT_NONE) {
      const source = String(args[0]);
      if (source.startsWith('path.')) {
        const param = source.slice(5);
        const raw = reqIngress?.pathParams?.[param];
        if (raw === undefined || raw === '') {
          return { $outcome: true, ok: false, $errVariant: 'BadRequest', fields: { msg: 'Missing path parameter' } };
        }
        const violations = [];
        const sc = validateScalar(raw, resolveType(schema, schemaRegistry), param, violations, true);
        if (sc.typeErr) return { $outcome: true, ok: false, $errVariant: 'BadRequest', fields: { msg: sc.typeErr } };
        if (violations.length > 0) return { $outcome: true, ok: false, $errVariant: 'Invalid', fields: { errors: violations } };
        return { $outcome: true, ok: true, value: optional ? optSome(sc.value) : sc.value };
      }
      if (source === 'query') {
        const qMap = reqIngress?.queryParams || {};
        const violations = [];
        const out = {};
        for (const fd of (schema?.fields || [])) {
          const ft = resolveType(fd.type, schemaRegistry);
          if (!Object.prototype.hasOwnProperty.call(qMap, fd.name)) {
            if (fd.default !== undefined) out[fd.name] = fd.default;
            else if (ft.kind === 'OPT') out[fd.name] = OPT_NONE;
            else if (fd.required) violations.push({ field: fd.name, message: 'Query parameter is required' });
            continue;
          }
          const innerType = ft.kind === 'OPT' ? resolveType(ft.elem, schemaRegistry) : ft;
          const sc = validateScalar(qMap[fd.name], innerType, fd.name, violations, true);
          if (sc.typeErr) return { $outcome: true, ok: false, $errVariant: 'BadRequest', fields: { msg: sc.typeErr } };
          if (sc.value !== null) out[fd.name] = ft.kind === 'OPT' ? optSome(sc.value) : sc.value;
        }
        if (violations.length > 0) return { $outcome: true, ok: false, $errVariant: 'Invalid', fields: { errors: violations } };
        return { $outcome: true, ok: true, value: optional ? optSome(out) : out };
      }
      // Body binding
      const rawBody = reqIngress?.rawBody ?? '';
      if (optional && (!rawBody || !String(rawBody).trim())) {
        return { $outcome: true, ok: true, value: OPT_NONE };
      }
      if (!rawBody || !String(rawBody).trim()) {
        return { $outcome: true, ok: false, $errVariant: 'BadRequest', fields: { msg: 'Request body is empty' } };
      }
      let parsed;
      try {
        parsed = JSON.parse(rawBody);
      } catch {
        return { $outcome: true, ok: false, $errVariant: 'BadRequest', fields: { msg: 'Malformed JSON payload' } };
      }
      if (!parsed || typeof parsed !== 'object' || Array.isArray(parsed)) {
        return { $outcome: true, ok: false, $errVariant: 'BadRequest', fields: { msg: 'Expected JSON object payload' } };
      }
      const violations = [];
      const validated = validateRecordObject(parsed, schema, '', schemaRegistry, violations, optSome, OPT_NONE);
      if (violations.length > 0) {
        return { $outcome: true, ok: false, $errVariant: 'Invalid', fields: { errors: violations } };
      }
      return { $outcome: true, ok: true, value: optional ? optSome(validated) : validated };
    }

    return {
      bind: ({ args, schema, optSome, OPT_NONE }) => bindImpl(args, schema, false, optSome, OPT_NONE),
      bindOpt: ({ args, schema, optSome, OPT_NONE }) => bindImpl(args, schema, true, optSome, OPT_NONE),
      requireAuth() {
        const tok = extractAuthToken(reqIngress);
        if (!tok) return { $outcome: true, ok: false, $errVariant: 'Unauthorized', fields: { msg: 'Authentication required' } };
        const res = authPort.verifyToken(tok);
        if (!res.ok) return { $outcome: true, ok: false, $errVariant: 'Unauthorized', fields: { msg: 'Invalid or expired token' } };
        return { $outcome: true, ok: true, value: res.userId };
      },
      optionalAuth({ optSome, OPT_NONE }) {
        const tok = extractAuthToken(reqIngress);
        if (!tok) return OPT_NONE;
        const res = authPort.verifyToken(tok);
        return res.ok ? optSome(res.userId) : OPT_NONE;
      },
      reply({ args, toPlainJson }) {
        const status = Number(args[0]);
        const body = toPlainJson(args[1]);
        const headers = args.length >= 3 && args[2] ? toPlainJson(args[2]) : {};
        return { status, body, headers };
      },
      empty({ args }) {
        return { status: Number(args[0]), body: null, headers: {} };
      },
      fail({ args, toPlainJson }) {
        const status = Number(args[0]);
        const code = String(args[1] || 'INTERNAL_ERROR');
        const category = args.length >= 5 ? String(args[2] || 'INTERNAL') : 'INTERNAL';
        const rawMsg = args.length >= 5 ? args[3] : args[2];
        const rawErrors = args.length >= 5 ? (toPlainJson(args[4]) || []) : [];
        const safeErrors = Array.isArray(rawErrors)
          ? rawErrors.map((v) => ({
            field: String(v.field || ''),
            message: FORBIDDEN_PUBLIC_LEAK_RE.test(String(v.message || '')) ? 'Invalid field value' : String(v.message || '')
          }))
          : [];
        return {
          status,
          headers: {},
          body: {
            code,
            category,
            message: sanitizePublicMessage(status, rawMsg),
            fieldErrors: safeErrors,
            timestamp: clockFn(),
            path: rawPath
          }
        };
      }
    };
  }

  const basePorts = {
    close: () => dbPort.close(),
    Http: makeHttpPort({ rawPath: '/' }),
    Db: dbPort,
    Fs: fsPort,
    Auth: authPort,
    Clock: { now: () => clockFn() },
    Id: { uuid: () => crypto.randomUUID() },
    Hash: {
      sha256Hex({ args, toPlainJson }) {
        const d = args[0];
        const buf = d instanceof Uint8Array
          ? Buffer.from(d)
          : Buffer.isBuffer(d)
            ? d
            : Buffer.from(typeof d === 'string' ? d : JSON.stringify(toPlainJson(d)), 'utf8');
        return crypto.createHash('sha256').update(buf).digest('hex');
      }
    },
    Codec: {
      toJson({ args, toPlainJson }) {
        return new Uint8Array(Buffer.from(JSON.stringify(toPlainJson(args[0])), 'utf8'));
      },
      toCsv({ args, toPlainJson }) {
        const row = toPlainJson(args[0]) || {};
        const cols = toPlainJson(args[1]) || [];
        const esc = (s) => (/[",\r\n]/.test(s) ? `"${s.replace(/"/g, '""')}"` : s);
        const h = cols.map((c) => esc(String(c))).join(',');
        const r = cols.map((c) => esc(row[c] === null || row[c] === undefined ? '' : String(row[c]))).join(',');
        return new Uint8Array(Buffer.from(`${h}\n${r}\n`, 'utf8'));
      },
      toMarkdown({ args }) {
        const doc = args[0] || {};
        const slug = renderMarkdownScalar(doc.slug);
        const title = renderMarkdownScalar(doc.title);
        const description = renderMarkdownScalar(doc.description);
        const body = renderMarkdownScalar(doc.body);
        const author = renderMarkdownScalar(doc.authorUsername);
        const readMins = renderMarkdownScalar(doc.readingTimeMinutes) || '1';
        const locked = renderMarkdownScalar(doc.locked) || 'false';
        const exportedAt = renderMarkdownScalar(doc.exportedAt);
        const tags = Array.isArray(doc.tagList) ? [...doc.tagList].map(String).sort() : [];
        const md = `---\nslug: ${slug}\ntitle: ${title}\nauthor: ${author}\nreadingTimeMinutes: ${readMins}\nlocked: ${locked}\ntags: [${tags.join(', ')}]\nexportedAt: ${exportedAt}\n---\n\n# ${title}\n\n> ${description}\n\n${body}\n`;
        return new Uint8Array(Buffer.from(md, 'utf8'));
      }
    },
    Str: {
      slugify({ args }) {
        const raw = String(args[0] || '').trim().toLowerCase();
        const slug = raw.replace(/[^a-z0-9]+/g, '-').replace(/^-+|-+$/g, '');
        return slug || 'article';
      },
      readingTimeMinutes({ args }) {
        const trimmed = String(args[0] || '').trim();
        if (!trimmed) return 1;
        const words = trimmed.split(/\s+/).length;
        return Math.max(1, Math.ceil(words / 200));
      },
      lower: ({ args }) => String(args[0] || '').toLowerCase(),
      trim: ({ args }) => String(args[0] || '').trim()
    },
    withRequest(ingress) {
      return { ...basePorts, Http: makeHttpPort(ingress) };
    }
  };

  return basePorts;
}

function compileRouteTable(artifactTable) {
  const routes = [];
  for (const entry of artifactTable) {
    if (!entry.method || !entry.path) continue;
    const segments = entry.path.split('/').filter(Boolean);
    const paramNames = [];
    let literalCount = 0;
    const regexParts = segments.map((seg) => {
      if (seg.startsWith('{') && seg.endsWith('}')) {
        paramNames.push(seg.slice(1, -1));
        return '([^/]+)';
      }
      literalCount += 1;
      return seg.replace(/[.*+?^${}()|[\]\\]/g, '\\$&');
    });
    routes.push({
      ...entry,
      literalCount,
      segmentCount: segments.length,
      paramNames,
      regex: new RegExp(`^/${regexParts.join('/')}$`)
    });
  }
  // Literal routes (e.g. /api/articles/feed) take strict precedence over parameterized routes (/api/articles/{slug})
  routes.sort((a, b) => (b.literalCount - a.literalCount) || (b.segmentCount - a.segmentCount));
  return routes;
}

async function main() {
  const argv = process.argv.slice(2);
  let wasmDir = process.env.ROSETTA_WASM_DIR || process.cwd();
  let verifyOnly = false;
  for (let i = 0; i < argv.length; i++) {
    if (argv[i] === '--dir' && argv[i + 1]) { wasmDir = path.resolve(argv[++i]); }
    else if (argv[i] === '--verify') { verifyOnly = true; }
  }

  const adapterPath = path.join(wasmDir, 'adapter.mjs');
  const dagIndexPath = path.join(wasmDir, 'dag-index.json');
  const schemaSqlPath = path.join(wasmDir, 'schema.sql');
  const wasmFile = fs.readdirSync(wasmDir).find((f) => f.endsWith('.wasm'));
  if (!wasmFile) throw new Error(`No .wasm binary found in ${wasmDir}`);
  const wasmBytes = fs.readFileSync(path.join(wasmDir, wasmFile));

  if (!WebAssembly.validate(wasmBytes)) {
    throw new Error(`WebAssembly.validate() failed for ${wasmFile}`);
  }

  const embeddedDag = extractCustomSectionUtf8(wasmBytes, 'rosetta.dag-index');
  const diskDag = fs.readFileSync(dagIndexPath, 'utf8');
  if (embeddedDag !== diskDag) {
    throw new Error('WASM embedded rosetta.dag-index custom section mismatch against dag-index.json');
  }

  const adapterMod = await import(pathToFileURL(adapterPath).href);
  const ddlSql = fs.existsSync(schemaSqlPath) ? fs.readFileSync(schemaSqlPath, 'utf8') : '';

  if (verifyOnly) {
    const tmpInst = await adapterMod.instantiateRosetta(wasmBytes);
    console.log(`ROSETTA_WASM_VERIFY_OK:${tmpInst.moduleName}:artifacts=${tmpInst.artifactCount()}`);
    return;
  }

  const port = Number.parseInt(process.env.BENCH01_PORT || process.env.SERVER_PORT || '8080', 10);
  const sqlitePath = process.env.BENCH01_SQLITE_PATH || ':memory:';
  const exportDir = process.env.BENCH01_EXPORT_DIR || path.join(wasmDir, 'exports-tmp');
  const jwtSecret = process.env.ROSETTA_JWT_SECRET || 'rosetta-wasm-default-jwt-secret-2026';

  const hostPorts = createHostPorts({
    sqlitePath,
    ddlSql,
    exportDir,
    jwtSecret,
    schemaRegistry: adapterMod.SCHEMA_REGISTRY
  });

  const rosetta = await adapterMod.instantiateRosetta(wasmBytes, hostPorts);
  const routes = compileRouteTable(rosetta.artifactTable);

  const server = http.createServer((req, res) => {
    const chunks = [];
    req.on('data', (c) => chunks.push(c));
    req.on('end', () => {
      try {
        const rawUrl = req.url || '/';
        const qIdx = rawUrl.indexOf('?');
        const pathname = qIdx >= 0 ? rawUrl.slice(0, qIdx) : rawUrl;
        const rawQuery = qIdx >= 0 ? rawUrl.slice(qIdx + 1) : '';
        const method = (req.method || 'GET').toUpperCase();

        let matchedRoute = null;
        let pathParams = {};
        for (const r of routes) {
          if (r.method !== method) continue;
          const m = r.regex.exec(pathname);
          if (m) {
            matchedRoute = r;
            r.paramNames.forEach((pName, idx) => { pathParams[pName] = decodeURIComponent(m[idx + 1]); });
            break;
          }
        }

        if (!matchedRoute) {
          const notFoundBody = JSON.stringify({
            code: 'NOT_FOUND',
            category: 'NOT_FOUND',
            message: 'Route not found',
            fieldErrors: [],
            timestamp: new Date().toISOString(),
            path: pathname
          });
          res.writeHead(404, { 'Content-Type': 'application/json; charset=utf-8' });
          res.end(notFoundBody);
          return;
        }

        const queryParams = {};
        if (rawQuery) {
          for (const [k, v] of new URLSearchParams(rawQuery).entries()) {
            queryParams[k] = v;
          }
        }

        const ingress = {
          method,
          rawPath: pathname,
          pathParams,
          queryParams,
          rawBody: Buffer.concat(chunks).toString('utf8'),
          headers: req.headers
        };

        const out = rosetta.invokeHttp(matchedRoute.index, ingress);
        const outHeaders = { ...(out.headers || {}) };
        if (out.body === null || out.body === undefined || out.status === 204) {
          res.writeHead(out.status, outHeaders);
          res.end();
        } else {
          const payload = JSON.stringify(out.body);
          outHeaders['Content-Type'] = 'application/json; charset=utf-8';
          res.writeHead(out.status, outHeaders);
          res.end(payload);
        }
      } catch {
        const fallback = JSON.stringify({
          code: 'INTERNAL_ERROR',
          category: 'INTERNAL',
          message: 'Internal server error',
          fieldErrors: [],
          timestamp: new Date().toISOString(),
          path: '/'
        });
        res.writeHead(500, { 'Content-Type': 'application/json; charset=utf-8' });
        res.end(fallback);
      }
    });
  });

  const shutdown = () => {
    server.close(() => {
      try { hostPorts.close(); } catch {}
      process.exit(0);
    });
  };
  process.on('SIGTERM', shutdown);
  process.on('SIGINT', shutdown);

  server.listen(port, '127.0.0.1', () => {
    console.log(`[wasm-host] Listening on http://127.0.0.1:${port} (module=${rosetta.moduleName}, artifacts=${rosetta.artifactCount()})`);
  });
}

main().catch((err) => {
  console.error(`[wasm-host] Fatal: ${err.message}`);
  process.exit(1);
});
