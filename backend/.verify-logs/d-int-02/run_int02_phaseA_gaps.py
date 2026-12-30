from __future__ import annotations

import json
import subprocess
import time
import urllib.error
import urllib.request
import uuid
from datetime import datetime, timedelta, timezone
from pathlib import Path
from typing import Any, Optional

BASE = "http://127.0.0.1:18080"
REPO = Path(__file__).resolve().parents[3]
CREDS = json.loads((REPO / "deploy/.secrets/int01_creds.json").read_text(encoding="utf-8"))
STATE01 = json.loads((REPO / "backend/.verify-logs/d-int-01/int01-state.json").read_text(encoding="utf-8"))
OUT_DIR = Path(__file__).resolve().parent
SHANGHAI = timezone(timedelta(hours=8))


def req(method: str, path: str, body: Any = None, token: Optional[str] = None,
        headers: Optional[dict[str, str]] = None, expected: tuple[int, ...] = (200,)) -> tuple[int, Any]:
    hdrs = {"Accept": "application/json"}
    if token:
        hdrs["Authorization"] = f"Bearer {token}"
    if headers:
        hdrs.update(headers)
    data = None
    if body is not None:
        data = json.dumps(body, ensure_ascii=False).encode("utf-8")
        hdrs["Content-Type"] = "application/json"
    r = urllib.request.Request(BASE + path, data=data, headers=hdrs, method=method)
    status, raw = 0, ""
    try:
        with urllib.request.urlopen(r, timeout=20) as resp:
            status = resp.status
            raw = resp.read().decode("utf-8", errors="replace")
    except urllib.error.HTTPError as e:
        status = e.code
        raw = e.read().decode("utf-8", errors="replace")
    parsed = None
    if raw:
        try:
            parsed = json.loads(raw)
        except Exception:
            parsed = raw[:400]
    if status not in expected:
        raise AssertionError(f"{method} {path} expected {expected} got {status}: {str(parsed)[:400]}")
    return status, parsed


def main() -> None:
    tid_a = STATE01["tenantAId"]
    # Gap 1: Cold-start Redis UP BEFORE any high-cost operation!
    _, la = req("POST", "/api/auth/login", {"tenantKey": CREDS["tenantAKey"], "username": CREDS["adminAUser"], "password": CREDS["adminAPass"]})
    tok_a = la["token"]
    _, ops = req("GET", f"/api/tenants/{tid_a}/operations/summary", token=tok_a)
    print("GAP1_COLD_START_COMPONENTS:", json.dumps(ops["components"], ensure_ascii=False))
    assert ops["components"]["redis"] == "UP", f"Expected redis UP on cold start, got {ops['components']}"
    assert ops["components"]["postgres"] == "UP"
    assert ops["components"]["rabbitmq"] == "UP"

    # Gap 3b: Trigger POST /plans so PowerShell immediately inspects live Redis KEYS/PTTL within 3s
    _, lp = req("POST", "/api/auth/login", {"tenantKey": CREDS["tenantAKey"], "username": CREDS["patientPUser"], "password": CREDS["patientPPass"]})
    tok_p = lp["token"]
    _, lq = req("POST", "/api/auth/login", {"tenantKey": CREDS["tenantAKey"], "username": CREDS["patientQUser"], "password": CREDS["patientQPass"]})
    tok_q = lq["token"]
    req("POST", f"/api/tenants/{tid_a}/exam-orders/{STATE01['orderQId']}/plans",
        {"expectedRevision": 1, "windowStart": STATE01["winStart"], "windowEnd": STATE01["winEnd"], "topK": 3},
        token=tok_q, expected=(200,))
    print("GAP3_PLANS_TRIGGERED_FOR_REDIS_CAPTURE")

    # Gap 4a: Replay historical CREATE_HOLD idempotency key from D-INT-01
    st_r, hold_r = req("POST", f"/api/tenants/{tid_a}/holds",
                       {"planId": STATE01["planPId"], "planDigest": STATE01["planPDigest"]},
                       token=tok_p, headers={"Idempotency-Key": STATE01["holdKey"]}, expected=(200,))
    assert hold_r["holdId"] == STATE01["holdId"] and hold_r.get("replayed") is True
    print(f"GAP4_CREATE_HOLD_REPLAY_OK: status={st_r} holdId={hold_r['holdId']} replayed={hold_r.get('replayed')}")

    # Gap 4b: Missing critical config (no calendar / no quota / no published rule) -> POST /plans explicit rejection
    code_miss = "int02-nocfg-" + uuid.uuid4().hex[:6]
    _, ex_miss = req("POST", f"/api/tenants/{tid_a}/exam-items",
                     {"code": code_miss, "name": "缺配置联调项", "categoryCode": "imaging", "description": "no calendar/quota"},
                     token=tok_a, expected=(201,))
    ev = int(ex_miss["version"])
    _, r1 = req("PUT", f"/api/tenants/{tid_a}/exam-items/{ex_miss['id']}/service-duration",
                {"expectedVersion": ev, "serviceDurationSeconds": 600}, token=tok_a)
    ev = int(r1["version"])
    _, r2 = req("PUT", f"/api/tenants/{tid_a}/exam-items/{ex_miss['id']}/occupation-offsets",
                {"expectedVersion": ev, "offsets": [
                    {"resourceKind": "EQUIPMENT", "beforeSeconds": 0, "afterSeconds": 0},
                    {"resourceKind": "ROOM", "beforeSeconds": 0, "afterSeconds": 0},
                    {"resourceKind": "STAFF", "beforeSeconds": 0, "afterSeconds": 0},
                    {"resourceKind": "PATIENT", "beforeSeconds": 0, "afterSeconds": 0},
                ]}, token=tok_a)
    ev = int(r2["version"])
    _, r3 = req("PUT", f"/api/tenants/{tid_a}/exam-items/{ex_miss['id']}/resource-requirements",
                {"expectedVersion": ev, "roomQuantity": 1,
                 "equipment": [{"capabilityCode": "ct", "quantity": 1}],
                 "staff": [{"kind": "TECHNICIAN", "quantity": 1}]}, token=tok_a)
    ev = int(r3["version"])
    today_local = datetime.now(SHANGHAI).date()
    d_miss = (today_local + timedelta(days=10)).isoformat()
    w_s = datetime.fromisoformat(d_miss + "T09:00:00+08:00").astimezone(timezone.utc).strftime("%Y-%m-%dT%H:%M:%SZ")
    w_e = datetime.fromisoformat(d_miss + "T12:00:00+08:00").astimezone(timezone.utc).strftime("%Y-%m-%dT%H:%M:%SZ")
    _, r4 = req("PUT", f"/api/tenants/{tid_a}/exam-items/{ex_miss['id']}/resource-policy",
                {"expectedVersion": ev, "combinations": [{
                    "id": str(uuid.uuid4()),
                    "equipmentIds": [STATE01["equipmentId"]],
                    "staffResourceIds": [STATE01["staffResourceId"]],
                    "roomIds": [STATE01["roomId"]],
                }], "substitutions": []}, token=tok_a)
    ev = int(r4["version"])
    _, r5 = req("PUT", f"/api/tenants/{tid_a}/exam-items/{ex_miss['id']}/booking-policy",
                {"expectedVersion": ev, "rules": {
                    "zoneId": "Asia/Shanghai",
                    "firstDate": today_local.isoformat(),
                    "lastDate": (today_local + timedelta(days=30)).isoformat(),
                    "minLeadSeconds": 0, "maxLeadSeconds": 86400 * 30,
                    "cancellationAllowed": True, "cancellationNoticeSeconds": 0,
                    "rescheduleAllowed": True, "rescheduleNoticeSeconds": 0,
                    "waitlistAllowed": False, "existingBookingWaitlistAllowed": False,
                    "invitationTtlSeconds": 300, "waitlistNoticeSeconds": 0,
                    "waitlistOrder": "REGISTRATION_ORDER",
                }}, token=tok_a)
    ev = int(r5["version"])
    req("POST", f"/api/tenants/{tid_a}/exam-items/{ex_miss['id']}/rules",
        {"expectedVersion": ev, "changeReason": "missing calendar/quota test"}, token=tok_a, expected=(201,))
    ord_miss_id = str(uuid.uuid4())
    req("POST", f"/api/tenants/{tid_a}/exam-orders",
        {"id": ord_miss_id, "patientId": STATE01["patientQId"],
         "items": [{"id": str(uuid.uuid4()), "examItemId": ex_miss["id"], "prerequisiteItemIds": []}]},
        token=tok_a, expected=(201,))
    st_m, res_m = req("POST", f"/api/tenants/{tid_a}/exam-orders/{ord_miss_id}/plans",
                      {"expectedRevision": 1, "windowStart": w_s, "windowEnd": w_e, "topK": 3},
                      token=tok_q, expected=(200, 400, 409, 422, 503))
    print(f"GAP4_MISSING_CFG_RESULT: http={st_m} body={json.dumps(res_m, ensure_ascii=False)[:300]}")
    if st_m == 200:
        assert not res_m.get("plans"), "Missing calendar/quota MUST NOT yield bookable plans!"
        assert res_m.get("status") != "FEASIBLE", "Missing calendar/quota MUST NOT report FEASIBLE!"
    print("PHASE_A_GAPS_ALL_PASS")


if __name__ == "__main__":
    main()
