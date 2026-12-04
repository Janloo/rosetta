import assert from 'node:assert/strict';
import crypto from 'node:crypto';
import fs from 'node:fs';
import path from 'node:path';

/**
 * Bench-02: ExpenseFlow External Black-Box Verification Suite ("Human at the Terminals").
 * Identical test harness executed unmodified against all 4 runtime targets:
 *   1) java-spring   (Java 21 + Spring Boot 4.2.0 + H2)
 *   2) python-fastapi (Python 3.14 + FastAPI + Pydantic v2 + SQLite)
 *   3) rosetta-jvm   (Rosetta v0.2 Target #1 JVM 21 Loom + H2)
 *   4) rosetta-wasm  (Rosetta v0.2 Target #2 WASM/WIT + V8 + node:sqlite)
 *
 * Supports `--mode v1` (Phase A) and `--mode v2` (Phase B: CR-1 & CR-2).
 */

function parseMode(argv) {
  let mode = process.env.BENCH02_MODE || 'v1';
  for (let i = 0; i < argv.length; i += 1) {
    if (argv[i] === '--mode' && argv[i + 1]) {
      mode = argv[i + 1];
      i += 1;
    } else if (argv[i].startsWith('--mode=')) {
      mode = argv[i].slice('--mode='.length);
    }
  }
  if (mode !== 'v1' && mode !== 'v2') {
    throw new Error(`Unsupported Bench-02 mode '${mode}'. Expected 'v1' or 'v2'.`);
  }
  return mode;
}

const MODE = parseMode(process.argv.slice(2));
const BASE_URL = (process.env.BENCH01_BASE_URL || 'http://127.0.0.1:8080').replace(/\/+$/, '');
const EXPORT_DIR = process.env.BENCH01_EXPORT_DIR || '';
const REPORT_PATH = process.env.BENCH01_BLACKBOX_REPORT || '';

const UUID_RE = /^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$/i;
const SHA256_RE = /^[0-9a-f]{64}$/;
const ISO_TS_RE = /^\d{4}-\d{2}-\d{2}T\d{2}:\d{2}:\d{2}/;

const ALICE_IBAN = 'IT60X0542811101000000123456';
const BOB_IBAN = 'DE89370400440532013000';
const CAROL_IBAN = 'FR7630006000011234567890189';
const DAVE_IBAN = 'ES9121000418450200051332';
const REJECTED_IBAN_PROBE = 'BAD-IBAN-SECRET-PROBE-999';
const REJECTED_PASS_PROBE = 'Sh0rt!';

const FORBIDDEN_LEAK_PATTERNS = [
  /"iban"\s*:/i,
  /"passwordHash"\s*:/i,
  /"password_hash"\s*:/i,
  /"rejectedValue"\s*:/i,
  new RegExp(ALICE_IBAN),
  new RegExp(BOB_IBAN),
  new RegExp(CAROL_IBAN),
  new RegExp(DAVE_IBAN),
  new RegExp(REJECTED_IBAN_PROBE),
  new RegExp(REJECTED_PASS_PROBE),
  /AlicePass123!/,
  /BobApprover99!/,
  /CarolPass456!/,
  /DaveApprover77!/,
  /rosetta-expenseflow-m7-jwt-secret/i,
  /\bat\s+org\.springframework\./,
  /\bat\s+dev\.rosetta\./,
  /Traceback \(most recent call last\)/,
  /sqlite3\.[A-Za-z]+Error/,
  /java\.lang\.[A-Za-z]+Exception/,
  /\bSELECT\s+.+\s+FROM\s+/i,
  /\bINSERT\s+INTO\s+/i
];

const endpointsCovered = new Set();
const testResults = [];

function recordEndpoint(sig) {
  endpointsCovered.add(sig);
}

function assertZeroLeak(rawText, label) {
  for (const re of FORBIDDEN_LEAK_PATTERNS) {
    assert.ok(
      !re.test(rawText),
      `[GDPR/Zero-Leak] Forbidden pattern ${re} leaked in ${label}: ${rawText.slice(0, 320)}`
    );
  }
}

function assertApiErrorShape(body, expectedCode, expectedCategory, label) {
  assert.equal(typeof body, 'object', `${label}: error body must be JSON object`);
  assert.ok(body !== null, `${label}: error body must not be null`);
  assert.equal(body.code, expectedCode, `${label}: expected code=${expectedCode}, got ${JSON.stringify(body)}`);
  assert.equal(body.category, expectedCategory, `${label}: expected category=${expectedCategory}, got ${JSON.stringify(body)}`);
  assert.equal(typeof body.message, 'string', `${label}: message must be string`);
  assert.ok(body.message.length > 0, `${label}: message must be non-empty`);
  assert.ok(Array.isArray(body.fieldErrors), `${label}: fieldErrors must be array`);
  for (const fe of body.fieldErrors) {
    assert.equal(typeof fe.field, 'string', `${label}: fieldError.field must be string`);
    assert.equal(typeof fe.message, 'string', `${label}: fieldError.message must be string`);
    assert.equal(fe.input, undefined, `${label}: Pydantic 'input' must never leak in fieldErrors`);
    assert.equal(fe.rejectedValue, undefined, `${label}: Spring 'rejectedValue' must never leak in fieldErrors`);
  }
  assert.match(String(body.timestamp), ISO_TS_RE, `${label}: timestamp must be ISO-8601`);
  assert.equal(typeof body.path, 'string', `${label}: path must be string`);
}

function assertClaimShape(claim, label) {
  assert.match(String(claim.id), UUID_RE, `${label}: id must be UUID`);
  assert.match(String(claim.claimantId), UUID_RE, `${label}: claimantId must be UUID`);
  assert.match(String(claim.costCenterId), UUID_RE, `${label}: costCenterId must be UUID`);
  assert.equal(typeof claim.costCenterCode, 'string');
  assert.equal(typeof claim.title, 'string');
  assert.equal(typeof claim.category, 'string');
  assert.equal(typeof claim.amountCents, 'number');
  assert.ok(Number.isInteger(claim.amountCents));
  assert.equal(typeof claim.status, 'string');
  assert.ok(claim.approverId === null || UUID_RE.test(String(claim.approverId)));
  assert.ok(claim.decisionNote === null || typeof claim.decisionNote === 'string');
  assert.ok(Number.isInteger(claim.version) && claim.version >= 1);
  assert.match(String(claim.createdAt), ISO_TS_RE);
  assert.match(String(claim.updatedAt), ISO_TS_RE);
  // GDPR minimization: zero operator PII or IBAN on ExpenseClaim
  assert.equal(claim.iban, undefined);
  assert.equal(claim.email, undefined);
  assert.equal(claim.fullName, undefined);
  assert.equal(claim.passwordHash, undefined);
  if (MODE === 'v2') {
    assert.ok(Number.isInteger(claim.reimbursableCents), `${label}: v2 must include integer reimbursableCents`);
    assert.equal(typeof claim.voucherIssued, 'boolean', `${label}: v2 must include boolean voucherIssued`);
  }
}

function assertZeroTmpFiles(exportDir) {
  if (!exportDir || !fs.existsSync(exportDir)) return;
  const leftovers = fs.readdirSync(exportDir).filter((f) => f.endsWith('.tmp') || f.includes('.rosetta-'));
  assert.deepEqual(leftovers, [], `Orphan temporary files left in exportDir: ${leftovers.join(', ')}`);
}

async function req(
  method,
  urlPath,
  { body = undefined, token = null, authScheme = 'Bearer', rawBody = undefined, contentType = 'application/json' } = {}
) {
  const headers = {};
  if (token) {
    headers.Authorization = `${authScheme} ${token}`;
  }
  let payload;
  if (rawBody !== undefined) {
    if (contentType) headers['Content-Type'] = contentType;
    payload = rawBody;
  } else if (body !== undefined) {
    headers['Content-Type'] = contentType;
    payload = JSON.stringify(body);
  }
  const res = await fetch(`${BASE_URL}${urlPath}`, { method, headers, body: payload });
  const text = await res.text();
  assertZeroLeak(text, `${method} ${urlPath} (${res.status})`);
  let json = null;
  if (text.length > 0) {
    try {
      json = JSON.parse(text);
    } catch {
      json = null;
    }
  }
  return { status: res.status, headers: res.headers, text, json };
}

async function sleep(ms) {
  return new Promise((resolve) => setTimeout(resolve, ms));
}

async function runCase(name, fn) {
  const t0 = performance.now();
  try {
    await fn();
    const durationMs = Math.round((performance.now() - t0) * 100) / 100;
    testResults.push({ name, passed: true, durationMs });
    console.log(`  [PASS] ${name} (${durationMs} ms)`);
  } catch (err) {
    const durationMs = Math.round((performance.now() - t0) * 100) / 100;
    testResults.push({ name, passed: false, durationMs, error: err.message });
    console.error(`  [FAIL] ${name}: ${err.message}`);
    throw err;
  }
}

async function main() {
  const suiteStart = performance.now();
  const st = {};

  console.log(`[blackbox-bench02] Mode=${MODE} BASE_URL=${BASE_URL} EXPORT_DIR=${EXPORT_DIR || '(none)'}`);

  await runCase('01. GET /health returns 200 UP', async () => {
    recordEndpoint('GET /health');
    const r = await req('GET', '/health');
    assert.equal(r.status, 200);
    assert.equal(r.json?.status, 'UP');
  });

  await runCase('02. POST /api/operators registers operators, enforces 409 duplicate & 422 GDPR-clean validation', async () => {
    recordEndpoint('POST /api/operators');
    const rAlice = await req('POST', '/api/operators', {
      body: {
        email: 'alice@expenseflow.io',
        fullName: 'Alice Rossi',
        role: 'EMPLOYEE',
        iban: ALICE_IBAN,
        password: 'AlicePass123!'
      }
    });
    assert.equal(rAlice.status, 201, rAlice.text);
    assert.match(String(rAlice.json.id), UUID_RE);
    assert.equal(rAlice.json.email, 'alice@expenseflow.io');
    assert.equal(rAlice.json.fullName, 'Alice Rossi');
    assert.equal(rAlice.json.role, 'EMPLOYEE');
    assert.ok(typeof rAlice.json.token === 'string' && rAlice.json.token.length > 20);
    assert.equal(rAlice.json.iban, undefined);
    assert.equal(rAlice.json.passwordHash, undefined);
    st.aliceId = rAlice.json.id;
    st.aliceToken = rAlice.json.token;

    const rBob = await req('POST', '/api/operators', {
      body: {
        email: 'bob@expenseflow.io',
        fullName: 'Bob Verdi',
        role: 'APPROVER',
        iban: BOB_IBAN,
        password: 'BobApprover99!'
      }
    });
    assert.equal(rBob.status, 201, rBob.text);
    assert.equal(rBob.json.role, 'APPROVER');
    st.bobId = rBob.json.id;
    st.bobToken = rBob.json.token;

    const rCarol = await req('POST', '/api/operators', {
      body: {
        email: 'carol@expenseflow.io',
        fullName: 'Carol Bianchi',
        role: 'EMPLOYEE',
        iban: CAROL_IBAN,
        password: 'CarolPass456!'
      }
    });
    assert.equal(rCarol.status, 201, rCarol.text);
    st.carolId = rCarol.json.id;
    st.carolToken = rCarol.json.token;

    const rDave = await req('POST', '/api/operators', {
      body: {
        email: 'dave@expenseflow.io',
        fullName: 'Dave Neri',
        role: 'APPROVER',
        iban: DAVE_IBAN,
        password: 'DaveApprover77!'
      }
    });
    assert.equal(rDave.status, 201, rDave.text);
    st.daveId = rDave.json.id;
    st.daveToken = rDave.json.token;

    // Duplicate email -> 409 DUPLICATE_OPERATOR
    const rDup = await req('POST', '/api/operators', {
      body: {
        email: 'alice@expenseflow.io',
        fullName: 'Alice Clone',
        role: 'EMPLOYEE',
        iban: ALICE_IBAN,
        password: 'AlicePass123!'
      }
    });
    assert.equal(rDup.status, 409);
    assertApiErrorShape(rDup.json, 'DUPLICATE_OPERATOR', 'DB_CONSTRAINT', 'duplicate operator');

    // Invalid IBAN & short password -> 422 VALIDATION_ERROR without echoing sensitive values
    const rInvalid = await req('POST', '/api/operators', {
      body: {
        email: 'not-an-email',
        fullName: '   ',
        role: 'EMPLOYEE',
        iban: REJECTED_IBAN_PROBE,
        password: REJECTED_PASS_PROBE
      }
    });
    assert.equal(rInvalid.status, 422);
    assertApiErrorShape(rInvalid.json, 'VALIDATION_ERROR', 'VALIDATION', 'invalid operator');
    assert.ok(rInvalid.json.fieldErrors.length >= 3);

    // Unknown JSON property -> 422 VALIDATION_ERROR
    const rExtra = await req('POST', '/api/operators', {
      body: {
        email: 'extra@expenseflow.io',
        fullName: 'Extra Field',
        role: 'EMPLOYEE',
        iban: ALICE_IBAN,
        password: 'AlicePass123!',
        isAdmin: true
      }
    });
    assert.equal(rExtra.status, 422);
    assertApiErrorShape(rExtra.json, 'VALIDATION_ERROR', 'VALIDATION', 'unknown field');
  });

  await runCase('03. POST /api/auth/login verifies credentials, issues JWT & rejects bad credentials with 401', async () => {
    recordEndpoint('POST /api/auth/login');
    const rOk = await req('POST', '/api/auth/login', {
      body: { email: 'alice@expenseflow.io', password: 'AlicePass123!' }
    });
    assert.equal(rOk.status, 200);
    assert.equal(rOk.json.id, st.aliceId);
    assert.equal(rOk.json.iban, undefined);
    assert.equal(rOk.json.passwordHash, undefined);
    st.aliceToken = rOk.json.token;

    const rWrongPw = await req('POST', '/api/auth/login', {
      body: { email: 'alice@expenseflow.io', password: 'WrongPassword99!' }
    });
    assert.equal(rWrongPw.status, 401);
    assertApiErrorShape(rWrongPw.json, 'INVALID_CREDENTIALS', 'SECURITY', 'wrong password');

    const rUnknown = await req('POST', '/api/auth/login', {
      body: { email: 'nobody@expenseflow.io', password: 'AlicePass123!' }
    });
    assert.equal(rUnknown.status, 401);
    assertApiErrorShape(rUnknown.json, 'INVALID_CREDENTIALS', 'SECURITY', 'unknown email');
  });

  await runCase('04. Cost Centers RBAC (401/403/201/409) & deterministic paginated GET (code ASC)', async () => {
    recordEndpoint('POST /api/cost-centers');
    recordEndpoint('GET /api/cost-centers');

    // Unauthenticated -> 401
    const rNoAuth = await req('GET', '/api/cost-centers');
    assert.equal(rNoAuth.status, 401);
    assertApiErrorShape(rNoAuth.json, 'UNAUTHORIZED', 'SECURITY', 'missing jwt');

    // EMPLOYEE forbidden -> 403 FORBIDDEN_ROLE
    const rForbidden = await req('POST', '/api/cost-centers', {
      token: st.aliceToken,
      body: { code: 'ENG-2026', name: 'Engineering R&D', maxClaimCents: 300000 }
    });
    assert.equal(rForbidden.status, 403);
    assertApiErrorShape(rForbidden.json, 'FORBIDDEN_ROLE', 'SECURITY', 'employee create cc');

    // Float in integer field -> 422 VALIDATION_ERROR
    const rFloat = await req('POST', '/api/cost-centers', {
      token: st.bobToken,
      body: { code: 'BAD-FLOAT', name: 'Float Dept', maxClaimCents: 1500.5 }
    });
    assert.equal(rFloat.status, 422);
    assertApiErrorShape(rFloat.json, 'VALIDATION_ERROR', 'VALIDATION', 'float maxClaimCents');

    // APPROVER creates 3 cost centers (1 inactive)
    const rSales = await req('POST', '/api/cost-centers', {
      token: st.bobToken,
      body: { code: 'SALES-2026', name: 'Global Sales', maxClaimCents: 150000 }
    });
    assert.equal(rSales.status, 201, rSales.text);
    assert.equal(rSales.json.active, true);

    const rEng = await req('POST', '/api/cost-centers', {
      token: st.bobToken,
      authScheme: 'Token',
      body: { code: 'ENG-2026', name: 'Engineering R&D', maxClaimCents: 300000 }
    });
    assert.equal(rEng.status, 201, rEng.text);
    st.engCcId = rEng.json.id;

    const rLegacy = await req('POST', '/api/cost-centers', {
      token: st.bobToken,
      body: { code: 'LEGACY-2024', name: 'Closed Legacy Program', maxClaimCents: 50000, active: false }
    });
    assert.equal(rLegacy.status, 201, rLegacy.text);
    assert.equal(rLegacy.json.active, false);

    // Duplicate code -> 409 DUPLICATE_COST_CENTER
    const rDupCc = await req('POST', '/api/cost-centers', {
      token: st.bobToken,
      body: { code: 'ENG-2026', name: 'Duplicate Eng', maxClaimCents: 200000 }
    });
    assert.equal(rDupCc.status, 409);
    assertApiErrorShape(rDupCc.json, 'DUPLICATE_COST_CENTER', 'DB_CONSTRAINT', 'duplicate cc');

    // GET all -> ordered by code ASC: ENG-2026, LEGACY-2024, SALES-2026
    const rListAll = await req('GET', '/api/cost-centers?page=0&size=10', { token: st.aliceToken });
    assert.equal(rListAll.status, 200);
    assert.equal(rListAll.json.totalItems, 3);
    assert.equal(rListAll.json.totalPages, 1);
    assert.deepEqual(
      rListAll.json.items.map((c) => c.code),
      ['ENG-2026', 'LEGACY-2024', 'SALES-2026']
    );

    // GET filtered by active=true -> 2 items
    const rActive = await req('GET', '/api/cost-centers?active=true', { token: st.aliceToken });
    assert.equal(rActive.status, 200);
    assert.equal(rActive.json.totalItems, 2);
    assert.deepEqual(rActive.json.items.map((c) => c.code), ['ENG-2026', 'SALES-2026']);
  });

  await runCase('05. POST /api/claims enforces 404/409/422 guards & CR-1 MEALS deductible when mode=v2', async () => {
    recordEndpoint('POST /api/claims');

    // Unknown cost center -> 404 COST_CENTER_NOT_FOUND
    const rMissingCc = await req('POST', '/api/claims', {
      token: st.aliceToken,
      body: { costCenterCode: 'NOPE-999', title: 'Flight to Berlin', category: 'TRAVEL', amountCents: 10000 }
    });
    assert.equal(rMissingCc.status, 404);
    assertApiErrorShape(rMissingCc.json, 'COST_CENTER_NOT_FOUND', 'NOT_FOUND', 'missing cc');

    // Inactive cost center -> 409 INACTIVE_COST_CENTER
    const rInactiveCc = await req('POST', '/api/claims', {
      token: st.aliceToken,
      body: { costCenterCode: 'LEGACY-2024', title: 'Old Taxi', category: 'TRAVEL', amountCents: 5000 }
    });
    assert.equal(rInactiveCc.status, 409);
    assertApiErrorShape(rInactiveCc.json, 'INACTIVE_COST_CENTER', 'INVARIANT', 'inactive cc');

    // Exceeds cap -> 422 EXCEEDS_COST_CENTER_CAP
    const rOverCap = await req('POST', '/api/claims', {
      token: st.aliceToken,
      body: { costCenterCode: 'ENG-2026', title: 'Luxury Jet', category: 'TRAVEL', amountCents: 300001 }
    });
    assert.equal(rOverCap.status, 422);
    assertApiErrorShape(rOverCap.json, 'EXCEEDS_COST_CENTER_CAP', 'INVARIANT', 'exceeds cap');

    // Alice Claim 1: TRAVEL 120000 cents
    const rClaim1 = await req('POST', '/api/claims', {
      token: st.aliceToken,
      body: { costCenterCode: 'ENG-2026', title: 'KubeCon Conference Flight', category: 'TRAVEL', amountCents: 120000 }
    });
    assert.equal(rClaim1.status, 201, rClaim1.text);
    assertClaimShape(rClaim1.json, 'claim1');
    assert.equal(rClaim1.json.status, 'DRAFT');
    assert.equal(rClaim1.json.version, 1);
    assert.equal(rClaim1.json.claimantId, st.aliceId);
    assert.equal(rClaim1.json.costCenterId, st.engCcId);
    if (MODE === 'v2') {
      assert.equal(rClaim1.json.reimbursableCents, 120000);
      assert.equal(rClaim1.json.voucherIssued, false);
    }
    st.claim1Id = rClaim1.json.id;

    await sleep(15);

    // Alice Claim 2: MEALS 1800 cents (in v2: reimbursableCents = 1300)
    const rClaim2 = await req('POST', '/api/claims', {
      token: st.aliceToken,
      body: { costCenterCode: 'ENG-2026', title: 'Client Working Lunch, Milan', category: 'MEALS', amountCents: 1800 }
    });
    assert.equal(rClaim2.status, 201, rClaim2.text);
    assertClaimShape(rClaim2.json, 'claim2');
    if (MODE === 'v2') {
      assert.equal(rClaim2.json.reimbursableCents, 1300);
      assert.equal(rClaim2.json.voucherIssued, false);
    }
    st.claim2Id = rClaim2.json.id;

    await sleep(15);

    // Carol Claim 3: MEALS 400 cents (< 500 deductible -> in v2: reimbursableCents = 0)
    const rClaim3 = await req('POST', '/api/claims', {
      token: st.carolToken,
      body: { costCenterCode: 'SALES-2026', title: 'Airport Espresso', category: 'MEALS', amountCents: 400 }
    });
    assert.equal(rClaim3.status, 201, rClaim3.text);
    assertClaimShape(rClaim3.json, 'claim3');
    if (MODE === 'v2') {
      assert.equal(rClaim3.json.reimbursableCents, 0);
    }
    st.claim3Id = rClaim3.json.id;

    await sleep(15);

    // Dave (APPROVER) Claim 4: HARDWARE 80000 cents (to test self-approval guard)
    const rClaim4 = await req('POST', '/api/claims', {
      token: st.daveToken,
      body: { costCenterCode: 'ENG-2026', title: 'USB-C Dock', category: 'HARDWARE', amountCents: 80000 }
    });
    assert.equal(rClaim4.status, 201, rClaim4.text);
    st.daveClaimId = rClaim4.json.id;
  });

  await runCase('06. GET /api/claims & GET /api/claims/{id} filter, paginate & validate query/path contracts', async () => {
    recordEndpoint('GET /api/claims');
    recordEndpoint('GET /api/claims/{id}');

    const rAll = await req('GET', '/api/claims?page=0&size=10', { token: st.aliceToken });
    assert.equal(rAll.status, 200);
    assert.equal(rAll.json.totalItems, 4);
    assert.deepEqual(
      rAll.json.items.map((c) => c.id),
      [st.daveClaimId, st.claim3Id, st.claim2Id, st.claim1Id]
    );

    const rAliceOnly = await req(`GET`, `/api/claims?claimantId=${st.aliceId}&costCenterCode=ENG-2026`, {
      token: st.aliceToken
    });
    assert.equal(rAliceOnly.status, 200);
    assert.equal(rAliceOnly.json.totalItems, 2);

    const rGetOne = await req('GET', `/api/claims/${st.claim1Id}`, { token: st.aliceToken });
    assert.equal(rGetOne.status, 200);
    assert.equal(rGetOne.json.id, st.claim1Id);

    const rNotFound = await req('GET', '/api/claims/00000000-0000-0000-0000-000000000999', { token: st.aliceToken });
    assert.equal(rNotFound.status, 404);
    assertApiErrorShape(rNotFound.json, 'CLAIM_NOT_FOUND', 'NOT_FOUND', 'missing claim');

    const rBadUuid = await req('GET', '/api/claims/not-a-valid-uuid', { token: st.aliceToken });
    assert.equal(rBadUuid.status, 400);
    assertApiErrorShape(rBadUuid.json, 'BAD_REQUEST', 'CONTRACT', 'bad path uuid');

    const rBadEnumQuery = await req('GET', '/api/claims?status=UNKNOWN_STATUS', { token: st.aliceToken });
    assert.equal(rBadEnumQuery.status, 400);
    assertApiErrorShape(rBadEnumQuery.json, 'BAD_REQUEST', 'CONTRACT', 'bad enum query');
  });

  await runCase('07. PUT /api/claims/{id} enforces owner guard, cap, CR-1 recalculation & concurrent optimistic lock', async () => {
    recordEndpoint('PUT /api/claims/{id}');

    // Non-owner Carol cannot edit Alice's claim -> 403 FORBIDDEN_NOT_OWNER
    const rNotOwner = await req('PUT', `/api/claims/${st.claim1Id}`, {
      token: st.carolToken,
      body: { title: 'Tampered', category: 'TRAVEL', amountCents: 10000, expectedVersion: 1 }
    });
    assert.equal(rNotOwner.status, 403);
    assertApiErrorShape(rNotOwner.json, 'FORBIDDEN_NOT_OWNER', 'SECURITY', 'non-owner edit');

    // Cap exceeded on PUT -> 422 EXCEEDS_COST_CENTER_CAP
    const rOverCap = await req('PUT', `/api/claims/${st.claim1Id}`, {
      token: st.aliceToken,
      body: { title: 'Over Cap Edit', category: 'TRAVEL', amountCents: 400000, expectedVersion: 1 }
    });
    assert.equal(rOverCap.status, 422);
    assertApiErrorShape(rOverCap.json, 'EXCEEDS_COST_CENTER_CAP', 'INVARIANT', 'put exceeds cap');

    // Stale expectedVersion -> 409 OPTIMISTIC_LOCK_CONFLICT
    const rStale = await req('PUT', `/api/claims/${st.claim1Id}`, {
      token: st.aliceToken,
      body: { title: 'Stale Edit', category: 'TRAVEL', amountCents: 125000, expectedVersion: 99 }
    });
    assert.equal(rStale.status, 409);
    assertApiErrorShape(rStale.json, 'OPTIMISTIC_LOCK_CONFLICT', 'CONCURRENCY', 'stale version');

    // Valid edit changing category to MEALS (2500 -> reimbursableCents=2000 in v2), then to LODGING 135000
    const rUpdMeals = await req('PUT', `/api/claims/${st.claim1Id}`, {
      token: st.aliceToken,
      body: { title: 'Team Dinner Updated', category: 'MEALS', amountCents: 2500, expectedVersion: 1 }
    });
    assert.equal(rUpdMeals.status, 200, rUpdMeals.text);
    assert.equal(rUpdMeals.json.version, 2);
    if (MODE === 'v2') {
      assert.equal(rUpdMeals.json.reimbursableCents, 2000);
    }

    // Concurrent optimistic lock race on expectedVersion=2 (6 parallel requests -> exactly 1 200 and 5 409s)
    const race = await Promise.all(
      Array.from({ length: 6 }, (_, idx) =>
        req('PUT', `/api/claims/${st.claim1Id}`, {
          token: st.aliceToken,
          body: {
            title: `Hotel & Conference Pass #${idx}`,
            category: 'LODGING',
            amountCents: 135000 + idx * 100,
            expectedVersion: 2
          }
        })
      )
    );
    const winners = race.filter((r) => r.status === 200);
    const conflicts = race.filter((r) => r.status === 409);
    assert.equal(winners.length, 1, `Expected 1 optimistic lock winner, got ${winners.length}`);
    assert.equal(conflicts.length, 5, `Expected 5 optimistic lock conflicts, got ${conflicts.length}`);
    assert.equal(winners[0].json.version, 3);
    if (MODE === 'v2') {
      assert.equal(winners[0].json.reimbursableCents, winners[0].json.amountCents);
    }
    for (const c of conflicts) {
      assertApiErrorShape(c.json, 'OPTIMISTIC_LOCK_CONFLICT', 'CONCURRENCY', 'race loser');
    }
    st.claim1Version = 3;
    st.claim1Amount = winners[0].json.amountCents;
    st.claim1Title = winners[0].json.title;
  });

  await runCase('08. POST /api/claims/{id}/submit & workflow guards (immutability after submit + 403 self-approval)', async () => {
    recordEndpoint('POST /api/claims/{id}/submit');
    recordEndpoint('POST /api/claims/{id}/decide');

    // Voucher on DRAFT -> 409 CLAIM_NOT_APPROVED
    const rDraftVoucher = await req('POST', `/api/claims/${st.claim1Id}/voucher`, { token: st.aliceToken });
    assert.equal(rDraftVoucher.status, 409);
    assertApiErrorShape(rDraftVoucher.json, 'CLAIM_NOT_APPROVED', 'INVARIANT', 'voucher on draft');

    // Non-owner cannot submit -> 403 FORBIDDEN_NOT_OWNER
    const rBadSub = await req('POST', `/api/claims/${st.claim1Id}/submit`, {
      token: st.carolToken,
      body: { expectedVersion: st.claim1Version }
    });
    assert.equal(rBadSub.status, 403);
    assertApiErrorShape(rBadSub.json, 'FORBIDDEN_NOT_OWNER', 'SECURITY', 'non-owner submit');

    // Decide on DRAFT -> 409 INVALID_STATE_TRANSITION
    const rDecideDraft = await req('POST', `/api/claims/${st.claim1Id}/decide`, {
      token: st.bobToken,
      body: { action: 'APPROVE', decisionNote: 'Too early', expectedVersion: st.claim1Version }
    });
    assert.equal(rDecideDraft.status, 409);
    assertApiErrorShape(rDecideDraft.json, 'INVALID_STATE_TRANSITION', 'INVARIANT', 'decide draft');

    // Submit claim1 (Alice), claim2 (Alice), claim3 (Carol), daveClaim (Dave)
    const rSub1 = await req('POST', `/api/claims/${st.claim1Id}/submit`, {
      token: st.aliceToken,
      body: { expectedVersion: st.claim1Version }
    });
    assert.equal(rSub1.status, 200);
    assert.equal(rSub1.json.status, 'SUBMITTED');
    assert.equal(rSub1.json.version, st.claim1Version + 1);
    st.claim1Version = rSub1.json.version;

    // Editing a SUBMITTED claim -> 409 CLAIM_NOT_EDITABLE
    const rEditSubmitted = await req('PUT', `/api/claims/${st.claim1Id}`, {
      token: st.aliceToken,
      body: { title: 'Post-submit edit', category: 'LODGING', amountCents: 100000, expectedVersion: st.claim1Version }
    });
    assert.equal(rEditSubmitted.status, 409);
    assertApiErrorShape(rEditSubmitted.json, 'CLAIM_NOT_EDITABLE', 'INVARIANT', 'edit submitted');

    // Re-submitting a SUBMITTED claim -> 409 INVALID_STATE_TRANSITION
    const rDoubleSub = await req('POST', `/api/claims/${st.claim1Id}/submit`, {
      token: st.aliceToken,
      body: { expectedVersion: st.claim1Version }
    });
    assert.equal(rDoubleSub.status, 409);
    assertApiErrorShape(rDoubleSub.json, 'INVALID_STATE_TRANSITION', 'INVARIANT', 'double submit');

    const rSub2 = await req('POST', `/api/claims/${st.claim2Id}/submit`, {
      token: st.aliceToken,
      body: { expectedVersion: 1 }
    });
    assert.equal(rSub2.status, 200);

    const rSub3 = await req('POST', `/api/claims/${st.claim3Id}/submit`, {
      token: st.carolToken,
      body: { expectedVersion: 1 }
    });
    assert.equal(rSub3.status, 200);

    const rSubDave = await req('POST', `/api/claims/${st.daveClaimId}/submit`, {
      token: st.daveToken,
      body: { expectedVersion: 1 }
    });
    assert.equal(rSubDave.status, 200);

    // EMPLOYEE cannot decide -> 403 FORBIDDEN_ROLE
    const rEmpDecide = await req('POST', `/api/claims/${st.claim1Id}/decide`, {
      token: st.carolToken,
      body: { action: 'APPROVE', decisionNote: 'Colleague approval', expectedVersion: st.claim1Version }
    });
    assert.equal(rEmpDecide.status, 403);
    assertApiErrorShape(rEmpDecide.json, 'FORBIDDEN_ROLE', 'SECURITY', 'employee decide');

    // APPROVER Dave cannot approve his OWN claim -> 403 SELF_APPROVAL_FORBIDDEN
    const rSelfApprove = await req('POST', `/api/claims/${st.daveClaimId}/decide`, {
      token: st.daveToken,
      body: { action: 'APPROVE', decisionNote: 'Approving myself', expectedVersion: 2 }
    });
    assert.equal(rSelfApprove.status, 403);
    assertApiErrorShape(rSelfApprove.json, 'SELF_APPROVAL_FORBIDDEN', 'SECURITY', 'self approval');
  });

  await runCase('09. POST /api/claims/{id}/decide transitions SUBMITTED -> APPROVED / REJECTED cleanly', async () => {
    // Bob approves Alice's claim1 & claim2
    const rApp1 = await req('POST', `/api/claims/${st.claim1Id}/decide`, {
      token: st.bobToken,
      body: { action: 'APPROVE', decisionNote: 'Hotel invoice verified', expectedVersion: st.claim1Version }
    });
    assert.equal(rApp1.status, 200, rApp1.text);
    assert.equal(rApp1.json.status, 'APPROVED');
    assert.equal(rApp1.json.approverId, st.bobId);
    assert.equal(rApp1.json.decisionNote, 'Hotel invoice verified');

    const rApp2 = await req('POST', `/api/claims/${st.claim2Id}/decide`, {
      token: st.bobToken,
      body: { action: 'APPROVE', decisionNote: 'Lunch receipt verified', expectedVersion: 2 }
    });
    assert.equal(rApp2.status, 200, rApp2.text);
    assert.equal(rApp2.json.status, 'APPROVED');

    // Bob rejects Carol's claim3
    const rRej3 = await req('POST', `/api/claims/${st.claim3Id}/decide`, {
      token: st.bobToken,
      body: { action: 'REJECT', decisionNote: 'Below minimum receipt policy', expectedVersion: 2 }
    });
    assert.equal(rRej3.status, 200, rRej3.text);
    assert.equal(rRej3.json.status, 'REJECTED');
    assert.equal(rRej3.json.approverId, st.bobId);

    // Re-deciding APPROVED claim -> 409 INVALID_STATE_TRANSITION
    const rRedecide = await req('POST', `/api/claims/${st.claim1Id}/decide`, {
      token: st.bobToken,
      body: { action: 'REJECT', decisionNote: 'Changed mind', expectedVersion: rApp1.json.version }
    });
    assert.equal(rRedecide.status, 409);
    assertApiErrorShape(rRedecide.json, 'INVALID_STATE_TRANSITION', 'INVARIANT', 're-decide approved');

    // Voucher on REJECTED claim -> 409 CLAIM_NOT_APPROVED
    const rRejVoucher = await req('POST', `/api/claims/${st.claim3Id}/voucher`, { token: st.carolToken });
    assert.equal(rRejVoucher.status, 409);
    assertApiErrorShape(rRejVoucher.json, 'CLAIM_NOT_APPROVED', 'INVARIANT', 'voucher on rejected');
  });

  await runCase('10. POST /api/claims/{id}/voucher writes atomic disk files (v1 JSON; v2 JSON+CSV+SHA256+409 guard)', async () => {
    recordEndpoint('POST /api/claims/{id}/voucher');

    // Voucher 1: default JSON (no request body)
    const rV1 = await req('POST', `/api/claims/${st.claim1Id}/voucher`, { token: st.aliceToken });
    assert.equal(rV1.status, 200, rV1.text);
    assert.equal(rV1.json.claimId, st.claim1Id);
    assert.equal(rV1.json.fileName, `voucher-${st.claim1Id}.json`);
    assert.ok(Number.isInteger(rV1.json.bytesWritten) && rV1.json.bytesWritten >= 50);
    assert.match(String(rV1.json.generatedAt), ISO_TS_RE);

    if (EXPORT_DIR) {
      assertZeroTmpFiles(EXPORT_DIR);
      const diskPath = path.join(EXPORT_DIR, rV1.json.fileName);
      assert.ok(fs.existsSync(diskPath), `Expected voucher file at ${diskPath}`);
      const diskBytes = fs.readFileSync(diskPath);
      assert.equal(diskBytes.byteLength, rV1.json.bytesWritten, 'Disk byteLength must match bytesWritten');
      const diskText = diskBytes.toString('utf8');
      assertZeroLeak(diskText, 'disk voucher JSON');
      const diskJson = JSON.parse(diskText);
      assert.equal(diskJson.id, st.claim1Id);
      assert.equal(diskJson.claimantId, st.aliceId);
      assert.equal(diskJson.approverId, st.bobId);
      assert.equal(diskJson.status, 'APPROVED');
      assert.equal(diskJson.amountCents, st.claim1Amount);
      assert.equal(diskJson.iban, undefined);
      assert.equal(diskJson.email, undefined);

      if (MODE === 'v2') {
        assert.equal(rV1.json.format, 'JSON');
        assert.match(String(rV1.json.checksumSha256), SHA256_RE);
        const actualSha = crypto.createHash('sha256').update(diskBytes).digest('hex');
        assert.equal(rV1.json.checksumSha256, actualSha, 'JSON voucher SHA-256 must match disk bytes');
      }
    }

    if (MODE === 'v2') {
      // Verify claim1 now has voucherIssued=true
      const rAfter1 = await req('GET', `/api/claims/${st.claim1Id}`, { token: st.aliceToken });
      assert.equal(rAfter1.status, 200);
      assert.equal(rAfter1.json.voucherIssued, true);

      // Re-issuing voucher on claim1 -> 409 VOUCHER_ALREADY_ISSUED
      const rDupV1 = await req('POST', `/api/claims/${st.claim1Id}/voucher`, {
        token: st.aliceToken,
        body: { format: 'JSON' }
      });
      assert.equal(rDupV1.status, 409);
      assertApiErrorShape(rDupV1.json, 'VOUCHER_ALREADY_ISSUED', 'INVARIANT', 'duplicate voucher');

      // Issue CSV voucher on claim2 (MEALS with comma in title -> tests CSV RFC-4180 escaping & reimbursableCents=1300!)
      const rCsv = await req('POST', `/api/claims/${st.claim2Id}/voucher`, {
        token: st.aliceToken,
        body: { format: 'CSV' }
      });
      assert.equal(rCsv.status, 200, rCsv.text);
      assert.equal(rCsv.json.claimId, st.claim2Id);
      assert.equal(rCsv.json.format, 'CSV');
      assert.equal(rCsv.json.fileName, `voucher-${st.claim2Id}.csv`);
      assert.match(String(rCsv.json.checksumSha256), SHA256_RE);

      if (EXPORT_DIR) {
        assertZeroTmpFiles(EXPORT_DIR);
        const csvPath = path.join(EXPORT_DIR, rCsv.json.fileName);
        assert.ok(fs.existsSync(csvPath), `Expected CSV voucher file at ${csvPath}`);
        const csvBytes = fs.readFileSync(csvPath);
        assert.equal(csvBytes.byteLength, rCsv.json.bytesWritten);
        const csvSha = crypto.createHash('sha256').update(csvBytes).digest('hex');
        assert.equal(rCsv.json.checksumSha256, csvSha, 'CSV voucher SHA-256 must match disk bytes');
        const csvText = csvBytes.toString('utf8');
        assertZeroLeak(csvText, 'disk voucher CSV');
        const csvLines = csvText.trimEnd().split('\n');
        assert.equal(csvLines.length, 2, 'CSV voucher must contain header + 1 data row');
        assert.ok(csvLines[0].includes('reimbursableCents'), 'CSV header must include reimbursableCents');
        assert.ok(csvLines[1].includes('"Client Working Lunch, Milan"'), 'CSV row must escape comma title');
        assert.ok(csvLines[1].includes(',1800,1300,'), 'CSV row must contain amountCents=1800 and reimbursableCents=1300');
      }

      // Re-issuing CSV voucher -> 409 VOUCHER_ALREADY_ISSUED
      const rDupCsv = await req('POST', `/api/claims/${st.claim2Id}/voucher`, {
        token: st.aliceToken,
        body: { format: 'CSV' }
      });
      assert.equal(rDupCsv.status, 409);
      assertApiErrorShape(rDupCsv.json, 'VOUCHER_ALREADY_ISSUED', 'INVARIANT', 'duplicate csv voucher');
    }
  });

  await runCase('11. Contract hygiene: malformed JSON, array payload & empty required body return 400 BAD_REQUEST', async () => {
    const rMalformed = await req('POST', '/api/operators', { rawBody: '{"email": "broken' });
    assert.equal(rMalformed.status, 400);
    assertApiErrorShape(rMalformed.json, 'BAD_REQUEST', 'CONTRACT', 'malformed json');

    const rArray = await req('POST', '/api/operators', { rawBody: '[1, 2, 3]' });
    assert.equal(rArray.status, 400);
    assertApiErrorShape(rArray.json, 'BAD_REQUEST', 'CONTRACT', 'array json');

    const rEmpty = await req('POST', '/api/claims', { token: st.aliceToken, rawBody: '' });
    assert.equal(rEmpty.status, 400);
    assertApiErrorShape(rEmpty.json, 'BAD_REQUEST', 'CONTRACT', 'empty body');
  });

  const totalDurationMs = Math.round((performance.now() - suiteStart) * 100) / 100;
  const passedCount = testResults.filter((t) => t.passed).length;
  const report = {
    benchmark: 'Bench-02: ExpenseFlow',
    mode: MODE,
    timestamp: new Date().toISOString(),
    baseUrl: BASE_URL,
    passed: passedCount === testResults.length && endpointsCovered.size === 12,
    totalDurationMs,
    endpointsCoveredCount: endpointsCovered.size,
    endpointsCovered: Array.from(endpointsCovered).sort(),
    casesTotal: testResults.length,
    casesPassed: passedCount,
    cases: testResults
  };

  if (REPORT_PATH) {
    fs.mkdirSync(path.dirname(path.resolve(REPORT_PATH)), { recursive: true });
    fs.writeFileSync(path.resolve(REPORT_PATH), `${JSON.stringify(report, null, 2)}\n`, 'utf8');
  }

  console.log(
    `[blackbox-bench02] ALL PASSED (${MODE}): ${passedCount}/${testResults.length} cases, ${endpointsCovered.size}/12 endpoints in ${totalDurationMs} ms`
  );
}

main().catch((err) => {
  console.error(`[blackbox-bench02] SUITE FAILED: ${err.message}`);
  process.exit(1);
});
