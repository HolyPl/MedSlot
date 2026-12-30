from __future__ import annotations

import json
import sys
import time
import urllib.error
import urllib.request
import uuid
from datetime import date, datetime, timedelta, timezone
from pathlib import Path
from typing import Any, Dict, Optional, Tuple

BASE = "http://127.0.0.1:18080"
REPO = Path(__file__).resolve().parents[3]
CREDS = json.loads((REPO / "deploy/.secrets/int01_creds.json").read_text(encoding="utf-8"))
OUT_DIR = Path(__file__).resolve().parent
SHANGHAI = timezone(timedelta(hours=8))

# Record every HTTP call for System Integration Interface Coverage CSV (NEVER store tokens/passwords)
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


def save_ledger() -> None:
    (OUT_DIR / "03-http-ledger.json").write_text(
        json.dumps(LEDGER, ensure_ascii=False, indent=2), encoding="utf-8"
    )


def main() -> None:
    mode = sys.argv[1] if len(sys.argv) > 1 else "full"
    if mode == "restart_verify":
        verify_after_restart()
        return

    print("=== D-INT-01 STEP 1: Auth, Tenant Isolation, Dept, Staff, Patients ===")
    # Health check
    st, health, _ = req("GET", "/actuator/health", "/actuator/health", "ANON", "整服启动健康检查", expected=(200,))
    print("health:", health)

    # Login A & B admins
    _, login_a, _ = req("POST", "/api/auth/login", "/api/auth/login", "ADMIN_A", "机构A管理员登录",
                        {"tenantKey": CREDS["tenantAKey"], "username": CREDS["adminAUser"], "password": CREDS["adminAPass"]})
    tok_a = login_a["token"]
    _, login_b, _ = req("POST", "/api/auth/login", "/api/auth/login", "ADMIN_B", "机构B管理员登录",
                        {"tenantKey": CREDS["tenantBKey"], "username": CREDS["adminBUser"], "password": CREDS["adminBPass"]})
    tok_b = login_b["token"]

    _, me_a, _ = req("GET", "/api/auth/me", "/api/auth/me", "ADMIN_A", "查询当前身份", token=tok_a)
    _, tenant_a, _ = req("GET", "/api/tenants/me", "/api/tenants/me", "ADMIN_A", "查询当前机构A", token=tok_a)
    _, tenant_b, _ = req("GET", "/api/tenants/me", "/api/tenants/me", "ADMIN_B", "查询当前机构B", token=tok_b)
    tid_a = tenant_a["id"]
    tid_b = tenant_b["id"]
    assert tid_a != tid_b
    req("GET", f"/api/tenants/{tid_a}", "/api/tenants/{id}", "ADMIN_A", "查询机构A详情", token=tok_a, expected=(200,))
    req("GET", f"/api/tenants/{tid_a}", "/api/tenants/{id}", "ADMIN_B", "跨租户B访问A被拒", token=tok_b, expected=(403,))

    # B logout + replay rejected
    req("POST", "/api/auth/logout", "/api/auth/logout", "ADMIN_B", "机构B管理员退出", token=tok_b, expected=(204,))
    req("GET", "/api/tenants/me", "/api/tenants/me", "ADMIN_B", "退出后旧令牌重放被拒", token=tok_b, expected=(401,))

    # Audit events fact
    _, ae, _ = req("GET", f"/api/tenants/{tid_a}/auth-events?limit=20&offset=0", "/api/tenants/{tenantId}/auth-events",
                   "ADMIN_A", "查询认证审计事件", token=tok_a)
    assert len(ae.get("items", [])) >= 1, "expected at least one auth event"

    # Create department, staff, staff resource, staff account
    _, dept, _ = req("POST", f"/api/tenants/{tid_a}/departments", "/api/tenants/{tenantId}/departments",
                     "ADMIN_A", "创建影像科室", {"code": "int-rad", "name": "联调影像科"}, token=tok_a, expected=(201,))
    dept_id = dept["id"]
    _, staff, _ = req("POST", f"/api/tenants/{tid_a}/departments/{dept_id}/staff",
                      "/api/tenants/{tenantId}/departments/{departmentId}/staff",
                      "ADMIN_A", "创建检查技师档案", {"code": "int-st1", "name": "王技师"}, token=tok_a, expected=(201,))
    staff_id = staff["id"]
    _, staff_res, _ = req("POST", f"/api/tenants/{tid_a}/departments/{dept_id}/staff/{staff_id}/resource",
                          "/api/tenants/{tenantId}/departments/{departmentId}/staff/{staffId}/resource",
                          "ADMIN_A", "开通技师资源", {"kind": "TECHNICIAN"}, token=tok_a, expected=(201,))
    staff_res_id = staff_res["id"]
    st_res_ver = int(staff_res["version"])
    req("POST", f"/api/tenants/{tid_a}/staff/{staff_id}/account", "/api/tenants/{tenantId}/staff/{staffId}/account",
        "ADMIN_A", "创建技师登录账号", {"username": CREDS["staffUser"], "password": CREDS["staffPass"]}, token=tok_a, expected=(201,))

    # Create patients P & Q + accounts
    _, pat_p, _ = req("POST", f"/api/tenants/{tid_a}/patients", "/api/tenants/{tenantId}/patients",
                      "ADMIN_A", "创建合成患者P", {"code": "int-pat-p", "name": "合成患者P"}, token=tok_a, expected=(201,))
    _, pat_q, _ = req("POST", f"/api/tenants/{tid_a}/patients", "/api/tenants/{tenantId}/patients",
                      "ADMIN_A", "创建合成患者Q", {"code": "int-pat-q", "name": "合成患者Q"}, token=tok_a, expected=(201,))
    pat_p_id, pat_q_id = pat_p["id"], pat_q["id"]
    req("POST", f"/api/tenants/{tid_a}/patients/{pat_p_id}/account", "/api/tenants/{tenantId}/patients/{patientId}/account",
        "ADMIN_A", "开通患者P账号", {"username": CREDS["patientPUser"], "password": CREDS["patientPPass"]}, token=tok_a, expected=(201,))
    req("POST", f"/api/tenants/{tid_a}/patients/{pat_q_id}/account", "/api/tenants/{tenantId}/patients/{patientId}/account",
        "ADMIN_A", "开通患者Q账号", {"username": CREDS["patientQUser"], "password": CREDS["patientQPass"]}, token=tok_a, expected=(201,))

    print("=== D-INT-01 STEP 2: Resources, Rules, Calendar, Quotas & Exam Orders ===")
    # Room + Equipment
    _, room, _ = req("POST", f"/api/tenants/{tid_a}/departments/{dept_id}/rooms",
                     "/api/tenants/{tenantId}/departments/{departmentId}/rooms",
                     "ADMIN_A", "创建检查室1", {"code": "int-rm1", "name": "联调检查室1"}, token=tok_a, expected=(201,))
    room_id, room_ver = room["id"], int(room["version"])
    _, eq, _ = req("POST", f"/api/tenants/{tid_a}/departments/{dept_id}/equipment",
                   "/api/tenants/{tenantId}/departments/{departmentId}/equipment",
                   "ADMIN_A", "创建单容量CT设备", {"code": "int-ct1", "name": "甲设备", "typeCode": "ct"}, token=tok_a, expected=(201,))
    eq_id, eq_ver = eq["id"], int(eq["version"])

    # Capabilities & compatibility
    _, eq_cap, _ = req("PUT", f"/api/tenants/{tid_a}/departments/{dept_id}/equipment/{eq_id}/capabilities",
                       "/api/tenants/{tenantId}/departments/{departmentId}/equipment/{id}/capabilities",
                       "ADMIN_A", "设置设备CT能力", {"expectedVersion": eq_ver, "codes": ["ct"]}, token=tok_a)
    eq_ver = int(eq_cap["version"])
    _, rm_eq, _ = req("PUT", f"/api/tenants/{tid_a}/departments/{dept_id}/rooms/{room_id}/compatible-equipment",
                      "/api/tenants/{tenantId}/departments/{departmentId}/rooms/{id}/compatible-equipment",
                      "ADMIN_A", "配置房间兼容设备", {"expectedVersion": room_ver, "equipmentIds": [eq_id]}, token=tok_a)
    room_ver = int(rm_eq["version"])

    # Exam item (zero consumables)
    _, exam, _ = req("POST", f"/api/tenants/{tid_a}/exam-items", "/api/tenants/{tenantId}/exam-items",
                     "ADMIN_A", "创建胸部CT检查项目(无耗材)",
                     {"code": "int-ct-chest", "name": "联调胸部CT", "categoryCode": "imaging", "description": "无耗材联调项目"},
                     token=tok_a, expected=(201,))
    exam_id, exam_ver = exam["id"], int(exam["version"])

    # Supported exam item on room & qualification on staff
    _, rm_ex, _ = req("PUT", f"/api/tenants/{tid_a}/departments/{dept_id}/rooms/{room_id}/supported-exam-items",
                      "/api/tenants/{tenantId}/departments/{departmentId}/rooms/{id}/supported-exam-items",
                      "ADMIN_A", "配置房间支持检查项目", {"expectedVersion": room_ver, "examItemIds": [exam_id]}, token=tok_a)
    room_ver = int(rm_ex["version"])
    _, st_q, _ = req("PUT", f"/api/tenants/{tid_a}/departments/{dept_id}/staff/{staff_id}/resource/qualifications",
                     "/api/tenants/{tenantId}/departments/{departmentId}/staff/{staffId}/resource/qualifications",
                     "ADMIN_A", "配置技师资质", {"expectedVersion": st_res_ver, "examItemIds": [exam_id], "equipmentIds": [eq_id]}, token=tok_a)
    st_res_ver = int(st_q["version"])

    # Single-capacity explicitly set
    _, eq_cap_v, _ = req("PUT", f"/api/tenants/{tid_a}/resources/EQUIPMENT/{eq_id}/capacity",
                         "/api/tenants/{tenantId}/resources/{kind}/{resourceId}/capacity",
                         "ADMIN_A", "显式设置设备容量为1", {"expectedVersion": eq_ver, "unitCount": 1}, token=tok_a)
    eq_ver = int(eq_cap_v["version"])
    _, rm_cap_v, _ = req("PUT", f"/api/tenants/{tid_a}/resources/ROOM/{room_id}/capacity",
                         "/api/tenants/{tenantId}/resources/{kind}/{resourceId}/capacity",
                         "ADMIN_A", "显式设置房间容量为1", {"expectedVersion": room_ver, "unitCount": 1}, token=tok_a)
    room_ver = int(rm_cap_v["version"])
    _, st_cap_v, _ = req("PUT", f"/api/tenants/{tid_a}/resources/STAFF/{staff_res_id}/capacity",
                         "/api/tenants/{tenantId}/resources/{kind}/{resourceId}/capacity",
                         "ADMIN_A", "显式设置技师容量为1", {"expectedVersion": st_res_ver, "unitCount": 1}, token=tok_a)
    st_res_ver = int(st_cap_v["version"])

    # Future local day D = today + 2 days (Asia/Shanghai), 09:00-12:00 open window
    today_local = datetime.now(SHANGHAI).date()
    day_d = today_local + timedelta(days=2)
    day_str = day_d.isoformat()
    win_start = datetime(day_d.year, day_d.month, day_d.day, 9, 0, tzinfo=SHANGHAI).astimezone(timezone.utc).strftime("%Y-%m-%dT%H:%M:%SZ")
    win_end = datetime(day_d.year, day_d.month, day_d.day, 12, 0, tzinfo=SHANGHAI).astimezone(timezone.utc).strftime("%Y-%m-%dT%H:%M:%SZ")

    # Calendar + Daily quotas for room/eq/staff (single capacity, quota=10 so occupancy conflict triggers cleanly!)
    for kind, rid, ver_ref in [("EQUIPMENT", eq_id, eq_ver), ("ROOM", room_id, room_ver), ("STAFF", staff_res_id, st_res_ver)]:
        _, c_resp, _ = req("PUT", f"/api/tenants/{tid_a}/resources/{kind}/{rid}/calendar/{day_str}",
                           "/api/tenants/{tenantId}/resources/{kind}/{id}/calendar/{date}",
                           "ADMIN_A", f"配置{kind}日历",
                           {"expectedVersion": ver_ref, "zoneId": "Asia/Shanghai", "openWindows": [{"start": win_start, "end": win_end}], "breaks": []},
                           token=tok_a)
        nv = int(c_resp["version"])
        _, q_resp, _ = req("PUT", f"/api/tenants/{tid_a}/resources/{kind}/{rid}/daily-quotas/{day_str}",
                           "/api/tenants/{tenantId}/resources/{kind}/{resourceId}/daily-quotas/{date}",
                           "ADMIN_A", f"配置{kind}日配额",
                           {"expectedVersion": 0, "zoneId": "Asia/Shanghai", "generalCapacity": 10, "reservedCapacity": 0},
                           token=tok_a)
        if kind == "EQUIPMENT": eq_ver = nv
        elif kind == "ROOM": room_ver = nv
        else: st_res_ver = nv

    # Exam item duration, offsets, resource requirements, resource policy, booking policy, publish rule
    _, r1, _ = req("PUT", f"/api/tenants/{tid_a}/exam-items/{exam_id}/service-duration",
                   "/api/tenants/{tenantId}/exam-items/{id}/service-duration",
                   "ADMIN_A", "配置检查时长600秒", {"expectedVersion": exam_ver, "serviceDurationSeconds": 600}, token=tok_a)
    exam_ver = int(r1["version"])
    _, r2, _ = req("PUT", f"/api/tenants/{tid_a}/exam-items/{exam_id}/occupation-offsets",
                   "/api/tenants/{tenantId}/exam-items/{id}/occupation-offsets",
                   "ADMIN_A", "配置资源前后偏移",
                   {"expectedVersion": exam_ver, "offsets": [
                       {"resourceKind": "EQUIPMENT", "beforeSeconds": 60, "afterSeconds": 60},
                       {"resourceKind": "ROOM", "beforeSeconds": 60, "afterSeconds": 60},
                       {"resourceKind": "STAFF", "beforeSeconds": 0, "afterSeconds": 0},
                       {"resourceKind": "PATIENT", "beforeSeconds": 0, "afterSeconds": 0},
                   ]}, token=tok_a)
    exam_ver = int(r2["version"])
    _, r3, _ = req("PUT", f"/api/tenants/{tid_a}/exam-items/{exam_id}/resource-requirements",
                   "/api/tenants/{tenantId}/exam-items/{id}/resource-requirements",
                   "ADMIN_A", "配置检查资源需求",
                   {"expectedVersion": exam_ver, "roomQuantity": 1,
                    "equipment": [{"capabilityCode": "ct", "quantity": 1}],
                    "staff": [{"kind": "TECHNICIAN", "quantity": 1}]}, token=tok_a)
    exam_ver = int(r3["version"])
    _, r4, _ = req("PUT", f"/api/tenants/{tid_a}/exam-items/{exam_id}/resource-policy",
                   "/api/tenants/{tenantId}/exam-items/{id}/resource-policy",
                   "ADMIN_A", "配置合法资源组合策略",
                   {"expectedVersion": exam_ver,
                    "combinations": [{"id": str(uuid.uuid4()), "equipmentIds": [eq_id], "staffResourceIds": [staff_res_id], "roomIds": [room_id]}],
                    "substitutions": []}, token=tok_a)
    exam_ver = int(r4["version"])
    _, r5, _ = req("PUT", f"/api/tenants/{tid_a}/exam-items/{exam_id}/booking-policy",
                   "/api/tenants/{tenantId}/exam-items/{examId}/booking-policy",
                   "ADMIN_A", "配置预约规则",
                   {"expectedVersion": exam_ver, "rules": {
                       "zoneId": "Asia/Shanghai",
                       "firstDate": (today_local - timedelta(days=1)).isoformat(),
                       "lastDate": (today_local + timedelta(days=30)).isoformat(),
                       "minLeadSeconds": 3600,
                       "maxLeadSeconds": 86400 * 30,
                       "cancellationAllowed": True,
                       "cancellationNoticeSeconds": 0,
                       "rescheduleAllowed": True,
                       "rescheduleNoticeSeconds": 0,
                       "waitlistAllowed": True,
                       "existingBookingWaitlistAllowed": True,
                       "invitationTtlSeconds": 300,
                       "waitlistNoticeSeconds": 0,
                       "waitlistOrder": "REGISTRATION_ORDER"
                   }}, token=tok_a)
    exam_ver = int(r5["version"])
    _, pub, _ = req("POST", f"/api/tenants/{tid_a}/exam-items/{exam_id}/rules",
                    "/api/tenants/{tenantId}/exam-items/{examId}/rules",
                    "ADMIN_A", "发布检查预约规则", {"expectedVersion": exam_ver, "changeReason": "D-INT-01 cold start publish"}, token=tok_a, expected=(201,))
    rule_ref = pub.get("ruleRef") or pub.get("id")

    # Create exam orders for P and Q
    ord_p_id, ord_q_id = str(uuid.uuid4()), str(uuid.uuid4())
    _, ord_p, _ = req("POST", f"/api/tenants/{tid_a}/exam-orders", "/api/tenants/{tenantId}/exam-orders",
                      "ADMIN_A", "为患者P创建检查任务单",
                      {"id": ord_p_id, "patientId": pat_p_id, "items": [{"id": str(uuid.uuid4()), "examItemId": exam_id, "prerequisiteItemIds": []}]},
                      token=tok_a, expected=(201,))
    _, ord_q, _ = req("POST", f"/api/tenants/{tid_a}/exam-orders", "/api/tenants/{tenantId}/exam-orders",
                      "ADMIN_A", "为患者Q创建检查任务单",
                      {"id": ord_q_id, "patientId": pat_q_id, "items": [{"id": str(uuid.uuid4()), "examItemId": exam_id, "prerequisiteItemIds": []}]},
                      token=tok_a, expected=(201,))
    ord_p_rev = int(ord_p.get("revision", 1))
    ord_q_rev = int(ord_q.get("revision", 1))

    # Read back order & rule
    req("GET", f"/api/tenants/{tid_a}/exam-orders/{ord_p_id}", "/api/tenants/{tenantId}/exam-orders/{orderId}",
        "ADMIN_A", "回读患者P任务单及冻结规则", token=tok_a)

    print("=== D-INT-01 STEP 3: Patient Login, Agent Read-Only Trial & Formal Plans ===")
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
    print("AGENT_RO_FINAL:", json.dumps({
        "runId": run_id, "phase": agent_final.get("phase"), "outcomeCode": agent_final.get("outcomeCode"),
        "validityState": agent_final.get("validityState"), "solverEngine": agent_final.get("solverEngine"),
        "candidates": len(agent_final.get("trialCandidates", []))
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
    print(f"PLANS_OK: P=({plan_p_id}) Q=({plan_q_id})")

    print("=== D-INT-01 STEP 4: Hold, Replay, Q Conflict, Confirm, Replay, Detail & History ===")
    hold_key = str(uuid.uuid4())
    st_h1, hold1, _ = req("POST", f"/api/tenants/{tid_a}/holds", "/api/tenants/{tenantId}/holds",
                          "PATIENT_P", "患者P首次创建预占", {"planId": plan_p_id, "planDigest": plan_p_dig},
                          token=tok_p, headers={"Idempotency-Key": hold_key}, expected=(201,))
    hold_id = hold1["holdId"]
    _, hdet, _ = req("GET", f"/api/tenants/{tid_a}/holds/{hold_id}",
                     "/api/tenants/{tenantId}/holds/{holdId}",
                     "PATIENT_P", "患者P查询预占详情", token=tok_p, expected=(200,))
    hold_ver = int(hdet["version"])
    st_h2, hold2, _ = req("POST", f"/api/tenants/{tid_a}/holds", "/api/tenants/{tenantId}/holds",
                          "PATIENT_P", "患者P同键重放预占", {"planId": plan_p_id, "planDigest": plan_p_dig},
                          token=tok_p, headers={"Idempotency-Key": hold_key}, expected=(200,))
    assert hold2["holdId"] == hold_id and hold2.get("replayed") is True, "Idempotent hold replay must return same holdId"

    # Q tries to grab the exact same occupied resource
    q_hold_key = str(uuid.uuid4())
    req("POST", f"/api/tenants/{tid_a}/holds", "/api/tenants/{tenantId}/holds",
        "PATIENT_Q", "患者Q抢占同一已占资源被拒", {"planId": plan_q_id, "planDigest": plan_q_dig},
        token=tok_q, headers={"Idempotency-Key": q_hold_key}, expected=(409,))

    # Q cannot view P's hold
    req("GET", f"/api/tenants/{tid_a}/holds/{hold_id}", "/api/tenants/{tenantId}/holds/{holdId}",
        "PATIENT_Q", "患者Q读取P的预占不可见", token=tok_q, expected=(403, 404))
    req("GET", f"/api/tenants/{tid_a}/holds/{hold_id}", "/api/tenants/{tenantId}/holds/{holdId}",
        "PATIENT_P", "患者P查询预占详情", token=tok_p, expected=(200,))

    # P confirms hold + idempotent replay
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

    # Query booking operations, appointment detail, history
    req("GET", f"/api/tenants/{tid_a}/booking-operations/CREATE_HOLD",
        "/api/tenants/{tenantId}/booking-operations/{operationType}",
        "PATIENT_P", "查询CREATE_HOLD幂等回执", token=tok_p, headers={"Idempotency-Key": hold_key})
    req("GET", f"/api/tenants/{tid_a}/booking-operations/CONFIRM",
        "/api/tenants/{tenantId}/booking-operations/{operationType}",
        "PATIENT_P", "查询CONFIRM幂等回执", token=tok_p, headers={"Idempotency-Key": conf_key})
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

    print("=== D-INT-01 STEP 5: Auto Notification, Read Receipt & Operations Observation ===")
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
    print("OPS_SUMMARY:", json.dumps(ops_sum, ensure_ascii=False)[:400])
    print("OPS_EVENTS_COUNT:", len(ops_ev.get("items", [])))

    # Save non-sensitive manifest for Step 6 & D-INT-02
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
        "ruleRef": rule_ref,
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
    save_ledger()
    print("D_INT_01_STEPS_1_TO_5_PASS")


def verify_after_restart() -> None:
    print("=== D-INT-01 STEP 6: Restart Verification ===")
    state = json.loads((OUT_DIR / "int01-state.json").read_text(encoding="utf-8"))
    tid_a = state["tenantAId"]
    _, login_p, _ = req("POST", "/api/auth/login", "/api/auth/login", "PATIENT_P", "重启后患者P重新登录",
                        {"tenantKey": CREDS["tenantAKey"], "username": CREDS["patientPUser"], "password": CREDS["patientPPass"]})
    tok_p = login_p["token"]

    # Re-read appointment, receipt, notices
    _, appt, _ = req("GET", f"/api/tenants/{tid_a}/appointments/{state['appointmentId']}",
                     "/api/tenants/{tenantId}/appointments/{appointmentId}",
                     "PATIENT_P", "重启后回查预约详情", token=tok_p)
    assert (appt.get("appointmentId") or appt.get("id")) == state["appointmentId"]
    _, rcpt, _ = req("GET", f"/api/tenants/{tid_a}/booking-operations/{state.get('confirmOpType', 'CONFIRM')}",
                     "/api/tenants/{tenantId}/booking-operations/{operationType}",
                     "PATIENT_P", "重启后回查确认回执", token=tok_p,
                     headers={"Idempotency-Key": state["confirmKey"]})
    # Replay confirm command with exact same key
    _, replay, _ = req("POST", f"/api/tenants/{tid_a}/holds/{state['holdId']}/confirm",
                       "/api/tenants/{tenantId}/holds/{holdId}/confirm",
                       "PATIENT_P", "重启后重放成功确认命令",
                       {"expectedHoldVersion": state["holdVersion"], "planDigest": state["planPDigest"]},
                       token=tok_p, headers={"Idempotency-Key": state["confirmKey"]}, expected=(200, 201))
    assert (replay.get("appointmentId") or replay.get("id")) == state["appointmentId"]
    _, hist, _ = req("GET", f"/api/tenants/{tid_a}/appointments",
                     "/api/tenants/{tenantId}/appointments",
                     "PATIENT_P", "重启后确认唯一预约记录", token=tok_p)
    assert len(hist.get("items", [])) == 1
    _, n_resp, _ = req("GET", f"/api/tenants/{tid_a}/notifications",
                       "/api/tenants/{tenantId}/notifications",
                       "PATIENT_P", "重启后回查通知列表", token=tok_p)
    assert len(n_resp.get("items", [])) == state["noticeCount"]
    (OUT_DIR / "03-http-ledger-restart.json").write_text(
        json.dumps(LEDGER, ensure_ascii=False, indent=2), encoding="utf-8"
    )
    print("D_INT_01_STEP_6_RESTART_PASS")


if __name__ == "__main__":
    main()
