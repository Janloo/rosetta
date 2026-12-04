from __future__ import annotations

import hashlib
import json
import re
import time
from pathlib import Path
from uuid import uuid4

import pytest
from fastapi.testclient import TestClient

from app.main import Settings, create_app
from app.security import issue_jwt

UUID_RE = re.compile(r"^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$")
ISO_UTC_Z_RE = re.compile(r"^\d{4}-\d{2}-\d{2}T\d{2}:\d{2}:\d{2}\.\d+Z$")

SECRET_IBAN_ALICE = "IT60X0542811101000000123456"
SECRET_IBAN_BOB = "DE89370400440532013000"
SECRET_PASS_ALICE = "AlicePass#2026!"
SECRET_PASS_BOB = "BobApprover#2026!"
TEST_JWT_SECRET = "test-expenseflow-jwt-secret-key-min-32-bytes"


def assert_zero_leak(raw_text: str, extra_forbidden: list[str] | None = None) -> None:
    forbidden = [
        SECRET_IBAN_ALICE,
        SECRET_IBAN_BOB,
        SECRET_PASS_ALICE,
        SECRET_PASS_BOB,
        TEST_JWT_SECRET,
        "passwordHash",
        "password_hash",
        "pbkdf2$sha256$",
        "Traceback (most recent call last)",
        "sqlite3.",
        "SQLITE_",
        "INSERT INTO",
        "SELECT ",
        "UPDATE expense_claims",
    ]
    if extra_forbidden:
        forbidden.extend(extra_forbidden)
    for marker in forbidden:
        assert marker not in raw_text, f"GDPR/Zero-Leak violation: '{marker}' leaked in response: {raw_text}"


def assert_error_envelope(
    res,
    expected_status: int,
    expected_code: str,
    expected_category: str,
    extra_forbidden: list[str] | None = None,
) -> dict:
    assert res.status_code == expected_status, f"Expected {expected_status}, got {res.status_code}: {res.text}"
    assert_zero_leak(res.text, extra_forbidden)
    body = res.json()
    assert set(body.keys()) == {"code", "category", "message", "fieldErrors", "timestamp", "path"}
    assert body["code"] == expected_code
    assert body["category"] == expected_category
    assert isinstance(body["message"], str) and len(body["message"]) > 0
    assert isinstance(body["fieldErrors"], list)
    for fe in body["fieldErrors"]:
        assert set(fe.keys()) == {"field", "message"}
        assert isinstance(fe["field"], str) and len(fe["field"]) > 0
        assert isinstance(fe["message"], str) and len(fe["message"]) > 0
    assert ISO_UTC_Z_RE.match(body["timestamp"])
    assert body["path"].startswith("/")
    return body


@pytest.fixture()
def env_ctx(tmp_path: Path):
    export_dir = tmp_path / "exports"
    settings = Settings(
        port=8080,
        sqlite_path=":memory:",
        export_dir=str(export_dir),
        jwt_secret=TEST_JWT_SECRET,
    )
    app = create_app(settings)
    with TestClient(app, raise_server_exceptions=False) as client:
        yield client, export_dir


def _register(
    client: TestClient,
    email: str = "alice@expenseflow.test",
    full_name: str = "Alice Rossi",
    role: str = "EMPLOYEE",
    iban: str = SECRET_IBAN_ALICE,
    password: str = SECRET_PASS_ALICE,
):
    return client.post(
        "/api/operators",
        json={
            "email": email,
            "fullName": full_name,
            "role": role,
            "iban": iban,
            "password": password,
        },
    )


def test_health_up(env_ctx) -> None:
    client, _ = env_ctx
    res = client.get("/health")
    assert res.status_code == 200
    assert res.json() == {"status": "UP"}


def test_operator_register_login_and_auth_schemes(env_ctx) -> None:
    client, _ = env_ctx

    r_alice = _register(client)
    assert r_alice.status_code == 201
    assert_zero_leak(r_alice.text)
    alice = r_alice.json()
    assert set(alice.keys()) == {"id", "email", "fullName", "role", "token"}
    assert UUID_RE.match(alice["id"])
    assert alice["email"] == "alice@expenseflow.test"
    assert alice["fullName"] == "Alice Rossi"
    assert alice["role"] == "EMPLOYEE"

    r_dup = _register(client, full_name="Other Name")
    assert_error_envelope(r_dup, 409, "DUPLICATE_OPERATOR", "DB_CONSTRAINT")

    r_login = client.post(
        "/api/auth/login",
        json={"email": "alice@expenseflow.test", "password": SECRET_PASS_ALICE},
    )
    assert r_login.status_code == 200
    assert_zero_leak(r_login.text)
    assert r_login.json()["id"] == alice["id"]

    r_bad_pw = client.post(
        "/api/auth/login",
        json={"email": "alice@expenseflow.test", "password": "WrongPassword99!"},
    )
    assert_error_envelope(r_bad_pw, 401, "INVALID_CREDENTIALS", "SECURITY", ["WrongPassword99!"])

    r_unknown = client.post(
        "/api/auth/login",
        json={"email": "nobody@expenseflow.test", "password": "WrongPassword99!"},
    )
    assert_error_envelope(r_unknown, 401, "INVALID_CREDENTIALS", "SECURITY", ["nobody@expenseflow.test"])

    # Both Bearer and Token headers must be accepted
    for prefix in ("Bearer", "Token"):
        res = client.get("/api/cost-centers", headers={"Authorization": f"{prefix} {alice['token']}"})
        assert res.status_code == 200
        assert res.json() == {"items": [], "page": 0, "size": 20, "totalItems": 0, "totalPages": 0}

    # Missing, malformed, expired, and unknown-operator tokens -> 401 UNAUTHORIZED
    assert_error_envelope(client.get("/api/cost-centers"), 401, "UNAUTHORIZED", "SECURITY")
    assert_error_envelope(
        client.get("/api/cost-centers", headers={"Authorization": "Bearer not.a.jwt"}),
        401,
        "UNAUTHORIZED",
        "SECURITY",
    )
    expired_tok = issue_jwt(alice["id"], TEST_JWT_SECRET, ttl_seconds=-10)
    assert_error_envelope(
        client.get("/api/cost-centers", headers={"Authorization": f"Bearer {expired_tok}"}),
        401,
        "UNAUTHORIZED",
        "SECURITY",
    )
    ghost_tok = issue_jwt(str(uuid4()), TEST_JWT_SECRET)
    assert_error_envelope(
        client.post(
            "/api/cost-centers",
            headers={"Authorization": f"Bearer {ghost_tok}"},
            json={"code": "ENG-01", "name": "Engineering", "maxClaimCents": 50000},
        ),
        401,
        "UNAUTHORIZED",
        "SECURITY",
    )


def test_full_lifecycle_rbac_caps_optimistic_lock_and_voucher(env_ctx) -> None:
    client, export_dir = env_ctx

    alice = _register(client).json()
    bob = _register(
        client,
        email="bob@expenseflow.test",
        full_name="Bob Verdi",
        role="APPROVER",
        iban=SECRET_IBAN_BOB,
        password=SECRET_PASS_BOB,
    ).json()
    approver2 = _register(
        client,
        email="carla@expenseflow.test",
        full_name="Carla Neri",
        role="APPROVER",
        iban=SECRET_IBAN_BOB,
        password=SECRET_PASS_BOB,
    ).json()

    alice_h = {"Authorization": f"Bearer {alice['token']}"}
    bob_h = {"Authorization": f"Token {bob['token']}"}
    carla_h = {"Authorization": f"Bearer {carla['token']}"} if (carla := approver2) else {}

    # EMPLOYEE cannot create cost center
    r_forbidden_cc = client.post(
        "/api/cost-centers",
        headers=alice_h,
        json={"code": "ENG-2026", "name": "Engineering", "maxClaimCents": 100_000},
    )
    assert_error_envelope(r_forbidden_cc, 403, "FORBIDDEN_ROLE", "SECURITY")

    # APPROVER creates active and inactive cost centers
    r_cc1 = client.post(
        "/api/cost-centers",
        headers=bob_h,
        json={"code": "ENG-2026", "name": "Engineering R&D", "maxClaimCents": 100_000},
    )
    assert r_cc1.status_code == 201
    cc1 = r_cc1.json()
    assert cc1["active"] is True
    assert ISO_UTC_Z_RE.match(cc1["createdAt"])

    r_cc_dup = client.post(
        "/api/cost-centers",
        headers=bob_h,
        json={"code": "ENG-2026", "name": "Duplicate", "maxClaimCents": 50_000},
    )
    assert_error_envelope(r_cc_dup, 409, "DUPLICATE_COST_CENTER", "DB_CONSTRAINT")

    r_cc_inactive = client.post(
        "/api/cost-centers",
        headers=bob_h,
        json={"code": "ARCH-OLD", "name": "Archived Dept", "maxClaimCents": 50_000, "active": False},
    )
    assert r_cc_inactive.status_code == 201
    assert r_cc_inactive.json()["active"] is False

    # Cost centers pagination & ordering (code ASC, id ASC) + active filter
    r_list_all = client.get("/api/cost-centers", headers=alice_h)
    assert r_list_all.status_code == 200
    assert [c["code"] for c in r_list_all.json()["items"]] == ["ARCH-OLD", "ENG-2026"]
    assert r_list_all.json()["totalItems"] == 2
    assert r_list_all.json()["totalPages"] == 1

    r_list_active = client.get("/api/cost-centers?active=true&page=0&size=1", headers=alice_h)
    assert r_list_active.status_code == 200
    assert [c["code"] for c in r_list_active.json()["items"]] == ["ENG-2026"]
    assert r_list_active.json()["totalItems"] == 1
    assert r_list_active.json()["totalPages"] == 1

    # Claim creation guards: 404 unknown CC, 409 inactive CC, 422 exceeds cap
    assert_error_envelope(
        client.post(
            "/api/claims",
            headers=alice_h,
            json={"costCenterCode": "NOPE-99", "title": "Flight", "category": "TRAVEL", "amountCents": 5_000},
        ),
        404,
        "COST_CENTER_NOT_FOUND",
        "NOT_FOUND",
    )
    assert_error_envelope(
        client.post(
            "/api/claims",
            headers=alice_h,
            json={"costCenterCode": "ARCH-OLD", "title": "Flight", "category": "TRAVEL", "amountCents": 5_000},
        ),
        409,
        "INACTIVE_COST_CENTER",
        "INVARIANT",
    )
    assert_error_envelope(
        client.post(
            "/api/claims",
            headers=alice_h,
            json={"costCenterCode": "ENG-2026", "title": "Laptop", "category": "HARDWARE", "amountCents": 100_001},
        ),
        422,
        "EXCEEDS_COST_CENTER_CAP",
        "INVARIANT",
    )

    # Create valid claim (DRAFT, version=1)
    r_claim = client.post(
        "/api/claims",
        headers=alice_h,
        json={"costCenterCode": "ENG-2026", "title": "Train to Milan", "category": "TRAVEL", "amountCents": 45_000},
    )
    assert r_claim.status_code == 201
    assert_zero_leak(r_claim.text)
    claim = r_claim.json()
    claim_id = claim["id"]
    assert claim["status"] == "DRAFT"
    assert claim["version"] == 1
    assert claim["approverId"] is None
    assert claim["decisionNote"] is None

    # Voucher before APPROVED -> 409 CLAIM_NOT_APPROVED
    assert_error_envelope(
        client.post(f"/api/claims/{claim_id}/voucher", headers=alice_h),
        409,
        "CLAIM_NOT_APPROVED",
        "INVARIANT",
    )

    # Non-owner cannot edit or submit -> 403 FORBIDDEN_NOT_OWNER
    assert_error_envelope(
        client.put(
            f"/api/claims/{claim_id}",
            headers=bob_h,
            json={"title": "Hijack", "category": "TRAVEL", "amountCents": 1_000, "expectedVersion": 1},
        ),
        403,
        "FORBIDDEN_NOT_OWNER",
        "SECURITY",
    )
    assert_error_envelope(
        client.post(f"/api/claims/{claim_id}/submit", headers=bob_h, json={"expectedVersion": 1}),
        403,
        "FORBIDDEN_NOT_OWNER",
        "SECURITY",
    )

    # Update cap check & optimistic lock check -> version becomes 2
    assert_error_envelope(
        client.put(
            f"/api/claims/{claim_id}",
            headers=alice_h,
            json={"title": "Too Expensive", "category": "TRAVEL", "amountCents": 200_000, "expectedVersion": 1},
        ),
        422,
        "EXCEEDS_COST_CENTER_CAP",
        "INVARIANT",
    )
    assert_error_envelope(
        client.put(
            f"/api/claims/{claim_id}",
            headers=alice_h,
            json={"title": "Wrong Ver", "category": "TRAVEL", "amountCents": 50_000, "expectedVersion": 99},
        ),
        409,
        "OPTIMISTIC_LOCK_CONFLICT",
        "CONCURRENCY",
    )
    r_upd = client.put(
        f"/api/claims/{claim_id}",
        headers=alice_h,
        json={"title": "Train + Metro Milan", "category": "TRAVEL", "amountCents": 52_000, "expectedVersion": 1},
    )
    assert r_upd.status_code == 200
    assert r_upd.json()["version"] == 2
    assert r_upd.json()["amountCents"] == 52_000

    # Decide on DRAFT -> 409 INVALID_STATE_TRANSITION
    assert_error_envelope(
        client.post(
            f"/api/claims/{claim_id}/decide",
            headers=bob_h,
            json={"action": "APPROVE", "decisionNote": "Too early", "expectedVersion": 2},
        ),
        409,
        "INVALID_STATE_TRANSITION",
        "INVARIANT",
    )

    # Submit with stale version -> 409 OPTIMISTIC_LOCK_CONFLICT, then valid submit -> version 3
    assert_error_envelope(
        client.post(f"/api/claims/{claim_id}/submit", headers=alice_h, json={"expectedVersion": 1}),
        409,
        "OPTIMISTIC_LOCK_CONFLICT",
        "CONCURRENCY",
    )
    r_sub = client.post(f"/api/claims/{claim_id}/submit", headers=alice_h, json={"expectedVersion": 2})
    assert r_sub.status_code == 200
    assert r_sub.json()["status"] == "SUBMITTED"
    assert r_sub.json()["version"] == 3

    # Edit or re-submit after SUBMITTED -> 409
    assert_error_envelope(
        client.put(
            f"/api/claims/{claim_id}",
            headers=alice_h,
            json={"title": "Late Edit", "category": "TRAVEL", "amountCents": 50_000, "expectedVersion": 3},
        ),
        409,
        "CLAIM_NOT_EDITABLE",
        "INVARIANT",
    )
    assert_error_envelope(
        client.post(f"/api/claims/{claim_id}/submit", headers=alice_h, json={"expectedVersion": 3}),
        409,
        "INVALID_STATE_TRANSITION",
        "INVARIANT",
    )

    # EMPLOYEE cannot decide -> 403 FORBIDDEN_ROLE
    assert_error_envelope(
        client.post(
            f"/api/claims/{claim_id}/decide",
            headers=alice_h,
            json={"action": "APPROVE", "decisionNote": "Self employee", "expectedVersion": 3},
        ),
        403,
        "FORBIDDEN_ROLE",
        "SECURITY",
    )

    # APPROVER cannot self-approve own claim -> 403 SELF_APPROVAL_FORBIDDEN
    bob_claim = client.post(
        "/api/claims",
        headers=bob_h,
        json={"costCenterCode": "ENG-2026", "title": "Conference", "category": "TRAINING", "amountCents": 30_000},
    ).json()
    client.post(f"/api/claims/{bob_claim['id']}/submit", headers=bob_h, json={"expectedVersion": 1})
    assert_error_envelope(
        client.post(
            f"/api/claims/{bob_claim['id']}/decide",
            headers=bob_h,
            json={"action": "APPROVE", "decisionNote": "Approving myself", "expectedVersion": 2},
        ),
        403,
        "SELF_APPROVAL_FORBIDDEN",
        "SECURITY",
    )
    # Second approver rejects Bob's claim
    r_rej = client.post(
        f"/api/claims/{bob_claim['id']}/decide",
        headers=carla_h,
        json={"action": "REJECT", "decisionNote": "Missing receipt", "expectedVersion": 2},
    )
    assert r_rej.status_code == 200
    assert r_rej.json()["status"] == "REJECTED"
    assert r_rej.json()["approverId"] == carla["id"]
    assert r_rej.json()["decisionNote"] == "Missing receipt"

    # Decide Alice's claim: stale version -> 409, then APPROVE -> version 4
    assert_error_envelope(
        client.post(
            f"/api/claims/{claim_id}/decide",
            headers=bob_h,
            json={"action": "APPROVE", "decisionNote": "Stale", "expectedVersion": 2},
        ),
        409,
        "OPTIMISTIC_LOCK_CONFLICT",
        "CONCURRENCY",
    )
    r_app = client.post(
        f"/api/claims/{claim_id}/decide",
        headers=bob_h,
        json={"action": "APPROVE", "decisionNote": "Receipts verified", "expectedVersion": 3},
    )
    assert r_app.status_code == 200
    approved_claim = r_app.json()
    assert approved_claim["status"] == "APPROVED"
    assert approved_claim["approverId"] == bob["id"]
    assert approved_claim["decisionNote"] == "Receipts verified"
    assert approved_claim["version"] == 4

    # Re-deciding an APPROVED claim -> 409 INVALID_STATE_TRANSITION
    assert_error_envelope(
        client.post(
            f"/api/claims/{claim_id}/decide",
            headers=bob_h,
            json={"action": "REJECT", "decisionNote": "Changed mind", "expectedVersion": 4},
        ),
        409,
        "INVALID_STATE_TRANSITION",
        "INVARIANT",
    )

    # List claims filtering & GET by id
    r_get = client.get(f"/api/claims/{claim_id}", headers=alice_h)
    assert r_get.status_code == 200
    assert r_get.json() == approved_claim
    assert_error_envelope(
        client.get(f"/api/claims/{uuid4()}", headers=alice_h),
        404,
        "CLAIM_NOT_FOUND",
        "NOT_FOUND",
    )

    r_filtered = client.get(
        f"/api/claims?status=APPROVED&costCenterCode=ENG-2026&claimantId={alice['id']}",
        headers=alice_h,
    )
    assert r_filtered.status_code == 200
    assert r_filtered.json()["totalItems"] == 1
    assert r_filtered.json()["items"][0]["id"] == claim_id

    # Atomic voucher generation & disk verification (v2: JSON + CSV + SHA-256 + 409 guard)
    r_voucher = client.post(f"/api/claims/{claim_id}/voucher", headers=alice_h)
    assert r_voucher.status_code == 200
    assert_zero_leak(r_voucher.text)
    v_body = r_voucher.json()
    expected_file = f"voucher-{claim_id}.json"
    assert v_body["claimId"] == claim_id
    assert v_body["format"] == "JSON"
    assert v_body["fileName"] == expected_file
    assert ISO_UTC_Z_RE.match(v_body["generatedAt"])

    voucher_path = export_dir / expected_file
    assert voucher_path.is_file()
    raw_voucher = voucher_path.read_bytes()
    assert v_body["bytesWritten"] == len(raw_voucher)
    assert v_body["checksumSha256"] == hashlib.sha256(raw_voucher).hexdigest()
    assert_zero_leak(raw_voucher.decode("utf-8"))
    assert json.loads(raw_voucher.decode("utf-8")) == {**approved_claim, "voucherIssued": True}
    assert list(export_dir.glob("*.tmp")) == []

    # Re-issuing voucher on same claim -> 409 VOUCHER_ALREADY_ISSUED
    assert_error_envelope(
        client.post(f"/api/claims/{claim_id}/voucher", headers=alice_h),
        409,
        "VOUCHER_ALREADY_ISSUED",
        "INVARIANT",
    )

    # CR-1 MEALS deductible + CR-2 CSV voucher verification
    r_meals = client.post(
        "/api/claims",
        headers=alice_h,
        json={"costCenterCode": "ENG-2026", "title": "Team Dinner, Rome", "category": "MEALS", "amountCents": 1_800},
    )
    assert r_meals.status_code == 201
    meals_claim = r_meals.json()
    assert meals_claim["reimbursableCents"] == 1_300
    assert meals_claim["voucherIssued"] is False
    meals_id = meals_claim["id"]
    client.post(f"/api/claims/{meals_id}/submit", headers=alice_h, json={"expectedVersion": 1})
    client.post(
        f"/api/claims/{meals_id}/decide",
        headers=bob_h,
        json={"action": "APPROVE", "decisionNote": "Approved lunch", "expectedVersion": 2},
    )
    r_csv = client.post(f"/api/claims/{meals_id}/voucher", headers=alice_h, json={"format": "CSV"})
    assert r_csv.status_code == 200
    csv_body = r_csv.json()
    assert csv_body["format"] == "CSV"
    assert csv_body["fileName"] == f"voucher-{meals_id}.csv"
    csv_bytes = (export_dir / csv_body["fileName"]).read_bytes()
    assert csv_body["bytesWritten"] == len(csv_bytes)
    assert csv_body["checksumSha256"] == hashlib.sha256(csv_bytes).hexdigest()
    assert '"Team Dinner, Rome"' in csv_bytes.decode("utf-8")


def test_voucher_io_obstacle_returns_503_and_cleans_tmp(env_ctx) -> None:
    client, export_dir = env_ctx
    alice = _register(client).json()
    bob = _register(
        client,
        email="bob@expenseflow.test",
        full_name="Bob Verdi",
        role="APPROVER",
        iban=SECRET_IBAN_BOB,
        password=SECRET_PASS_BOB,
    ).json()
    alice_h = {"Authorization": f"Bearer {alice['token']}"}
    bob_h = {"Authorization": f"Bearer {bob['token']}"}

    client.post(
        "/api/cost-centers",
        headers=bob_h,
        json={"code": "OPS-01", "name": "Operations", "maxClaimCents": 50_000},
    )
    claim_id = client.post(
        "/api/claims",
        headers=alice_h,
        json={"costCenterCode": "OPS-01", "title": "Hotel", "category": "LODGING", "amountCents": 12_000},
    ).json()["id"]
    client.post(f"/api/claims/{claim_id}/submit", headers=alice_h, json={"expectedVersion": 1})
    client.post(
        f"/api/claims/{claim_id}/decide",
        headers=bob_h,
        json={"action": "APPROVE", "decisionNote": "OK", "expectedVersion": 2},
    )

    # Create obstacle directory named voucher-{claim_id}.json so os.replace fails
    obstacle_dir = export_dir / f"voucher-{claim_id}.json"
    obstacle_dir.mkdir(parents=True, exist_ok=True)

    r_err = client.post(f"/api/claims/{claim_id}/voucher", headers=alice_h)
    assert_error_envelope(r_err, 503, "VOUCHER_IO_ERROR", "FS_IO", [str(export_dir)])
    assert list(export_dir.glob(".*tmp")) == []
    assert list(export_dir.glob("*.tmp")) == []


def test_contract_400_vs_validation_422_and_gdpr_zero_leak(env_ctx) -> None:
    client, _ = env_ctx
    bob = _register(
        client,
        email="bob@expenseflow.test",
        full_name="Bob Verdi",
        role="APPROVER",
        iban=SECRET_IBAN_BOB,
        password=SECRET_PASS_BOB,
    ).json()
    bob_h = {"Authorization": f"Bearer {bob['token']}"}

    # 1. Missing/empty body, malformed JSON, non-object JSON roots -> 400 BAD_REQUEST (CONTRACT)
    for raw in (b"", b"   ", b"{malformed", b"[]", b'"just-a-string"', b"123", b"null"):
        res = client.post(
            "/api/operators",
            content=raw,
            headers={"Content-Type": "application/json"},
        )
        assert_error_envelope(res, 400, "BAD_REQUEST", "CONTRACT")

    # Protected endpoint with missing auth + malformed JSON -> 401 UNAUTHORIZED takes precedence
    res_unauth_bad = client.post(
        "/api/claims",
        content=b"{malformed",
        headers={"Content-Type": "application/json"},
    )
    assert_error_envelope(res_unauth_bad, 401, "UNAUTHORIZED", "SECURITY")

    # 2. Path & query contract errors -> 400 BAD_REQUEST (CONTRACT)
    for bad_url in (
        f"/api/claims/not-a-uuid-{SECRET_IBAN_ALICE}",
        "/api/claims?status=BOGUS",
        "/api/claims?page=abc",
        "/api/claims?size=xyz",
        "/api/claims?size=1.5",
        "/api/claims?claimantId=not-uuid",
        "/api/cost-centers?active=maybe",
        "/api/cost-centers?active=1",
    ):
        res = client.get(bad_url, headers=bob_h)
        assert_error_envelope(res, 400, "BAD_REQUEST", "CONTRACT")

    # 3. Query integer out-of-range -> 422 VALIDATION_ERROR (VALIDATION)
    for range_url in (
        "/api/cost-centers?page=-1",
        "/api/cost-centers?size=0",
        "/api/cost-centers?size=101",
        "/api/claims?page=-1",
        "/api/claims?size=0",
        "/api/claims?size=101",
    ):
        res = client.get(range_url, headers=bob_h)
        err = assert_error_envelope(res, 422, "VALIDATION_ERROR", "VALIDATION")
        assert len(err["fieldErrors"]) >= 1

    # 4. Strict Pydantic v2 body validation + GDPR zero-leak on rejected sensitive values -> 422
    bad_iban = "BAD_SECRET_IBAN_99999999"
    bad_email = "leaked-email-without-domain"
    bad_pw = "short7!"
    r_bad_op = client.post(
        "/api/operators",
        json={
            "email": bad_email,
            "fullName": "   \n\t  ",
            "role": "SUPERADMIN",
            "iban": bad_iban,
            "password": bad_pw,
            "extraSecret": "MUST_NOT_ECHO_EXTRA",
        },
    )
    err_op = assert_error_envelope(
        r_bad_op,
        422,
        "VALIDATION_ERROR",
        "VALIDATION",
        [bad_iban, bad_email, bad_pw, "MUST_NOT_ECHO_EXTRA", "SUPERADMIN"],
    )
    fields_reported = {fe["field"] for fe in err_op["fieldErrors"]}
    assert {"email", "fullName", "role", "iban", "password", "extraSecret"} <= fields_reported

    # Trailing newline in IBAN must be rejected
    r_nl_iban = _register(client, email="nl@expenseflow.test", iban=f"{SECRET_IBAN_ALICE}\n")
    assert_error_envelope(r_nl_iban, 422, "VALIDATION_ERROR", "VALIDATION")

    # StrictInt must reject booleans (True/False), floats, and numeric strings!
    for invalid_int in (True, False, 100.0, 250.5, "500"):
        r_strict = client.post(
            "/api/cost-centers",
            headers=bob_h,
            json={"code": "STR-01", "name": "Strict Dept", "maxClaimCents": invalid_int},
        )
        assert_error_envelope(r_strict, 422, "VALIDATION_ERROR", "VALIDATION")


def test_file_backed_wal_database_persistence(tmp_path: Path) -> None:
    db_file = tmp_path / "db" / "expenseflow.sqlite"
    export_dir = tmp_path / "exports"
    cfg = Settings(
        port=8080,
        sqlite_path=str(db_file),
        export_dir=str(export_dir),
        jwt_secret=TEST_JWT_SECRET,
    )
    with TestClient(create_app(cfg)) as c1:
        op = _register(c1, email="persisted@expenseflow.test").json()
        assert op["email"] == "persisted@expenseflow.test"

    # Re-open a fresh app instance on the same SQLite WAL file
    with TestClient(create_app(cfg)) as c2:
        r_login = c2.post(
            "/api/auth/login",
            json={"email": "persisted@expenseflow.test", "password": SECRET_PASS_ALICE},
        )
        assert r_login.status_code == 200
        assert r_login.json()["id"] == op["id"]
        time.sleep(0.01)
