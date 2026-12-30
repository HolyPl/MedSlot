from __future__ import annotations

import hashlib
import unicodedata
from datetime import datetime, timezone
from typing import Any, Dict, List, Literal, Optional
from pydantic import BaseModel, ConfigDict, Field, field_validator

PROTOCOL_VERSION = "MS_AGENT_RO_V1"
MAX_FRAME_BYTES = 256 * 1024
MAX_FRAMES_PER_TURN = 24
MAX_UTTERANCE_CODE_POINTS = 1024


class StrictModel(BaseModel):
    model_config = ConfigDict(extra="forbid", strict=True)


class SourceRefModel(StrictModel):
    turnId: str = Field(min_length=1, max_length=32)
    startCodePoint: int = Field(ge=0, le=MAX_UTTERANCE_CODE_POINTS)
    endCodePoint: int = Field(ge=0, le=MAX_UTTERANCE_CODE_POINTS)
    quotedText: Optional[str] = Field(default=None, max_length=256)


class TimeWindowModel(StrictModel):
    start: str
    end: str


class ConstraintValueModel(StrictModel):
    instant: Optional[str] = None
    inclusive: Optional[bool] = None
    windows: Optional[List[TimeWindowModel]] = None
    resourceAliases: Optional[List[str]] = None
    flag: Optional[bool] = None


class ConstraintEntryModel(StrictModel):
    id: str = Field(pattern=r"^c[1-9][0-9]*$")
    type: Literal[
        "ALLOWED_WINDOWS",
        "LATEST_FINISH",
        "EARLIEST_START",
        "SAME_DAY",
        "ALLOW_CROSS_DAY",
        "REQUIRED_EQUIPMENT",
        "PREFERRED_EQUIPMENT",
        "REQUIRED_STAFF",
        "PREFERRED_STAFF",
        "PREFERRED_WINDOWS",
    ]
    items: List[str] = Field(min_length=1, max_length=10)
    value: ConstraintValueModel
    strength: Literal["HARD", "SOFT", "PENDING"]
    source: Literal["SYSTEM_LOCKED", "USER_DRAFT", "USER_CONFIRMED"]
    sourceRef: SourceRefModel
    scope: Literal["CURRENT_RUN"]
    revision: int = Field(ge=1)
    status: Literal["ACTIVE", "REVOKED", "SUPERSEDED"]
    relaxation: Literal["NEVER", "USER_CONFIRM_REQUIRED", "DISCUSSABLE"]


class OrderedAlternativeModel(StrictModel):
    branchId: str = Field(pattern=r"^alt[0-2]$")
    priorityOrder: int = Field(ge=0, le=2)
    label: str = Field(min_length=1, max_length=128)
    localConstraints: List[ConstraintEntryModel] = Field(default_factory=list, max_length=16)
    requiresExplicitConfirm: bool


class ConstraintSetModel(StrictModel):
    schemaVersion: Literal["1.0"]
    setId: str = Field(min_length=1, max_length=64)
    version: int = Field(ge=1)
    orderRef: str = Field(pattern=r"^o[1-9][0-9]*$")
    orderRevision: int = Field(ge=1)
    itemRefs: List[str] = Field(min_length=1, max_length=10)
    policyDigest: str = Field(pattern=r"^[0-9a-f]{64}$")
    zone: str = Field(min_length=1, max_length=64)
    anchorAsOf: str
    constraints: List[ConstraintEntryModel] = Field(default_factory=list, max_length=32)
    orderedAlternatives: List[OrderedAlternativeModel] = Field(default_factory=list, max_length=3)
    pending: List[str] = Field(default_factory=list, max_length=32)


class ChangeProposalModel(StrictModel):
    protocolVersion: Literal["CHANGE_PROPOSAL_V1"] = "CHANGE_PROPOSAL_V1"
    intent: Literal["RESCHEDULE", "CANCEL_APPOINTMENT", "STOP_RUN", "QUERY", "CLARIFY", "OUT_OF_DOMAIN"]
    polarity: Literal["AFFIRMATIVE", "NEGATIVE", "QUESTION"]
    scope: Literal["ALL_REMAINING", "SUBSET", "UNSPECIFIED"]
    targetTaskAliases: List[str] = Field(default_factory=list, max_length=16)
    requestedEquipmentAliases: List[str] = Field(default_factory=list, max_length=16)
    excludedEquipmentAliases: List[str] = Field(default_factory=list, max_length=16)
    unknownEquipmentMentions: List[str] = Field(default_factory=list, max_length=16)
    dayOffset: Optional[int] = Field(default=None, ge=0, le=30)
    weekday: Optional[int] = Field(default=None, ge=1, le=7)
    period: Optional[Literal["MORNING", "AFTERNOON"]] = None
    latestFinishHm: Optional[str] = Field(default=None, max_length=16)
    earliestStartHm: Optional[str] = Field(default=None, max_length=16)
    sameDayRequired: bool = False
    clarifications: List[str] = Field(default_factory=list, max_length=16)
    unsupported: List[str] = Field(default_factory=list, max_length=16)


class WireFrame(StrictModel):
    protocol: Literal["MS_AGENT_RO_V1"]
    sessionRef: str = Field(min_length=1, max_length=64)
    turnId: str = Field(min_length=1, max_length=32)
    requestId: str = Field(min_length=1, max_length=64)
    type: Literal[
        "TURN",
        "ACTION",
        "PROPOSE_PATCH",
        "VALIDATION_RESULT",
        "TOOL_CALL",
        "TOOL_RESULT",
        "DISPLAY",
        "EXTRACT_CHANGE_PROPOSAL",
        "CHANGE_PROPOSAL",
    ]
    body: Dict[str, Any]

    @field_validator("body")
    @classmethod
    def check_no_nan(cls, v: Dict[str, Any]) -> Dict[str, Any]:
        _reject_nan(v)
        return v


def _reject_nan(obj: Any) -> None:
    if isinstance(obj, float) and (obj != obj or obj in (float("inf"), float("-inf"))):
        raise ValueError("NaN/Inf forbidden in wire frames")
    if isinstance(obj, dict):
        for val in obj.values():
            _reject_nan(val)
    elif isinstance(obj, list):
        for val in obj:
            _reject_nan(val)


def iso_to_epoch_micros(iso_str: str) -> int:
    s = iso_str.strip()
    if s.endswith("Z"):
        s = s[:-1] + "+00:00"
    dt = datetime.fromisoformat(s).astimezone(timezone.utc)
    # Exact integer microseconds avoiding float precision loss
    epoch = datetime(1970, 1, 1, tzinfo=timezone.utc)
    delta = dt - epoch
    return (delta.days * 86400 + delta.seconds) * 1_000_000 + delta.microseconds


class CanonicalEncoder:
    """Exact byte-for-byte mirror of Java ConstraintIr.CanonicalEncoder (IR_V1)."""

    def __init__(self) -> None:
        self._parts: List[str] = []

    def tag(self, t: str) -> None:
        self._parts.append(f"{t}|")

    def str(self, s: Optional[str]) -> None:
        if s is None:
            self._parts.append("null|")
            return
        nfc = unicodedata.normalize("NFC", s)
        b_len = len(nfc.encode("utf-8"))
        self._parts.append(f"{b_len}:{nfc}|")

    def num(self, n: int) -> None:
        self._parts.append(f"#{n}|")

    def bool(self, b: bool) -> None:
        self._parts.append("T|" if b else "F|")

    def micros(self, iso_str: str) -> None:
        self._parts.append(f"@{iso_to_epoch_micros(iso_str)}|")

    def str_set(self, values: List[str]) -> None:
        uniq = sorted(set(values))
        self._parts.append(f"{{{len(uniq)}:")
        for v in uniq:
            self.str(v)
        self._parts.append("}|")

    def sha256_hex(self) -> str:
        payload = "".join(self._parts).encode("utf-8")
        return hashlib.sha256(payload).hexdigest()


def _normalize_windows_micros(windows: List[TimeWindowModel]) -> List[tuple[int, int]]:
    pairs = sorted((iso_to_epoch_micros(w.start), iso_to_epoch_micros(w.end)) for w in windows)
    if not pairs:
        return []
    merged = [pairs[0]]
    for s, e in pairs[1:]:
        ps, pe = merged[-1]
        if s <= pe:
            merged[-1] = (ps, max(pe, e))
        else:
            merged.append((s, e))
    return merged


def _encode_entry(enc: CanonicalEncoder, c: ConstraintEntryModel) -> None:
    enc.str(c.id)
    enc.str(c.type)
    enc.str_set(c.items)
    enc.str(c.strength)
    enc.str(c.source)
    enc.str(c.scope)
    enc.num(c.revision)
    enc.str(c.status)
    enc.str(c.relaxation)
    enc.str(c.sourceRef.turnId)
    enc.num(c.sourceRef.startCodePoint)
    enc.num(c.sourceRef.endCodePoint)
    v = c.value
    if v.instant is None:
        enc.tag("N")
    else:
        enc.tag("I")
        enc.micros(v.instant)
    if v.inclusive is None:
        enc.tag("N")
    else:
        enc.tag("B")
        enc.bool(v.inclusive)
    if v.windows is None:
        enc.tag("N")
    else:
        enc.tag("W")
        norm = _normalize_windows_micros(v.windows)
        enc.num(len(norm))
        for s_us, e_us in norm:
            enc._parts.append(f"@{s_us}|")
            enc._parts.append(f"@{e_us}|")
    if v.resourceAliases is None:
        enc.tag("N")
    else:
        enc.tag("R")
        enc.str_set(v.resourceAliases)
    if v.flag is None:
        enc.tag("N")
    else:
        enc.tag("F")
        enc.bool(v.flag)


def canonical_ir_digest(cs: ConstraintSetModel) -> str:
    enc = CanonicalEncoder()
    enc.str("IR_V1")
    enc.str(cs.schemaVersion)
    enc.str(cs.orderRef)
    enc.num(cs.orderRevision)
    enc.str_set(cs.itemRefs)
    enc.str(cs.policyDigest)
    enc.str(cs.zone)
    enc.micros(cs.anchorAsOf)

    sorted_entries = sorted(cs.constraints, key=lambda c: c.id)
    enc.num(len(sorted_entries))
    for c in sorted_entries:
        _encode_entry(enc, c)

    enc.num(len(cs.orderedAlternatives))
    for alt in cs.orderedAlternatives:
        enc.str(alt.branchId)
        enc.num(alt.priorityOrder)
        enc.str(alt.label)
        enc.bool(alt.requiresExplicitConfirm)
        sorted_local = sorted(alt.localConstraints, key=lambda c: c.id)
        enc.num(len(sorted_local))
        for lc in sorted_local:
            _encode_entry(enc, lc)

    enc.str_set(cs.pending)
    return enc.sha256_hex()
