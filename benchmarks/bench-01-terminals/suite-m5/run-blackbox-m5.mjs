import assert from 'node:assert/strict';
import crypto from 'node:crypto';
import fs from 'node:fs';
import path from 'node:path';

const BASE_URL = (process.env.BENCH01_BASE_URL || 'http://127.0.0.1:8080').replace(/\/+$/, '');
const EXPORT_DIR = process.env.BENCH01_EXPORT_DIR || '';
const REPORT_PATH = process.env.BENCH01_BLACKBOX_REPORT || '';

const SHA256_RE = /^[0-9a-f]{64}$/;
const UUID_RE = /^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$/i;
const FORBIDDEN_SECRET_PATTERNS = [
  /"passwordHash"\s*:/i,
  /"password_hash"\s*:/i,
  /S3cur3Pass!/,
  /BobPass123!/,
  /rosetta-realworld-dev-jwt-secret/i,
  /at\s+org\.springframework\./,
  /at\s+dev\.rosetta\./,
  /java\.lang\.[A-Za-z]+Exception/
];

const endpointsCovered = new Set();
const testResults = [];

function recordEndpoint(signature) {
  endpointsCovered.add(signature);
}

function assertNoSecretOrStackLeak(rawText, label) {
  for (const re of FORBIDDEN_SECRET_PATTERNS) {
    assert.ok(!re.test(rawText), `[GDPR/Zero-Leak] Forbidden pattern ${re} leaked in ${label}: ${rawText.slice(0, 300)}`);
  }
}

function assertApiErrorShape(body, expectedCode, expectedCategory, label) {
  assert.equal(typeof body, 'object', `${label}: error body must be JSON object`);
  assert.equal(body.code, expectedCode, `${label}: expected code=${expectedCode}, got ${JSON.stringify(body)}`);
  assert.equal(body.category, expectedCategory, `${label}: expected category=${expectedCategory}, got ${JSON.stringify(body)}`);
  assert.equal(typeof body.message, 'string', `${label}: message must be string`);
  assert.ok(Array.isArray(body.fieldErrors), `${label}: fieldErrors must be array`);
  assert.equal(typeof body.timestamp, 'string', `${label}: timestamp must be string`);
  assert.equal(typeof body.path, 'string', `${label}: path must be string`);
}

async function req(method, urlPath, { body = undefined, token = null, rawBody = undefined, contentType = 'application/json' } = {}) {
  const headers = {};
  if (token) {
    headers.Authorization = `Token ${token}`;
  }
  let payload;
  if (rawBody !== undefined) {
    headers['Content-Type'] = contentType;
    payload = rawBody;
  } else if (body !== undefined) {
    headers['Content-Type'] = contentType;
    payload = JSON.stringify(body);
  }
  const res = await fetch(`${BASE_URL}${urlPath}`, { method, headers, body: payload });
  const text = await res.text();
  assertNoSecretOrStackLeak(text, `${method} ${urlPath} (${res.status})`);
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
  const state = {};

  console.log(`[blackbox-m5] Target BASE_URL=${BASE_URL} EXPORT_DIR=${EXPORT_DIR || '(none)'}`);

  await runCase('01. GET /health returns 200 UP', async () => {
    recordEndpoint('GET /health');
    const r = await req('GET', '/health');
    assert.equal(r.status, 200);
    assert.equal(r.json?.status, 'UP');
  });

  await runCase('02. POST /api/users registers alice & bob, enforces 409 duplicate and 422 validation', async () => {
    recordEndpoint('POST /api/users');
    const rAlice = await req('POST', '/api/users', {
      body: { email: 'alice@conduit.dev', username: 'alice', password: 'S3cur3Pass!' }
    });
    assert.equal(rAlice.status, 201);
    assert.match(rAlice.json.id, UUID_RE);
    assert.equal(rAlice.json.username, 'alice');
    assert.equal(rAlice.json.email, 'alice@conduit.dev');
    assert.ok(typeof rAlice.json.token === 'string' && rAlice.json.token.length > 20);
    assert.equal(rAlice.json.passwordHash, undefined);
    state.aliceId = rAlice.json.id;
    state.aliceToken = rAlice.json.token;

    const rBob = await req('POST', '/api/users', {
      body: { email: 'bob@conduit.dev', username: 'bob', password: 'BobPass123!' }
    });
    assert.equal(rBob.status, 201);
    state.bobId = rBob.json.id;
    state.bobToken = rBob.json.token;

    const rDup = await req('POST', '/api/users', {
      body: { email: 'alice@conduit.dev', username: 'alice2', password: 'S3cur3Pass!' }
    });
    assert.equal(rDup.status, 409);
    assertApiErrorShape(rDup.json, 'DUPLICATE_USER', 'DB_CONSTRAINT', 'duplicate email');

    const rBad = await req('POST', '/api/users', {
      body: { email: 'not-an-email', username: 'bad', password: '123' }
    });
    assert.equal(rBad.status, 422);
    assertApiErrorShape(rBad.json, 'VALIDATION_ERROR', 'VALIDATION', 'invalid register');
  });

  await runCase('03. POST /api/users/login verifies credentials and rejects bad password with 401', async () => {
    recordEndpoint('POST /api/users/login');
    const rOk = await req('POST', '/api/users/login', {
      body: { email: 'alice@conduit.dev', password: 'S3cur3Pass!' }
    });
    assert.equal(rOk.status, 200);
    assert.equal(rOk.json.username, 'alice');
    assert.ok(rOk.json.token.length > 20);

    const rWrong = await req('POST', '/api/users/login', {
      body: { email: 'alice@conduit.dev', password: 'WrongPassword!' }
    });
    assert.equal(rWrong.status, 401);
    assertApiErrorShape(rWrong.json, 'INVALID_CREDENTIALS', 'SECURITY', 'wrong password');
  });

  await runCase('04. GET /api/user & PUT /api/user require JWT and update bio cleanly', async () => {
    recordEndpoint('GET /api/user');
    recordEndpoint('PUT /api/user');
    const rUnauth = await req('GET', '/api/user');
    assert.equal(rUnauth.status, 401);
    assertApiErrorShape(rUnauth.json, 'UNAUTHORIZED', 'SECURITY', 'missing auth');

    const rCur = await req('GET', '/api/user', { token: state.aliceToken });
    assert.equal(rCur.status, 200);
    assert.equal(rCur.json.username, 'alice');

    const rUpd = await req('PUT', '/api/user', {
      token: state.aliceToken,
      body: { bio: 'Chief Systems Architect' }
    });
    assert.equal(rUpd.status, 200);
    assert.equal(rUpd.json.bio, 'Chief Systems Architect');
    state.aliceToken = rUpd.json.token;
  });

  await runCase('05. Profiles: GET, POST follow (422 self-follow + 200), DELETE unfollow', async () => {
    recordEndpoint('GET /api/profiles/{username}');
    recordEndpoint('POST /api/profiles/{username}/follow');
    recordEndpoint('DELETE /api/profiles/{username}/follow');

    const rAnon = await req('GET', '/api/profiles/bob');
    assert.equal(rAnon.status, 200);
    assert.equal(rAnon.json.username, 'bob');
    assert.equal(rAnon.json.following, false);

    const rSelf = await req('POST', '/api/profiles/alice/follow', { token: state.aliceToken });
    assert.equal(rSelf.status, 422);
    assertApiErrorShape(rSelf.json, 'SELF_FOLLOW_FORBIDDEN', 'INVARIANT', 'self follow');

    const rFollow = await req('POST', '/api/profiles/bob/follow', { token: state.aliceToken });
    assert.equal(rFollow.status, 200);
    assert.equal(rFollow.json.following, true);

    const rProfAfter = await req('GET', '/api/profiles/bob', { token: state.aliceToken });
    assert.equal(rProfAfter.status, 200);
    assert.equal(rProfAfter.json.following, true);

    const rMissing = await req('GET', '/api/profiles/nonexistent-user-99');
    assert.equal(rMissing.status, 404);
    assertApiErrorShape(rMissing.json, 'PROFILE_NOT_FOUND', 'NOT_FOUND', 'missing profile');
  });

  await runCase('06. POST /api/articles + RW-MNT-1 readingTimeMinutes (401 words => 3 min) + 409 duplicate slug', async () => {
    recordEndpoint('POST /api/articles');
    const longBody = Array.from({ length: 401 }, (_, i) => `token${i}`).join(' ');
    const rCreate = await req('POST', '/api/articles', {
      token: state.bobToken,
      body: {
        title: 'Rosetta Level Two',
        description: 'Sub-linear context scaling proof',
        body: longBody,
        tagList: ['wasm', 'ai']
      }
    });
    assert.equal(rCreate.status, 201);
    assert.equal(rCreate.json.slug, 'rosetta-level-two');
    assert.equal(rCreate.json.readingTimeMinutes, 3);
    assert.equal(rCreate.json.locked, false);
    assert.equal(rCreate.json.version, 1);
    assert.equal(rCreate.json.favoritesCount, 0);
    assert.equal(rCreate.headers.get('location'), '/api/articles/rosetta-level-two');
    state.articleId = rCreate.json.id;

    const rDup = await req('POST', '/api/articles', {
      token: state.bobToken,
      body: {
        title: 'Rosetta Level Two',
        description: 'Duplicate',
        body: 'Duplicate body',
        tagList: ['ai']
      }
    });
    assert.equal(rDup.status, 409);
    assertApiErrorShape(rDup.json, 'DUPLICATE_SLUG', 'DB_CONSTRAINT', 'duplicate slug');
  });

  await runCase('07. Favorite, List with tag+author+favorited filters, Feed, Get by slug', async () => {
    recordEndpoint('POST /api/articles/{slug}/favorite');
    recordEndpoint('GET /api/articles');
    recordEndpoint('GET /api/articles/feed');
    recordEndpoint('GET /api/articles/{slug}');

    const rFav = await req('POST', '/api/articles/rosetta-level-two/favorite', { token: state.aliceToken });
    assert.equal(rFav.status, 200);
    assert.equal(rFav.json.favoritesCount, 1);

    // Idempotent favorite must keep count at 1
    const rFavAgain = await req('POST', '/api/articles/rosetta-level-two/favorite', { token: state.aliceToken });
    assert.equal(rFavAgain.status, 200);
    assert.equal(rFavAgain.json.favoritesCount, 1);

    const rList = await req('GET', '/api/articles?tag=wasm&author=bob&favorited=alice&page=0&size=10');
    assert.equal(rList.status, 200);
    assert.equal(rList.json.totalItems, 1);
    assert.equal(rList.json.items[0].slug, 'rosetta-level-two');
    assert.equal(rList.json.items[0].readingTimeMinutes, 3);

    const rFeed = await req('GET', '/api/articles/feed?page=0&size=10', { token: state.aliceToken });
    assert.equal(rFeed.status, 200);
    assert.equal(rFeed.json.totalItems, 1);
    assert.equal(rFeed.json.items[0].authorUsername, 'bob');

    const rFeedUnauth = await req('GET', '/api/articles/feed');
    assert.equal(rFeedUnauth.status, 401);

    const rGet = await req('GET', '/api/articles/rosetta-level-two');
    assert.equal(rGet.status, 200);
    assert.equal(rGet.json.id, state.articleId);
  });

  await runCase('08. Comments CRUD (POST, GET, 403 non-author DELETE, 204 author DELETE)', async () => {
    recordEndpoint('POST /api/articles/{slug}/comments');
    recordEndpoint('GET /api/articles/{slug}/comments');
    recordEndpoint('DELETE /api/articles/{slug}/comments/{id}');

    const rAdd = await req('POST', '/api/articles/rosetta-level-two/comments', {
      token: state.aliceToken,
      body: { body: 'Verified sub-linear scaling!' }
    });
    assert.equal(rAdd.status, 201);
    assert.match(rAdd.json.id, UUID_RE);
    state.commentId = rAdd.json.id;

    const rList = await req('GET', '/api/articles/rosetta-level-two/comments');
    assert.equal(rList.status, 200);
    assert.equal(rList.json.comments.length, 1);
    assert.equal(rList.json.comments[0].body, 'Verified sub-linear scaling!');

    const rForbid = await req('DELETE', `/api/articles/rosetta-level-two/comments/${state.commentId}`, {
      token: state.bobToken
    });
    assert.equal(rForbid.status, 403);
    assertApiErrorShape(rForbid.json, 'FORBIDDEN_COMMENT', 'SECURITY', 'delete comment by non-author');

    const rDel = await req('DELETE', `/api/articles/rosetta-level-two/comments/${state.commentId}`, {
      token: state.aliceToken
    });
    assert.equal(rDel.status, 204);
  });

  await runCase('09. PUT /api/articles/{slug}: 403 non-author, 409 stale version, RW-MNT-1 recompute & RW-MNT-2 lock guard', async () => {
    recordEndpoint('PUT /api/articles/{slug}');

    const rForbid = await req('PUT', '/api/articles/rosetta-level-two', {
      token: state.aliceToken,
      body: { title: 'Hijack', description: 'd', body: 'b', tagList: ['ai'], expectedVersion: 1 }
    });
    assert.equal(rForbid.status, 403);
    assertApiErrorShape(rForbid.json, 'FORBIDDEN_AUTHOR', 'SECURITY', 'non-author update');

    const rStale = await req('PUT', '/api/articles/rosetta-level-two', {
      token: state.bobToken,
      body: { title: 'Rosetta Level Two', description: 'd', body: 'b', tagList: ['ai'], expectedVersion: 99 }
    });
    assert.equal(rStale.status, 409);
    assertApiErrorShape(rStale.json, 'OPTIMISTIC_LOCK_CONFLICT', 'CONCURRENCY', 'stale version');

    const rLock = await req('PUT', '/api/articles/rosetta-level-two', {
      token: state.bobToken,
      body: {
        title: 'Rosetta Level Two',
        description: 'Locked final revision',
        body: 'Compact deterministic body.',
        tagList: ['wasm', 'ai'],
        expectedVersion: 1,
        locked: true
      }
    });
    assert.equal(rLock.status, 200);
    assert.equal(rLock.json.version, 2);
    assert.equal(rLock.json.readingTimeMinutes, 1);
    assert.equal(rLock.json.locked, true);

    const rLockedPut = await req('PUT', '/api/articles/rosetta-level-two', {
      token: state.bobToken,
      body: {
        title: 'Rosetta Level Two',
        description: 'Should fail',
        body: 'Blocked update',
        tagList: ['ai'],
        expectedVersion: 2
      }
    });
    assert.equal(rLockedPut.status, 409);
    assertApiErrorShape(rLockedPut.json, 'ARTICLE_LOCKED', 'INVARIANT', 'PUT on locked article');

    const rLockedComment = await req('POST', '/api/articles/rosetta-level-two/comments', {
      token: state.aliceToken,
      body: { body: 'Should be blocked by lock' }
    });
    assert.equal(rLockedComment.status, 409);
    assertApiErrorShape(rLockedComment.json, 'ARTICLE_LOCKED', 'INVARIANT', 'POST comment on locked article');
  });

  await runCase('10. GET /api/tags returns sorted distinct tags', async () => {
    recordEndpoint('GET /api/tags');
    const r = await req('GET', '/api/tags');
    assert.equal(r.status, 200);
    assert.deepEqual(r.json.tags, ['ai', 'wasm']);
  });

  await runCase('11. POST /api/articles/{slug}/export (RW-MNT-3 JSON + MARKDOWN + SHA-256 + atomic disk check)', async () => {
    recordEndpoint('POST /api/articles/{slug}/export');

    const rJson = await req('POST', '/api/articles/rosetta-level-two/export', { body: {} });
    assert.equal(rJson.status, 200);
    assert.equal(rJson.json.format, 'JSON');
    assert.equal(rJson.json.fileName, 'article-rosetta-level-two.json');
    assert.match(rJson.json.checksumSha256, SHA256_RE);

    const rMd = await req('POST', '/api/articles/rosetta-level-two/export', { body: { format: 'MARKDOWN' } });
    assert.equal(rMd.status, 200);
    assert.equal(rMd.json.format, 'MARKDOWN');
    assert.equal(rMd.json.fileName, 'article-rosetta-level-two.md');
    assert.match(rMd.json.checksumSha256, SHA256_RE);

    if (EXPORT_DIR) {
      const jsonFile = path.join(EXPORT_DIR, 'article-rosetta-level-two.json');
      const mdFile = path.join(EXPORT_DIR, 'article-rosetta-level-two.md');
      assert.ok(fs.existsSync(jsonFile), 'JSON export file missing on disk');
      assert.ok(fs.existsSync(mdFile), 'MARKDOWN export file missing on disk');

      const jsonBytes = fs.readFileSync(jsonFile);
      const mdBytes = fs.readFileSync(mdFile);
      assert.equal(jsonBytes.byteLength, rJson.json.bytesWritten);
      assert.equal(mdBytes.byteLength, rMd.json.bytesWritten);
      assert.equal(crypto.createHash('sha256').update(jsonBytes).digest('hex'), rJson.json.checksumSha256);
      assert.equal(crypto.createHash('sha256').update(mdBytes).digest('hex'), rMd.json.checksumSha256);

      const parsedJson = JSON.parse(jsonBytes.toString('utf8'));
      assert.equal(parsedJson.slug, 'rosetta-level-two');
      assert.equal(parsedJson.readingTimeMinutes, 1);
      assert.equal(parsedJson.locked, true);

      const mdText = mdBytes.toString('utf8');
      assert.ok(mdText.startsWith('---\nslug: rosetta-level-two\n'));
      assert.ok(mdText.includes('readingTimeMinutes: 1\n'));
      assert.ok(mdText.includes('locked: true\n'));
      assert.ok(mdText.includes('tags: [ai, wasm]\n'));
      assert.ok(mdText.includes('# Rosetta Level Two\n\n> Locked final revision\n\nCompact deterministic body.\n'));

      const entries = fs.readdirSync(EXPORT_DIR);
      const tmpFiles = entries.filter((e) => e.endsWith('.tmp'));
      assert.equal(tmpFiles.length, 0, `Leftover .tmp files found: ${tmpFiles.join(', ')}`);
    }

    const rBadFmt = await req('POST', '/api/articles/rosetta-level-two/export', { body: { format: 'XML' } });
    assert.equal(rBadFmt.status, 422);
    assertApiErrorShape(rBadFmt.json, 'VALIDATION_ERROR', 'VALIDATION', 'invalid export format');
  });

  await runCase('12. Unfavorite, Unfollow, and Delete article cascade (403 non-author + 204 author + 404 after)', async () => {
    recordEndpoint('DELETE /api/articles/{slug}/favorite');
    recordEndpoint('DELETE /api/articles/{slug}');

    const rUnfav = await req('DELETE', '/api/articles/rosetta-level-two/favorite', { token: state.aliceToken });
    assert.equal(rUnfav.status, 200);
    assert.equal(rUnfav.json.favoritesCount, 0);

    const rUnfollow = await req('DELETE', '/api/profiles/bob/follow', { token: state.aliceToken });
    assert.equal(rUnfollow.status, 200);
    assert.equal(rUnfollow.json.following, false);

    const rForbidDel = await req('DELETE', '/api/articles/rosetta-level-two', { token: state.aliceToken });
    assert.equal(rForbidDel.status, 403);
    assertApiErrorShape(rForbidDel.json, 'FORBIDDEN_AUTHOR', 'SECURITY', 'non-author delete');

    const rDel = await req('DELETE', '/api/articles/rosetta-level-two', { token: state.bobToken });
    assert.equal(rDel.status, 204);

    const rGone = await req('GET', '/api/articles/rosetta-level-two');
    assert.equal(rGone.status, 404);
    assertApiErrorShape(rGone.json, 'ARTICLE_NOT_FOUND', 'NOT_FOUND', 'deleted article');
  });

  await runCase('13. Malformed JSON returns 400 BAD_REQUEST (CONTRACT)', async () => {
    const r = await req('POST', '/api/users', { rawBody: '{not valid json' });
    assert.equal(r.status, 400);
    assertApiErrorShape(r.json, 'BAD_REQUEST', 'CONTRACT', 'malformed JSON');
  });

  const durationMs = Math.round((performance.now() - suiteStart) * 100) / 100;
  assert.equal(endpointsCovered.size, 21, `Expected 21 covered endpoints, got ${endpointsCovered.size}`);

  const summary = {
    schemaVersion: '0.2.0',
    milestone: 'M5',
    suite: 'realworld-conduit-m5-blackbox',
    generatedAtUtc: new Date().toISOString(),
    baseUrl: BASE_URL,
    totalCases: testResults.length,
    passedCases: testResults.filter((t) => t.passed).length,
    failedCases: testResults.filter((t) => !t.passed).length,
    endpointsCoveredCount: endpointsCovered.size,
    endpointsCovered: Array.from(endpointsCovered).sort(),
    durationMs,
    allPassed: testResults.every((t) => t.passed),
    cases: testResults
  };

  if (REPORT_PATH) {
    fs.mkdirSync(path.dirname(REPORT_PATH), { recursive: true });
    fs.writeFileSync(REPORT_PATH, `${JSON.stringify(summary, null, 2)}\n`, 'utf8');
  }
  console.log(`[blackbox-m5] ALL PASSED: ${summary.passedCases}/${summary.totalCases} cases, ${summary.endpointsCoveredCount}/21 endpoints in ${durationMs} ms`);
}

main().catch((err) => {
  console.error(`[blackbox-m5] FAILED: ${err.stack || err.message}`);
  process.exit(1);
});
