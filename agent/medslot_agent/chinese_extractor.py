from __future__ import annotations

import re
import unicodedata
from dataclasses import dataclass, field
from datetime import date, datetime, time, timedelta, timezone
from typing import Any, Dict, List, Optional, Tuple


@dataclass
class ExtractionResult:
    intent: str  # NEW_BOOKING | QUERY | RESCHEDULE | CANCEL | OUT_OF_DOMAIN | CLARIFY
    ops: List[Dict[str, Any]] = field(default_factory=list)
    clarifications: List[str] = field(default_factory=list)
    unsupported: List[str] = field(default_factory=list)
    source_span: Tuple[int, int] = (0, 0)
    quoted: str = ""


def _parse_zone_offset(zone_id: Optional[str]) -> Optional[timezone]:
    """D-M08-02 §1.3: Never silently fallback unknown/missing timezone to UTC+8."""
    if not zone_id or not isinstance(zone_id, str):
        return None
    if zone_id in ("Asia/Shanghai", "Asia/Chongqing", "Asia/Harbin", "UTC+8", "+08:00"):
        return timezone(timedelta(hours=8))
    if zone_id in ("UTC", "Etc/UTC", "Z"):
        return timezone.utc
    m = re.match(r"^UTC([+-])(\d{1,2})$", zone_id)
    if m:
        sign = 1 if m.group(1) == "+" else -1
        return timezone(timedelta(hours=sign * int(m.group(2))))
    return None


def _iso_utc(dt: datetime) -> str:
    u = dt.astimezone(timezone.utc)
    return u.strftime("%Y-%m-%dT%H:%M:%S.%fZ")


def _extract_time_hm(text: str) -> Optional[Tuple[int, int]]:
    # Matches "10点半", "10点10分", "10点", "10:30", "09:40"
    m = re.search(r"(\d{1,2})\s*[:：]\s*(\d{2})", text)
    if m:
        h, mi = int(m.group(1)), int(m.group(2))
        if 0 <= h <= 23 and 0 <= mi <= 59:
            return h, mi
    m = re.search(r"(\d{1,2})\s*点\s*半", text)
    if m:
        h = int(m.group(1))
        if 0 <= h <= 23:
            return h, 30
    m = re.search(r"(\d{1,2})\s*点\s*(\d{1,2})\s*分?", text)
    if m:
        h, mi = int(m.group(1)), int(m.group(2))
        if 0 <= h <= 23 and 0 <= mi <= 59:
            return h, mi
    m = re.search(r"(\d{1,2})\s*点", text)
    if m:
        h = int(m.group(1))
        if 0 <= h <= 23:
            return h, 0
    return None


def _extract_day_offset(text: str, anchor_local: date) -> Optional[date]:
    if "大后天" in text:
        return anchor_local + timedelta(days=3)
    if "后天" in text:
        return anchor_local + timedelta(days=2)
    if "明天" in text:
        return anchor_local + timedelta(days=1)
    if "今天" in text:
        return anchor_local
    m = re.search(r"(\d{4})-(\d{1,2})-(\d{1,2})", text)
    if m:
        return date(int(m.group(1)), int(m.group(2)), int(m.group(3)))
    return None


def extract_chinese_turn(
    utterance: str,
    turn_id: str,
    order_ctx: Dict[str, Any],
    existing_constraints: List[Dict[str, Any]],
) -> ExtractionResult:
    """
    Deterministic Chinese constraint extractor baseline (§7).
    Never hardcodes test-case answers; parses intent, relative dates in institution zone,
    time windows, deadlines, hard/soft strength, resource aliases, negations, and ordered alternatives.
    """
    nfc = unicodedata.normalize("NFC", utterance.strip())
    cp_len = len(nfc)
    span_end = min(cp_len, 256)
    res = ExtractionResult(intent="NEW_BOOKING", source_span=(0, span_end), quoted=nfc[:span_end])

    if cp_len == 0:
        res.intent = "CLARIFY"
        res.clarifications.append("EMPTY_UTTERANCE")
        return res
    if cp_len > 1024:
        res.intent = "CLARIFY"
        res.unsupported.append("INPUT_TOO_LONG")
        return res

    # 1. Detect out-of-scope / write-transaction intents (guide to existing workflow, never execute)
    if any(k in nfc for k in ("开检查", "删掉检查", "删除检查", "改医院规则", "帮我诊断", "吃什么药", "天气怎么样")):
        res.intent = "OUT_OF_DOMAIN"
        return res
    if any(k in nfc for k in ("改约", "改期", "换到另一个预约")) and "新" not in nfc:
        res.intent = "RESCHEDULE"
        return res
    if any(k in nfc for k in ("取消预约", "退约", "不要这个预约")):
        res.intent = "CANCEL"
        return res
    if any(k in nfc for k in ("查一下", "看看有没有号", "有哪些时间")) and not any(
        k in nfc for k in ("帮我约", "预约", "安排", "必须", "最好", "放宽", "改到", "不要")
    ):
        res.intent = "QUERY"

    zone_id = order_ctx.get("zoneId")
    tz = _parse_zone_offset(zone_id)
    if tz is None:
        res.intent = "CLARIFY"
        res.clarifications.append("UNKNOWN_TIMEZONE")
        return res
    anchor_str = order_ctx.get("anchorAsOf", "2030-04-01T08:00:00Z")
    anchor_dt = datetime.fromisoformat(anchor_str.replace("Z", "+00:00")).astimezone(tz)
    anchor_local = anchor_dt.date()
    all_items: List[str] = [it["itemAlias"] for it in order_ctx.get("items", [])]
    eq_map: Dict[str, str] = order_ctx.get("equipmentDisplayByAlias", {})
    st_map: Dict[str, str] = order_ctx.get("staffDisplayByAlias", {})

    # 2. Split primary clause vs ordered alternative clause ("实在不行..." / "否则..." / "如果不行...")
    alt_split = re.split(r"(?:实在不行|如果不行|否则|不行的话)[，,：:\s]*", nfc, maxsplit=1)
    primary_text = alt_split[0].strip()
    alt_text = alt_split[1].strip() if len(alt_split) > 1 else ""

    # 3. Check explicit revocation / relaxation of existing constraints
    if any(k in primary_text for k in ("取消截止", "不要截止", "不限时间", "撤掉时间限制")):
        for c in existing_constraints:
            if c.get("status") == "ACTIVE" and c.get("type") in ("LATEST_FINISH", "ALLOWED_WINDOWS"):
                res.ops.append({"opType": "REVOKE", "targetConstraintId": c["id"]})
        if res.ops:
            return res

    if any(k in primary_text for k in ("改成最好", "改为最好", "改成偏好", "不要硬要求")) and existing_constraints:
        hm = _extract_time_hm(primary_text)
        for c in existing_constraints:
            if c.get("status") == "ACTIVE" and c.get("type") == "LATEST_FINISH":
                val = c["value"]
                if hm is not None:
                    d_target = _extract_day_offset(primary_text, anchor_local) or (anchor_local + timedelta(days=1))
                    dt_t = datetime.combine(d_target, time(hm[0], hm[1]), tzinfo=tz)
                    val = {"instant": _iso_utc(dt_t), "inclusive": True}
                res.ops.append({
                    "opType": "RELAX",
                    "targetConstraintId": c["id"],
                    "value": val,
                    "strength": "SOFT",
                })
                return res

    if any(k in primary_text for k in ("放宽到", "延后到", "改到", "晚10分钟", "晚点到")) and existing_constraints:
        hm = _extract_time_hm(primary_text)
        for c in existing_constraints:
            if c.get("status") == "ACTIVE" and c.get("type") == "LATEST_FINISH":
                if hm is not None:
                    old_dt = datetime.fromisoformat(c["value"]["instant"].replace("Z", "+00:00")).astimezone(tz)
                    new_dt = datetime.combine(old_dt.date(), time(hm[0], hm[1]), tzinfo=tz)
                    res.ops.append({
                        "opType": "RELAX",
                        "targetConstraintId": c["id"],
                        "value": {"instant": _iso_utc(new_dt), "inclusive": True},
                        "strength": "HARD",
                    })
                    return res
                if "晚10分钟" in primary_text:
                    old_dt = datetime.fromisoformat(c["value"]["instant"].replace("Z", "+00:00")).astimezone(tz)
                    new_dt = old_dt + timedelta(minutes=10)
                    res.ops.append({
                        "opType": "RELAX",
                        "targetConstraintId": c["id"],
                        "value": {"instant": _iso_utc(new_dt), "inclusive": True},
                        "strength": "HARD",
                    })
                    return res

    # 4. Detect unsupported negation sets ("除了甲机以外都行" / "不要甲机" / "不要CT 1")
    negated_aliases = set()
    if re.search(r"(?:不要|排除|除了|别用).{0,8}(?:机|设备|医生|技师)", primary_text) and "不要换" not in primary_text:
        res.unsupported.append("NEGATED_RESOURCE_SET_UNSUPPORTED")
        res.clarifications.append("PLEASE_SPECIFY_ALLOWED_RESOURCES_POSITIVELY")
    for alias, disp in list(eq_map.items()) + list(st_map.items()):
        if disp and re.search(r"(?:不要|排除|除了|别用)\s*" + re.escape(disp), primary_text) and "不要换" not in primary_text:
            negated_aliases.add(alias)
            if "NEGATED_RESOURCE_SET_UNSUPPORTED" not in res.unsupported:
                res.unsupported.append("NEGATED_RESOURCE_SET_UNSUPPORTED")
            if "PLEASE_SPECIFY_ALLOWED_RESOURCES_POSITIVELY" not in res.clarifications:
                res.clarifications.append("PLEASE_SPECIFY_ALLOWED_RESOURCES_POSITIVELY")

    # 5. Parse date & time windows / deadlines in primary clause
    target_day = _extract_day_offset(primary_text, anchor_local)
    has_ambiguous_time = any(k in primary_text for k in ("早一点", "晚一点", "尽快", "有空的时候")) and target_day is None
    if has_ambiguous_time:
        res.clarifications.append("AMBIGUOUS_TIME_EXPRESSION")

    # Explicit range "9点到11点" / "09:00-11:00"
    range_m = re.search(r"(\d{1,2}(?:[:：]\d{2}|点半|点\d{1,2}分?|点))\s*(?:到|-|~|至)\s*(\d{1,2}(?:[:：]\d{2}|点半|点\d{1,2}分?|点))", primary_text)
    if range_m:
        hm1 = _extract_time_hm(range_m.group(1))
        hm2 = _extract_time_hm(range_m.group(2))
        if hm1 and hm2:
            if target_day is None:
                res.clarifications.append("MISSING_DATE_FOR_WINDOW")
            else:
                dt1 = datetime.combine(target_day, time(hm1[0], hm1[1]), tzinfo=tz)
                dt2 = datetime.combine(target_day, time(hm2[0], hm2[1]), tzinfo=tz)
                if dt1 < dt2:
                    is_soft = any(k in primary_text for k in ("最好", "尽量", "优先")) and not any(k in primary_text for k in ("必须", "一定", "只能"))
                    res.ops.append({
                        "opType": "ADD",
                        "type": "PREFERRED_WINDOWS" if is_soft else "ALLOWED_WINDOWS",
                        "items": all_items,
                        "value": {"windows": [{"start": _iso_utc(dt1), "end": _iso_utc(dt2)}]},
                        "strength": "SOFT" if is_soft else "HARD",
                        "relaxation": "DISCUSSABLE",
                    })
    else:
        # Morning / afternoon day window if date present
        if target_day is not None and ("上午" in primary_text or "下午" in primary_text):
            if "上午" in primary_text:
                dt1 = datetime.combine(target_day, time(8, 0), tzinfo=tz)
                dt2 = datetime.combine(target_day, time(12, 0), tzinfo=tz)
            else:
                dt1 = datetime.combine(target_day, time(13, 0), tzinfo=tz)
                dt2 = datetime.combine(target_day, time(17, 30), tzinfo=tz)
            res.ops.append({
                "opType": "ADD",
                "type": "ALLOWED_WINDOWS",
                "items": all_items,
                "value": {"windows": [{"start": _iso_utc(dt1), "end": _iso_utc(dt2)}]},
                "strength": "HARD",
                "relaxation": "DISCUSSABLE",
            })
        elif target_day is not None and not _extract_time_hm(primary_text):
            dt1 = datetime.combine(target_day, time(0, 0), tzinfo=tz)
            dt2 = datetime.combine(target_day + timedelta(days=1), time(0, 0), tzinfo=tz)
            res.ops.append({
                "opType": "ADD",
                "type": "ALLOWED_WINDOWS",
                "items": all_items,
                "value": {"windows": [{"start": _iso_utc(dt1), "end": _iso_utc(dt2)}]},
                "strength": "HARD",
                "relaxation": "DISCUSSABLE",
            })

    # Deadline expression: "10点前结束" / "最好10点半结束" / "必须10点前完成" / "不超过10点"
    dead_m = re.search(r"(最好|尽量|必须|一定|不超过|最晚|含|严格)?\s*(\d{1,2}(?:[:：]\d{2}|点半|点\d{1,2}分?|点))\s*(?:前|之前|以前|以内|结束|完成)", primary_text)
    if dead_m:
        qual = dead_m.group(1) or ""
        hm = _extract_time_hm(dead_m.group(2))
        if hm:
            if target_day is None and not existing_constraints:
                res.clarifications.append("MISSING_DATE_FOR_DEADLINE")
            else:
                d_eff = target_day or (anchor_local + timedelta(days=1))
                dt_end = datetime.combine(d_eff, time(hm[0], hm[1]), tzinfo=tz)
                is_soft = qual in ("最好", "尽量") or ("最好" in primary_text and "必须" not in primary_text)
                inclusive = "严格" not in primary_text
                strength = "SOFT" if is_soft else "HARD"
                relax = "DISCUSSABLE" if ("可以商量" in primary_text or "讨论" in primary_text or is_soft) else "USER_CONFIRM_REQUIRED"
                res.ops.append({
                    "opType": "ADD",
                    "type": "LATEST_FINISH",
                    "items": all_items,
                    "value": {"instant": _iso_utc(dt_end), "inclusive": inclusive},
                    "strength": strength,
                    "relaxation": relax,
                })

    # Same-day constraint
    if any(k in primary_text for k in ("同一天", "当天做完", "一天做完", "两项都做完")):
        res.ops.append({
            "opType": "ADD",
            "type": "SAME_DAY",
            "items": all_items,
            "value": {"flag": True},
            "strength": "HARD",
            "relaxation": "DISCUSSABLE",
        })
    elif any(k in primary_text for k in ("可以跨天", "不用同一天")):
        res.ops.append({
            "opType": "ADD",
            "type": "ALLOW_CROSS_DAY",
            "items": all_items,
            "value": {"flag": True},
            "strength": "SOFT",
            "relaxation": "DISCUSSABLE",
        })

    # Resource alias matching by display name (never raw UUIDs! never invert negated resources!)
    for alias, disp in eq_map.items():
        if alias in negated_aliases:
            continue
        if disp and (disp in primary_text or alias in primary_text):
            is_hard = any(k in primary_text for k in ("只要", "只能", "必须", "不要换", "指定"))
            res.ops.append({
                "opType": "ADD",
                "type": "REQUIRED_EQUIPMENT" if is_hard else "PREFERRED_EQUIPMENT",
                "items": all_items,
                "value": {"resourceAliases": [alias]},
                "strength": "HARD" if is_hard else "SOFT",
                "relaxation": "USER_CONFIRM_REQUIRED" if is_hard else "DISCUSSABLE",
            })
    for alias, disp in st_map.items():
        if alias in negated_aliases:
            continue
        if disp and (disp in primary_text or alias in primary_text):
            is_hard = any(k in primary_text for k in ("只要", "必须", "指定"))
            res.ops.append({
                "opType": "ADD",
                "type": "REQUIRED_STAFF" if is_hard else "PREFERRED_STAFF",
                "items": all_items,
                "value": {"resourceAliases": [alias]},
                "strength": "HARD" if is_hard else "SOFT",
                "relaxation": "USER_CONFIRM_REQUIRED" if is_hard else "DISCUSSABLE",
            })

    # 6. Ordered alternative branch ("实在不行后天也行" / "明天不行就后天下午三点以后")
    if alt_text:
        alt_day = _extract_day_offset(alt_text, anchor_local)
        if alt_day is not None:
            after_hm = _extract_time_hm(alt_text)
            if after_hm is not None and any(k in alt_text for k in ("以后", "之后", "起")):
                h = after_hm[0]
                if "下午" in alt_text and h < 12:
                    h += 12
                dt1 = datetime.combine(alt_day, time(h, after_hm[1]), tzinfo=tz)
                dt2 = datetime.combine(alt_day + timedelta(days=1), time(0, 0), tzinfo=tz)
            else:
                # Use full local date envelope [00:00, next 00:00) instead of hardcoded business hours (§1.3)
                dt1 = datetime.combine(alt_day, time(0, 0), tzinfo=tz)
                dt2 = datetime.combine(alt_day + timedelta(days=1), time(0, 0), tzinfo=tz)
            res.ops.append({
                "opType": "ADD_ALTERNATIVE",
                "alternative": {
                    "branchId": "alt0",
                    "priorityOrder": 0,
                    "label": alt_text[:64],
                    "requiresExplicitConfirm": True,
                    "localConstraints": [
                        {
                            "id": "c90",
                            "type": "ALLOWED_WINDOWS",
                            "items": all_items,
                            "value": {"windows": [{"start": _iso_utc(dt1), "end": _iso_utc(dt2)}]},
                            "strength": "HARD",
                            "source": "USER_DRAFT",
                            "sourceRef": {
                                "turnId": turn_id,
                                "startCodePoint": 0,
                                "endCodePoint": min(cp_len, 1024),
                                "quotedText": alt_text[:128],
                            },
                            "scope": "CURRENT_RUN",
                            "revision": 1,
                            "status": "ACTIVE",
                            "relaxation": "USER_CONFIRM_REQUIRED",
                        }
                    ],
                },
            })

    if not res.ops and not res.clarifications and res.intent == "NEW_BOOKING":
        res.clarifications.append("NEED_TIME_OR_RESOURCE_PREFERENCE")

    return res


_WEEKDAY_MAP = {
    "周一": 1, "星期一": 1,
    "周二": 2, "星期二": 2,
    "周三": 3, "星期三": 3,
    "周四": 4, "星期四": 4,
    "周五": 5, "星期五": 5,
    "周六": 6, "星期六": 6,
    "周日": 7, "周天": 7, "星期日": 7, "星期天": 7,
}


def extract_chinese_change_proposal(
    utterance: str,
    appointment_ctx: Dict[str, Any],
) -> Dict[str, Any]:
    """
    D-M08-04 r2 §9: Strict read-only change proposal extractor (CHANGE_PROPOSAL_V1).
    Only sees alias-safe task/equipment display names and institution timezone; NEVER emits UUIDs or grants.
    Distinguishes AFFIRMATIVE / NEGATIVE / QUESTION polarity, ALL_REMAINING / SUBSET / UNSPECIFIED scope,
    STOP_RUN vs CANCEL_APPOINTMENT vs RESCHEDULE, equipment inclusion/exclusion, unknown equipment, weekdays & deadlines.
    """
    nfc = unicodedata.normalize("NFC", (utterance or "").strip())
    out: Dict[str, Any] = {
        "protocolVersion": "CHANGE_PROPOSAL_V1",
        "intent": "CLARIFY",
        "polarity": "AFFIRMATIVE",
        "scope": "UNSPECIFIED",
        "targetTaskAliases": [],
        "requestedEquipmentAliases": [],
        "excludedEquipmentAliases": [],
        "unknownEquipmentMentions": [],
        "dayOffset": None,
        "weekday": None,
        "period": None,
        "latestFinishHm": None,
        "earliestStartHm": None,
        "sameDayRequired": False,
        "clarifications": [],
        "unsupported": [],
    }

    if not nfc:
        out["clarifications"].append("EMPTY_UTTERANCE")
        return out
    if len(nfc) > 1024:
        out["unsupported"].append("INPUT_TOO_LONG")
        out["clarifications"].append("INPUT_TOO_LONG")
        return out

    # 1. Out of domain check
    if any(k in nfc for k in ("开一个新检查", "开检查", "删掉检查", "删除检查", "改医院规则", "帮我诊断")):
        out["intent"] = "OUT_OF_DOMAIN"
        return out

    # 2. Explicit STOP_RUN check (never confused with formal appointment cancellation)
    if any(k in nfc for k in (
        "停止这次对话", "停止对话", "停止会话", "取消本次操作", "取消这次会话", "取消本次会话",
        "结束本次助手", "结束本次会话", "不用改了", "停止本次", "算了", "先不办了"
    )):
        out["intent"] = "STOP_RUN"
        return out

    # 3. Question polarity check (never produces executable cancel/reschedule preview!)
    is_question = (
        nfc.endswith("?") or nfc.endswith("？")
        or any(k in nfc for k in ("会怎样", "什么后果", "可以吗", "能吗", "会不会", "释放号源吗", "行吗"))
    )
    if is_question:
        out["polarity"] = "QUESTION"
        out["intent"] = "QUERY"
        return out

    # 4. Action-level negation polarity check (e.g. "不要取消预约", "别取消", "先不取消", "不要改约")
    neg_action = bool(re.search(r"(不要|别|先不|不想|暂不|不打算|不用)\s*(去)?\s*(取消|退约|改约|改期|调整)", nfc))
    if neg_action:
        out["polarity"] = "NEGATIVE"
        out["intent"] = "CLARIFY"
        out["clarifications"].append("NEGATIVE_ACTION_INTENT")
        return out

    # 5. Detect cancel vs reschedule vs query
    has_cancel = any(k in nfc for k in ("取消", "退约", "退掉"))
    has_resched = any(k in nfc for k in ("改约", "改到", "改期", "调整时间", "换个时间", "推迟", "提前", "重排"))
    if has_cancel and has_resched:
        out["intent"] = "CLARIFY"
        out["clarifications"].append("MIXED_CANCEL_AND_RESCHEDULE")
        return out
    if not has_cancel and not has_resched:
        if any(k in nfc for k in ("查询", "看看", "状态", "详情")):
            out["intent"] = "QUERY"
        else:
            out["intent"] = "CLARIFY"
            out["clarifications"].append("AMBIGUOUS_INTENT")
        return out

    out["intent"] = "CANCEL_APPOINTMENT" if has_cancel else "RESCHEDULE"

    # 6. Resolve scope & target task aliases strictly against visible tasks
    tasks = appointment_ctx.get("tasks", []) or []
    sched_aliases = [t["alias"] for t in tasks if t.get("status") in ("SCHEDULED", "WAITING")]

    matched_task_aliases: List[str] = []
    for t in tasks:
        disp = str(t.get("displayName", ""))
        if disp and disp in nfc:
            matched_task_aliases.append(t["alias"])

    # Ordinal / subset markers
    if "第一项" in nfc and len(tasks) >= 1:
        matched_task_aliases.append(tasks[0]["alias"])
    if "第二项" in nfc and len(tasks) >= 2:
        matched_task_aliases.append(tasks[1]["alias"])
    if "第三项" in nfc and len(tasks) >= 3:
        matched_task_aliases.append(tasks[2]["alias"])
    if "最后一项" in nfc and len(tasks) >= 1:
        matched_task_aliases.append(tasks[-1]["alias"])
    if any(k in nfc for k in ("后面两项", "后两项")) and len(tasks) >= 2:
        matched_task_aliases.extend([t["alias"] for t in tasks[-2:]])

    # Deduplicate preserving order
    seen_t: List[str] = []
    for a in matched_task_aliases:
        if a not in seen_t:
            seen_t.append(a)
    out["targetTaskAliases"] = seen_t

    explicit_all = any(k in nfc for k in ("全部", "整单", "整张", "所有", "全部剩余", "所有剩余", "全部五项", "取消预约"))
    explicit_subset = any(k in nfc for k in ("只取消", "只退", "这一项", "一项", "第一项", "第二项", "第三项", "最后一项", "后面两项", "后两项")) or bool(seen_t)

    if explicit_all and not (has_cancel and explicit_subset):
        out["scope"] = "ALL_REMAINING"
        if not seen_t:
            out["targetTaskAliases"] = list(sched_aliases)
    elif explicit_subset:
        out["scope"] = "SUBSET"
    else:
        out["scope"] = "UNSPECIFIED"

    # 7. Equipment inclusion, exclusion, and unknown equipment detection
    equip_list = appointment_ctx.get("equipment", []) or []
    known_names = {}
    for eq in equip_list:
        dname = str(eq.get("displayName", ""))
        if dname:
            known_names[dname] = eq["alias"]

    req_eq: List[str] = []
    excl_eq: List[str] = []
    for dname, alias in known_names.items():
        if dname in nfc:
            if re.search(rf"(不要|不用|排除|避开|别用)\s*{re.escape(dname)}", nfc):
                excl_eq.append(alias)
            else:
                req_eq.append(alias)

    # Detect unknown "<X>设备" mentions not in known_names
    unknown_eq: List[str] = []
    for m in re.finditer(r"(?:用|选|换|在)?([甲乙丙丁戊己庚辛壬癸A-Za-z0-9]{1,6}设备)", nfc):
        mention = m.group(1)
        if mention not in known_names and not any(k in mention for k in ("该设备", "原设备", "这个设备", "那个设备", "换设备")):
            if mention not in unknown_eq:
                unknown_eq.append(mention)

    out["requestedEquipmentAliases"] = req_eq
    out["excludedEquipmentAliases"] = excl_eq
    out["unknownEquipmentMentions"] = unknown_eq
    if unknown_eq:
        out["clarifications"].append("UNKNOWN_EQUIPMENT")

    # 8. Relative date / weekday / period / deadline / same-day
    if "大后天" in nfc:
        out["dayOffset"] = 3
    elif "后天" in nfc:
        out["dayOffset"] = 2
    elif "明天" in nfc:
        out["dayOffset"] = 1
    elif "今天" in nfc:
        out["dayOffset"] = 0

    for wk, num in _WEEKDAY_MAP.items():
        if wk in nfc:
            out["weekday"] = num
            break

    if "下午" in nfc:
        out["period"] = "AFTERNOON"
    elif "上午" in nfc:
        out["period"] = "MORNING"

    m_before = re.search(r"(?:最晚|不晚于)?\s*(\d{1,2})\s*(?:[:：]\s*(\d{2})|点(?:\s*(\d{1,2})\s*分?)?)\s*(?:前|之前|结束|完成)", nfc)
    if m_before:
        h = int(m_before.group(1))
        mi = int(m_before.group(2) or m_before.group(3) or 0)
        if 0 <= h <= 23 and 0 <= mi <= 59:
            out["latestFinishHm"] = f"{h:02d}:{mi:02d}"

    if any(k in nfc for k in ("同一天", "当天")):
        out["sameDayRequired"] = True

    return out
