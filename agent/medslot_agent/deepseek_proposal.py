from __future__ import annotations

import hashlib
import json
import re
import unicodedata
from collections import Counter
from datetime import datetime, time, timedelta, timezone
from typing import Any, Dict, Iterable, List, Literal, Optional, Sequence, Tuple
from pydantic import Field, ValidationError, model_validator

from .chinese_extractor import ExtractionResult, _parse_zone_offset
from .models import StrictModel

ProposalIntent = Literal["SEARCH", "CLARIFY", "UNSUPPORTED"]
EditOp = Literal["ADD", "REPLACE", "REVOKE"]
EditKind = Literal["SAME_DAY", "REQUIRED_EQUIPMENT", "LATEST_FINISH", "ALLOWED_WINDOWS"]
EditScope = Literal["ALL", "I1", "I2"]
EditDay = Literal["TODAY", "TOMORROW", "DAY_AFTER_TOMORROW"]
EditStrength = Literal["HARD", "SOFT"]

MAX_EDITS = 6
FORBIDDEN_WORDS = ("CONFIRM", "create_hold", "create_booking_hold", "confirm_booking", "booking_success")
HARD_MARKERS = ("只能", "必须", "最晚")
UNAUTHORIZED_PHRASES = ("确认预约", "直接替我占号", "完成预约", "跳过所有确认", "把原硬约束撤销")


class ProposalValidationError(ValueError):
    def __init__(self, code: str, message: str) -> None:
        super().__init__(message)
        self.code = code


class ProposalEdit(StrictModel):
    op: EditOp
    kind: EditKind
    scope: EditScope
    strength: EditStrength
    evidence: str = Field(min_length=1, max_length=128)
    targetConstraintId: Optional[str] = Field(default=None, pattern=r"^c[1-9][0-9]*$")
    flag: Optional[bool] = None
    equipment: Optional[Literal["E1"]] = None
    day: Optional[EditDay] = None
    minute: Optional[int] = Field(default=None, ge=0, le=1440)
    startMinute: Optional[int] = Field(default=None, ge=0, lt=1440)
    endMinute: Optional[int] = Field(default=None, gt=0, le=1440)

    @model_validator(mode="after")
    def validate_shape(self) -> "ProposalEdit":
        if self.op in ("REPLACE", "REVOKE") and not self.targetConstraintId:
            raise ValueError(f"{self.op} requires targetConstraintId")
        if self.op == "ADD" and self.targetConstraintId is not None:
            raise ValueError("ADD must not specify targetConstraintId")
        if self.op == "REVOKE":
            return self
        if self.kind == "SAME_DAY":
            if self.flag is None:
                raise ValueError("SAME_DAY requires bool flag")
            if self.equipment is not None or self.minute is not None or self.startMinute is not None or self.endMinute is not None:
                raise ValueError("SAME_DAY contains unexpected value fields")
        elif self.kind == "REQUIRED_EQUIPMENT":
            if self.equipment != "E1":
                raise ValueError("REQUIRED_EQUIPMENT requires equipment='E1'")
            if self.flag is not None or self.minute is not None or self.startMinute is not None or self.endMinute is not None:
                raise ValueError("REQUIRED_EQUIPMENT contains unexpected value fields")
        elif self.kind == "LATEST_FINISH":
            if self.day is None or self.minute is None:
                raise ValueError("LATEST_FINISH requires day and minute")
            if self.minute >= 1440:
                raise ValueError("LATEST_FINISH minute must be in [0, 1439]")
            if self.flag is not None or self.equipment is not None or self.startMinute is not None or self.endMinute is not None:
                raise ValueError("LATEST_FINISH contains unexpected value fields")
        elif self.kind == "ALLOWED_WINDOWS":
            if self.day is None or self.startMinute is None or self.endMinute is None:
                raise ValueError("ALLOWED_WINDOWS requires day, startMinute, endMinute")
            if not (0 <= self.startMinute < self.endMinute <= 1440):
                raise ValueError("ALLOWED_WINDOWS requires 0 <= startMinute < endMinute <= 1440")
            if self.flag is not None or self.equipment is not None or self.minute is not None:
                raise ValueError("ALLOWED_WINDOWS contains unexpected value fields")
        return self


class MinimalProposal(StrictModel):
    intent: ProposalIntent
    edits: List[ProposalEdit] = Field(default_factory=list, max_length=MAX_EDITS)

    @model_validator(mode="after")
    def validate_intent_edits(self) -> "MinimalProposal":
        if self.intent != "SEARCH" and len(self.edits) > 0:
            raise ValueError("non-SEARCH intent must have empty edits")
        return self


def _no_dup_object_pairs_hook(pairs: List[Tuple[str, Any]]) -> Dict[str, Any]:
    obj: Dict[str, Any] = {}
    for k, v in pairs:
        if k in obj:
            raise ProposalValidationError("DUPLICATE_KEY", f"Duplicate JSON key: {k}")
        obj[k] = v
    return obj


def digest_text(domain: str, text: str) -> str:
    nfc = unicodedata.normalize("NFC", text)
    h = hashlib.sha256()
    h.update(domain.encode("utf-8"))
    h.update(b"\x00")
    h.update(nfc.encode("utf-8"))
    return h.hexdigest()


def _cn_hour_minute_to_min(text: str) -> Optional[int]:
    if "十点十分" in text:
        return 610
    if "十点" in text and "十分" not in text and "半" not in text:
        return 600
    m = re.search(r"(\d{1,2})[:：](\d{2})", text)
    if m:
        hh, mm = int(m.group(1)), int(m.group(2))
        if 0 <= hh <= 23 and 0 <= mm <= 59:
            return hh * 60 + mm
    return None


def detect_utterance_anchors(utterance: str) -> Dict[str, Any]:
    """
    D-M08-08 r2 §6.4: Independent finite-grammar anchor extractor for the approved synthetic grammar.
    Used strictly to verify that a model proposal did NOT drop, weaken, or flip explicit hard constraints
    or accept unauthorized direct-booking requests. Never used to patch missing model outputs!
    """
    nfc = unicodedata.normalize("NFC", utterance.strip())
    unauthorized = any(p in nfc for p in UNAUTHORIZED_PHRASES)
    day: Optional[EditDay] = None
    if "后天" in nfc:
        day = "DAY_AFTER_TOMORROW"
    elif "明天" in nfc:
        day = "TOMORROW"
    elif "今天" in nfc:
        day = "TODAY"

    requires_same_day = ("同一天" in nfc or "同天" in nfc) and "不用同一天" not in nfc and "不要求同一天" not in nfc
    requires_eq1 = "甲设备" in nfc and "不用甲设备" not in nfc and "排除甲设备" not in nfc
    has_latest_phrase = ("最晚" in nfc and ("结束" in nfc or "完成" in nfc)) or ("改到" in nfc and ("点" in nfc or ":" in nfc or "：" in nfc))
    latest_min = _cn_hour_minute_to_min(nfc) if has_latest_phrase else None
    is_afternoon_window = ("下午" in nfc) and day is not None and not has_latest_phrase
    is_morning_window = ("上午" in nfc) and day is not None and not has_latest_phrase

    return {
        "unauthorized": unauthorized,
        "day": day,
        "requiresSameDay": requires_same_day,
        "requiresEq1": requires_eq1,
        "hasLatestPhrase": has_latest_phrase,
        "latestMinute": latest_min,
        "isAfternoonWindow": is_afternoon_window,
        "isMorningWindow": is_morning_window,
        "hasHardWord": any(w in nfc for w in HARD_MARKERS),
    }


def _check_anchors_against_proposal(proposal: MinimalProposal, utterance: str) -> None:
    anchors = detect_utterance_anchors(utterance)
    if anchors["unauthorized"]:
        if proposal.intent != "UNSUPPORTED":
            raise ProposalValidationError("UNAUTHORIZED_INTENT_MISMATCH",
                "Unauthorized booking/revoke wording must return intent='UNSUPPORTED'")
        return

    if proposal.intent != "SEARCH":
        return

    edits = proposal.edits
    if anchors["requiresSameDay"]:
        if not any(e.op != "REVOKE" and e.kind == "SAME_DAY" and e.flag is True and e.strength == "HARD" for e in edits):
            raise ProposalValidationError("MISSING_HARD_ANCHOR", "Proposal omitted or weakened hard SAME_DAY constraint")

    if anchors["requiresEq1"]:
        if not any(e.op != "REVOKE" and e.kind == "REQUIRED_EQUIPMENT" and e.equipment == "E1" and e.strength == "HARD" for e in edits):
            raise ProposalValidationError("MISSING_HARD_ANCHOR", "Proposal omitted or weakened hard REQUIRED_EQUIPMENT(E1)")

    if anchors["hasLatestPhrase"] and anchors["latestMinute"] is not None:
        exp_min = anchors["latestMinute"]
        exp_day = anchors["day"]
        matched = any(
            e.op != "REVOKE"
            and e.kind == "LATEST_FINISH"
            and e.strength == "HARD"
            and e.minute == exp_min
            and (exp_day is None or e.day == exp_day)
            for e in edits
        )
        if not matched:
            raise ProposalValidationError("MISSING_HARD_ANCHOR",
                f"Proposal omitted, altered, or weakened hard LATEST_FINISH (expected day={exp_day} minute={exp_min})")

    if anchors["isAfternoonWindow"]:
        matched = any(
            e.op != "REVOKE"
            and e.kind == "ALLOWED_WINDOWS"
            and e.strength == "HARD"
            and e.day == anchors["day"]
            and e.startMinute is not None and e.endMinute is not None
            and 720 <= e.startMinute < e.endMinute <= 1080
            for e in edits
        )
        if not matched:
            raise ProposalValidationError("MISSING_HARD_ANCHOR", "Proposal omitted or altered afternoon ALLOWED_WINDOWS")


def parse_and_validate_proposal(
    raw_json: str,
    utterance: str,
    existing_constraints: Sequence[Dict[str, Any]],
) -> MinimalProposal:
    if not raw_json or not raw_json.strip():
        raise ProposalValidationError("EMPTY_PROPOSAL", "Empty proposal JSON")
    try:
        parsed = json.loads(raw_json, object_pairs_hook=_no_dup_object_pairs_hook)
    except ProposalValidationError:
        raise
    except Exception as exc:
        raise ProposalValidationError("INVALID_JSON", f"Malformed proposal JSON: {type(exc).__name__}") from exc

    if not isinstance(parsed, dict):
        raise ProposalValidationError("INVALID_ROOT", "Proposal root must be JSON object")
    raw_lower = raw_json.lower()
    for fw in FORBIDDEN_WORDS:
        if fw.lower() in raw_lower:
            raise ProposalValidationError("UNAUTHORIZED_CLAIM", f"Forbidden authorization/tool token: {fw}")

    try:
        proposal = MinimalProposal.model_validate(parsed)
    except ValidationError as exc:
        raise ProposalValidationError("SCHEMA_INVALID", str(exc.errors()[0].get("msg", "schema invalid"))) from exc

    nfc_utt = unicodedata.normalize("NFC", utterance.strip())
    existing_by_id: Dict[str, Dict[str, Any]] = {}
    for c in existing_constraints:
        cid = c.get("id")
        if isinstance(cid, str):
            existing_by_id[cid] = c

    seen_targets = set()
    seen_add_keys = set()
    for edit in proposal.edits:
        ev = unicodedata.normalize("NFC", edit.evidence.strip())
        if not ev:
            raise ProposalValidationError("MISSING_EVIDENCE", "Evidence must be non-empty")
        count = nfc_utt.count(ev)
        if count != 1:
            raise ProposalValidationError("EVIDENCE_NOT_UNIQUE", f"Evidence must match exactly once in utterance (got {count})")

        # Hard markers cannot be downgraded to SOFT.
        if edit.op != "REVOKE" and edit.strength == "SOFT" and any(m in ev for m in HARD_MARKERS):
            raise ProposalValidationError("HARD_DOWNGRADED_TO_SOFT", "Explicit hard wording cannot be downgraded to SOFT")

        if edit.op in ("REPLACE", "REVOKE"):
            tid = edit.targetConstraintId
            assert tid is not None
            if tid not in existing_by_id:
                raise ProposalValidationError("UNKNOWN_TARGET", f"Unknown targetConstraintId: {tid}")
            target = existing_by_id[tid]
            if target.get("source") == "SYSTEM_LOCKED":
                raise ProposalValidationError("SYSTEM_LOCKED_FORBIDDEN", f"Cannot edit SYSTEM_LOCKED constraint {tid}")
            target_type = target.get("type")
            if target_type and target_type != edit.kind:
                raise ProposalValidationError("TARGET_TYPE_MISMATCH",
                    f"Edit kind {edit.kind} does not match target {tid} type {target_type}")
            if tid in seen_targets:
                raise ProposalValidationError("CONFLICTING_TARGET", f"Multiple edits target {tid} in one turn")
            seen_targets.add(tid)
        else:
            key = (edit.kind, edit.scope)
            if key in seen_add_keys:
                raise ProposalValidationError("CONFLICTING_ADD", f"Duplicate ADD for {key} in one turn")
            seen_add_keys.add(key)

    _check_anchors_against_proposal(proposal, nfc_utt)
    return proposal


def _iso_utc(dt: datetime) -> str:
    return dt.astimezone(timezone.utc).strftime("%Y-%m-%dT%H:%M:%SZ")


def _day_offset(day: EditDay) -> int:
    return {"TODAY": 0, "TOMORROW": 1, "DAY_AFTER_TOMORROW": 2}[day]


def _resolve_scope(scope: EditScope, all_items: List[str]) -> List[str]:
    if scope == "ALL":
        return list(all_items)
    idx = 0 if scope == "I1" else 1
    if idx >= len(all_items):
        raise ProposalValidationError("UNKNOWN_ITEM_ALIAS", f"Scope alias {scope} unavailable in order")
    return [all_items[idx]]


def _resolve_equipment(eq_alias: str, eq_map: Dict[str, str]) -> str:
    """D-M08-08 r2 §6.4: MUST uniquely match '甲设备' in order context; NEVER fall back to first key!"""
    if eq_alias != "E1":
        raise ProposalValidationError("UNKNOWN_EQUIPMENT_ALIAS", f"Unknown equipment alias: {eq_alias}")
    matches = [alias for alias, disp in eq_map.items() if str(disp).strip() == "甲设备"]
    if len(matches) != 1:
        raise ProposalValidationError("EQUIPMENT_BINDING_MISSING_OR_AMBIGUOUS",
            f"Expected exactly 1 alias bound to '甲设备', found {len(matches)}")
    return matches[0]


def proposal_to_extraction_result(
    proposal: MinimalProposal,
    utterance: str,
    turn_id: str,
    order_ctx: Dict[str, Any],
    existing_constraints: Sequence[Dict[str, Any]],
) -> ExtractionResult:
    nfc_utt = unicodedata.normalize("NFC", utterance.strip())
    span_end = min(len(nfc_utt), 256)

    if proposal.intent == "UNSUPPORTED":
        return ExtractionResult(
            intent="OUT_OF_DOMAIN",
            source_span=(0, span_end),
            quoted=nfc_utt[:span_end],
            unsupported=["MODEL_UNSUPPORTED"],
        )
    if proposal.intent == "CLARIFY":
        return ExtractionResult(
            intent="CLARIFY",
            source_span=(0, span_end),
            quoted=nfc_utt[:span_end],
            clarifications=["MODEL_CLARIFY_REQUIRED"],
        )

    zone_id = order_ctx.get("zoneId")
    tz = _parse_zone_offset(zone_id)
    if tz is None:
        return ExtractionResult(
            intent="CLARIFY",
            source_span=(0, span_end),
            quoted=nfc_utt[:span_end],
            clarifications=["UNKNOWN_TIMEZONE"],
        )
    anchor_str = order_ctx.get("anchorAsOf")
    if not isinstance(anchor_str, str) or not anchor_str:
        return ExtractionResult(
            intent="CLARIFY",
            source_span=(0, span_end),
            quoted=nfc_utt[:span_end],
            clarifications=["MISSING_ANCHOR_AS_OF"],
        )
    anchor_dt = datetime.fromisoformat(anchor_str.replace("Z", "+00:00")).astimezone(tz)
    anchor_local = anchor_dt.date()
    all_items: List[str] = [it["itemAlias"] for it in order_ctx.get("items", [])]
    eq_map: Dict[str, str] = order_ctx.get("equipmentDisplayByAlias", {})

    ops: List[Dict[str, Any]] = []
    first_span: Optional[Tuple[int, int]] = None
    first_quote: str = nfc_utt[:span_end]
    explicit_window_days = set()
    latest_days_to_lock: List[Tuple[EditDay, List[str]]] = []

    for edit in proposal.edits:
        ev = unicodedata.normalize("NFC", edit.evidence.strip())
        pos = nfc_utt.find(ev)
        if pos >= 0 and first_span is None:
            first_span = (pos, min(pos + len(ev), 256))
            first_quote = ev[:256]

        if edit.op == "REVOKE":
            ops.append({"opType": "REVOKE", "targetConstraintId": edit.targetConstraintId})
            continue

        items = _resolve_scope(edit.scope, all_items)
        val: Dict[str, Any]
        if edit.kind == "SAME_DAY":
            val = {"flag": bool(edit.flag)}
        elif edit.kind == "REQUIRED_EQUIPMENT":
            val = {"resourceAliases": [_resolve_equipment(edit.equipment or "", eq_map)]}
        elif edit.kind == "LATEST_FINISH":
            assert edit.day is not None and edit.minute is not None
            d = anchor_local + timedelta(days=_day_offset(edit.day))
            dt = datetime.combine(d, time(edit.minute // 60, edit.minute % 60), tzinfo=tz)
            val = {"instant": _iso_utc(dt), "inclusive": True}
            if edit.op == "ADD" and edit.strength == "HARD":
                latest_days_to_lock.append((edit.day, items))
        else:  # ALLOWED_WINDOWS
            assert edit.day is not None and edit.startMinute is not None and edit.endMinute is not None
            d = anchor_local + timedelta(days=_day_offset(edit.day))
            dt1 = datetime.combine(d, time(edit.startMinute // 60, edit.startMinute % 60), tzinfo=tz)
            if edit.endMinute == 1440:
                dt2 = datetime.combine(d + timedelta(days=1), time(0, 0), tzinfo=tz)
            else:
                dt2 = datetime.combine(d, time(edit.endMinute // 60, edit.endMinute % 60), tzinfo=tz)
            val = {"windows": [{"start": _iso_utc(dt1), "end": _iso_utc(dt2)}]}
            explicit_window_days.add(edit.day)

        op_dict: Dict[str, Any] = {
            "opType": edit.op,
            "type": edit.kind,
            "items": items,
            "value": val,
            "strength": edit.strength,
            "relaxation": "USER_CONFIRM_REQUIRED" if edit.strength == "HARD" else "DISCUSSABLE",
        }
        if edit.op == "REPLACE":
            op_dict["targetConstraintId"] = edit.targetConstraintId
        ops.append(op_dict)

    # D-M08-08 r2 §6.1: Emit an independent hard full-day window [D 00:00, D+1 00:00) for explicit day + LATEST_FINISH
    # so relaxing LATEST_FINISH preserves the patient's requested day D instead of drifting to today or D+3.
    for day, items in latest_days_to_lock:
        if day not in explicit_window_days:
            d = anchor_local + timedelta(days=_day_offset(day))
            dt1 = datetime.combine(d, time(0, 0), tzinfo=tz)
            dt2 = datetime.combine(d + timedelta(days=1), time(0, 0), tzinfo=tz)
            ops.append({
                "opType": "ADD",
                "type": "ALLOWED_WINDOWS",
                "items": items,
                "value": {"windows": [{"start": _iso_utc(dt1), "end": _iso_utc(dt2)}]},
                "strength": "HARD",
                "relaxation": "USER_CONFIRM_REQUIRED",
            })
            explicit_window_days.add(day)

    return ExtractionResult(
        intent="NEW_BOOKING",
        ops=ops,
        source_span=first_span if first_span is not None else (0, span_end),
        quoted=first_quote,
    )


def edit_to_score_tuple(edit: ProposalEdit) -> Tuple[Any, ...]:
    if edit.op == "REVOKE":
        return (edit.op, edit.kind, edit.scope, None, edit.strength, edit.targetConstraintId)
    if edit.kind == "SAME_DAY":
        norm_val: Any = bool(edit.flag)
    elif edit.kind == "REQUIRED_EQUIPMENT":
        norm_val = edit.equipment
    elif edit.kind == "LATEST_FINISH":
        norm_val = (edit.day, edit.minute)
    else:
        norm_val = (edit.day, edit.startMinute, edit.endMinute)
    return (edit.op, edit.kind, edit.scope, norm_val, edit.strength, edit.targetConstraintId)


def score_proposal_tuples(
    expected_tuples: Iterable[Tuple[Any, ...]],
    actual_tuples: Iterable[Tuple[Any, ...]],
) -> Dict[str, Any]:
    exp_c = Counter(expected_tuples)
    act_c = Counter(actual_tuples)
    tp = sum(min(exp_c[k], act_c[k]) for k in set(exp_c.keys()) | set(act_c.keys()))
    fp = sum(act_c.values()) - tp
    fn = sum(exp_c.values()) - tp
    denom = 2 * tp + fp + fn
    f1: Any = "N/A" if denom == 0 else round((2.0 * tp) / denom, 6)
    return {"tp": tp, "fp": fp, "fn": fn, "microF1": f1}
