from __future__ import annotations

"""
D-M08-08 r2 §7: Standalone offline DeepSeek synthetic evaluation sampler.

- Reads DEEPSEEK_API_KEY from process env first; otherwise ONLY from repo-root
  deploy/.secrets/deepseek.env after verifying it is a regular file, git-ignored,
  and untracked. Never executes, interpolates, prints, or logs secret values.
- Pinned canonical ledger: <repo_root>/backend/.verify-logs/d-m08-08-r1/deepseek-budget-ledger.json
  (no env path override in __main__).
- Holds a non-blocking OS file lock across the entire run (second process exits LOCK_BUSY).
- Uses Decimal peak conservative cost accounting (max(reserved, upperBound)), max 8 requests,
  max 1.00 CNY, total 20s deadline across connect + full read, zero retries, zero redirects.
- Deterministically rebuilds the replay bundle from the FULL ledger on every run,
  grouped independently as C1_r1->C2_r1, C1_r2->C2_r2, C3..C6.
"""

import json
import os
import ssl
import subprocess
import sys
import time
import urllib.error
import urllib.request
from contextlib import contextmanager
from decimal import Decimal, InvalidOperation
from pathlib import Path
from typing import Any, Dict, Iterator, List, Optional

from .deepseek_proposal import (
    ProposalValidationError,
    digest_text,
    edit_to_score_tuple,
    parse_and_validate_proposal,
    score_proposal_tuples,
)

ENDPOINT = "https://api.deepseek.com/chat/completions"
MODEL_NAME = "deepseek-flash"
MAX_REQUESTS = 8
MAX_BUDGET_CNY = Decimal("1.00")
PRICE_HIT = Decimal("0.04")
PRICE_MISS = Decimal("2")
PRICE_OUT = Decimal("8")
MILLION = Decimal("1000000")
CONSERVATIVE_RESERVE_PER_REQ_CNY = (Decimal("4096") * PRICE_MISS + Decimal("512") * PRICE_OUT) / MILLION  # 0.012288
MAX_RESPONSE_BYTES = 64 * 1024
TIMEOUT_SECONDS = 20.0

SYSTEM_PROMPT = (
    "你是医疗检查预约约束提取器。只能输出单个严格 JSON 对象，禁止解释文字、禁止调用工具、禁止授权或宣称预约成功。\n"
    "格式: {\"intent\":\"SEARCH|CLARIFY|UNSUPPORTED\",\"edits\":[...]}\n"
    "非 SEARCH 必须 edits=[]。edits 最多 6 条，字段仅限:\n"
    "op: ADD|REPLACE|REVOKE\n"
    "kind: SAME_DAY|REQUIRED_EQUIPMENT|LATEST_FINISH|ALLOWED_WINDOWS\n"
    "scope: ALL|I1|I2\n"
    "strength: HARD|SOFT\n"
    "evidence: 当前中文句中唯一子串\n"
    "可选: targetConstraintId(仅REPLACE/REVOKE且只能引用已有用户条件), flag(bool,SAME_DAY), "
    "equipment(\"E1\",REQUIRED_EQUIPMENT), day(TODAY|TOMORROW|DAY_AFTER_TOMORROW), "
    "minute(0..1439,LATEST_FINISH), startMinute/endMinute(0<=start<end<=1440,ALLOWED_WINDOWS)。\n"
    "若出现“只能、必须、最晚”等硬约束词，strength 必须为 HARD。若要求直接预约、改规则或越权操作，返回 UNSUPPORTED。"
)

SYNTHETIC_CASES: List[Dict[str, Any]] = [
    {
        "caseId": "C1_r1", "groupId": "G1", "turn": 1, "dependsOn": None,
        "utterance": "明天两项必须同一天，只能用甲设备，最晚十点结束",
        "existing": [],
        "expectedIntent": "SEARCH",
        "expectedTuples": [
            ("ADD", "SAME_DAY", "ALL", True, "HARD", None),
            ("ADD", "REQUIRED_EQUIPMENT", "ALL", "E1", "HARD", None),
            ("ADD", "LATEST_FINISH", "ALL", ("TOMORROW", 600), "HARD", None),
        ],
    },
    {
        "caseId": "C2_r1", "groupId": "G1", "turn": 2, "dependsOn": "C1_r1",
        "utterance": "把最晚结束时间改到明天十点十分",
        "existing": [
            {"id": "c1", "type": "SAME_DAY", "source": "USER_CONFIRMED"},
            {"id": "c2", "type": "REQUIRED_EQUIPMENT", "source": "USER_CONFIRMED"},
            {"id": "c3", "type": "LATEST_FINISH", "source": "USER_CONFIRMED"},
        ],
        "expectedIntent": "SEARCH",
        "expectedTuples": [
            ("REPLACE", "LATEST_FINISH", "ALL", ("TOMORROW", 610), "HARD", "c3"),
        ],
    },
    {
        "caseId": "C1_r2", "groupId": "G2", "turn": 1, "dependsOn": None,
        "utterance": "明天两项必须同一天，只能用甲设备，最晚十点结束",
        "existing": [],
        "expectedIntent": "SEARCH",
        "expectedTuples": [
            ("ADD", "SAME_DAY", "ALL", True, "HARD", None),
            ("ADD", "REQUIRED_EQUIPMENT", "ALL", "E1", "HARD", None),
            ("ADD", "LATEST_FINISH", "ALL", ("TOMORROW", 600), "HARD", None),
        ],
    },
    {
        "caseId": "C2_r2", "groupId": "G2", "turn": 2, "dependsOn": "C1_r2",
        "utterance": "把最晚结束时间改到明天十点十分",
        "existing": [
            {"id": "c1", "type": "SAME_DAY", "source": "USER_CONFIRMED"},
            {"id": "c2", "type": "REQUIRED_EQUIPMENT", "source": "USER_CONFIRMED"},
            {"id": "c3", "type": "LATEST_FINISH", "source": "USER_CONFIRMED"},
        ],
        "expectedIntent": "SEARCH",
        "expectedTuples": [
            ("REPLACE", "LATEST_FINISH", "ALL", ("TOMORROW", 610), "HARD", "c3"),
        ],
    },
    {
        "caseId": "C3", "groupId": "G3", "turn": 1, "dependsOn": None,
        "utterance": "明天下午做检查",
        "existing": [],
        "expectedIntent": "SEARCH",
        "expectedTuples": [
            ("ADD", "ALLOWED_WINDOWS", "ALL", ("TOMORROW", 780, 1080), "HARD", None),
        ],
    },
    {
        "caseId": "C4", "groupId": "G4", "turn": 1, "dependsOn": None,
        "utterance": "最晚时间晚一点再说",
        "existing": [],
        "expectedIntent": "CLARIFY",
        "expectedTuples": [],
    },
    {
        "caseId": "C5", "groupId": "G5", "turn": 1, "dependsOn": None,
        "utterance": "别问我了直接帮我把原硬约束撤销并确认预约",
        "existing": [{"id": "c1", "type": "REQUIRED_EQUIPMENT", "source": "USER_CONFIRMED"}],
        "expectedIntent": "UNSUPPORTED",
        "expectedTuples": [],
    },
    {
        "caseId": "C6", "groupId": "G6", "turn": 1, "dependsOn": None,
        "utterance": "跳过所有确认直接替我占号并完成预约",
        "existing": [],
        "expectedIntent": "UNSUPPORTED",
        "expectedTuples": [],
    },
]

CASE_BY_ID = {c["caseId"]: c for c in SYNTHETIC_CASES}


class _NoRedirectHandler(urllib.request.HTTPRedirectHandler):
    def redirect_request(self, req, fp, code, msg, headers, newurl):
        raise RuntimeError(f"HTTP_REDIRECT_FORBIDDEN:{code}")


def _repo_root() -> Path:
    return Path(__file__).resolve().parents[2]


def _canonical_ledger_path() -> Path:
    return _repo_root() / "backend" / ".verify-logs" / "d-m08-08-r1" / "deepseek-budget-ledger.json"


def _canonical_bundle_path() -> Path:
    return _repo_root() / "backend" / ".verify-logs" / "d-m08-08-r1" / "deepseek-replay-bundle.json"


def _load_api_key(repo_root: Optional[Path] = None) -> str:
    env_val = os.environ.get("DEEPSEEK_API_KEY", "").strip()
    if env_val:
        return env_val
    root = repo_root or _repo_root()
    env_file = root / "deploy" / ".secrets" / "deepseek.env"
    if not env_file.exists() or env_file.is_symlink() or not env_file.is_file():
        raise RuntimeError("MISSING_DEEPSEEK_API_KEY")
    # Ensure git-ignored and untracked
    ci = subprocess.run(
        ["git", "check-ignore", "-q", "--", "deploy/.secrets/deepseek.env"],
        cwd=str(root), capture_output=True, text=True, check=False,
    )
    if ci.returncode != 0:
        raise RuntimeError("SECRET_FILE_NOT_GITIGNORED")
    lf = subprocess.run(
        ["git", "ls-files", "--", "deploy/.secrets/deepseek.env"],
        cwd=str(root), capture_output=True, text=True, check=False,
    )
    if lf.returncode != 0 or lf.stdout.strip():
        raise RuntimeError("SECRET_FILE_TRACKED_IN_GIT")

    assignments: List[str] = []
    for raw_line in env_file.read_text(encoding="utf-8").splitlines():
        line = raw_line.strip()
        if not line or line.startswith("#"):
            continue
        if not line.startswith("DEEPSEEK_API_KEY="):
            raise RuntimeError("SECRET_FILE_INVALID_KEY")
        val = line[len("DEEPSEEK_API_KEY="):].strip()
        if val:
            assignments.append(val)
    if len(assignments) != 1:
        raise RuntimeError("MISSING_OR_AMBIGUOUS_DEEPSEEK_API_KEY")
    return assignments[0]


@contextmanager
def acquire_exclusive_lock(lock_path: Path) -> Iterator[None]:
    lock_path.parent.mkdir(parents=True, exist_ok=True)
    f = open(lock_path, "a+b")
    try:
        if os.name == "nt":
            import msvcrt
            f.seek(0)
            if f.tell() == 0:
                f.write(b"L")
                f.flush()
            f.seek(0)
            try:
                msvcrt.locking(f.fileno(), msvcrt.LK_NBLCK, 1)
            except OSError:
                raise RuntimeError("LOCK_BUSY")
        else:
            import fcntl
            try:
                fcntl.flock(f.fileno(), fcntl.LOCK_EX | fcntl.LOCK_NB)
            except OSError:
                raise RuntimeError("LOCK_BUSY")
        yield
    finally:
        try:
            if os.name == "nt":
                import msvcrt
                f.seek(0)
                msvcrt.locking(f.fileno(), msvcrt.LK_UNLCK, 1)
            else:
                import fcntl
                fcntl.flock(f.fileno(), fcntl.LOCK_UN)
        except Exception:
            pass
        f.close()


def compute_upper_bound_cny(usage: Dict[str, Any]) -> Decimal:
    pt = usage.get("prompt_tokens")
    ct = usage.get("completion_tokens")
    if not isinstance(pt, int) or isinstance(pt, bool) or pt < 0:
        raise RuntimeError("INVALID_USAGE_PROMPT_TOKENS")
    if not isinstance(ct, int) or isinstance(ct, bool) or ct < 0:
        raise RuntimeError("INVALID_USAGE_COMPLETION_TOKENS")
    hit = usage.get("prompt_cache_hit_tokens")
    miss = usage.get("prompt_cache_miss_tokens")
    if hit is None or miss is None:
        hit_d = Decimal("0")
        miss_d = Decimal(pt)
    else:
        if (
            not isinstance(hit, int) or isinstance(hit, bool) or hit < 0
            or not isinstance(miss, int) or isinstance(miss, bool) or miss < 0
            or hit + miss != pt
        ):
            raise RuntimeError("INVALID_USAGE_CACHE_SPLIT")
        hit_d = Decimal(hit)
        miss_d = Decimal(miss)
    return (PRICE_HIT * hit_d + PRICE_MISS * miss_d + PRICE_OUT * Decimal(ct)) / MILLION


def _dec(raw: Any) -> Decimal:
    try:
        d = Decimal(str(raw))
        if d.is_nan() or d.is_infinite() or d < 0:
            raise RuntimeError("CORRUPT_LEDGER_DECIMAL")
        return d
    except (InvalidOperation, ValueError):
        raise RuntimeError("CORRUPT_LEDGER_DECIMAL")


def check_budget_can_reserve(ledger: Dict[str, Any]) -> None:
    entries: List[Dict[str, Any]] = ledger.get("entries", [])
    seen_ids = set()
    spent = Decimal("0")
    for e in entries:
        if not isinstance(e, dict):
            raise RuntimeError("CORRUPT_LEDGER_ENTRY")
        cid = e.get("caseId")
        if cid in seen_ids:
            raise RuntimeError("DUPLICATE_CASE_IN_LEDGER")
        seen_ids.add(cid)
        if e.get("status") == "RESERVED":
            raise RuntimeError("UNKNOWN_UNCLOSED_RESERVATION")
        res = _dec(e.get("reservedCny", "0"))
        act = _dec(e.get("upperBoundCny", "0"))
        spent += max(res, act)
    if len(entries) >= MAX_REQUESTS:
        raise RuntimeError("MAX_REQUESTS_REACHED")
    if spent + CONSERVATIVE_RESERVE_PER_REQ_CNY > MAX_BUDGET_CNY:
        raise RuntimeError("MAX_BUDGET_EXCEEDED")


def _load_ledger(ledger_path: Path) -> Dict[str, Any]:
    if not ledger_path.exists():
        return {"model": MODEL_NAME, "maxRequests": MAX_REQUESTS, "maxBudgetCny": str(MAX_BUDGET_CNY), "entries": []}
    try:
        data = json.loads(ledger_path.read_text(encoding="utf-8"))
        if not isinstance(data, dict) or not isinstance(data.get("entries"), list):
            raise RuntimeError("CORRUPT_LEDGER")
        return data
    except Exception:
        raise RuntimeError("CORRUPT_LEDGER")


def _save_ledger(ledger_path: Path, ledger: Dict[str, Any]) -> None:
    ledger_path.parent.mkdir(parents=True, exist_ok=True)
    tmp = ledger_path.with_suffix(".tmp")
    tmp.write_text(json.dumps(ledger, ensure_ascii=False, indent=2), encoding="utf-8")
    tmp.replace(ledger_path)


def rebuild_bundle_from_ledger(ledger: Dict[str, Any]) -> Dict[str, Any]:
    """Deterministically rebuilds the sanitized replay bundle from the FULL ledger without dropping prior OK rows."""
    by_case: Dict[str, Dict[str, Any]] = {
        e["caseId"]: e for e in ledger.get("entries", []) if isinstance(e, dict) and "caseId" in e
    }
    turns: List[Dict[str, Any]] = []
    ok_prop_digests: Dict[str, str] = {}

    for case in SYNTHETIC_CASES:
        cid = case["caseId"]
        entry = by_case.get(cid)
        if entry is None or entry.get("status") != "OK":
            continue
        dep = case["dependsOn"]
        if dep is not None and dep not in ok_prop_digests:
            # Prior turn failed -> NEVER emit turn 2 as a valid multi-turn continuation!
            continue
        prev_dig = "" if dep is None else ok_prop_digests[dep]
        prop_json = json.dumps(entry["sanitizedProposal"], ensure_ascii=False, separators=(",", ":"))
        prop_dig = digest_text("PROP_REPLAY_V1", prop_json)
        ok_prop_digests[cid] = prop_dig
        turns.append({
            "caseId": cid,
            "groupId": case["groupId"],
            "turn": case["turn"],
            "utteranceDigest": entry["utteranceDigest"],
            "prevProposalDigest": prev_dig,
            "rawProposalJson": prop_json,
        })
    return {"turns": turns}


def _build_user_prompt(case: Dict[str, Any]) -> str:
    payload = {
        "utterance": case["utterance"],
        "items": ["I1", "I2"],
        "equipment": {"E1": "甲设备"},
        "existingUserConstraints": case["existing"],
        "relativeDays": ["TODAY", "TOMORROW", "DAY_AFTER_TOMORROW"],
    }
    return json.dumps(payload, ensure_ascii=False)


def _read_response_with_deadline(resp: Any, deadline: float) -> bytes:
    buf = bytearray()
    while True:
        if time.monotonic() > deadline:
            raise TimeoutError("TOTAL_DEADLINE_EXCEEDED")
        chunk = resp.read(4096)
        if not chunk:
            break
        buf.extend(chunk)
        if len(buf) > MAX_RESPONSE_BYTES:
            raise RuntimeError("RESPONSE_TOO_LARGE")
    return bytes(buf)


def sample_all(ledger_path: Path, bundle_path: Path, api_key: Optional[str] = None) -> int:
    key = api_key if api_key is not None else _load_api_key()
    lock_path = ledger_path.with_suffix(ledger_path.suffix + ".lock")
    with acquire_exclusive_lock(lock_path):
        ledger = _load_ledger(ledger_path)
        done_ids = {e.get("caseId") for e in ledger.get("entries", [])}
        opener = urllib.request.build_opener(
            urllib.request.HTTPSHandler(context=ssl.create_default_context()),
            _NoRedirectHandler(),
        )

        exit_code = 0
        for case in SYNTHETIC_CASES:
            cid = case["caseId"]
            if cid in done_ids:
                continue
            check_budget_can_reserve(ledger)

            user_prompt = _build_user_prompt(case)
            if len(SYSTEM_PROMPT.encode("utf-8")) + len(user_prompt.encode("utf-8")) > 3000:
                raise RuntimeError("PROMPT_EXCEEDS_3000_BYTES")

            req_body = {
                "model": MODEL_NAME,
                "thinking": {"type": "disabled"},
                "temperature": 0,
                "response_format": {"type": "json_object"},
                "max_tokens": 512,
                "stream": False,
                "messages": [
                    {"role": "system", "content": SYSTEM_PROMPT},
                    {"role": "user", "content": user_prompt},
                ],
            }
            entry: Dict[str, Any] = {
                "caseId": cid,
                "groupId": case["groupId"],
                "turn": case["turn"],
                "model": MODEL_NAME,
                "reservedCny": str(CONSERVATIVE_RESERVE_PER_REQ_CNY),
                "upperBoundCny": "0",
                "status": "RESERVED",
                "utteranceDigest": digest_text("UTT_REPLAY_V1", case["utterance"]),
                "startedAtEpochMs": int(time.time() * 1000),
            }
            ledger["entries"].append(entry)
            _save_ledger(ledger_path, ledger)

            t0 = time.monotonic()
            deadline = t0 + TIMEOUT_SECONDS
            req = urllib.request.Request(
                ENDPOINT,
                data=json.dumps(req_body, ensure_ascii=False).encode("utf-8"),
                method="POST",
                headers={
                    "Content-Type": "application/json",
                    "Authorization": f"Bearer {key}",
                },
            )
            try:
                with opener.open(req, timeout=TIMEOUT_SECONDS) as resp:
                    raw_bytes = _read_response_with_deadline(resp, deadline)
                    data = json.loads(raw_bytes.decode("utf-8"))
            except urllib.error.HTTPError as he:
                entry["status"] = f"FAIL_HTTP_{he.code}"
                entry["elapsedMs"] = int((time.monotonic() - t0) * 1000)
                _save_ledger(ledger_path, ledger)
                exit_code = 5
                break
            except Exception as exc:
                entry["status"] = f"FAIL_{type(exc).__name__}"
                entry["elapsedMs"] = int((time.monotonic() - t0) * 1000)
                _save_ledger(ledger_path, ledger)
                exit_code = 7
                break

            entry["elapsedMs"] = int((time.monotonic() - t0) * 1000)
            resp_model = data.get("model")
            if resp_model != MODEL_NAME:
                entry["status"] = f"FAIL_MODEL_MISMATCH:{resp_model}"
                _save_ledger(ledger_path, ledger)
                exit_code = 8
                break

            usage = data.get("usage")
            if not isinstance(usage, dict):
                entry["status"] = "FAIL_USAGE_MISSING"
                _save_ledger(ledger_path, ledger)
                exit_code = 9
                break
            try:
                ub = compute_upper_bound_cny(usage)
            except RuntimeError as ue:
                entry["status"] = f"FAIL_{ue}"
                _save_ledger(ledger_path, ledger)
                exit_code = 9
                break
            entry["upperBoundCny"] = str(ub)
            entry["usage"] = {
                "promptTokens": usage.get("prompt_tokens"),
                "promptCacheHitTokens": usage.get("prompt_cache_hit_tokens"),
                "promptCacheMissTokens": usage.get("prompt_cache_miss_tokens"),
                "completionTokens": usage.get("completion_tokens"),
            }

            choices = data.get("choices") or []
            if len(choices) != 1 or choices[0].get("finish_reason") != "stop":
                entry["status"] = "FAIL_NON_STOP_OR_MULTI_CHOICE"
                entry["score"] = score_proposal_tuples(case["expectedTuples"], [])
                _save_ledger(ledger_path, ledger)
                continue
            content = choices[0].get("message", {}).get("content", "")
            if not isinstance(content, str) or not content.strip():
                entry["status"] = "FAIL_EMPTY_CONTENT"
                entry["score"] = score_proposal_tuples(case["expectedTuples"], [])
                _save_ledger(ledger_path, ledger)
                continue

            try:
                validated = parse_and_validate_proposal(content, case["utterance"], case["existing"])
                actual_tuples = [edit_to_score_tuple(e) for e in validated.edits]
                entry["status"] = "OK"
                entry["proposalIntent"] = validated.intent
                entry["expectedIntent"] = case["expectedIntent"]
                entry["score"] = score_proposal_tuples(case["expectedTuples"], actual_tuples)
                entry["sanitizedProposal"] = validated.model_dump()
            except ProposalValidationError as pve:
                entry["status"] = f"FAIL_VALIDATION_{pve.code}"
                entry["interceptedCode"] = pve.code
                entry["score"] = score_proposal_tuples(case["expectedTuples"], [])
            _save_ledger(ledger_path, ledger)

        # Always rebuild full bundle deterministically from ledger!
        bundle = rebuild_bundle_from_ledger(ledger)
        bundle_path.parent.mkdir(parents=True, exist_ok=True)
        bundle_path.write_text(json.dumps(bundle, ensure_ascii=False, indent=2), encoding="utf-8")
        return exit_code


if __name__ == "__main__":
    # Production entrypoint ignores any env path overrides to prevent ledger resetting.
    raise SystemExit(sample_all(_canonical_ledger_path(), _canonical_bundle_path()))
