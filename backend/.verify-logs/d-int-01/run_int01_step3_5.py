from __future__ import annotations

import json
import sys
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
OUT_DIR = Path(__file__).resolve().parent
SHANGHAI = timezone(timedelta(hours=8))

LEDGER: list[dict[str, Any]] = []


def req(
    method: str,
    path: str,
    template: str,
    role: str,
    scenario: str,
    body: Any = None,
    token: Optional[str] = None,
    headers: Optional[dict[str, str]] = None,
    expected: tuple[int, ...] = (200,),
) -> tuple[int, Any, dict[str, str]]:
    url = BASE + path
    hdrs = {"Accept": "application/json"}
    if token:
        hdrs["Authorization"] = f"Bearer {token}"
    if headers:
        hdrs.update(headers)
    data = None
    if body is not None:
        data = json.dumps(body, ensure_ascii=False).encode("utf-8")
        hdrs["Content-Type"] = "application/json"
    r = urllib.request.Request(url, data=data, headers=hdrs, method=method)
    status = 0
    resp_headers: dict[str, str] = {}
    parsed: Any = None
    raw = ""
    try:
        with urllib.request.urlopen(r, timeout=20) as resp:
            status = resp.status
            resp_headers = {k.lower(): v for k, v in resp.headers.items()}
            raw = resp.read().decode("utf-8", errors="replace")
    except urllib.error.HTTPError as e:
        status = e.code
        resp_headers = {k.lower(): v for k, v in e.headers.items()}
        raw = e.read().decode("utf-8", errors="replace")
    if raw:
        try:
            parsed = json.loads(raw)
        except Exception:
            parsed = raw[:300]
    err_code = ""
    if isinstance(parsed, dict):
        err_code = str(parsed.get("code") or parsed.get("error") or parsed.get("errorCode") or "")
    ok = status in expected
    LEDGER.append({
        "method": method,
        "template": template,
        "role": role,
        "scenario": scenario,
        "expected": "/".join(str(x) for x in expected),
        "actualStatus": status,
        "bizCode": err_code,
        "ok": ok,
    })
    if not ok:
        raise AssertionError(
            f"HTTP {method} {path} ({scenario}) expected {expected} got {status}, err={err_code}, body={str(parsed)[:400]}"
        )
    return status, parsed, resp_headers


def main() -> None:
    tid_a = "c1334291-24f0-47a8-8bcc-ae5fc6f059d3"
    tid_b = "e0eca12a-5a12-4d76-9feb-2964f6cbdfc1"
    dept_id = "8e2f3790-bd08-4ab5-acc7-301e89b3f51f"
    staff_id = "fbe5a6b7-e1cc-41af-bddc-6fb54858b3a8"
    staff_res_id = "82f84e2c-d86c-40a9-8025-d114d3039813"
    room_id = "7c8206c1-f74c-4ed6-8286-56d897ef2805"
    eq_id = "f033c0f3-51e1-45f3-8182-098e532e64e0"
    exam_id = "f1df1d82-e0b4-41ce-a679-903d9af9672c"
    pat_p_id = "cd6cce9e-b37e-4a57-96ad-c2f3e14fcbc0"
    pat_q_id = "5fe0ecc8-ce42-4b0b-9139-ef1d70f77fc9"
    ord_p_id = "bfdf77d4-7836-4b01-a620-0a74d51c1599"
    ord_q_id = "d4c61396-d9c8-4fc8-8f77-2ce65b49f9f7"

    today_local = datetime.now(SHANGHAI).date()
    day_d = today_local + timedelta(days=2)
    day_str = day_d.isoformat()
    win_start = datetime(day_d.year, day_d.month, day_d.day, 9, 0, tzinfo=SHANGHAI).astimezone(timezone.utc).strftime("%Y-%m-%dT%H:%M:%SZ")
    win_end = datetime(day_d.year, day_d.month, day_d.day, 12, 0, tzinfo=SHANGHAI).astimezone(timezone.utc).strftime("%Y-%m-%dT%H:%M:%SZ")

    print("=== RESUME STEP 3: Admin/Patient login & Agent Read-Only Trial ===")
    _, login_a, _ = req("POST", "/api/auth/login", "/api/auth/login", "ADMIN_A", "机构A管理员登录",
                        {"tenantKey": CREDS["tenantAKey"], "username": CREDS["adminAUser"], "password": CREDS["adminAPass"]})
    tok_a = login_a["token"]
    _, ord_p, _ = req("GET", f"/api/tenants/{tid_a}/exam-orders/{ord_p_id}",
                      "/api/tenants/{tenantId}/exam-orders/{orderId}", "ADMIN_A", "回读患者P任务单", token=tok_a)
    _, ord_q, _ = req("GET", f"/api/tenants/{tid_a}/exam-orders/{ord_q_id}",
                      "/api/tenants/{tenantId}/exam-orders/{orderId}", "ADMIN_A", "回读患者Q任务单", token=tok_a)
    ord_p_rev = int(ord_p.get("revision", 1))
    ord_q_rev = int(ord_q.get("revision", 1))

    _, login_p, _ = req("POST", "/api/auth/login", "/api/auth/login", "PATIENT_P", "患者P登录",
                        {"tenantKey": CREDS["tenantAKey"], "username": CREDS["patientPUser"], "password": CREDS["patientPPass"]})
    tok_p = login_p["token"]
    _, login_q, _ = req("POST", "/api/auth/login", "/api/auth/login", "PATIENT_Q", "患者Q登录",
                        {"tenantKey": CREDS["tenantAKey"], "username": CREDS["patientQUser"], "password": CREDS["patientQPass"]})
    tok_q = login_q["token"]

    # Patient P starts real Agent read-only negotiation run (Python subprocess + Worker + PG)
    agent_idem = str(uuid.uuid4())
    _, ar_start, _ = req("POST", f"/api/tenants/{tid_a}/agent-runs", "/api/tenants/{tenantId}/agent-runs",
                         "PATIENT_P", "发起Agent只读中文试算",
                         {"orderId": ord_p_id, "utterance": "后天只能用甲设备，帮我试算"},
                         token=tok_p, headers={"Idempotency-Key": agent_idem}, expected=(200, 202))
    run_id = ar_start["run"]["runId"]
    agent_final = None
    for _ in range(60):
        time.sleep(0.5)
        _, ar_get, _ = req("GET", f"/api/tenants/{tid_a}/agent-runs/{run_id}", "/api/tenants/{tenantId}/agent-runs/{runId}",
                           "PATIENT_P", "轮询Agent只读试算状态", token=tok_p)
        phase = ar_get.get("phase")
        if phase in ("TRIAL_READY", "WAITING_USER", "PROVEN_INFEASIBLE", "FAILED", "UNKNOWN", "BUDGET_EXCEEDED", "STOP_NO_PROGRESS", "REJECTED"):
            agent_final = ar_get
            break
    assert agent_final is not None, "Agent read-only run timed out"
    cands = agent_final.get("candidates") or agent_final.get("candidateSummaries") or []
    print("AGENT_RO_FINAL:", json.dumps({
        "runId": run_id, "phase": agent_final.get("phase"), "outcomeCode": agent_final.get("outcomeCode"),
        "validityState": agent_final.get("validityState"), "solverEngine": agent_final.get("solverEngine"),
        "keys": sorted(agent_final.keys()),
        "candidates": len(cands)
    }, ensure_ascii=False))

    # Formal plans for P and Q on same window
    plan_req_p = {"expectedRevision": ord_p_rev, "windowStart": win_start, "windowEnd": win_end, "topK": 3}
    plan_req_q = {"expectedRevision": ord_q_rev, "windowStart": win_start, "windowEnd": win_end, "topK": 3}
    _, plans_p, _ = req("POST", f"/api/tenants/{tid_a}/exam-orders/{ord_p_id}/plans",
                        "/api/tenants/{tenantId}/exam-orders/{orderId}/plans",
                        "PATIENT_P", "患者P生成正式预约候选方案", plan_req_p, token=tok_p)
    _, plans_q, _ = req("POST", f"/api/tenants/{tid_a}/exam-orders/{ord_q_id}/plans",
                        "/api/tenants/{tenantId}/exam-orders/{orderId}/plans",
                        "PATIENT_Q", "患者Q生成冲突时段候选方案", plan_req_q, token=tok_q)
    cand_p = plans_p["plans"][0]
    cand_q = plans_q["plans"][0]
    plan_p_id = cand_p["planId"]
    plan_p_dig = cand_p["planDigest"]
    plan_q_id = cand_q["planId"]
    plan_q_dig = cand_q["planDigest"]
    print(f"PLANS_OK: P=({plan_p_id}) Q=({plan_q_id}) P_start={cand_p.get('items',[{}])[0].get('serviceStart')} Q_start={cand_q.get('items',[{}])[0].get('serviceStart')}")

    print("=== STEP 4: Hold, Replay, Q Conflict, Confirm, Replay, Detail & History ===")
    hold_key = str(uuid.uuid4())
    _, hold1, _ = req("POST", f"/api/tenants/{tid_a}/holds", "/api/tenants/{tenantId}/holds",
                      "PATIENT_P", "患者P首次创建预占", {"planId": plan_p_id, "planDigest": plan_p_dig},
                      token=tok_p, headers={"Idempotency-Key": hold_key}, expected=(201,))
    hold_id = hold1["holdId"]
    hold_ver = int(hold1["version"])
    _, hold2, _ = req("POST", f"/api/tenants/{tid_a}/holds", "/api/tenants/{tenantId}/holds",
                      "PATIENT_P", "患者P同键重放预占", {"planId": plan_p_id, "planDigest": plan_p_dig},
                      token=tok_p, headers={"Idempotency-Key": hold_key}, expected=(200, 201))
    assert hold2["holdId"] == hold_id, "Idempotent hold replay must return same holdId"

    q_hold_key = str(uuid.uuid4())
    req("POST", f"/api/tenants/{tid_a}/holds", "/api/tenants/{tenantId}/holds",
        "PATIENT_Q", "患者Q抢占同一已占资源被拒", {"planId": plan_q_id, "planDigest": plan_q_dig},
        token=tok_q, headers={"Idempotency-Key": q_hold_key}, expected=(409,))

    req("GET", f"/api/tenants/{tid_a}/holds/{hold_id}", "/api/tenants/{tenantId}/holds/{holdId}",
        "PATIENT_Q", "患者Q读取P的预占不可见", token=tok_q, expected=(403, 404))
    req("GET", f"/api/tenants/{tid_a}/holds/{hold_id}", "/api/tenants/{tenantId}/holds/{holdId}",
        "PATIENT_P", "患者P查询预占详情", token=tok_p, expected=(200,))

    conf_key = str(uuid.uuid4())
    _, appt1, _ = req("POST", f"/api/tenants/{tid_a}/holds/{hold_id}/confirm",
                      "/api/tenants/{tenantId}/holds/{holdId}/confirm",
                      "PATIENT_P", "患者P首次确认预约", {"expectedHoldVersion": hold_ver, "planDigest": plan_p_dig},
                      token=tok_p, headers={"Idempotency-Key": conf_key}, expected=(200, 201))
    appt_id = appt1.get("appointmentId") or appt1.get("id")
    _, appt2, _ = req("POST", f"/api/tenants/{tid_a}/holds/{hold_id}/confirm",
                      "/api/tenants/{tenantId}/holds/{holdId}/confirm",
                      "PATIENT_P", "患者P同键重放确认预约", {"expectedHoldVersion": hold_ver, "planDigest": plan_p_dig},
                      token=tok_p, headers={"Idempotency-Key": conf_key}, expected=(200, 201))
    assert (appt2.get("appointmentId") or appt2.get("id")) == appt_id

    req("GET", f"/api/tenants/{tid_a}/booking-operations/CREATE_HOLD",
        "/api/tenants/{tenantId}/booking-operations/{operationType}",
        "PATIENT_P", "查询CREATE_HOLD幂等回执", token=tok_p, headers={"Idempotency-Key": hold_key})
    req("GET", f"/api/tenants/{tid_a}/booking-operations/CONFIRM_HOLD",
        "/api/tenants/{tenantId}/booking-operations/{operationType}",
        "PATIENT_P", "查询CONFIRM_HOLD幂等回执", token=tok_p, headers={"Idempotency-Key": conf_key})
    req("GET", f"/api/tenants/{tid_a}/appointments/{appt_id}",
        "/api/tenants/{tenantId}/appointments/{appointmentId}",
        "PATIENT_P", "查询预约详情", token=tok_p)
    req("GET", f"/api/tenants/{tid_a}/appointments/{appt_id}",
        "/api/tenants/{tenantId}/appointments/{appointmentId}",
        "PATIENT_Q", "患者Q读取P的预约不可见", token=tok_q, expected=(403, 404))
    _, appt_hist, _ = req("GET", f"/api/tenants/{tid_a}/appointments",
                          "/api/tenants/{tenantId}/appointments",
                          "PATIENT_P", "查询预约历史列表", token=tok_p)
    assert len(appt_hist.get("items", [])) == 1

    print("=== STEP 5: Auto Notification, Read Receipt & Operations Observation ===")
    notices = []
    for _ in range(60):
        time.sleep(0.5)
        _, n_resp, _ = req("GET", f"/api/tenants/{tid_a}/notifications",
                           "/api/tenants/{tenantId}/notifications",
                           "PATIENT_P", "轮询自动站内通知", token=tok_p)
        items = n_resp.get("items", [])
        if items:
            notices = items
            break
    assert notices, "Automatic patient notification did not arrive within 30s"
    notice_id = notices[0]["id"]
    req("PUT", f"/api/tenants/{tid_a}/notifications/{notice_id}/read",
        "/api/tenants/{tenantId}/notifications/{id}/read",
        "PATIENT_P", "患者P标记通知首次已读", token=tok_p, expected=(200, 204))
    req("PUT", f"/api/tenants/{tid_a}/notifications/{notice_id}/read",
        "/api/tenants/{tenantId}/notifications/{id}/read",
        "PATIENT_Q", "患者Q不能标记P的通知已读", token=tok_q, expected=(403, 404))

    _, ops_sum, _ = req("GET", f"/api/tenants/{tid_a}/operations/summary",
                        "/api/tenants/{tenantId}/operations/summary",
                        "ADMIN_A", "管理员查运行观测摘要", token=tok_a)
    _, ops_ev, _ = req("GET", f"/api/tenants/{tid_a}/operations/events?limit=20",
                       "/api/tenants/{tenantId}/operations/events",
                       "ADMIN_A", "管理员查运行观测事件", token=tok_a)
    print("OPS_SUMMARY:", json.dumps(ops_sum, ensure_ascii=False)[:500])
    print("OPS_EVENTS_COUNT:", len(ops_ev.get("items", [])))

    state = {
        "runTag": "20261229_int01",
        "dbName": "ms_int_20261229_int01",
        "tenantAId": tid_a,
        "tenantBId": tid_b,
        "departmentId": dept_id,
        "staffId": staff_id,
        "staffResourceId": staff_res_id,
        "roomId": room_id,
        "equipmentId": eq_id,
        "examItemId": exam_id,
        "patientPId": pat_p_id,
        "patientQId": pat_q_id,
        "orderPId": ord_p_id,
        "orderQId": ord_q_id,
        "dayD": day_str,
        "winStart": win_start,
        "winEnd": win_end,
        "agentRunId": run_id,
        "agentPhase": agent_final.get("phase"),
        "agentOutcome": agent_final.get("outcomeCode"),
        "planPId": plan_p_id,
        "planPDigest": plan_p_dig,
        "holdId": hold_id,
        "holdVersion": hold_ver,
        "holdKey": hold_key,
        "confirmKey": conf_key,
        "appointmentId": appt_id,
        "noticeId": notice_id,
        "noticeCount": len(notices),
    }
    (OUT_DIR / "int01-state.json").write_text(json.dumps(state, ensure_ascii=False, indent=2), encoding="utf-8")
    (OUT_DIR / "03-http-ledger.json").write_text(json.dumps(LEDGER, ensure_ascii=False, indent=2), encoding="utf-8")
    print("D_INT_01_STEPS_3_TO_5_PASS")


if __name__ == "__main__":
    main()
