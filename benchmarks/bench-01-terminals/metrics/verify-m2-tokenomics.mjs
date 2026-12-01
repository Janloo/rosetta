import fs from 'node:fs';
import path from 'node:path';
import { fileURLToPath } from 'node:url';
import {
  TOKENIZER_IDS,
  addTokenCounts,
  countLines,
  emptyTokenCounts,
  loadTokenizers
} from './lib/tokenizers.mjs';
import {
  formatInt,
  parseCliArgs,
  renderAsciiTable,
  resolveMetricRoots
} from './lib/cli.mjs';

const ENVELOPE_TOKEN_MIN = 40;
const ENVELOPE_TOKEN_MAX = 100;

const VALID_STAGES = new Set([
  'PARSE',
  'TYPE',
  'EFFECT',
  'SMT',
  'PORT',
  'FFI',
  'TEST'
]);

const VALID_CODES = new Set([
  'VALIDATION',
  'INVARIANT',
  'CONTRACT',
  'DB_CONSTRAINT',
  'DB_CONNECTIVITY',
  'FS_IO',
  'EXT_FFI',
  'CONCURRENCY',
  'NOT_FOUND',
  'CAPABILITY_DENIED',
  'LINEARITY_VIOLATION',
  'DAG_CYCLE',
  'UNHANDLED_ERROR_VARIANT',
  'URL_SENSITIVE_FIELD',
  'BUG_INTERNAL'
]);

const REQUIRED_PATCH_OPS = Object.freeze([
  'add_schema_field',
  'update_schema_field',
  'add_node',
  'replace_node',
  'set_guard',
  'wire_error',
  'delete_node',
  'update_topology'
]);

// Baseline #1 M1 measured diagnostic bloat reference (from PROJECT-STATE.md / baseline-java-spring-m1.json)
const BASELINE_M1_DIAGNOSTIC_BLOAT = Object.freeze({
  flt1_plus_flt2: {
    lines: 212,
    bytes: 29489,
    tokens: {
      o200k_base: 7890,
      cl100k_base: 8020,
      gemma_sentencepiece: 10451
    }
  }
});

const RESERVED_KEYWORDS = new Set([
  'module', 'schema', 'port', 'artifact', 'topology', 'enum', 'union',
  'op', 'from', 'on', 'http', 'call', 'req', 'ens', 'inv', 'guard',
  'else', 'emit', 'bind', 'target', 'serve', 'if', 'then', 'match', 'fn',
  'true', 'false'
]);

/**
 * Representative M2 compile-time (CMP-1..5) and runtime fault-injection (FLT-1..3)
 * UnifiedDiagnosticEnvelope samples adhering strictly to docs/analisi/02-specifica-m2-rosetta-v0.1.md Section 5.1.
 */
const REPRESENTATIVE_M2_ENVELOPES = Object.freeze([
  {
    id: 'CMP-1',
    scenario: 'Compile-time DAG cycle (dag_cycle.ros)',
    envelope: {
      stage: 'TYPE',
      code: 'DAG_CYCLE',
      origin: 'Calc.Loop#n1',
      cause: { cycle: ['n1', 'n2', 'n1'] },
      slice: { n1: 'n2 + 1', n2: 'n1 + 1' },
      expect: ['acyclic_ssa_dag', 'cycle:n1->n2->n1'],
      cap: null,
      fix: ['replace_node', 'n2', 'const_or_upstream_expr']
    }
  },
  {
    id: 'CMP-2',
    scenario: 'Compile-time unhandled error variant (unhandled_error.ros)',
    envelope: {
      stage: 'EFFECT',
      code: 'UNHANDLED_ERROR_VARIANT',
      origin: 'Note.Create#saved',
      cause: { port: 'Db', op: 'insert', missing: ['Unique'] },
      slice: { covered: ['DbIo'], declared: ['Unique', 'DbIo'] },
      expect: ['exhaustive_arms', 'missing:Unique'],
      cap: null,
      fix: ['wire_error', 'saved', 'Unique(constraint)']
    }
  },
  {
    id: 'CMP-3',
    scenario: 'Compile-time undeclared capability port (undeclared_port.ros)',
    envelope: {
      stage: 'EFFECT',
      code: 'CAPABILITY_DENIED',
      origin: 'Report.Export#written',
      cause: { port: 'Fs', op: 'writeAtomic', header: ['Http', 'Db'] },
      slice: { call: 'Fs.writeAtomic("report.txt", rep.content)' },
      expect: ['declared_cap:Fs', 'header:[Http,Db]'],
      cap: null,
      fix: ['add_capability', 'Report.Export', 'Fs']
    }
  },
  {
    id: 'CMP-4',
    scenario: 'Compile-time GDPR URL PII leak gate (url_pii_leak.ros)',
    envelope: {
      stage: 'TYPE',
      code: 'URL_SENSITIVE_FIELD',
      origin: 'Patient.Search#q',
      cause: { schema: 'PatientSearchQuery', field: 'ssn', tag: '@pii' },
      slice: { route: '/patients/search/{ssn}', bind: 'query' },
      expect: ['no_url_pii', 'bound_in:query'],
      cap: null,
      fix: ['replace_node', 'q', 'bind_body']
    }
  },
  {
    id: 'CMP-5',
    scenario: 'Compile-time static refinement violation (static_refinement_fail.ros)',
    envelope: {
      stage: 'SMT',
      code: 'INVARIANT',
      origin: 'Invoice.CreateInvalid#bad',
      cause: { schema: 'Invoice', field: 'amount', pred: 'dec(>0)' },
      slice: { 'bad.code': 'INV-001', 'bad.amount': -5 },
      expect: ['amount > 0', 'counterexample:-5'],
      cap: null,
      fix: ['replace_node', 'bad', 'amount: 5.0']
    }
  },
  {
    id: 'FLT-1',
    scenario: 'Runtime unmapped DB CHECK constraint violation',
    envelope: {
      stage: 'PORT',
      code: 'DB_CONSTRAINT',
      origin: 'Record.Create#ins',
      cause: { port: 'Db', sql: '23514', ck: 'ck_flt1_forbidden_title' },
      slice: { 'body.amount': 20.0, 'body.code': 'FLT1B-1' },
      expect: ['schema_ok', 'violated:CHECK'],
      cap: 'cap:7a91c0',
      fix: ['wire_error', 'ins', 'Check']
    }
  },
  {
    id: 'FLT-2',
    scenario: 'Runtime atomic FS export obstacle / permission error',
    envelope: {
      stage: 'PORT',
      code: 'FS_IO',
      origin: 'Record.Export#write',
      cause: { port: 'Fs', op: 'writeAtomic', errno: 'EISDIR' },
      slice: { code: 'REC-02', file: 'record-02.json', tok: '[REDACTED]' },
      expect: ['atomic_move_ok', 'errno:EISDIR'],
      cap: 'cap:4f19b2',
      fix: ['wire_error', 'write', 'FsIo']
    }
  },
  {
    id: 'FLT-3',
    scenario: 'Runtime optimistic concurrency conflict with GDPR HMAC slice',
    envelope: {
      stage: 'PORT',
      code: 'CONCURRENCY',
      origin: 'Item.Update#updated',
      cause: { port: 'Db', table: 'items', expVer: 1, actVer: 2 },
      slice: { 'body.expectedVersion': 1, email: 'hmac:9a41e2c8|len:18' },
      expect: ['ver==1', 'actual:2'],
      cap: 'cap:9c3e11',
      fix: ['wire_error', 'updated', 'Conflict']
    }
  }
]);

function printUsage() {
  console.log(`Usage: node metrics/verify-m2-tokenomics.mjs [options]

Options:
  --envelopes <path>   Optional JSON / JSONL / NDJSON file of emitted UnifiedDiagnosticEnvelope samples
  --grammar <path>     Path to rosetta-v0.1.gbnf (default: compiler/src/main/resources/grammar/rosetta-v0.1.gbnf)
  --fixture <path>     Path to minimal_service.ros (default: compiler/src/test/resources/fixtures/valid/minimal_service.ros)
  --patches <path>     Path to mnt_sample.ndjson (default: compiler/src/test/resources/fixtures/patches/mnt_sample.ndjson)
  --out <path>         Output report path (default: bench-out/m2-tokenomics-audit.json)
  -h, --help           Show this help message`);
}

/**
 * Exact LL(1) recursive-descent recognizer aligned 1:1 with compiler/src/main/resources/grammar/rosetta-v0.1.gbnf.
 * Ensures every valid and negative semantic .ros fixture conforms strictly to the GBNF grammar.
 */
export function validateRosettaGbnf(source, fileLabel = '<input>') {
  if (source.includes('\r')) {
    return {
      valid: false,
      error: `${fileLabel}: contains CR (\\r); canonical Rosetta GBNF requires strict LF (\\n) line endings`
    };
  }

  let pos = 0;
  const len = source.length;

  function lineColAt(index) {
    let line = 1;
    let col = 1;
    for (let i = 0; i < index && i < len; i += 1) {
      if (source[i] === '\n') {
        line += 1;
        col = 1;
      } else {
        col += 1;
      }
    }
    return `${line}:${col}`;
  }

  function fail(expected) {
    const snippet = JSON.stringify(source.slice(pos, Math.min(pos + 28, len)));
    throw new Error(`${fileLabel}:${lineColAt(pos)}: expected ${expected}, found ${snippet}`);
  }

  function startsWith(lit) {
    return source.startsWith(lit, pos);
  }

  function consume(lit) {
    if (!startsWith(lit)) {
      fail(JSON.stringify(lit));
    }
    pos += lit.length;
  }

  function tryConsume(lit) {
    if (startsWith(lit)) {
      pos += lit.length;
      return true;
    }
    return false;
  }

  function isIdentStart(ch) {
    return ch !== undefined && ((ch >= 'A' && ch <= 'Z') || (ch >= 'a' && ch <= 'z') || ch === '_');
  }

  function isIdentPart(ch) {
    return isIdentStart(ch) || (ch !== undefined && ch >= '0' && ch <= '9');
  }

  function tryKeyword(kw) {
    if (source.startsWith(kw, pos) && !isIdentPart(source[pos + kw.length])) {
      pos += kw.length;
      return true;
    }
    return false;
  }

  function parseWs() {
    while (pos < len) {
      const ch = source[pos];
      if (ch === ' ' || ch === '\t' || ch === '\n' || ch === '\r') {
        pos += 1;
        continue;
      }
      if (source.startsWith('//', pos)) {
        pos += 2;
        while (pos < len && source[pos] !== '\n') {
          pos += 1;
        }
        if (pos < len && source[pos] === '\n') {
          pos += 1;
        }
        continue;
      }
      break;
    }
  }

  function parseNl() {
    if (source[pos] !== '\n') {
      fail('newline (\\n)');
    }
    while (pos < len && source[pos] === '\n') {
      pos += 1;
    }
  }

  function parseIdent(allowBuiltInGeneric = false) {
    if (!isIdentStart(source[pos])) {
      fail('identifier');
    }
    const start = pos;
    pos += 1;
    while (pos < len && isIdentPart(source[pos])) {
      pos += 1;
    }
    const word = source.slice(start, pos);
    if (!allowBuiltInGeneric && RESERVED_KEYWORDS.has(word)) {
      pos = start;
      fail(`non-reserved identifier (found reserved keyword "${word}")`);
    }
    return word;
  }

  function parseQIdent() {
    let out = parseIdent();
    while (tryConsume('.')) {
      out += `.${parseIdent()}`;
    }
    return out;
  }

  function isNumberAt(idx) {
    let i = idx;
    if (source[i] === '-') {
      i += 1;
    }
    const ch = source[i];
    return ch !== undefined && ch >= '0' && ch <= '9';
  }

  function parseNumber() {
    const start = pos;
    if (source[pos] === '-') {
      pos += 1;
    }
    if (source[pos] === '0') {
      pos += 1;
    } else if (source[pos] >= '1' && source[pos] <= '9') {
      pos += 1;
      while (pos < len && source[pos] >= '0' && source[pos] <= '9') {
        pos += 1;
      }
    } else {
      fail('number');
    }
    if (source[pos] === '.') {
      if (!(source[pos + 1] >= '0' && source[pos + 1] <= '9')) {
        // Do not consume '..' range operator as decimal point
        return source.slice(start, pos);
      }
      pos += 1;
      while (pos < len && source[pos] >= '0' && source[pos] <= '9') {
        pos += 1;
      }
    }
    return source.slice(start, pos);
  }

  function parseString() {
    consume('"');
    while (pos < len && source[pos] !== '"') {
      const ch = source[pos];
      if (ch === '\n' || ch === '\r') {
        fail('closing quote before newline');
      }
      if (ch === '\\') {
        pos += 1;
        const esc = source[pos];
        if (!esc || !'"\\/bfnrtu'.includes(esc)) {
          fail('valid string escape (\\"\\\\/bfnrtu)');
        }
        pos += 1;
      } else {
        pos += 1;
      }
    }
    consume('"');
  }

  function parseLiteral() {
    if (tryKeyword('true') || tryKeyword('false')) {
      return;
    }
    if (source[pos] === '"') {
      parseString();
      return;
    }
    if (isNumberAt(pos)) {
      parseNumber();
      return;
    }
    fail('literal');
  }

  function parseAnnotations() {
    while (source[pos] === '@') {
      consume('@');
      parseIdent();
      if (tryConsume('(')) {
        parseString();
        consume(')');
      }
      parseWs();
    }
  }

  function peekSectionKeywordAfterNl() {
    const saved = pos;
    try {
      if (source[pos] !== '\n') {
        return null;
      }
      parseNl();
      if (startsWith('topology ')) {
        return 'topology';
      }
      parseAnnotations();
      if (startsWith('schema ')) {
        return 'schema';
      }
      if (startsWith('port ')) {
        return 'port';
      }
      if (startsWith('artifact ')) {
        return 'artifact';
      }
      return null;
    } catch {
      return null;
    } finally {
      pos = saved;
    }
  }

  function parseConstraint() {
    if (tryConsume('>=') || tryConsume('<=') || tryConsume('>') || tryConsume('<')) {
      parseNumber();
      return;
    }
    if (tryConsume('~')) {
      parseString();
      return;
    }
    parseNumber();
    consume('..');
    parseNumber();
  }

  function parseRefine() {
    consume('(');
    parseConstraint();
    while (tryConsume(', ')) {
      parseConstraint();
    }
    consume(')');
  }

  function parseInlineField() {
    parseIdent();
    consume(': ');
    parseTypeSpec();
    if (tryConsume(' = ')) {
      parseLiteral();
    }
  }

  function parseInlineFields() {
    parseInlineField();
    while (tryConsume(', ')) {
      parseInlineField();
    }
  }

  function parseVariantDecl() {
    parseIdent();
    if (tryConsume('(')) {
      parseInlineFields();
      consume(')');
    }
  }

  function parseTypeSpec() {
    if (tryKeyword('str') || tryKeyword('int') || tryKeyword('dec')) {
      if (source[pos] === '(') {
        parseRefine();
      }
      return;
    }
    if (
      tryKeyword('bool') ||
      tryKeyword('uuid') ||
      tryKeyword('time') ||
      tryKeyword('bytes') ||
      tryKeyword('unit')
    ) {
      return;
    }
    if (startsWith('list[') || startsWith('opt[') || startsWith('page[')) {
      parseIdent();
      consume('[');
      parseTypeSpec();
      consume(']');
      return;
    }
    if (tryConsume('map[')) {
      parseTypeSpec();
      consume(', ');
      parseTypeSpec();
      consume(']');
      return;
    }
    if (tryConsume('pick[') || tryConsume('omit[')) {
      parseIdent();
      consume(', ');
      parseIdent();
      while (tryConsume(', ')) {
        parseIdent();
      }
      consume(']');
      return;
    }
    if (tryConsume('extend[')) {
      parseTypeSpec();
      consume(', {');
      parseInlineFields();
      consume('}]');
      return;
    }
    if (tryConsume('enum[')) {
      parseIdent();
      while (tryConsume(', ')) {
        parseIdent();
      }
      consume(']');
      return;
    }
    if (tryConsume('union { ')) {
      parseVariantDecl();
      while (tryConsume(', ')) {
        parseVariantDecl();
      }
      consume(' }');
      return;
    }
    if (tryConsume('{')) {
      if (source[pos] !== '}') {
        parseInlineFields();
      }
      consume('}');
      return;
    }
    parseIdent();
    if (tryConsume('[')) {
      parseTypeSpec();
      while (tryConsume(', ')) {
        parseTypeSpec();
      }
      consume(']');
    }
  }

  function parseFieldDecl() {
    parseAnnotations();
    parseIdent();
    consume(': ');
    parseTypeSpec();
    if (tryConsume(' = ')) {
      parseLiteral();
    }
  }

  function parseSchemaBlock() {
    parseAnnotations();
    consume('schema ');
    parseIdent();
    if (tryConsume(' = ')) {
      parseTypeSpec();
    } else {
      consume(' {\n');
      consume('  ');
      parseFieldDecl();
      while (tryConsume(',\n  ')) {
        parseFieldDecl();
      }
      consume('\n}');
    }
  }

  function parseParamList() {
    parseAnnotations();
    parseIdent();
    consume(': ');
    parseTypeSpec();
    while (tryConsume(', ')) {
      parseAnnotations();
      parseIdent();
      consume(': ');
      parseTypeSpec();
    }
  }

  function parsePortOp() {
    consume('op ');
    parseIdent();
    if (tryConsume('[')) {
      parseIdent();
      while (tryConsume(', ')) {
        parseIdent();
      }
      consume(']');
    }
    consume('(');
    if (source[pos] !== ')') {
      parseParamList();
    }
    consume(') -> ');
    parseTypeSpec();
    if (tryConsume(' ! ')) {
      parseVariantDecl();
      while (tryConsume(' | ')) {
        parseVariantDecl();
      }
    }
  }

  function parsePortBlock() {
    parseAnnotations();
    consume('port ');
    parseIdent();
    if (tryConsume(' from ')) {
      parseString();
    }
    consume(' {\n');
    consume('  ');
    parsePortOp();
    while (tryConsume('\n  ')) {
      parsePortOp();
    }
    consume('\n}');
  }

  function parsePattern() {
    if (tryKeyword('_')) {
      return;
    }
    if (
      tryKeyword('true') ||
      tryKeyword('false') ||
      source[pos] === '"' ||
      isNumberAt(pos)
    ) {
      if (source[pos] === '"') {
        parseString();
      } else if (isNumberAt(pos)) {
        parseNumber();
      }
      return;
    }
    parseIdent();
    if (tryConsume('(')) {
      if (source[pos] !== ')') {
        if (!tryKeyword('_')) {
          parseIdent();
        }
        while (tryConsume(', ')) {
          if (!tryKeyword('_')) {
            parseIdent();
          }
        }
      }
      consume(')');
    }
  }

  function parseArgList() {
    parseExpr();
    while (tryConsume(', ')) {
      parseExpr();
    }
  }

  function parseRecordExpr() {
    if (tryConsume('...')) {
      parseExpr();
      while (tryConsume(', ')) {
        parseIdent();
        consume(': ');
        parseExpr();
      }
      return;
    }
    parseIdent();
    consume(': ');
    parseExpr();
    while (tryConsume(', ')) {
      parseIdent();
      consume(': ');
      parseExpr();
    }
  }

  function parsePrimary() {
    if (tryConsume('if ')) {
      parseExpr();
      consume(' then ');
      parseExpr();
      consume(' else ');
      parseExpr();
      return;
    }
    if (tryConsume('match ')) {
      parseExpr();
      consume(' { ');
      consume('| ');
      parsePattern();
      consume(' -> ');
      parseExpr();
      while (startsWith(' | ')) {
        consume(' | ');
        parsePattern();
        consume(' -> ');
        parseExpr();
      }
      consume(' }');
      return;
    }
    if (tryConsume('fn(')) {
      if (source[pos] !== ')') {
        parseParamList();
      }
      consume(') -> ');
      parseExpr();
      return;
    }
    if (tryKeyword('true') || tryKeyword('false')) {
      return;
    }
    if (source[pos] === '"') {
      parseString();
      return;
    }
    if (isNumberAt(pos)) {
      parseNumber();
      return;
    }
    if (tryConsume('(')) {
      parseExpr();
      consume(')');
      return;
    }
    if (tryConsume('{')) {
      if (source[pos] !== '}') {
        parseRecordExpr();
      }
      consume('}');
      return;
    }
    if (tryConsume('[')) {
      if (source[pos] !== ']') {
        parseArgList();
      }
      consume(']');
      return;
    }
    parseIdent();
  }

  function parsePostfixExpr() {
    parsePrimary();
    while (pos < len) {
      if (tryConsume('.')) {
        parseIdent(true);
      } else if (tryConsume('[')) {
        parseTypeSpec();
        while (tryConsume(', ')) {
          parseTypeSpec();
        }
        consume(']');
      } else if (tryConsume('(')) {
        if (source[pos] !== ')') {
          parseArgList();
        }
        consume(')');
      } else {
        break;
      }
    }
  }

  function parseUnaryExpr() {
    if (source[pos] === '!') {
      pos += 1;
      parseUnaryExpr();
      return;
    }
    if (source[pos] === '-' && !isNumberAt(pos)) {
      pos += 1;
      parseUnaryExpr();
      return;
    }
    parsePostfixExpr();
  }

  function parseMulExpr() {
    parseUnaryExpr();
    while (tryConsume(' * ') || tryConsume(' / ') || tryConsume(' % ')) {
      parseUnaryExpr();
    }
  }

  function parseAddExpr() {
    parseMulExpr();
    while (tryConsume(' + ') || tryConsume(' - ')) {
      parseMulExpr();
    }
  }

  function parseCmpExpr() {
    parseAddExpr();
    if (
      tryConsume(' == ') ||
      tryConsume(' != ') ||
      tryConsume(' <= ') ||
      tryConsume(' < ') ||
      tryConsume(' >= ') ||
      tryConsume(' > ')
    ) {
      parseAddExpr();
    }
  }

  function parseAndExpr() {
    parseCmpExpr();
    while (tryConsume(' && ')) {
      parseCmpExpr();
    }
  }

  function parseOrExpr() {
    parseAndExpr();
    while (tryConsume(' || ')) {
      parseAndExpr();
    }
  }

  function parseExpr() {
    parseOrExpr();
  }

  function parseArtifactBlock() {
    parseAnnotations();
    consume('artifact ');
    parseQIdent();
    consume(' [');
    if (source[pos] !== ']') {
      parseIdent();
      while (tryConsume(', ')) {
        parseIdent();
      }
    }
    consume('] -> ');
    parseTypeSpec();
    consume(' {\n');

    if (tryConsume('  on ')) {
      if (tryConsume('http ')) {
        if (
          !tryConsume('GET ') &&
          !tryConsume('POST ') &&
          !tryConsume('PUT ') &&
          !tryConsume('DELETE ') &&
          !tryConsume('PATCH ')
        ) {
          fail('HTTP method (GET|POST|PUT|DELETE|PATCH)');
        }
        parseString();
      } else {
        consume('call(');
        if (source[pos] !== ')') {
          parseParamList();
        }
        consume(')');
      }
      consume('\n');
    }

    while (startsWith('  req ') || startsWith('  ens ') || startsWith('  inv ')) {
      pos += 6;
      parseExpr();
      consume('\n');
    }

    while (!startsWith('  emit ')) {
      if (pos >= len || startsWith('}')) {
        fail('"  emit "');
      }
      consume('  ');
      parseIdent();
      consume(' = ');
      if (tryConsume('guard ')) {
        parseExpr();
        consume(' else ');
        parseIdent();
      } else {
        parseExpr();
      }
      consume('\n');
      while (tryConsume('    | ')) {
        parsePattern();
        consume(' -> ');
        parseExpr();
        consume('\n');
      }
    }

    consume('  emit ');
    parseExpr();
    consume('\n}');
  }

  function parseTopologyBlock() {
    consume('topology ');
    parseIdent();
    consume(' {\n');

    function parseTopoStmt() {
      if (tryConsume('target ')) {
        parseString();
        return;
      }
      if (tryConsume('serve [')) {
        parseQIdent();
        while (tryConsume(', ')) {
          parseQIdent();
        }
        consume(']');
        return;
      }
      consume('bind ');
      parseIdent();
      consume(' = ');
      parseExpr();
    }

    consume('  ');
    parseTopoStmt();
    while (tryConsume('\n  ')) {
      parseTopoStmt();
    }
    consume('\n}');
  }

  try {
    parseWs();
    consume('module ');
    parseIdent();

    while (peekSectionKeywordAfterNl() === 'schema') {
      parseNl();
      parseSchemaBlock();
    }
    while (peekSectionKeywordAfterNl() === 'port') {
      parseNl();
      parsePortBlock();
    }
    while (peekSectionKeywordAfterNl() === 'artifact') {
      parseNl();
      parseArtifactBlock();
    }
    while (peekSectionKeywordAfterNl() === 'topology') {
      parseNl();
      parseTopologyBlock();
    }

    parseWs();
    if (pos !== len) {
      fail('end of file (canonical section order: module -> schema* -> port* -> artifact* -> topology*)');
    }
    return { valid: true, error: null };
  } catch (err) {
    return { valid: false, error: err.message };
  }
}

function measureFile(absPath, relLabel, kind, tokenizerSuite, checkGbnf = false) {
  const buffer = fs.readFileSync(absPath);
  const text = buffer.toString('utf8');
  const gbnf = checkGbnf ? validateRosettaGbnf(text, relLabel) : null;
  return {
    label: relLabel,
    path: absPath,
    kind,
    bytes: buffer.byteLength,
    lines: countLines(text),
    tokens: tokenizerSuite.countTokens(text),
    gbnfValid: gbnf ? gbnf.valid : null,
    gbnfError: gbnf ? gbnf.error : null
  };
}

function parsePatchesNdjson(absPath, tokenizerSuite) {
  const rawText = fs.readFileSync(absPath, 'utf8');
  if (rawText.includes('\r')) {
    throw new Error(`Patch file contains CR (\\r); expected strict LF NDJSON: ${absPath}`);
  }
  const rawLines = rawText
    .split('\n')
    .map((l) => l.trim())
    .filter((l) => l.length > 0);

  const operations = [];
  const seenOps = new Set();

  rawLines.forEach((line, idx) => {
    let parsed;
    try {
      parsed = JSON.parse(line);
    } catch (err) {
      throw new Error(`Invalid JSON on line ${idx + 1} of ${absPath}: ${err.message}`);
    }
    if (!parsed || typeof parsed.op !== 'string') {
      throw new Error(`Missing string "op" field on line ${idx + 1} of ${absPath}`);
    }
    seenOps.add(parsed.op);
    const target = parsed.artifact
      ? `${parsed.artifact}#${parsed.node ?? '*'}`
      : parsed.schema
        ? `${parsed.schema}.${parsed.field ?? '*'}`
        : parsed.topology
          ? `${parsed.topology}:${parsed.port ?? '*'}`
          : 'module';

    operations.push({
      index: idx + 1,
      op: parsed.op,
      target,
      bytes: Buffer.byteLength(line, 'utf8'),
      tokens: tokenizerSuite.countTokens(line)
    });
  });

  const missingRequiredOps = REQUIRED_PATCH_OPS.filter((op) => !seenOps.has(op));
  return {
    operations,
    missingRequiredOps,
    allRequiredOpsCovered: missingRequiredOps.length === 0
  };
}

function loadExternalEnvelopes(envelopesPath) {
  const absPath = path.resolve(process.cwd(), envelopesPath);
  if (!fs.existsSync(absPath) || !fs.statSync(absPath).isFile()) {
    throw new Error(`--envelopes file not found: ${absPath}`);
  }
  const raw = fs.readFileSync(absPath, 'utf8').trim();
  if (raw.length === 0) {
    throw new Error(`--envelopes file is empty: ${absPath}`);
  }

  // Try whole-file JSON first (array, wrapper object, or single envelope)
  try {
    const whole = JSON.parse(raw);
    const arr = Array.isArray(whole)
      ? whole
      : Array.isArray(whole.envelopes)
        ? whole.envelopes
        : Array.isArray(whole.diagnostics)
          ? whole.diagnostics
          : [whole];

    return arr.map((item, idx) => {
      const envObj = item && typeof item === 'object' && item.envelope && typeof item.envelope === 'object'
        ? item.envelope
        : item;
      const serialized = JSON.stringify(envObj);
      return {
        id: item?.id ?? `EXT-${idx + 1}`,
        scenario: item?.scenario ?? `External envelope #${idx + 1}`,
        envelope: envObj,
        serialized
      };
    });
  } catch {
    // Fallback to JSONL / NDJSON or structured log lines containing JSON envelopes
    const lines = raw.split(/\r?\n/).map((l) => l.trim()).filter((l) => l.length > 0);
    const loaded = [];
    lines.forEach((line, idx) => {
      const braceStart = line.indexOf('{');
      if (braceStart === -1) {
        return;
      }
      const candidate = line.slice(braceStart);
      try {
        const parsed = JSON.parse(candidate);
        if (parsed && typeof parsed === 'object' && ('stage' in parsed || 'envelope' in parsed)) {
          const envObj = parsed.envelope && typeof parsed.envelope === 'object' ? parsed.envelope : parsed;
          const serialized = parsed.envelope ? JSON.stringify(envObj) : candidate;
          loaded.push({
            id: parsed.id ?? `EXT-${loaded.length + 1}`,
            scenario: parsed.scenario ?? `Line ${idx + 1}`,
            envelope: envObj,
            serialized
          });
        }
      } catch {
        // Ignore non-JSON log lines when scanning mixed server logs
      }
    });

    if (loaded.length === 0) {
      throw new Error(`No valid UnifiedDiagnosticEnvelope JSON objects found in: ${absPath}`);
    }
    return loaded;
  }
}

function evaluateEnvelope(sample, tokenizerSuite) {
  const serialized = sample.serialized ?? JSON.stringify(sample.envelope);
  const env = sample.envelope;
  const bytes = Buffer.byteLength(serialized, 'utf8');
  const lines = countLines(serialized);
  const tokens = tokenizerSuite.countTokens(serialized);
  const violations = [];

  if (lines !== 1) {
    violations.push(`expected single-line envelope (lines=1), got ${lines}`);
  }
  if (!env || typeof env !== 'object') {
    violations.push('envelope is not a JSON object');
  } else {
    if (!VALID_STAGES.has(env.stage)) {
      violations.push(`invalid stage "${env.stage}"`);
    }
    if (!VALID_CODES.has(env.code)) {
      violations.push(`invalid code "${env.code}"`);
    }
    if (!env.origin || (typeof env.origin !== 'string' && typeof env.origin !== 'object')) {
      violations.push('missing origin');
    }
  }

  if (/java\.lang\.|org\.springframework\.|org\.hibernate\.|\n\s*at\s+/i.test(serialized)) {
    violations.push('leaks raw JVM/framework stack trace markers');
  }

  const withinBudgetByTokenizer = {};
  for (const id of TOKENIZER_IDS) {
    const count = tokens[id];
    const ok = count >= ENVELOPE_TOKEN_MIN && count <= ENVELOPE_TOKEN_MAX;
    withinBudgetByTokenizer[id] = ok;
    if (!ok) {
      violations.push(`${id}=${count} outside [${ENVELOPE_TOKEN_MIN}..${ENVELOPE_TOKEN_MAX}]`);
    }
  }

  return {
    id: sample.id,
    scenario: sample.scenario,
    stage: env?.stage ?? 'UNKNOWN',
    code: env?.code ?? 'UNKNOWN',
    origin: typeof env?.origin === 'string' ? env.origin : JSON.stringify(env?.origin ?? null),
    serialized,
    bytes,
    lines,
    tokens,
    withinBudgetByTokenizer,
    pass: violations.length === 0,
    violations
  };
}

function auditSingleTokenPrimitives(tokenizerSuite) {
  const keywords = [
    'module', 'schema', 'port', 'artifact', 'topology', 'enum', 'union',
    'op', 'from', 'on', 'http', 'call', 'req', 'ens', 'inv', 'guard',
    'else', 'emit', 'bind', 'target', 'serve', 'if', 'then', 'match', 'fn'
  ];
  const primitiveTypes = [
    'str', 'int', 'dec', 'bool', 'uuid', 'time', 'bytes', 'unit',
    'list', 'opt', 'map', 'page', 'pick', 'omit', 'extend'
  ];

  const items = [...keywords, ...primitiveTypes].map((lexeme) => {
    // Measure both bare lexeme and space-prefixed contextual token (as seen inside code)
    const bare = tokenizerSuite.countTokens(lexeme);
    const contextual = tokenizerSuite.countTokens(` ${lexeme}`);
    return {
      lexeme,
      bare,
      contextual,
      singleTokenContextualAll: TOKENIZER_IDS.every((id) => contextual[id] === 1)
    };
  });

  return {
    totalChecked: items.length,
    singleTokenContextualCount: items.filter((i) => i.singleTokenContextualAll).length,
    items
  };
}

function main() {
  const { options } = parseCliArgs(process.argv.slice(2), [
    'envelopes',
    'grammar',
    'fixture',
    'patches',
    'out'
  ]);

  if (options.help) {
    printUsage();
    process.exit(0);
  }

  const { repoRoot } = resolveMetricRoots(import.meta.url);
  const tokenizerSuite = loadTokenizers();

  const grammarPath = options.grammar
    ? path.resolve(process.cwd(), String(options.grammar))
    : path.join(repoRoot, 'compiler', 'src', 'main', 'resources', 'grammar', 'rosetta-v0.1.gbnf');

  const validFixturePath = options.fixture
    ? path.resolve(process.cwd(), String(options.fixture))
    : path.join(repoRoot, 'compiler', 'src', 'test', 'resources', 'fixtures', 'valid', 'minimal_service.ros');

  const patchesPath = options.patches
    ? path.resolve(process.cwd(), String(options.patches))
    : path.join(repoRoot, 'compiler', 'src', 'test', 'resources', 'fixtures', 'patches', 'mnt_sample.ndjson');

  const invalidFixturesDir = path.join(repoRoot, 'compiler', 'src', 'test', 'resources', 'fixtures', 'invalid');

  const outPath = options.out
    ? path.resolve(process.cwd(), String(options.out))
    : path.join(repoRoot, 'bench-out', 'm2-tokenomics-audit.json');

  for (const requiredPath of [grammarPath, validFixturePath, patchesPath]) {
    if (!fs.existsSync(requiredPath)) {
      throw new Error(`Required M2 artifact missing: ${requiredPath}`);
    }
  }

  const measuredArtifacts = [
    measureFile(grammarPath, 'rosetta-v0.1.gbnf', 'grammar_gbnf', tokenizerSuite, false),
    measureFile(validFixturePath, 'valid/minimal_service.ros', 'valid_ros', tokenizerSuite, true),
    measureFile(patchesPath, 'patches/mnt_sample.ndjson', 'patches_ndjson', tokenizerSuite, false)
  ];

  if (fs.existsSync(invalidFixturesDir) && fs.statSync(invalidFixturesDir).isDirectory()) {
    const invalidFiles = fs.readdirSync(invalidFixturesDir)
      .filter((f) => f.endsWith('.ros'))
      .sort();
    for (const fileName of invalidFiles) {
      measuredArtifacts.push(
        measureFile(
          path.join(invalidFixturesDir, fileName),
          `invalid/${fileName}`,
          'negative_ros',
          tokenizerSuite,
          true
        )
      );
    }
  }

  const patchAudit = parsePatchesNdjson(patchesPath, tokenizerSuite);

  const envelopeSource = options.envelopes ? String(options.envelopes) : 'builtin:representative-m2-corpus';
  const rawEnvelopeSamples = options.envelopes
    ? loadExternalEnvelopes(String(options.envelopes))
    : REPRESENTATIVE_M2_ENVELOPES;

  const evaluatedEnvelopes = rawEnvelopeSamples.map((s) => evaluateEnvelope(s, tokenizerSuite));
  const lexicalAudit = auditSingleTokenPrimitives(tokenizerSuite);

  // Compute FLT-1 + FLT-2 diagnostic comparison when present
  const flt1 = evaluatedEnvelopes.find((e) => e.id === 'FLT-1');
  const flt2 = evaluatedEnvelopes.find((e) => e.id === 'FLT-2');
  let diagnosticComparisonVsBaselineM1 = null;
  if (flt1 && flt2) {
    const rosettaFlt12Tokens = emptyTokenCounts();
    addTokenCounts(rosettaFlt12Tokens, flt1.tokens);
    addTokenCounts(rosettaFlt12Tokens, flt2.tokens);
    const reductionPct = {};
    for (const id of TOKENIZER_IDS) {
      const base = BASELINE_M1_DIAGNOSTIC_BLOAT.flt1_plus_flt2.tokens[id];
      const ros = rosettaFlt12Tokens[id];
      reductionPct[id] = Number((((ros - base) / base) * 100).toFixed(2));
    }
    diagnosticComparisonVsBaselineM1 = {
      baselineJavaSpringFlt1PlusFlt2: BASELINE_M1_DIAGNOSTIC_BLOAT.flt1_plus_flt2,
      rosettaFlt1PlusFlt2: {
        lines: flt1.lines + flt2.lines,
        bytes: flt1.bytes + flt2.bytes,
        tokens: rosettaFlt12Tokens
      },
      tokenDeltaPct: reductionPct
    };
  }

  const gbnfFailures = measuredArtifacts.filter((a) => a.gbnfValid === false);
  const envelopeFailures = evaluatedEnvelopes.filter((e) => !e.pass);
  const overallPass =
    gbnfFailures.length === 0 &&
    patchAudit.allRequiredOpsCovered &&
    evaluatedEnvelopes.length > 0 &&
    envelopeFailures.length === 0;

  const report = {
    schemaVersion: '0.2.0',
    milestone: 'M2',
    generatedAtUtc: new Date().toISOString(),
    overallStatus: overallPass ? 'PASS' : 'FAIL',
    tokenizers: tokenizerSuite.metadata,
    gates: {
      gbnfFixtureConformance: {
        status: gbnfFailures.length === 0 ? 'PASS' : 'FAIL',
        checkedFixtures: measuredArtifacts.filter((a) => a.gbnfValid !== null).length,
        failures: gbnfFailures.map((f) => ({ label: f.label, error: f.gbnfError }))
      },
      atomicPatchCoverage: {
        status: patchAudit.allRequiredOpsCovered ? 'PASS' : 'FAIL',
        requiredOps: REQUIRED_PATCH_OPS,
        missingOps: patchAudit.missingRequiredOps,
        operationCount: patchAudit.operations.length
      },
      diagnosticEnvelopeBudget: {
        status: envelopeFailures.length === 0 ? 'PASS' : 'FAIL',
        minTokens: ENVELOPE_TOKEN_MIN,
        maxTokens: ENVELOPE_TOKEN_MAX,
        source: envelopeSource,
        checkedEnvelopes: evaluatedEnvelopes.length,
        failures: envelopeFailures.map((f) => ({ id: f.id, violations: f.violations }))
      }
    },
    artifacts: measuredArtifacts,
    patches: patchAudit.operations,
    envelopes: evaluatedEnvelopes,
    lexicalPrimitivesAudit: {
      totalChecked: lexicalAudit.totalChecked,
      singleTokenContextualCount: lexicalAudit.singleTokenContextualCount
    },
    diagnosticComparisonVsBaselineM1
  };

  fs.mkdirSync(path.dirname(outPath), { recursive: true });
  fs.writeFileSync(outPath, `${JSON.stringify(report, null, 2)}\n`, 'utf8');

  console.log('\nRosetta M2 Multi-Tokenizer Grammar, Fixture & Diagnostic Envelope Audit');
  console.log(`Status: ${report.overallStatus} | Tokenizers: ${TOKENIZER_IDS.join(', ')}\n`);

  const artHeaders = ['Artifact / Fixture', 'Kind', 'GBNF', 'Lines', 'Bytes', 'o200k_base', 'cl100k_base', 'gemma_sp'];
  const artRows = measuredArtifacts.map((a) => [
    a.label,
    a.kind,
    a.gbnfValid === null ? 'N/A' : (a.gbnfValid ? 'PASS' : 'FAIL'),
    formatInt(a.lines),
    formatInt(a.bytes),
    formatInt(a.tokens.o200k_base),
    formatInt(a.tokens.cl100k_base),
    formatInt(a.tokens.gemma_sentencepiece)
  ]);
  console.log(renderAsciiTable(artHeaders, artRows, new Set([3, 4, 5, 6, 7])));

  console.log('\nAtomic Node-Addressed Patch Operations (mnt_sample.ndjson):');
  const patchHeaders = ['#', 'Operation', 'Target', 'Bytes', 'o200k_base', 'cl100k_base', 'gemma_sp'];
  const patchRows = patchAudit.operations.map((p) => [
    String(p.index),
    p.op,
    p.target,
    formatInt(p.bytes),
    formatInt(p.tokens.o200k_base),
    formatInt(p.tokens.cl100k_base),
    formatInt(p.tokens.gemma_sentencepiece)
  ]);
  console.log(renderAsciiTable(patchHeaders, patchRows, new Set([0, 3, 4, 5, 6])));

  console.log(`\nUnifiedDiagnosticEnvelope Token Budget Gate ([${ENVELOPE_TOKEN_MIN}..${ENVELOPE_TOKEN_MAX}] tokens across all 3 tokenizers | source: ${envelopeSource}):`);
  const envHeaders = ['ID', 'Stage', 'Code', 'Origin', 'Bytes', 'o200k_base', 'cl100k_base', 'gemma_sp', 'Gate [40..100]'];
  const envRows = evaluatedEnvelopes.map((e) => [
    e.id,
    e.stage,
    e.code,
    e.origin,
    formatInt(e.bytes),
    formatInt(e.tokens.o200k_base),
    formatInt(e.tokens.cl100k_base),
    formatInt(e.tokens.gemma_sentencepiece),
    e.pass ? 'PASS' : `FAIL (${e.violations.join('; ')})`
  ]);
  console.log(renderAsciiTable(envHeaders, envRows, new Set([4, 5, 6, 7])));

  if (diagnosticComparisonVsBaselineM1) {
    const cmp = diagnosticComparisonVsBaselineM1;
    console.log(
      `\nDiagnostic Bloat Reduction (FLT-1 + FLT-2 vs Baseline #1 Java/Spring): ` +
      `o200k_base ${formatInt(cmp.rosettaFlt1PlusFlt2.tokens.o200k_base)} vs ${formatInt(cmp.baselineJavaSpringFlt1PlusFlt2.tokens.o200k_base)} (${cmp.tokenDeltaPct.o200k_base}%), ` +
      `cl100k_base ${formatInt(cmp.rosettaFlt1PlusFlt2.tokens.cl100k_base)} vs ${formatInt(cmp.baselineJavaSpringFlt1PlusFlt2.tokens.cl100k_base)} (${cmp.tokenDeltaPct.cl100k_base}%), ` +
      `gemma_sp ${formatInt(cmp.rosettaFlt1PlusFlt2.tokens.gemma_sentencepiece)} vs ${formatInt(cmp.baselineJavaSpringFlt1PlusFlt2.tokens.gemma_sentencepiece)} (${cmp.tokenDeltaPct.gemma_sentencepiece}%)`
    );
  }

  console.log(`\nAudit report written to: ${outPath}`);

  if (!overallPass) {
    if (gbnfFailures.length > 0) {
      for (const f of gbnfFailures) {
        console.error(`GBNF Failure: ${f.gbnfError}`);
      }
    }
    if (!patchAudit.allRequiredOpsCovered) {
      console.error(`Patch Coverage Failure: missing ops ${patchAudit.missingRequiredOps.join(', ')}`);
    }
    if (envelopeFailures.length > 0) {
      for (const f of envelopeFailures) {
        console.error(`Envelope Failure [${f.id}]: ${f.violations.join('; ')}`);
      }
    }
    process.exit(1);
  }
}

const isEntrypoint = process.argv[1] && path.resolve(process.argv[1]) === path.resolve(fileURLToPath(import.meta.url));
if (isEntrypoint) {
  try {
    main();
  } catch (err) {
    console.error(`Error: ${err.message}`);
    process.exit(1);
  }
}
