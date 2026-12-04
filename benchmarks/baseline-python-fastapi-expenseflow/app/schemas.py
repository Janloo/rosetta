from __future__ import annotations

import re
from typing import Annotated, Generic, Literal, TypeVar

from pydantic import AfterValidator, BaseModel, BeforeValidator, ConfigDict, Field, StrictBool, StrictInt, StrictStr
from pydantic_core import PydanticCustomError

OperatorRole = Literal["EMPLOYEE", "APPROVER"]
ExpenseCategory = Literal["TRAVEL", "MEALS", "LODGING", "HARDWARE", "TRAINING"]
ClaimStatus = Literal["DRAFT", "SUBMITTED", "APPROVED", "REJECTED"]
DecisionAction = Literal["APPROVE", "REJECT"]
VoucherFormat = Literal["JSON", "CSV"]

EMAIL_PATTERN = r"^[^@\s]+@[^@\s]+\.[^@\s]+$"
IBAN_PATTERN = r"^[A-Z]{2}[0-9]{2}[A-Z0-9]{11,30}$"
COST_CENTER_CODE_PATTERN = r"^[A-Z0-9-]+$"
INT_QUERY_RE = re.compile(r"-?\d+")


def _require_non_blank(value: str) -> str:
    if not value.strip():
        raise PydanticCustomError("blank_string", "Must not be blank")
    return value


def _parse_query_bool(value: object) -> bool:
    if isinstance(value, bool):
        return value
    if isinstance(value, str):
        low = value.lower()
        if low == "true":
            return True
        if low == "false":
            return False
    raise PydanticCustomError("bool_parsing", "Invalid boolean parameter")


def _parse_query_int(value: object) -> int:
    if isinstance(value, int) and not isinstance(value, bool):
        return value
    if isinstance(value, str) and INT_QUERY_RE.fullmatch(value):
        return int(value)
    raise PydanticCustomError("int_parsing", "Invalid integer parameter")


NonBlankStrictStr = Annotated[StrictStr, AfterValidator(_require_non_blank)]
QueryBool = Annotated[bool, BeforeValidator(_parse_query_bool)]
QueryInt = Annotated[int, BeforeValidator(_parse_query_int)]


class StrictRequestModel(BaseModel):
    model_config = ConfigDict(extra="forbid", strict=True)


class RegisterOperatorRequest(StrictRequestModel):
    email: StrictStr = Field(min_length=3, max_length=120, pattern=EMAIL_PATTERN)
    fullName: NonBlankStrictStr = Field(min_length=1, max_length=80)
    role: OperatorRole
    iban: StrictStr = Field(min_length=15, max_length=34, pattern=IBAN_PATTERN)
    password: NonBlankStrictStr = Field(min_length=8, max_length=128)


class LoginRequest(StrictRequestModel):
    email: StrictStr = Field(min_length=3, max_length=120, pattern=EMAIL_PATTERN)
    password: NonBlankStrictStr = Field(min_length=8, max_length=128)


class CreateCostCenterRequest(StrictRequestModel):
    code: StrictStr = Field(min_length=2, max_length=24, pattern=COST_CENTER_CODE_PATTERN)
    name: NonBlankStrictStr = Field(min_length=1, max_length=100)
    maxClaimCents: StrictInt = Field(ge=100, le=10_000_000)
    active: StrictBool = True


class CreateClaimRequest(StrictRequestModel):
    costCenterCode: StrictStr = Field(min_length=2, max_length=24, pattern=COST_CENTER_CODE_PATTERN)
    title: NonBlankStrictStr = Field(min_length=1, max_length=140)
    category: ExpenseCategory
    amountCents: StrictInt = Field(ge=1, le=10_000_000)


class UpdateClaimRequest(StrictRequestModel):
    title: NonBlankStrictStr = Field(min_length=1, max_length=140)
    category: ExpenseCategory
    amountCents: StrictInt = Field(ge=1, le=10_000_000)
    expectedVersion: StrictInt = Field(ge=1, le=2_147_483_647)


class SubmitClaimRequest(StrictRequestModel):
    expectedVersion: StrictInt = Field(ge=1, le=2_147_483_647)


class DecideClaimRequest(StrictRequestModel):
    action: DecisionAction
    decisionNote: NonBlankStrictStr = Field(min_length=1, max_length=300)
    expectedVersion: StrictInt = Field(ge=1, le=2_147_483_647)


class IssueVoucherRequest(StrictRequestModel):
    format: VoucherFormat | None = None


class HealthResponse(BaseModel):
    status: str


class AuthOperatorResponse(BaseModel):
    id: str
    email: str
    fullName: str
    role: OperatorRole
    token: str


class CostCenterResponse(BaseModel):
    id: str
    code: str
    name: str
    maxClaimCents: int
    active: bool
    createdAt: str


class ExpenseClaimResponse(BaseModel):
    id: str
    claimantId: str
    costCenterId: str
    costCenterCode: str
    title: str
    category: ExpenseCategory
    amountCents: int
    reimbursableCents: int
    status: ClaimStatus
    approverId: str | None
    decisionNote: str | None
    version: int
    voucherIssued: bool
    createdAt: str
    updatedAt: str


T = TypeVar("T")


class PageResponse(BaseModel, Generic[T]):
    items: list[T]
    page: int
    size: int
    totalItems: int
    totalPages: int


class VoucherResponse(BaseModel):
    claimId: str
    format: VoucherFormat
    fileName: str
    bytesWritten: int
    checksumSha256: str
    generatedAt: str
