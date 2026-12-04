import hashlib
import json
import os
import re
import sqlite3
from collections.abc import AsyncIterator
from contextlib import asynccontextmanager, suppress
from dataclasses import dataclass
from datetime import UTC, datetime
from pathlib import Path
from typing import Annotated, Any
from uuid import UUID, uuid4

import uvicorn
from fastapi import Body, Depends, FastAPI, Query, Request
from fastapi.exceptions import RequestValidationError
from fastapi.responses import JSONResponse
from pydantic import ValidationError
from starlette.exceptions import HTTPException as StarletteHTTPException

from app.db import Database
from app.schemas import (
    COST_CENTER_CODE_PATTERN,
    AuthOperatorResponse,
    ClaimStatus,
    CostCenterResponse,
    CreateClaimRequest,
    CreateCostCenterRequest,
    DecideClaimRequest,
    ExpenseClaimResponse,
    HealthResponse,
    IssueVoucherRequest,
    LoginRequest,
    PageResponse,
    QueryBool,
    QueryInt,
    RegisterOperatorRequest,
    SubmitClaimRequest,
    UpdateClaimRequest,
    VoucherResponse,
)
from app.security import extract_auth_token, hash_password, issue_jwt, verify_jwt, verify_password

DEFAULT_JWT_SECRET = "rosetta-expenseflow-m7-jwt-secret-2026-min-32-bytes"
PROTECTED_PREFIXES = ("/api/cost-centers", "/api/claims")
CONTRACT_QUERY_ERROR_TYPES = frozenset(
    {
        "int_parsing",
        "int_type",
        "int_from_float",
        "bool_parsing",
        "bool_type",
        "uuid_parsing",
        "uuid_type",
        "literal_error",
        "enum",
    }
)


@dataclass(frozen=True, slots=True)
class Settings:
    port: int = 8080
    sqlite_path: str = ":memory:"
    export_dir: str = "./build/exports"
    jwt_secret: str = DEFAULT_JWT_SECRET

    @classmethod
    def from_env(cls) -> Settings:
        raw_port = os.getenv("BENCH01_PORT") or os.getenv("SERVER_PORT") or "8080"
        return cls(
            port=int(raw_port),
            sqlite_path=os.getenv("BENCH01_SQLITE_PATH") or ":memory:",
            export_dir=os.getenv("BENCH01_EXPORT_DIR") or "./build/exports",
            jwt_secret=os.getenv("ROSETTA_JWT_SECRET") or DEFAULT_JWT_SECRET,
        )


class ApiError(Exception):
    def __init__(
        self,
        status_code: int,
        code: str,
        category: str,
        message: str,
        field_errors: list[dict[str, str]] | None = None,
    ) -> None:
        super().__init__(message)
        self.status_code = status_code
        self.code = code
        self.category = category
        self.message = message
        self.field_errors = field_errors or []


def utc_now_iso() -> str:
    return datetime.now(UTC).strftime("%Y-%m-%dT%H:%M:%S.%fZ")


IBAN_PATH_REDACT_RE = re.compile(r"[A-Z]{2}[0-9]{2}[A-Z0-9]{11,30}")


def build_error_response(
    request: Request,
    status_code: int,
    code: str,
    category: str,
    message: str,
    field_errors: list[dict[str, str]] | None = None,
) -> JSONResponse:
    safe_path = IBAN_PATH_REDACT_RE.sub("[REDACTED]", request.url.path)
    return JSONResponse(
        status_code=status_code,
        content={
            "code": code,
            "category": category,
            "message": message,
            "fieldErrors": field_errors or [],
            "timestamp": utc_now_iso(),
            "path": safe_path,
        },
    )


def _safe_validation_message(err: dict[str, Any]) -> str:
    etype = str(err.get("type", ""))
    ctx = err.get("ctx") if isinstance(err.get("ctx"), dict) else {}
    if etype == "missing":
        return "Field is required"
    if etype == "extra_forbidden":
        return "Unknown field"
    if etype == "string_type":
        return "Expected string value"
    if etype == "string_too_short":
        bound = ctx.get("min_length")
        return f"Length must be >= {bound}" if isinstance(bound, int) else "String is too short"
    if etype == "string_too_long":
        bound = ctx.get("max_length")
        return f"Length must be <= {bound}" if isinstance(bound, int) else "String is too long"
    if etype == "string_pattern_mismatch":
        return "Value does not match required format"
    if etype == "blank_string":
        return "Must not be blank"
    if etype in {"int_type", "int_parsing", "int_from_float"}:
        return "Expected integer value"
    if etype in {"bool_type", "bool_parsing"}:
        return "Expected boolean value"
    if etype == "greater_than_equal":
        bound = ctx.get("ge")
        return f"Must be >= {bound}" if isinstance(bound, int) else "Value is below minimum"
    if etype == "less_than_equal":
        bound = ctx.get("le")
        return f"Must be <= {bound}" if isinstance(bound, int) else "Value exceeds maximum"
    if etype == "greater_than":
        bound = ctx.get("gt")
        return f"Must be > {bound}" if isinstance(bound, int) else "Value is too small"
    if etype == "less_than":
        bound = ctx.get("lt")
        return f"Must be < {bound}" if isinstance(bound, int) else "Value is too large"
    if etype in {"literal_error", "enum"}:
        return "Unsupported enum value"
    if etype in {"uuid_parsing", "uuid_type"}:
        return "Invalid UUID format"
    return "Invalid field value"


def _row_to_cost_center(row: sqlite3.Row) -> dict[str, Any]:
    return {
        "id": row["id"],
        "code": row["code"],
        "name": row["name"],
        "maxClaimCents": int(row["max_claim_cents"]),
        "active": bool(row["active"]),
        "createdAt": row["created_at"],
    }


def _compute_reimbursable_cents(category: str, amount_cents: int) -> int:
    if category == "MEALS":
        return amount_cents - 500 if amount_cents > 500 else 0
    return amount_cents


VOUCHER_CSV_COLS = (
    "id",
    "claimantId",
    "costCenterId",
    "costCenterCode",
    "title",
    "category",
    "amountCents",
    "reimbursableCents",
    "status",
    "approverId",
    "decisionNote",
    "version",
    "voucherIssued",
)


def _escape_csv_cell(val: Any) -> str:
    if val is None:
        return ""
    if isinstance(val, bool):
        s = "true" if val else "false"
    else:
        s = str(val)
    if any(ch in s for ch in (',', '"', '\r', '\n')):
        return '"' + s.replace('"', '""') + '"'
    return s


def _encode_voucher_csv(doc: dict[str, Any]) -> bytes:
    header = ",".join(_escape_csv_cell(c) for c in VOUCHER_CSV_COLS)
    row = ",".join(_escape_csv_cell(doc.get(c)) for c in VOUCHER_CSV_COLS)
    return f"{header}\n{row}\n".encode("utf-8")


def _row_to_claim(row: sqlite3.Row) -> dict[str, Any]:
    return {
        "id": row["id"],
        "claimantId": row["claimant_id"],
        "costCenterId": row["cost_center_id"],
        "costCenterCode": row["cost_center_code"],
        "title": row["title"],
        "category": row["category"],
        "amountCents": int(row["amount_cents"]),
        "reimbursableCents": int(row["reimbursable_cents"]),
        "status": row["status"],
        "approverId": row["approver_id"],
        "decisionNote": row["decision_note"],
        "version": int(row["version"]),
        "voucherIssued": bool(row["voucher_issued"]),
        "createdAt": row["created_at"],
        "updatedAt": row["updated_at"],
    }


def create_app(settings: Settings | None = None) -> FastAPI:
    cfg = settings or Settings.from_env()
    db = Database(cfg.sqlite_path)

    @asynccontextmanager
    async def lifespan(_app: FastAPI) -> AsyncIterator[None]:
        try:
            yield
        finally:
            db.close()

    app = FastAPI(title="ExpenseFlow Baseline API", version="0.1.0", lifespan=lifespan)
    app.state.settings = cfg
    app.state.db = db

    def require_auth_uid(request: Request) -> str:
        token = extract_auth_token(request.headers.get("authorization"))
        if not token:
            raise ApiError(401, "UNAUTHORIZED", "SECURITY", "Authentication required")
        uid = verify_jwt(token, cfg.jwt_secret)
        if not uid:
            raise ApiError(401, "UNAUTHORIZED", "SECURITY", "Invalid or expired token")
        return uid

    @app.exception_handler(ApiError)
    async def handle_api_error(request: Request, exc: ApiError) -> JSONResponse:
        return build_error_response(
            request,
            exc.status_code,
            exc.code,
            exc.category,
            exc.message,
            exc.field_errors,
        )

    @app.exception_handler(RequestValidationError)
    async def handle_validation_error(request: Request, exc: RequestValidationError) -> JSONResponse:
        if request.url.path.startswith(PROTECTED_PREFIXES):
            token = extract_auth_token(request.headers.get("authorization"))
            if not token or not verify_jwt(token, cfg.jwt_secret):
                return build_error_response(request, 401, "UNAUTHORIZED", "SECURITY", "Authentication required")

        errors = exc.errors()
        for err in errors:
            loc = err.get("loc", ())
            source = str(loc[0]) if loc else ""
            etype = str(err.get("type", ""))
            if source == "path":
                return build_error_response(request, 400, "BAD_REQUEST", "CONTRACT", "Invalid path parameter")
            if source == "body" and (etype == "json_invalid" or len(loc) == 1):
                return build_error_response(request, 400, "BAD_REQUEST", "CONTRACT", "Malformed or missing JSON object")
            if source == "query" and etype in CONTRACT_QUERY_ERROR_TYPES:
                return build_error_response(request, 400, "BAD_REQUEST", "CONTRACT", "Invalid query parameter")

        field_errors = [
            {
                "field": ".".join(str(part) for part in err.get("loc", ())[1:]) or "request",
                "message": _safe_validation_message(err),
            }
            for err in errors
        ]
        return build_error_response(
            request,
            422,
            "VALIDATION_ERROR",
            "VALIDATION",
            "Request validation failed",
            field_errors,
        )

    @app.exception_handler(StarletteHTTPException)
    async def handle_http_exception(request: Request, exc: StarletteHTTPException) -> JSONResponse:
        if exc.status_code == 404:
            return build_error_response(request, 404, "NOT_FOUND", "NOT_FOUND", "Resource not found")
        if exc.status_code == 405:
            return build_error_response(request, 405, "METHOD_NOT_ALLOWED", "CONTRACT", "Method not allowed")
        return build_error_response(request, exc.status_code, "HTTP_ERROR", "CONTRACT", "Request failed")

    @app.exception_handler(Exception)
    async def handle_unexpected_exception(request: Request, _exc: Exception) -> JSONResponse:
        return build_error_response(request, 500, "INTERNAL_ERROR", "INTERNAL", "Internal server error")

    @app.get("/health", response_model=HealthResponse)
    def health() -> dict[str, str]:
        return {"status": "UP"}

    @app.post("/api/operators", status_code=201, response_model=AuthOperatorResponse)
    def register_operator(body: Annotated[RegisterOperatorRequest, Body()]) -> dict[str, Any]:
        op_id = str(uuid4())
        now = utc_now_iso()
        pw_hash = hash_password(body.password)
        try:
            with db.write() as conn:
                conn.execute(
                    """
                    INSERT INTO operators (id, email, full_name, role, iban, password_hash, created_at)
                    VALUES (?, ?, ?, ?, ?, ?, ?)
                    """,
                    (op_id, body.email, body.fullName, body.role, body.iban, pw_hash, now),
                )
        except sqlite3.IntegrityError as exc:
            if "UNIQUE" in str(exc).upper():
                raise ApiError(409, "DUPLICATE_OPERATOR", "DB_CONSTRAINT", "Operator email already exists") from exc
            raise
        token = issue_jwt(op_id, cfg.jwt_secret)
        return {
            "id": op_id,
            "email": body.email,
            "fullName": body.fullName,
            "role": body.role,
            "token": token,
        }

    @app.post("/api/auth/login", response_model=AuthOperatorResponse)
    def login(body: Annotated[LoginRequest, Body()]) -> dict[str, Any]:
        with db.read() as conn:
            row = conn.execute(
                "SELECT id, email, full_name, role, password_hash FROM operators WHERE email = ?",
                (body.email,),
            ).fetchone()
        if row is None or not verify_password(body.password, row["password_hash"]):
            raise ApiError(401, "INVALID_CREDENTIALS", "SECURITY", "Invalid email or password")
        token = issue_jwt(row["id"], cfg.jwt_secret)
        return {
            "id": row["id"],
            "email": row["email"],
            "fullName": row["full_name"],
            "role": row["role"],
            "token": token,
        }

    @app.post("/api/cost-centers", status_code=201, response_model=CostCenterResponse)
    def create_cost_center(
        body: Annotated[CreateCostCenterRequest, Body()],
        uid: Annotated[str, Depends(require_auth_uid)],
    ) -> dict[str, Any]:
        cc_id = str(uuid4())
        now = utc_now_iso()
        try:
            with db.write() as conn:
                actor = conn.execute("SELECT role FROM operators WHERE id = ?", (uid,)).fetchone()
                if actor is None:
                    raise ApiError(401, "UNAUTHORIZED", "SECURITY", "Operator not found")
                if actor["role"] != "APPROVER":
                    raise ApiError(403, "FORBIDDEN_ROLE", "SECURITY", "Approver role required")
                conn.execute(
                    """
                    INSERT INTO cost_centers (id, code, name, max_claim_cents, active, created_at)
                    VALUES (?, ?, ?, ?, ?, ?)
                    """,
                    (cc_id, body.code, body.name, body.maxClaimCents, int(body.active), now),
                )
        except sqlite3.IntegrityError as exc:
            if "UNIQUE" in str(exc).upper():
                raise ApiError(409, "DUPLICATE_COST_CENTER", "DB_CONSTRAINT", "Cost center code already exists") from exc
            raise
        return {
            "id": cc_id,
            "code": body.code,
            "name": body.name,
            "maxClaimCents": body.maxClaimCents,
            "active": body.active,
            "createdAt": now,
        }

    @app.get("/api/cost-centers", response_model=PageResponse[CostCenterResponse])
    def list_cost_centers(
        _uid: Annotated[str, Depends(require_auth_uid)],
        active: Annotated[QueryBool | None, Query()] = None,
        page: Annotated[QueryInt, Query(ge=0, le=10_000)] = 0,
        size: Annotated[QueryInt, Query(ge=1, le=100)] = 20,
    ) -> dict[str, Any]:
        where_sql = " WHERE active = ?" if active is not None else ""
        params: tuple[Any, ...] = (int(active),) if active is not None else ()
        with db.read() as conn:
            total_items = int(
                conn.execute(f"SELECT COUNT(*) FROM cost_centers{where_sql}", params).fetchone()[0]
            )
            total_pages = (total_items + size - 1) // size
            rows = (
                conn.execute(
                    f"SELECT * FROM cost_centers{where_sql} ORDER BY code ASC, id ASC LIMIT ? OFFSET ?",
                    (*params, size, page * size),
                ).fetchall()
                if total_items > 0 and page * size < total_items
                else []
            )
        return {
            "items": [_row_to_cost_center(r) for r in rows],
            "page": page,
            "size": size,
            "totalItems": total_items,
            "totalPages": total_pages,
        }

    @app.post("/api/claims", status_code=201, response_model=ExpenseClaimResponse)
    def create_claim(
        body: Annotated[CreateClaimRequest, Body()],
        uid: Annotated[str, Depends(require_auth_uid)],
    ) -> dict[str, Any]:
        claim_id = str(uuid4())
        now = utc_now_iso()
        with db.write() as conn:
            if conn.execute("SELECT 1 FROM operators WHERE id = ?", (uid,)).fetchone() is None:
                raise ApiError(401, "UNAUTHORIZED", "SECURITY", "Operator not found")
            cc = conn.execute(
                "SELECT id, code, max_claim_cents, active FROM cost_centers WHERE code = ?",
                (body.costCenterCode,),
            ).fetchone()
            if cc is None:
                raise ApiError(404, "COST_CENTER_NOT_FOUND", "NOT_FOUND", "Cost center not found")
            if not bool(cc["active"]):
                raise ApiError(409, "INACTIVE_COST_CENTER", "INVARIANT", "Cost center is inactive")
            if body.amountCents > int(cc["max_claim_cents"]):
                raise ApiError(422, "EXCEEDS_COST_CENTER_CAP", "INVARIANT", "Claim amount exceeds cost center cap")
            reimbursable_cents = _compute_reimbursable_cents(body.category, body.amountCents)
            try:
                conn.execute(
                    """
                    INSERT INTO expense_claims (
                        id, claimant_id, cost_center_id, cost_center_code, title, category,
                        amount_cents, reimbursable_cents, status, approver_id, decision_note, version, created_at, updated_at
                    )
                    VALUES (?, ?, ?, ?, ?, ?, ?, ?, 'DRAFT', NULL, NULL, 1, ?, ?)
                    """,
                    (
                        claim_id,
                        uid,
                        cc["id"],
                        cc["code"],
                        body.title,
                        body.category,
                        body.amountCents,
                        reimbursable_cents,
                        now,
                        now,
                    ),
                )
            except sqlite3.IntegrityError as exc:
                if "check constraint" in str(exc).lower():
                    raise ApiError(
                        422,
                        "POLICY_CHECK_VIOLATION",
                        "INVARIANT",
                        "Claim violates database policy constraint",
                    ) from exc
                raise
            saved = conn.execute("SELECT * FROM expense_claims WHERE id = ?", (claim_id,)).fetchone()
        return _row_to_claim(saved)

    @app.get("/api/claims", response_model=PageResponse[ExpenseClaimResponse])
    def list_claims(
        _uid: Annotated[str, Depends(require_auth_uid)],
        status: Annotated[ClaimStatus | None, Query()] = None,
        costCenterCode: Annotated[
            str | None, Query(min_length=2, max_length=24, pattern=COST_CENTER_CODE_PATTERN)
        ] = None,
        claimantId: Annotated[UUID | None, Query()] = None,
        page: Annotated[QueryInt, Query(ge=0, le=10_000)] = 0,
        size: Annotated[QueryInt, Query(ge=1, le=100)] = 20,
    ) -> dict[str, Any]:
        clauses: list[str] = []
        params: list[Any] = []
        if status is not None:
            clauses.append("status = ?")
            params.append(status)
        if costCenterCode is not None:
            clauses.append("cost_center_code = ?")
            params.append(costCenterCode)
        if claimantId is not None:
            clauses.append("claimant_id = ?")
            params.append(str(claimantId).lower())
        where_sql = f" WHERE {' AND '.join(clauses)}" if clauses else ""

        with db.read() as conn:
            total_items = int(
                conn.execute(f"SELECT COUNT(*) FROM expense_claims{where_sql}", params).fetchone()[0]
            )
            total_pages = (total_items + size - 1) // size
            rows = (
                conn.execute(
                    f"SELECT * FROM expense_claims{where_sql} ORDER BY created_at DESC, id ASC LIMIT ? OFFSET ?",
                    (*params, size, page * size),
                ).fetchall()
                if total_items > 0 and page * size < total_items
                else []
            )
        return {
            "items": [_row_to_claim(r) for r in rows],
            "page": page,
            "size": size,
            "totalItems": total_items,
            "totalPages": total_pages,
        }

    @app.get("/api/claims/{id}", response_model=ExpenseClaimResponse)
    def get_claim(
        id: UUID,
        _uid: Annotated[str, Depends(require_auth_uid)],
    ) -> dict[str, Any]:
        claim_id = str(id).lower()
        with db.read() as conn:
            row = conn.execute("SELECT * FROM expense_claims WHERE id = ?", (claim_id,)).fetchone()
        if row is None:
            raise ApiError(404, "CLAIM_NOT_FOUND", "NOT_FOUND", "Expense claim not found")
        return _row_to_claim(row)

    @app.put("/api/claims/{id}", response_model=ExpenseClaimResponse)
    def update_claim(
        id: UUID,
        body: Annotated[UpdateClaimRequest, Body()],
        uid: Annotated[str, Depends(require_auth_uid)],
    ) -> dict[str, Any]:
        claim_id = str(id).lower()
        now = utc_now_iso()
        with db.write() as conn:
            cur = conn.execute("SELECT * FROM expense_claims WHERE id = ?", (claim_id,)).fetchone()
            if cur is None:
                raise ApiError(404, "CLAIM_NOT_FOUND", "NOT_FOUND", "Expense claim not found")
            if cur["claimant_id"] != uid:
                raise ApiError(403, "FORBIDDEN_NOT_OWNER", "SECURITY", "Only the claimant can edit this claim")
            if cur["status"] != "DRAFT":
                raise ApiError(409, "CLAIM_NOT_EDITABLE", "INVARIANT", "Only DRAFT claims can be edited")
            cc = conn.execute(
                "SELECT max_claim_cents FROM cost_centers WHERE id = ?",
                (cur["cost_center_id"],),
            ).fetchone()
            if cc is None:
                raise ApiError(404, "COST_CENTER_NOT_FOUND", "NOT_FOUND", "Cost center not found")
            if body.amountCents > int(cc["max_claim_cents"]):
                raise ApiError(422, "EXCEEDS_COST_CENTER_CAP", "INVARIANT", "Claim amount exceeds cost center cap")
            reimbursable_cents = _compute_reimbursable_cents(body.category, body.amountCents)
            res = conn.execute(
                """
                UPDATE expense_claims
                SET title = ?, category = ?, amount_cents = ?, reimbursable_cents = ?, version = version + 1, updated_at = ?
                WHERE id = ? AND version = ?
                """,
                (body.title, body.category, body.amountCents, reimbursable_cents, now, claim_id, body.expectedVersion),
            )
            if res.rowcount == 0:
                raise ApiError(409, "OPTIMISTIC_LOCK_CONFLICT", "CONCURRENCY", "Optimistic lock conflict")
            updated = conn.execute("SELECT * FROM expense_claims WHERE id = ?", (claim_id,)).fetchone()
        return _row_to_claim(updated)

    @app.post("/api/claims/{id}/submit", response_model=ExpenseClaimResponse)
    def submit_claim(
        id: UUID,
        body: Annotated[SubmitClaimRequest, Body()],
        uid: Annotated[str, Depends(require_auth_uid)],
    ) -> dict[str, Any]:
        claim_id = str(id).lower()
        now = utc_now_iso()
        with db.write() as conn:
            cur = conn.execute("SELECT * FROM expense_claims WHERE id = ?", (claim_id,)).fetchone()
            if cur is None:
                raise ApiError(404, "CLAIM_NOT_FOUND", "NOT_FOUND", "Expense claim not found")
            if cur["claimant_id"] != uid:
                raise ApiError(403, "FORBIDDEN_NOT_OWNER", "SECURITY", "Only the claimant can submit this claim")
            if cur["status"] != "DRAFT":
                raise ApiError(409, "INVALID_STATE_TRANSITION", "INVARIANT", "Invalid claim state transition")
            res = conn.execute(
                """
                UPDATE expense_claims
                SET status = 'SUBMITTED', version = version + 1, updated_at = ?
                WHERE id = ? AND version = ?
                """,
                (now, claim_id, body.expectedVersion),
            )
            if res.rowcount == 0:
                raise ApiError(409, "OPTIMISTIC_LOCK_CONFLICT", "CONCURRENCY", "Optimistic lock conflict")
            updated = conn.execute("SELECT * FROM expense_claims WHERE id = ?", (claim_id,)).fetchone()
        return _row_to_claim(updated)

    @app.post("/api/claims/{id}/decide", response_model=ExpenseClaimResponse)
    def decide_claim(
        id: UUID,
        body: Annotated[DecideClaimRequest, Body()],
        uid: Annotated[str, Depends(require_auth_uid)],
    ) -> dict[str, Any]:
        claim_id = str(id).lower()
        next_status = "APPROVED" if body.action == "APPROVE" else "REJECTED"
        now = utc_now_iso()
        with db.write() as conn:
            actor = conn.execute("SELECT role FROM operators WHERE id = ?", (uid,)).fetchone()
            if actor is None:
                raise ApiError(401, "UNAUTHORIZED", "SECURITY", "Operator not found")
            if actor["role"] != "APPROVER":
                raise ApiError(403, "FORBIDDEN_ROLE", "SECURITY", "Approver role required")
            cur = conn.execute("SELECT * FROM expense_claims WHERE id = ?", (claim_id,)).fetchone()
            if cur is None:
                raise ApiError(404, "CLAIM_NOT_FOUND", "NOT_FOUND", "Expense claim not found")
            if uid == cur["claimant_id"]:
                raise ApiError(403, "SELF_APPROVAL_FORBIDDEN", "SECURITY", "Self-approval is forbidden")
            if cur["status"] != "SUBMITTED":
                raise ApiError(409, "INVALID_STATE_TRANSITION", "INVARIANT", "Invalid claim state transition")
            res = conn.execute(
                """
                UPDATE expense_claims
                SET status = ?, approver_id = ?, decision_note = ?, version = version + 1, updated_at = ?
                WHERE id = ? AND version = ?
                """,
                (next_status, uid, body.decisionNote, now, claim_id, body.expectedVersion),
            )
            if res.rowcount == 0:
                raise ApiError(409, "OPTIMISTIC_LOCK_CONFLICT", "CONCURRENCY", "Optimistic lock conflict")
            updated = conn.execute("SELECT * FROM expense_claims WHERE id = ?", (claim_id,)).fetchone()
        return _row_to_claim(updated)

    @app.post("/api/claims/{id}/voucher", response_model=VoucherResponse)
    async def issue_voucher(
        id: UUID,
        request: Request,
        _uid: Annotated[str, Depends(require_auth_uid)],
    ) -> dict[str, Any]:
        raw_body = await request.body()
        fmt = "JSON"
        if raw_body and raw_body.strip():
            try:
                parsed = json.loads(raw_body)
            except ValueError as exc:
                raise ApiError(400, "BAD_REQUEST", "CONTRACT", "Malformed JSON payload") from exc
            if not isinstance(parsed, dict):
                raise ApiError(400, "BAD_REQUEST", "CONTRACT", "Expected JSON object payload")
            try:
                req_model = IssueVoucherRequest.model_validate(parsed)
            except ValidationError as exc:
                field_errors = [
                    {
                        "field": ".".join(str(p) for p in err.get("loc", ())) or "request",
                        "message": _safe_validation_message(err),
                    }
                    for err in exc.errors()
                ]
                raise ApiError(422, "VALIDATION_ERROR", "VALIDATION", "Request validation failed", field_errors) from exc
            if req_model.format is not None:
                fmt = req_model.format

        claim_id = str(id).lower()
        with db.read() as conn:
            row = conn.execute("SELECT * FROM expense_claims WHERE id = ?", (claim_id,)).fetchone()
        if row is None:
            raise ApiError(404, "CLAIM_NOT_FOUND", "NOT_FOUND", "Expense claim not found")
        claim = _row_to_claim(row)
        if claim["status"] != "APPROVED":
            raise ApiError(409, "CLAIM_NOT_APPROVED", "INVARIANT", "Claim must be APPROVED before issuing voucher")
        if claim["voucherIssued"]:
            raise ApiError(409, "VOUCHER_ALREADY_ISSUED", "INVARIANT", "Voucher already issued")

        doc = {**claim, "voucherIssued": True}
        ext = "json" if fmt == "JSON" else "csv"
        file_name = f"voucher-{claim_id}.{ext}"
        payload_bytes = (
            json.dumps(doc, separators=(",", ":"), ensure_ascii=False).encode("utf-8")
            if fmt == "JSON"
            else _encode_voucher_csv(doc)
        )
        export_root = Path(cfg.export_dir)
        tmp_path: Path | None = None
        fd: int | None = None
        try:
            export_root.mkdir(parents=True, exist_ok=True)
            target_path = export_root / file_name
            tmp_path = export_root / f".{file_name}.{uuid4().hex}.tmp"
            fd = os.open(tmp_path, os.O_WRONLY | os.O_CREAT | os.O_EXCL | getattr(os, "O_BINARY", 0), 0o600)
            os.write(fd, payload_bytes)
            os.fsync(fd)
            os.close(fd)
            fd = None
            os.replace(tmp_path, target_path)
        except OSError as exc:
            if fd is not None:
                with suppress(OSError):
                    os.close(fd)
            if tmp_path is not None:
                with suppress(OSError):
                    tmp_path.unlink(missing_ok=True)
            raise ApiError(503, "VOUCHER_IO_ERROR", "FS_IO", "Failed writing voucher file") from exc

        now = utc_now_iso()
        with db.write() as conn:
            conn.execute(
                "UPDATE expense_claims SET voucher_issued = 1, updated_at = ? WHERE id = ?",
                (now, claim_id),
            )

        checksum_sha256 = hashlib.sha256(payload_bytes).hexdigest()
        return {
            "claimId": claim_id,
            "format": fmt,
            "fileName": file_name,
            "bytesWritten": len(payload_bytes),
            "checksumSha256": checksum_sha256,
            "generatedAt": now,
        }

    return app


if __name__ == "__main__":
    runtime_cfg = Settings.from_env()
    uvicorn.run(create_app(runtime_cfg), host="127.0.0.1", port=runtime_cfg.port, log_level="warning")
else:
    app = create_app()
