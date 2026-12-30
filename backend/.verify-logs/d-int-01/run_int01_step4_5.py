from __future__ import annotations

import json
import time
import urllib.error
import urllib.request
import uuid
from pathlib import Path
from typing import Any, Optional

BASE = "http://127.0.0.1:18080"
REPO = Path(__file__).resolve().parents[3]
CREDS = json.loads((REPO / "deploy/.secrets/int01_creds.json").read_text(encoding="utf-8"))
OUT_DIR = Path(__file__).resolve().parent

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
    ord_p_id = "bfdf77d4-7836-4b01-a620-0a74d51c1599"
    ord_q_id = "d4c61396-d9c8-4fc8-8f77-2ce65b49f9f7"
    plan_p_id = "140e6ebb-df33-4bce-ac7f-c5b14064fbd7"
    plan_p_dig = "c7fdb1a30cfaffb7cfd8db3c5b0b1ab7c9a593a5422d7f32ae78e9e07a9aadd0"
    plan_q_id = "1b2e0907-475c-4836-a3c5-1783deb89315"
    plan_q_dig = "433237055817fa7c9f62ff3dc08f28941c0555884ff9ddceedf2489b63507d2c"
    hold_id = "3faf6aaa-915a-466b-b5fd-882892d818e0"
    hold_key = "85014a2c-2143-4a40-9e83-7376ce7f9d17"

    _, login_a, _ = req("POST", "/api/auth/login", "/api/auth/login", "ADMIN_A", "机构A管理员登录",
                        {"tenantKey": CREDS["tenantAKey"], "username": CREDS["adminAUser"], "password": CREDS["adminAPass"]})
    tok_a = login_a["token"]
    _, login_p, _ = req("POST", "/api/auth/login", "/api/auth/login", "PATIENT_P", "患者P登录",
                        {"tenantKey": CREDS["tenantAKey"], "username": CREDS["patientPUser"], "password": CREDS["patientPPass"]})
    tok_p = login_p["token"]
    _, login_q, _ = req("POST", "/api/auth/login", "/api/auth/login", "PATIENT_Q", "患者Q登录",
                        {"tenantKey": CREDS["tenantAKey"], "username": CREDS["patientQUser"], "password": CREDS["patientQPass"]})
    tok_q = login_q["token"]

    print("=== STEP 4: Replay Hold, Q Conflict, Confirm, Replay, Detail & History ===")
    st_det, hdet, _ = req("GET", f"/api/tenants/{tid_a}/holds/{hold_id}",
                          "/api/tenants/{tenantId}/holds/{holdId}", "PATIENT_P", "患者P查询预占详情", token=tok_p)
    print("HOLD_DETAIL_KEYS:", sorted(hdet.keys()), "state=", hdet.get("state"), "holdVersion=", hdet.get("holdVersion"), "version=", hdet.get("version"))
    if hdet.get("state") != "HELD":
        # Existing hold expired while inspecting — generate fresh P & Q plans and fresh hold!
        print("EXISTING_HOLD_EXPIRED_REFRESHING_PLANS")
        _, plans_p, _ = req("POST", f"/api/tenants/{tid_a}/exam-orders/{ord_p_id}/plans",
                            "/api/tenants/{tenantId}/exam-orders/{orderId}/plans",
                            "PATIENT_P", "刷新患者P候选方案",
                            {"expectedRevision": 1, "windowStart": "2026-12-31T01:00:00Z", "windowEnd": "2026-12-31T04:00:00Z", "topK": 3},
                            token=tok_p)
        _, plans_q, _ = req("POST", f"/api/tenants/{tid_a}/exam-orders/{ord_q_id}/plans",
                            "/api/tenants/{tenantId}/exam-orders/{orderId}/plans",
                            "PATIENT_Q", "刷新患者Q冲突候选方案",
                            {"expectedRevision": 1, "windowStart": "2026-12-31T01:00:00Z", "windowEnd": "2026-12-31T04:00:00Z", "topK": 3},
                            token=tok_q)
        plan_p_id, plan_p_dig = plans_p["plans"][0]["planId"], plans_p["plans"][0]["planDigest"]
        plan_q_id, plan_q_dig = plans_q["plans"][0]["planId"], plans_q["plans"][0]["planDigest"]
        hold_key = str(uuid.uuid4())
        _, hold1, _ = req("POST", f"/api/tenants/{tid_a}/holds", "/api/tenants/{tenantId}/holds",
                          "PATIENT_P", "患者P创建新预占", {"planId": plan_p_id, "planDigest": plan_p_dig},
                          token=tok_p, headers={"Idempotency-Key": hold_key}, expected=(201,))
        hold_id = hold1["holdId"]
        _, hdet, _ = req("GET", f"/api/tenants/{tid_a}/holds/{hold_id}",
                         "/api/tenants/{tenantId}/holds/{holdId}", "PATIENT_P", "患者P查询新预占详情", token=tok_p)

    hold_ver = int(hdet.get("holdVersion") or hdet.get("version") or 1)

    # Idempotent replay of hold
    st_r, hold_r, _ = req("POST", f"/api/tenants/{tid_a}/holds", "/api/tenants/{tenantId}/holds",
                          "PATIENT_P", "患者P同键重放预占", {"planId": plan_p_id, "planDigest": plan_p_dig},
                          token=tok_p, headers={"Idempotency-Key": hold_key}, expected=(200,))
    assert hold_r["holdId"] == hold_id and hold_r.get("replayed") is True
    print(f"HOLD_REPLAY_OK: status={st_r} holdId={hold_id} replayed={hold_r.get('replayed')}")

    # Q tries to grab same occupied resource
    q_hold_key = str(uuid.uuid4())
    _, q_err, _ = req("POST", f"/api/tenants/{tid_a}/holds", "/api/tenants/{tenantId}/holds",
                      "PATIENT_Q", "患者Q抢占同一已占资源被拒", {"planId": plan_q_id, "planDigest": plan_q_dig},
                      token=tok_q, headers={"Idempotency-Key": q_hold_key}, expected=(409,))
    print("Q_CONFLICT_409:", json.dumps(q_err, ensure_ascii=False)[:200])

    # Q cannot view P's hold
    req("GET", f"/api/tenants/{tid_a}/holds/{hold_id}", "/api/tenants/{tenantId}/holds/{holdId}",
        "PATIENT_Q", "患者Q读取P的预占不可见", token=tok_q, expected=(403, 404))

    # P confirms hold + idempotent replay
    conf_key = str(uuid.uuid4())
    st_c1, appt1, _ = req("POST", f"/api/tenants/{tid_a}/holds/{hold_id}/confirm",
                          "/api/tenants/{tenantId}/holds/{holdId}/confirm",
                          "PATIENT_P", "患者P首次确认预约", {"expectedHoldVersion": hold_ver, "planDigest": plan_p_dig},
                          token=tok_p, headers={"Idempotency-Key": conf_key}, expected=(201,))
    print("CONFIRM_KEYS:", sorted(appt1.keys()))
    appt_id = appt1.get("appointmentId") or appt1.get("id")
    st_c2, appt2, _ = req("POST", f"/api/tenants/{tid_a}/holds/{hold_id}/confirm",
                          "/api/tenants/{tenantId}/holds/{holdId}/confirm",
                          "PATIENT_P", "患者P同键重放确认预约", {"expectedHoldVersion": hold_ver, "planDigest": plan_p_dig},
                          token=tok_p, headers={"Idempotency-Key": conf_key}, expected=(200,))
    assert (appt2.get("appointmentId") or appt2.get("id")) == appt_id and appt2.get("replayed") is True
    print(f"CONFIRM_OK: apptId={appt_id} st1={st_c1} st2={st_c2} replayed={appt2.get('replayed')}")

    # Query booking operations receipts
    _, op_h, _ = req("GET", f"/api/tenants/{tid_a}/booking-operations/CREATE_HOLD",
                     "/api/tenants/{tenantId}/booking-operations/{operationType}",
                     "PATIENT_P", "查询CREATE_HOLD幂等回执", token=tok_p, headers={"Idempotency-Key": hold_key})
    # Try CONFIRM_HOLD (fall back to inspecting if enum differs)
    op_c_type = "CONFIRM_HOLD"
    try:
        _, op_c, _ = req("GET", f"/api/tenants/{tid_a}/booking-operations/{op_c_type}",
                         "/api/tenants/{tenantId}/booking-operations/{operationType}",
                         "PATIENT_P", "查询CONFIRM_HOLD幂等回执", token=tok_p, headers={"Idempotency-Key": conf_key})
    except AssertionError:
        op_c_type = "CONFIRM"
        _, op_c, _ = req("GET", f"/api/tenants/{tid_a}/booking-operations/{op_c_type}",
                         "/api/tenants/{tenantId}/booking-operations/{operationType}",
                         "PATIENT_P", "查询CONFIRM幂等回执", token=tok_p, headers={"Idempotency-Key": conf_key})
    print(f"RECEIPTS_OK: hold={op_h.get('operationType')} confirm={op_c_type}")

    _, appt_det, _ = req("GET", f"/api/tenants/{tid_a}/appointments/{appt_id}",
                         "/api/tenants/{tenantId}/appointments/{appointmentId}",
                         "PATIENT_P", "查询预约详情", token=tok_p)
    req("GET", f"/api/tenants/{tid_a}/appointments/{appt_id}",
        "/api/tenants/{tenantId}/appointments/{appointmentId}",
        "PATIENT_Q", "患者Q读取P的预约不可见", token=tok_q, expected=(403, 404))
    _, appt_hist, _ = req("GET", f"/api/tenants/{tid_a}/appointments",
                          "/api/tenants/{tenantId}/appointments",
                          "PATIENT_P", "查询预约历史列表", token=tok_p)
    assert len(appt_hist.get("items", [])) == 1
    print(f"APPT_HISTORY_OK: count=1 status={appt_det.get('status') or appt_det.get('state')}")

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
    print("NOTICE_KEYS:", sorted(notices[0].keys()), "count=", len(notices))
    notice_id = notices[0].get("noticeId") or notices[0].get("id")
    st_nr, nr, _ = req("PUT", f"/api/tenants/{tid_a}/notifications/{notice_id}/read",
                       "/api/tenants/{tenantId}/notifications/{id}/read",
                       "PATIENT_P", "患者P标记通知首次已读", token=tok_p, expected=(200, 204))
    req("PUT", f"/api/tenants/{tid_a}/notifications/{notice_id}/read",
        "/api/tenants/{tenantId}/notifications/{id}/read",
        "PATIENT_Q", "患者Q不能标记P的通知已读", token=tok_q, expected=(403, 404))
    print(f"NOTICE_READ_OK: id={notice_id} status={st_nr}")

    _, ops_sum, _ = req("GET", f"/api/tenants/{tid_a}/operations/summary",
                        "/api/tenants/{tenantId}/operations/summary",
                        "ADMIN_A", "管理员查运行观测摘要", token=tok_a)
    _, ops_ev, _ = req("GET", f"/api/tenants/{tid_a}/operations/events?limit=20",
                       "/api/tenants/{tenantId}/operations/events",
                       "ADMIN_A", "管理员查运行观测事件", token=tok_a)
    print("OPS_SUMMARY:", json.dumps(ops_sum, ensure_ascii=False)[:600])
    print("OPS_EVENTS_COUNT:", len(ops_ev.get("items", [])))

    state = {
        "runTag": "20261229_int01",
        "dbName": "ms_int_20261229_int01",
        "tenantAId": tid_a,
        "tenantBId": tid_b,
        "departmentId": "8e2f3790-bd08-4ab5-acc7-301e89b3f51f",
        "staffId": "fbe5a6b7-e1cc-41af-bddc-6fb54858b3a8",
        "staffResourceId": "82f84e2c-d86c-40a9-8025-d114d3039813",
        "roomId": "7c8206c1-f74c-4ed6-8286-56d897ef2805",
        "equipmentId": "f033c0f3-51e1-45f3-8182-098e532e64e0",
        "examItemId": "f1df1d82-e0b4-41ce-a679-903d9af9672c",
        "patientPId": "cd6cce9e-b37e-4a57-96ad-c2f3e14fcbc0",
        "patientQId": "5fe0ecc8-ce42-4b0b-9139-ef1d70f77fc9",
        "orderPId": ord_p_id,
        "orderQId": ord_q_id,
        "dayD": "2026-12-31",
        "winStart": "2026-12-31T01:00:00Z",
        "winEnd": "2026-12-31T04:00:00Z",
        "agentRunId": "26bf1bf5-aabe-4cfd-8e7f-02934f928cc3",
        "agentPhase": "TRIAL_READY",
        "agentOutcome": "READ_ONLY_TRIAL",
        "planPId": plan_p_id,
        "planPDigest": plan_p_dig,
        "holdId": hold_id,
        "holdVersion": hold_ver,
        "holdKey": hold_key,
        "confirmKey": conf_key,
        "confirmOpType": op_c_type,
        "appointmentId": appt_id,
        "noticeId": notice_id,
        "noticeCount": len(notices),
    }
    (OUT_DIR / "int01-state.json").write_text(json.dumps(state, ensure_ascii=False, indent=2), encoding="utf-8")
    (OUT_DIR / "03-http-ledger.json").write_text(json.dumps(LEDGER, ensure_ascii=False, indent=2), encoding="utf-8")
    print("D_INT_01_STEPS_4_TO_5_PASS")


if __name__ == "__main__":
    main()
