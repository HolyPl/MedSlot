from __future__ import annotations

import json
import sys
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

LEDGER: dict[str, dict[str, Any]] = {}


def record(method: str, tpl: str, role: str, scen: str, exp: str, act: int, code: str, note: str, ok: bool) -> None:
    key = f"{method} {tpl}"
    entry = LEDGER.setdefault(key, {
        "method": method, "template": tpl, "roles": [], "scenarios": [],
        "expected": [], "actual": [], "codes": [], "notes": [], "ok": True,
    })
    if role not in entry["roles"]: entry["roles"].append(role)
    entry["scenarios"].append(scen)
    entry["expected"].append(exp)
    entry["actual"].append(str(act))
    if code and code not in entry["codes"]: entry["codes"].append(code)
    if note: entry["notes"].append(note)
    if not ok: entry["ok"] = False


def req(method: str, path: str, tpl: str, role: str, scen: str, body: Any = None,
        token: Optional[str] = None, headers: Optional[dict[str, str]] = None,
        expected: tuple[int, ...] = (200,), note: str = "") -> tuple[int, Any]:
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
            parsed = raw[:300]
    code = ""
    if isinstance(parsed, dict):
        code = str(parsed.get("code") or parsed.get("error") or parsed.get("errorCode") or "")
    ok = status in expected
    record(method, tpl, role, scen, "/".join(str(x) for x in expected), status, code, note, ok)
    if not ok:
        raise AssertionError(f"{method} {path} ({scen}) expected {expected} got {status} code={code} body={str(parsed)[:400]}")
    return status, parsed


def main() -> None:
    tid_a = STATE01["tenantAId"]
    tid_b = STATE01["tenantBId"]
    dept_id = STATE01["departmentId"]
    staff_id = STATE01["staffId"]
    staff_res_id = STATE01["staffResourceId"]
    room_id = STATE01["roomId"]
    eq_id = STATE01["equipmentId"]
    exam_id = STATE01["examItemId"]
    pat_p_id = STATE01["patientPId"]
    pat_q_id = STATE01["patientQId"]
    ord_q_id = STATE01["orderQId"]

    tag = uuid.uuid4().hex[:6]
    today_local = datetime.now(SHANGHAI).date()
    d_g2 = (today_local + timedelta(days=3)).isoformat()
    d_g2_start = datetime.fromisoformat(d_g2 + "T09:00:00+08:00").astimezone(timezone.utc).strftime("%Y-%m-%dT%H:%M:%SZ")
    d_g2_end = datetime.fromisoformat(d_g2 + "T12:00:00+08:00").astimezone(timezone.utc).strftime("%Y-%m-%dT%H:%M:%SZ")
    maint_start = datetime.fromisoformat(d_g2 + "T09:00:00+08:00").astimezone(timezone.utc).strftime("%Y-%m-%dT%H:%M:%SZ")
    maint_end = datetime.fromisoformat(d_g2 + "T10:00:00+08:00").astimezone(timezone.utc).strftime("%Y-%m-%dT%H:%M:%SZ")

    _, la = req("POST", "/api/auth/login", "/api/auth/login", "ADMIN_A", "登录A管理员",
                {"tenantKey": CREDS["tenantAKey"], "username": CREDS["adminAUser"], "password": CREDS["adminAPass"]})
    tok_a = la["token"]
    _, lb = req("POST", "/api/auth/login", "/api/auth/login", "ADMIN_B", "登录B管理员",
                {"tenantKey": CREDS["tenantBKey"], "username": CREDS["adminBUser"], "password": CREDS["adminBPass"]})
    tok_b = lb["token"]
    _, lp = req("POST", "/api/auth/login", "/api/auth/login", "PATIENT_P", "登录患者P",
                {"tenantKey": CREDS["tenantAKey"], "username": CREDS["patientPUser"], "password": CREDS["patientPPass"]})
    tok_p = lp["token"]
    _, lq = req("POST", "/api/auth/login", "/api/auth/login", "PATIENT_Q", "登录患者Q",
                {"tenantKey": CREDS["tenantAKey"], "username": CREDS["patientQUser"], "password": CREDS["patientQPass"]})
    tok_q = lq["token"]
    _, ls = req("POST", "/api/auth/login", "/api/auth/login", "EXAM_STAFF", "登录技师staff_01",
                {"tenantKey": CREDS["tenantAKey"], "username": CREDS["staffUser"], "password": CREDS["staffPass"]})
    tok_s = ls["token"]

    print("=== GROUP 1: Identity, Dept, Accounts, Staff, Patients (24 ops) ===")
    # 1. PATCH /tenants/{id}
    _, ta = req("GET", f"/api/tenants/{tid_a}", "/api/tenants/{id}", "ADMIN_A", "读A租户版本", token=tok_a)
    t_ver = int(ta["version"])
    _, ta2 = req("PATCH", f"/api/tenants/{tid_a}", "/api/tenants/{id}", "ADMIN_A", "修改机构A名称",
                 {"name": "联调合成机构A-v2", "expectedVersion": t_ver}, token=tok_a)
    t_ver = int(ta2["version"])
    req("PATCH", f"/api/tenants/{tid_a}", "/api/tenants/{id}", "ADMIN_A", "陈旧版本改机构名409",
        {"name": "stale", "expectedVersion": t_ver - 1}, token=tok_a, expected=(409,))
    req("PATCH", f"/api/tenants/{tid_a}", "/api/tenants/{id}", "ADMIN_B", "跨租户改机构名403",
        {"name": "evil", "expectedVersion": t_ver}, token=tok_b, expected=(403,))
    req("PATCH", f"/api/tenants/{tid_a}", "/api/tenants/{id}", "PATIENT_P", "患者改机构名403",
        {"name": "evil", "expectedVersion": t_ver}, token=tok_p, expected=(403,))
    _, ta3 = req("PATCH", f"/api/tenants/{tid_a}", "/api/tenants/{id}", "ADMIN_A", "恢复机构A名称",
                 {"name": "联调合成机构A", "expectedVersion": t_ver}, token=tok_a)

    # 2. Departments GET/by-code/PATCH
    _, depts = req("GET", f"/api/tenants/{tid_a}/departments?limit=50&offset=0",
                   "/api/tenants/{tenantId}/departments", "ADMIN_A", "分页查科室列表", token=tok_a)
    assert any(x["id"] == dept_id for x in depts["items"])
    _, d_by_code = req("GET", f"/api/tenants/{tid_a}/departments/by-code/int-rad",
                       "/api/tenants/{tenantId}/departments/by-code/{code}", "ADMIN_A", "按编码查科室", token=tok_a)
    assert d_by_code["id"] == dept_id
    _, d_det = req("GET", f"/api/tenants/{tid_a}/departments/{dept_id}",
                   "/api/tenants/{tenantId}/departments/{id}", "ADMIN_A", "查科室详情", token=tok_a)
    d_ver = int(d_det["version"])
    # EXAM_STAFF can read own dept
    req("GET", f"/api/tenants/{tid_a}/departments/{dept_id}",
        "/api/tenants/{tenantId}/departments/{id}", "EXAM_STAFF", "技师可读所属科室", token=tok_s, expected=(200,))
    _, d2 = req("PATCH", f"/api/tenants/{tid_a}/departments/{dept_id}",
                "/api/tenants/{tenantId}/departments/{id}", "ADMIN_A", "更新科室名称",
                {"name": "联调影像科-v2", "expectedVersion": d_ver}, token=tok_a)
    d_ver = int(d2["version"])
    req("PATCH", f"/api/tenants/{tid_a}/departments/{dept_id}",
        "/api/tenants/{tenantId}/departments/{id}", "ADMIN_A", "陈旧版本改科室409",
        {"name": "stale", "expectedVersion": d_ver - 1}, token=tok_a, expected=(409,))
    req("PATCH", f"/api/tenants/{tid_a}/departments/{dept_id}",
        "/api/tenants/{tenantId}/departments/{id}", "ADMIN_A", "恢复科室名称",
        {"name": "联调影像科", "expectedVersion": d_ver}, token=tok_a)

    # 3. Accounts list/detail/patch/password/roles + Last ADMIN protection!
    _, accts = req("GET", f"/api/tenants/{tid_a}/accounts?limit=50&offset=0",
                   "/api/tenants/{tenantId}/accounts", "ADMIN_A", "分页查账号目录", token=tok_a)
    admin_acct = next(x for x in accts["items"] if x["username"] == CREDS["adminAUser"])
    admin_aid, admin_aver = admin_acct["principalId"], int(admin_acct["version"])
    staff_acct = next(x for x in accts["items"] if x["username"] == CREDS["staffUser"])
    st_aid, st_aver = staff_acct["principalId"], int(staff_acct["version"])
    req("GET", f"/api/tenants/{tid_a}/accounts/{admin_aid}",
        "/api/tenants/{tenantId}/accounts/{id}", "ADMIN_A", "查管理员账号详情", token=tok_a)
    # Last effective ADMIN protection: disable & demote MUST 409!
    req("PATCH", f"/api/tenants/{tid_a}/accounts/{admin_aid}",
        "/api/tenants/{tenantId}/accounts/{id}", "ADMIN_A", "停用唯一ADMIN被拒409",
        {"active": False, "expectedVersion": admin_aver}, token=tok_a, expected=(409,), note="last-admin-protected")
    req("PUT", f"/api/tenants/{tid_a}/accounts/{admin_aid}/roles",
        "/api/tenants/{tenantId}/accounts/{id}/roles", "ADMIN_A", "降权唯一ADMIN被拒409",
        {"roles": ["EXAM_STAFF"], "expectedVersion": admin_aver}, token=tok_a, expected=(400, 409), note="last-admin-role-protected")

    # Test aux staff account: disable -> old token 401 -> re-enable -> password reset -> roles grant/revoke
    _, st_dis = req("PATCH", f"/api/tenants/{tid_a}/accounts/{st_aid}",
                    "/api/tenants/{tenantId}/accounts/{id}", "ADMIN_A", "停用技师账号",
                    {"active": False, "expectedVersion": st_aver}, token=tok_a)
    st_aver = int(st_dis["version"])
    req("GET", f"/api/tenants/{tid_a}/departments/{dept_id}",
        "/api/tenants/{tenantId}/departments/{id}", "EXAM_STAFF", "停用账号后旧令牌401", token=tok_s, expected=(401,))
    _, st_en = req("PATCH", f"/api/tenants/{tid_a}/accounts/{st_aid}",
                   "/api/tenants/{tenantId}/accounts/{id}", "ADMIN_A", "恢复技师账号",
                   {"active": True, "expectedVersion": st_aver}, token=tok_a)
    st_aver = int(st_en["version"])
    new_st_pw = "IntS2-" + uuid.uuid4().hex[:16]
    _, st_pw_r = req("PUT", f"/api/tenants/{tid_a}/accounts/{st_aid}/password",
                     "/api/tenants/{tenantId}/accounts/{id}/password", "ADMIN_A", "重设技师账号密码",
                     {"password": new_st_pw, "expectedVersion": st_aver}, token=tok_a)
    st_aver = int(st_pw_r["version"])
    # Restore original staff password
    _, st_pw_b = req("PUT", f"/api/tenants/{tid_a}/accounts/{st_aid}/password",
                     "/api/tenants/{tenantId}/accounts/{id}/password", "ADMIN_A", "恢复技师原密码",
                     {"password": CREDS["staffPass"], "expectedVersion": st_aver}, token=tok_a)
    st_aver = int(st_pw_b["version"])
    # Grant ADMIN+EXAM_STAFF temporarily then revert to EXAM_STAFF
    _, st_r1 = req("PUT", f"/api/tenants/{tid_a}/accounts/{st_aid}/roles",
                   "/api/tenants/{tenantId}/accounts/{id}/roles", "ADMIN_A", "赋予技师ADMIN+EXAM_STAFF",
                   {"roles": ["ADMIN", "EXAM_STAFF"], "expectedVersion": st_aver}, token=tok_a)
    st_aver = int(st_r1["version"])
    _, st_r2 = req("PUT", f"/api/tenants/{tid_a}/accounts/{st_aid}/roles",
                   "/api/tenants/{tenantId}/accounts/{id}/roles", "ADMIN_A", "恢复技师仅EXAM_STAFF",
                   {"roles": ["EXAM_STAFF"], "expectedVersion": st_aver}, token=tok_a)
    st_aver = int(st_r2["version"])
    # Re-login staff
    _, ls2 = req("POST", "/api/auth/login", "/api/auth/login", "EXAM_STAFF", "技师恢复后重登",
                 {"tenantKey": CREDS["tenantAKey"], "username": CREDS["staffUser"], "password": CREDS["staffPass"]})
    tok_s = ls2["token"]

    # 4. Staff list/detail/by-code/patch/status/account + EXAM_STAFF boundary
    _, st_list = req("GET", f"/api/tenants/{tid_a}/departments/{dept_id}/staff?limit=50&offset=0",
                     "/api/tenants/{tenantId}/departments/{departmentId}/staff", "ADMIN_A", "查技师列表", token=tok_a)
    assert any(x["id"] == staff_id for x in st_list["items"])
    req("GET", f"/api/tenants/{tid_a}/departments/{dept_id}/staff?limit=50&offset=0",
        "/api/tenants/{tenantId}/departments/{departmentId}/staff", "EXAM_STAFF", "技师越权查列表403", token=tok_s, expected=(403,))
    req("GET", f"/api/tenants/{tid_a}/departments/{dept_id}/staff/by-code/int-st1",
        "/api/tenants/{tenantId}/departments/{departmentId}/staff/by-code/{code}", "ADMIN_A", "按编码查技师", token=tok_a)
    _, st_det = req("GET", f"/api/tenants/{tid_a}/departments/{dept_id}/staff/{staff_id}",
                    "/api/tenants/{tenantId}/departments/{departmentId}/staff/{id}", "ADMIN_A", "管理员查技师详情", token=tok_a)
    req("GET", f"/api/tenants/{tid_a}/departments/{dept_id}/staff/{staff_id}",
        "/api/tenants/{tenantId}/departments/{departmentId}/staff/{id}", "EXAM_STAFF", "技师查本人详情", token=tok_s, expected=(200,))
    st_ver = int(st_det["version"])
    _, st_p1 = req("PATCH", f"/api/tenants/{tid_a}/departments/{dept_id}/staff/{staff_id}",
                   "/api/tenants/{tenantId}/departments/{departmentId}/staff/{id}", "ADMIN_A", "编辑技师姓名",
                   {"name": "王技师-v2", "expectedVersion": st_ver}, token=tok_a)
    st_ver = int(st_p1["version"])
    _, st_p2 = req("PATCH", f"/api/tenants/{tid_a}/departments/{dept_id}/staff/{staff_id}",
                   "/api/tenants/{tenantId}/departments/{departmentId}/staff/{id}", "ADMIN_A", "恢复技师姓名",
                   {"name": "王技师", "expectedVersion": st_ver}, token=tok_a)
    # Create a second staff just to verify EXAM_STAFF cannot read colleague (403)
    _, st2 = req("POST", f"/api/tenants/{tid_a}/departments/{dept_id}/staff",
                 "/api/tenants/{tenantId}/departments/{departmentId}/staff", "ADMIN_A", "创建同事技师用于边界检查",
                 {"code": f"int2-st-{tag}", "name": "李技师"}, token=tok_a, expected=(201,))
    req("GET", f"/api/tenants/{tid_a}/departments/{dept_id}/staff/{st2['id']}",
        "/api/tenants/{tenantId}/departments/{departmentId}/staff/{id}", "EXAM_STAFF", "技师越权读同事403", token=tok_s, expected=(403,))
    # Disable staff status -> old token 401 -> check safety assignable=false -> re-enable
    _, ss0 = req("GET", f"/api/tenants/{tid_a}/departments/{dept_id}/staff/{staff_id}/status",
                 "/api/tenants/{tenantId}/departments/{departmentId}/staff/{id}/status", "ADMIN_A", "查技师启停状态", token=tok_a)
    ss_ver = int(ss0["version"])
    _, ss1 = req("PATCH", f"/api/tenants/{tid_a}/departments/{dept_id}/staff/{staff_id}/status",
                 "/api/tenants/{tenantId}/departments/{departmentId}/staff/{id}/status", "ADMIN_A", "停用技师档案",
                 {"active": False, "expectedVersion": ss_ver}, token=tok_a)
    ss_ver = int(ss1["version"])
    req("GET", f"/api/tenants/{tid_a}/departments/{dept_id}/staff/{staff_id}",
        "/api/tenants/{tenantId}/departments/{departmentId}/staff/{id}", "EXAM_STAFF", "技师停用后旧会话401", token=tok_s, expected=(401,))
    _, st_res_dis = req("GET", f"/api/tenants/{tid_a}/departments/{dept_id}/staff/{staff_id}/resource",
                        "/api/tenants/{tenantId}/departments/{departmentId}/staff/{staffId}/resource", "ADMIN_A", "验证停用技师后assignable=false", token=tok_a)
    print("STAFF_RES_WHEN_DISABLED:", json.dumps(st_res_dis, ensure_ascii=False))
    if "assignable" in st_res_dis:
        assert st_res_dis["assignable"] is False, f"Expected assignable=false, got {st_res_dis}"
    req("PATCH", f"/api/tenants/{tid_a}/departments/{dept_id}/staff/{staff_id}/status",
        "/api/tenants/{tenantId}/departments/{departmentId}/staff/{id}/status", "ADMIN_A", "恢复技师档案",
        {"active": True, "expectedVersion": ss_ver}, token=tok_a)
    _, ls3 = req("POST", "/api/auth/login", "/api/auth/login", "EXAM_STAFF", "技师启用后重登",
                 {"tenantKey": CREDS["tenantAKey"], "username": CREDS["staffUser"], "password": CREDS["staffPass"]})
    tok_s = ls3["token"]
    req("GET", f"/api/tenants/{tid_a}/staff/{staff_id}/account",
        "/api/tenants/{tenantId}/staff/{staffId}/account", "ADMIN_A", "查技师账号关联", token=tok_a)

    # 5. Patients list/detail/by-code/patch/account/me/password
    _, pats = req("GET", f"/api/tenants/{tid_a}/patients?limit=50&offset=0",
                  "/api/tenants/{tenantId}/patients", "ADMIN_A", "查患者列表", token=tok_a)
    assert any(x["id"] == pat_p_id for x in pats["items"])
    req("GET", f"/api/tenants/{tid_a}/patients?limit=50&offset=0",
        "/api/tenants/{tenantId}/patients", "EXAM_STAFF", "技师越权查患者列表403", token=tok_s, expected=(403,))
    req("GET", f"/api/tenants/{tid_a}/patients/by-code/int-pat-p",
        "/api/tenants/{tenantId}/patients/by-code/{code}", "ADMIN_A", "按编码查患者P", token=tok_a)
    _, p_det = req("GET", f"/api/tenants/{tid_a}/patients/{pat_p_id}",
                   "/api/tenants/{tenantId}/patients/{id}", "ADMIN_A", "查患者P详情", token=tok_a)
    p_ver = int(p_det["version"])
    _, p2 = req("PATCH", f"/api/tenants/{tid_a}/patients/{pat_p_id}",
                "/api/tenants/{tenantId}/patients/{id}", "ADMIN_A", "修改患者P姓名",
                {"name": "合成患者P-v2", "expectedVersion": p_ver}, token=tok_a)
    p_ver = int(p2["version"])
    req("PATCH", f"/api/tenants/{tid_a}/patients/{pat_p_id}",
        "/api/tenants/{tenantId}/patients/{id}", "ADMIN_A", "恢复患者P姓名",
        {"name": "合成患者P", "expectedVersion": p_ver}, token=tok_a)
    req("GET", f"/api/tenants/{tid_a}/patients/{pat_p_id}/account",
        "/api/tenants/{tenantId}/patients/{patientId}/account", "ADMIN_A", "查患者P账号", token=tok_a)
    req("GET", f"/api/tenants/{tid_a}/patients/me",
        "/api/tenants/{tenantId}/patients/me", "PATIENT_P", "患者P查本人档案", token=tok_p)
    req("GET", f"/api/tenants/{tid_a}/patients/{pat_p_id}",
        "/api/tenants/{tenantId}/patients/{id}", "PATIENT_Q", "患者Q越权读患者P403", token=tok_q, expected=(403,))
    # Patient Q change password counterexamples: wrong current 401, same password 400, valid 204 -> old token 401 -> re-login -> restore
    req("PUT", f"/api/tenants/{tid_a}/patients/me/password",
        "/api/tenants/{tenantId}/patients/me/password", "PATIENT_Q", "错原密码改密401",
        {"currentPassword": "WrongCurrentPassword-1", "newPassword": "NewValidPassword-123"}, token=tok_q, expected=(401,))
    req("PUT", f"/api/tenants/{tid_a}/patients/me/password",
        "/api/tenants/{tenantId}/patients/me/password", "PATIENT_Q", "新旧相同改密400",
        {"currentPassword": CREDS["patientQPass"], "newPassword": CREDS["patientQPass"]}, token=tok_q, expected=(400,))
    tmp_q_pw = "IntQ2-" + uuid.uuid4().hex[:16]
    req("PUT", f"/api/tenants/{tid_a}/patients/me/password",
        "/api/tenants/{tenantId}/patients/me/password", "PATIENT_Q", "患者Q合法改密204",
        {"currentPassword": CREDS["patientQPass"], "newPassword": tmp_q_pw}, token=tok_q, expected=(204,))
    req("GET", f"/api/tenants/{tid_a}/patients/me",
        "/api/tenants/{tenantId}/patients/me", "PATIENT_Q", "改密后旧令牌401", token=tok_q, expected=(401,))
    _, lq2 = req("POST", "/api/auth/login", "/api/auth/login", "PATIENT_Q", "新密码重登200",
                 {"tenantKey": CREDS["tenantAKey"], "username": CREDS["patientQUser"], "password": tmp_q_pw})
    tok_q = lq2["token"]
    # Restore Q password to keep creds file untouched and reusable
    req("PUT", f"/api/tenants/{tid_a}/patients/me/password",
        "/api/tenants/{tenantId}/patients/me/password", "PATIENT_Q", "恢复患者Q原密码",
        {"currentPassword": tmp_q_pw, "newPassword": CREDS["patientQPass"]}, token=tok_q, expected=(204,))
    _, lq3 = req("POST", "/api/auth/login", "/api/auth/login", "PATIENT_Q", "原密码重登200",
                 {"tenantKey": CREDS["tenantAKey"], "username": CREDS["patientQUser"], "password": CREDS["patientQPass"]})
    tok_q = lq3["token"]
    print("GROUP_1_COMPLETE")

    print("=== GROUP 2: Resources, Consumables, Rules, DAG, Safety, Search, Refresh (39 ops) ===")
    # Equipment GETs/PATCH/capabilities
    req("GET", f"/api/tenants/{tid_a}/departments/{dept_id}/equipment?limit=50&offset=0",
        "/api/tenants/{tenantId}/departments/{departmentId}/equipment", "ADMIN_A", "查设备列表", token=tok_a)
    req("GET", f"/api/tenants/{tid_a}/departments/{dept_id}/equipment/by-code/int-ct1",
        "/api/tenants/{tenantId}/departments/{departmentId}/equipment/by-code/{code}", "ADMIN_A", "按编码查设备", token=tok_a)
    _, eq_det = req("GET", f"/api/tenants/{tid_a}/departments/{dept_id}/equipment/{eq_id}",
                    "/api/tenants/{tenantId}/departments/{departmentId}/equipment/{id}", "ADMIN_A", "查设备详情", token=tok_a)
    eq_ver = int(eq_det["version"])
    _, eq_p1 = req("PATCH", f"/api/tenants/{tid_a}/departments/{dept_id}/equipment/{eq_id}",
                   "/api/tenants/{tenantId}/departments/{departmentId}/equipment/{id}", "ADMIN_A", "修改设备名称",
                   {"name": "甲设备-v2", "typeCode": "ct", "expectedVersion": eq_ver}, token=tok_a)
    eq_ver = int(eq_p1["version"])
    _, eq_p2 = req("PATCH", f"/api/tenants/{tid_a}/departments/{dept_id}/equipment/{eq_id}",
                   "/api/tenants/{tenantId}/departments/{departmentId}/equipment/{id}", "ADMIN_A", "恢复设备名称",
                   {"name": "甲设备", "typeCode": "ct", "expectedVersion": eq_ver}, token=tok_a)
    eq_ver = int(eq_p2["version"])
    req("GET", f"/api/tenants/{tid_a}/departments/{dept_id}/equipment/{eq_id}/capabilities",
        "/api/tenants/{tenantId}/departments/{departmentId}/equipment/{id}/capabilities", "ADMIN_A", "查设备能力", token=tok_a)

    # Room GETs/PATCH/compatible-equipment/supported-exam-items
    req("GET", f"/api/tenants/{tid_a}/departments/{dept_id}/rooms?limit=50&offset=0",
        "/api/tenants/{tenantId}/departments/{departmentId}/rooms", "ADMIN_A", "查检查室列表", token=tok_a)
    req("GET", f"/api/tenants/{tid_a}/departments/{dept_id}/rooms/by-code/int-rm1",
        "/api/tenants/{tenantId}/departments/{departmentId}/rooms/by-code/{code}", "ADMIN_A", "按编码查检查室", token=tok_a)
    _, rm_det = req("GET", f"/api/tenants/{tid_a}/departments/{dept_id}/rooms/{room_id}",
                    "/api/tenants/{tenantId}/departments/{departmentId}/rooms/{id}", "ADMIN_A", "查检查室详情", token=tok_a)
    rm_ver = int(rm_det["version"])
    _, rm_p1 = req("PATCH", f"/api/tenants/{tid_a}/departments/{dept_id}/rooms/{room_id}",
                   "/api/tenants/{tenantId}/departments/{departmentId}/rooms/{id}", "ADMIN_A", "编辑检查室名称",
                   {"name": "联调检查室1-v2", "expectedVersion": rm_ver}, token=tok_a)
    rm_ver = int(rm_p1["version"])
    _, rm_p2 = req("PATCH", f"/api/tenants/{tid_a}/departments/{dept_id}/rooms/{room_id}",
                   "/api/tenants/{tenantId}/departments/{departmentId}/rooms/{id}", "ADMIN_A", "恢复检查室名称",
                   {"name": "联调检查室1", "expectedVersion": rm_ver}, token=tok_a)
    req("GET", f"/api/tenants/{tid_a}/departments/{dept_id}/rooms/{room_id}/compatible-equipment",
        "/api/tenants/{tenantId}/departments/{departmentId}/rooms/{id}/compatible-equipment", "ADMIN_A", "查房间兼容设备", token=tok_a)
    req("GET", f"/api/tenants/{tid_a}/departments/{dept_id}/rooms/{room_id}/supported-exam-items",
        "/api/tenants/{tenantId}/departments/{departmentId}/rooms/{id}/supported-exam-items", "ADMIN_A", "查房间支持项目", token=tok_a)

    # Staff resource GET/PUT/qualifications
    _, sr_det = req("GET", f"/api/tenants/{tid_a}/departments/{dept_id}/staff/{staff_id}/resource",
                    "/api/tenants/{tenantId}/departments/{departmentId}/staff/{staffId}/resource", "ADMIN_A", "查人员资源", token=tok_a)
    sr_ver = int(sr_det["version"])
    _, sr_u1 = req("PUT", f"/api/tenants/{tid_a}/departments/{dept_id}/staff/{staff_id}/resource",
                   "/api/tenants/{tenantId}/departments/{departmentId}/staff/{staffId}/resource", "ADMIN_A", "更新人员资源类型为DOCTOR",
                   {"kind": "DOCTOR", "expectedVersion": sr_ver}, token=tok_a)
    sr_ver = int(sr_u1["version"])
    _, sr_u2 = req("PUT", f"/api/tenants/{tid_a}/departments/{dept_id}/staff/{staff_id}/resource",
                   "/api/tenants/{tenantId}/departments/{departmentId}/staff/{staffId}/resource", "ADMIN_A", "恢复人员资源类型为TECHNICIAN",
                   {"kind": "TECHNICIAN", "expectedVersion": sr_ver}, token=tok_a)
    req("GET", f"/api/tenants/{tid_a}/departments/{dept_id}/staff/{staff_id}/resource/qualifications",
        "/api/tenants/{tenantId}/departments/{departmentId}/staff/{staffId}/resource/qualifications", "ADMIN_A", "查技师资质", token=tok_a)

    # Consumable POST/GET (positive inventory initialQuantity=2)
    cons_id = str(uuid.uuid4())
    req("POST", f"/api/tenants/{tid_a}/consumables", "/api/tenants/{tenantId}/consumables",
        "ADMIN_A", "创建正库存耗材(initialQuantity=2)",
        {"id": cons_id, "departmentId": dept_id, "code": f"int2-dye-{tag}", "name": "联调造影剂", "quantityUnit": "ml", "initialQuantity": 2},
        token=tok_a, expected=(201,))
    req("GET", f"/api/tenants/{tid_a}/consumables/{cons_id}", "/api/tenants/{tenantId}/consumables/{id}",
        "ADMIN_A", "查耗材详情", token=tok_a)

    # Exam items GET/by-code/detail/PUT + subresources
    req("GET", f"/api/tenants/{tid_a}/exam-items?limit=50&offset=0",
        "/api/tenants/{tenantId}/exam-items", "ADMIN_A", "查检查项目列表", token=tok_a)
    req("GET", f"/api/tenants/{tid_a}/exam-items/by-code/int-ct-chest",
        "/api/tenants/{tenantId}/exam-items/by-code/{code}", "ADMIN_A", "按编码查检查项目", token=tok_a)
    _, ex_det = req("GET", f"/api/tenants/{tid_a}/exam-items/{exam_id}",
                    "/api/tenants/{tenantId}/exam-items/{id}", "ADMIN_A", "查检查项目详情", token=tok_a)
    # Create a dedicated DAG pair (A -> B) so we don't mutate D-INT-01's exam_item!
    _, ex_a = req("POST", f"/api/tenants/{tid_a}/exam-items", "/api/tenants/{tenantId}/exam-items",
                  "ADMIN_A", "创建DAG前置项A", {"code": f"int2-a-{tag}", "name": "联调前置检查A", "categoryCode": "imaging", "description": "dag A"},
                  token=tok_a, expected=(201,))
    _, ex_b = req("POST", f"/api/tenants/{tid_a}/exam-items", "/api/tenants/{tenantId}/exam-items",
                  "ADMIN_A", "创建DAG后置项B", {"code": f"int2-b-{tag}", "name": "联调后置检查B", "categoryCode": "imaging", "description": "dag B"},
                  token=tok_a, expected=(201,))
    ex_a_id, ex_a_v = ex_a["id"], int(ex_a["version"])
    ex_b_id, ex_b_v = ex_b["id"], int(ex_b["version"])
    _, ex_a_u = req("PUT", f"/api/tenants/{tid_a}/exam-items/{ex_a_id}",
                    "/api/tenants/{tenantId}/exam-items/{id}", "ADMIN_A", "更新检查项目A描述",
                    {"expectedVersion": ex_a_v, "name": "联调前置检查A", "categoryCode": "imaging", "description": "dag A updated"}, token=tok_a)
    ex_a_v = int(ex_a_u["version"])
    # Bind consumables (1 ml on A), read back
    _, ex_a_c = req("PUT", f"/api/tenants/{tid_a}/exam-items/{ex_a_id}/consumables",
                    "/api/tenants/{tenantId}/exam-items/{examId}/consumables", "ADMIN_A", "配置项目A耗材用量=1",
                    {"expectedVersion": ex_a_v, "needs": [{"consumableId": cons_id, "quantity": 1}]}, token=tok_a)
    ex_a_v = int(ex_a_c["version"])
    req("GET", f"/api/tenants/{tid_a}/exam-items/{ex_a_id}/consumables",
        "/api/tenants/{tenantId}/exam-items/{examId}/consumables", "ADMIN_A", "查项目A耗材用量", token=tok_a)
    # Dependencies: set B depends on A (minGap=300s), then attempt CYCLE A depends on B -> MUST reject!
    _, ex_b_d = req("PUT", f"/api/tenants/{tid_a}/exam-items/{ex_b_id}/dependencies",
                    "/api/tenants/{tenantId}/exam-items/{id}/dependencies", "ADMIN_A", "配置DAG依赖B依赖A间隔300s",
                    {"expectedVersion": ex_b_v, "prerequisites": [{"prerequisiteExamItemId": ex_a_id, "minGapSeconds": 300}]}, token=tok_a)
    ex_b_v = int(ex_b_d["version"])
    req("PUT", f"/api/tenants/{tid_a}/exam-items/{ex_a_id}/dependencies",
        "/api/tenants/{tenantId}/exam-items/{id}/dependencies", "ADMIN_A", "DAG循环依赖被拒400/409",
        {"expectedVersion": ex_a_v, "prerequisites": [{"prerequisiteExamItemId": ex_b_id, "minGapSeconds": 60}]},
        token=tok_a, expected=(400, 409), note="dag-cycle-rejected")
    req("GET", f"/api/tenants/{tid_a}/exam-items/{ex_b_id}/dependencies",
        "/api/tenants/{tenantId}/exam-items/{id}/dependencies", "ADMIN_A", "查项目B依赖", token=tok_a)

    # Read remaining exam-item subresources on exam_id
    req("GET", f"/api/tenants/{tid_a}/exam-items/{exam_id}/booking-policy",
        "/api/tenants/{tenantId}/exam-items/{examId}/booking-policy", "ADMIN_A", "查预约策略", token=tok_a)
    req("GET", f"/api/tenants/{tid_a}/exam-items/{exam_id}/occupation-offsets",
        "/api/tenants/{tenantId}/exam-items/{id}/occupation-offsets", "ADMIN_A", "查资源占用偏移", token=tok_a)
    req("GET", f"/api/tenants/{tid_a}/exam-items/{exam_id}/resource-policy",
        "/api/tenants/{tenantId}/exam-items/{id}/resource-policy", "ADMIN_A", "查资源组合策略", token=tok_a)
    req("GET", f"/api/tenants/{tid_a}/exam-items/{exam_id}/resource-requirements",
        "/api/tenants/{tenantId}/exam-items/{id}/resource-requirements", "ADMIN_A", "查资源需求", token=tok_a)
    req("GET", f"/api/tenants/{tid_a}/exam-items/{exam_id}/service-duration",
        "/api/tenants/{tenantId}/exam-items/{id}/service-duration", "ADMIN_A", "查服务时长", token=tok_a)
    _, rules_l = req("GET", f"/api/tenants/{tid_a}/exam-items/{exam_id}/rules",
                     "/api/tenants/{tenantId}/exam-items/{examId}/rules", "ADMIN_A", "查已发布规则列表", token=tok_a)
    r_items = rules_l if isinstance(rules_l, list) else (rules_l.get("items") or rules_l.get("rules") or [rules_l])
    first_rule = r_items[0]
    rule_ref = first_rule.get("ruleRef") or first_rule.get("id")
    rule_dig = first_rule.get("ruleDigest") or first_rule.get("digest")
    req("GET", f"/api/tenants/{tid_a}/exam-rules/{rule_ref}",
        "/api/tenants/{tenantId}/exam-rules/{ruleRef}", "ADMIN_A", "查单条冻结规则", token=tok_a)

    # Calendar/capacity/quotas GET + set calendar/quota on d_g2 for maintenance/safety test
    _, eq_cal_0 = req("GET", f"/api/tenants/{tid_a}/resources/EQUIPMENT/{eq_id}/calendar/{STATE01['dayD']}",
                      "/api/tenants/{tenantId}/resources/{kind}/{id}/calendar/{date}", "ADMIN_A", "查设备日历", token=tok_a)
    req("GET", f"/api/tenants/{tid_a}/resources/EQUIPMENT/{eq_id}/capacity",
        "/api/tenants/{tenantId}/resources/{kind}/{resourceId}/capacity", "ADMIN_A", "查设备容量", token=tok_a)
    req("GET", f"/api/tenants/{tid_a}/resources/EQUIPMENT/{eq_id}/daily-quotas/{STATE01['dayD']}",
        "/api/tenants/{tenantId}/resources/{kind}/{resourceId}/daily-quotas/{date}", "ADMIN_A", "查设备日配额", token=tok_a)

    # Configure d_g2 open window (09:00-12:00) on EQ/ROOM/STAFF for maintenance exclusion check
    for kind, rid in [("EQUIPMENT", eq_id), ("ROOM", room_id), ("STAFF", staff_res_id)]:
        _, c0 = req("GET", f"/api/tenants/{tid_a}/resources/{kind}/{rid}/calendar/{d_g2}",
                    "/api/tenants/{tenantId}/resources/{kind}/{id}/calendar/{date}", "ADMIN_A", f"查{kind}日历d_g2", token=tok_a)
        req("PUT", f"/api/tenants/{tid_a}/resources/{kind}/{rid}/calendar/{d_g2}",
            "/api/tenants/{tenantId}/resources/{kind}/{id}/calendar/{date}", "ADMIN_A", f"配{kind}日历d_g2",
            {"expectedVersion": int(c0["version"]), "zoneId": "Asia/Shanghai",
             "openWindows": [{"start": d_g2_start, "end": d_g2_end}], "breaks": []}, token=tok_a)
        _, q0 = req("GET", f"/api/tenants/{tid_a}/resources/{kind}/{rid}/daily-quotas/{d_g2}",
                    "/api/tenants/{tenantId}/resources/{kind}/{resourceId}/daily-quotas/{date}", "ADMIN_A", f"查{kind}配额d_g2版本", token=tok_a)
        qv = int(q0.get("version", 0)) if isinstance(q0, dict) else 0
        req("PUT", f"/api/tenants/{tid_a}/resources/{kind}/{rid}/daily-quotas/{d_g2}",
            "/api/tenants/{tenantId}/resources/{kind}/{resourceId}/daily-quotas/{date}", "ADMIN_A", f"配{kind}配额d_g2",
            {"expectedVersion": qv, "zoneId": "Asia/Shanghai", "generalCapacity": 10, "reservedCapacity": 0}, token=tok_a)

    # Maintenance window 09:00-10:00 MUST exclude slots before 10:00 in POST /plans!
    _, saf0 = req("GET", f"/api/tenants/{tid_a}/resources/EQUIPMENT/{eq_id}/safety",
                  "/api/tenants/{tenantId}/resources/{kind}/{id}/safety", "ADMIN_A", "查设备安全状态", token=tok_a)
    saf_v = int(saf0["version"])
    _, m1 = req("PUT", f"/api/tenants/{tid_a}/resources/EQUIPMENT/{eq_id}/maintenance",
                "/api/tenants/{tenantId}/resources/{kind}/{id}/maintenance", "ADMIN_A", "添加09:00-10:00维护窗",
                {"expectedVersion": saf_v, "windows": [{"id": str(uuid.uuid4()), "start": maint_start, "end": maint_end, "reason": "D-INT-02 maint"}]},
                token=tok_a)
    saf_v = int(m1["version"])
    _, pm = req("POST", f"/api/tenants/{tid_a}/exam-orders/{ord_q_id}/plans",
                "/api/tenants/{tenantId}/exam-orders/{orderId}/plans", "PATIENT_Q", "验证维护窗真实排斥09:00-10:00候选",
                {"expectedRevision": 1, "windowStart": d_g2_start, "windowEnd": d_g2_end, "topK": 3}, token=tok_q)
    assert pm.get("plans"), "Expected plans after maintenance window"
    for p in pm["plans"]:
        ss = datetime.fromisoformat(p["items"][0]["serviceStart"].replace("Z", "+00:00"))
        assert ss >= datetime.fromisoformat(maint_end.replace("Z", "+00:00")), f"Maintenance window violated: {ss}"
    old_plan_id, old_plan_dig = pm["plans"][0]["planId"], pm["plans"][0]["planDigest"]
    print(f"MAINT_EXCLUDED_OK: earliestStart={pm['plans'][0]['items'][0]['serviceStart']} >= {maint_end}")

    # Clear maintenance window, then test operating-status UNAVAILABLE blocks old Plan POST /holds -> restore AVAILABLE
    _, m_clr = req("PUT", f"/api/tenants/{tid_a}/resources/EQUIPMENT/{eq_id}/maintenance",
                   "/api/tenants/{tenantId}/resources/{kind}/{id}/maintenance", "ADMIN_A", "清除维护窗",
                   {"expectedVersion": saf_v, "windows": []}, token=tok_a)
    saf_v = int(m_clr["version"])
    _, os1 = req("PUT", f"/api/tenants/{tid_a}/resources/EQUIPMENT/{eq_id}/operating-status",
                 "/api/tenants/{tenantId}/resources/{kind}/{id}/operating-status", "ADMIN_A", "置设备UNAVAILABLE",
                 {"expectedVersion": saf_v, "status": "UNAVAILABLE"}, token=tok_a)
    saf_v = int(os1["version"])
    req("POST", f"/api/tenants/{tid_a}/holds", "/api/tenants/{tenantId}/holds", "PATIENT_Q", "设备停机阻断旧Plan预占409",
        {"planId": old_plan_id, "planDigest": old_plan_dig},
        token=tok_q, headers={"Idempotency-Key": str(uuid.uuid4())}, expected=(409,), note="unavailable-blocks-hold")
    # Restore AVAILABLE via RECOVERY_PENDING -> AVAILABLE (or direct if allowed)
    _, os2 = req("PUT", f"/api/tenants/{tid_a}/resources/EQUIPMENT/{eq_id}/operating-status",
                 "/api/tenants/{tenantId}/resources/{kind}/{id}/operating-status", "ADMIN_A", "设备置RECOVERY_PENDING",
                 {"expectedVersion": saf_v, "status": "RECOVERY_PENDING"}, token=tok_a)
    saf_v = int(os2["version"])
    req("PUT", f"/api/tenants/{tid_a}/resources/EQUIPMENT/{eq_id}/operating-status",
        "/api/tenants/{tenantId}/resources/{kind}/{id}/operating-status", "ADMIN_A", "恢复设备AVAILABLE",
        {"expectedVersion": saf_v, "status": "AVAILABLE"}, token=tok_a)

    # POST /resource-search (ADMIN 200 diagnostic, PATIENT 403)
    _, ord_q = req("GET", f"/api/tenants/{tid_a}/exam-orders/{ord_q_id}",
                   "/api/tenants/{tenantId}/exam-orders/{orderId}", "ADMIN_A", "读ord_q获取itemId与ruleRef", token=tok_a)
    q_item = ord_q["items"][0]
    rs_body = {
        "orderId": ord_q_id, "expectedRevision": int(ord_q["revision"]),
        "items": [{"itemId": q_item["id"], "ruleRef": q_item["rule"]["id"], "ruleDigest": q_item["rule"]["digest"]}],
        "windowStart": d_g2_start, "windowEnd": d_g2_end,
    }
    _, rs = req("POST", f"/api/tenants/{tid_a}/resource-search", "/api/tenants/{tenantId}/resource-search",
                "ADMIN_A", "ADMIN诊断检索(非承诺)", rs_body, token=tok_a, expected=(200,))
    req("POST", f"/api/tenants/{tid_a}/resource-search", "/api/tenants/{tenantId}/resource-search",
        "PATIENT_Q", "患者调用诊断检索被拒403", rs_body, token=tok_q, expected=(403,))
    print("RESOURCE_SEARCH_OK: keys=", sorted(rs.keys()) if isinstance(rs, dict) else type(rs))

    # Rule-refresh on a fresh unbooked order -> revision increments, old revision POST /plans returns 409!
    _, ex_cur = req("GET", f"/api/tenants/{tid_a}/exam-items/{exam_id}",
                    "/api/tenants/{tenantId}/exam-items/{id}", "ADMIN_A", "读exam_id当前版本准备发新版规则", token=tok_a)
    ord_ref_id = str(uuid.uuid4())
    item_ref_id = str(uuid.uuid4())
    req("POST", f"/api/tenants/{tid_a}/exam-orders", "/api/tenants/{tenantId}/exam-orders",
        "ADMIN_A", "建rule-refresh测试单",
        {"id": ord_ref_id, "patientId": pat_q_id, "items": [{"id": item_ref_id, "examItemId": exam_id, "prerequisiteItemIds": []}]},
        token=tok_a, expected=(201,))
    # Bump exam item metadata so a genuinely new rule revision can be published
    _, ex_bump = req("PUT", f"/api/tenants/{tid_a}/exam-items/{exam_id}",
                     "/api/tenants/{tenantId}/exam-items/{id}", "ADMIN_A", "微调描述以发布新规则版",
                     {"expectedVersion": int(ex_cur["version"]), "name": ex_cur["name"],
                      "categoryCode": ex_cur["categoryCode"], "description": f"无耗材联调项目 rev-{tag}"}, token=tok_a)
    req("POST", f"/api/tenants/{tid_a}/exam-items/{exam_id}/rules",
        "/api/tenants/{tenantId}/exam-items/{examId}/rules", "ADMIN_A", "发布规则新版准备刷新",
        {"expectedVersion": int(ex_bump["version"]), "changeReason": "D-INT-02 refresh test"}, token=tok_a, expected=(201,))
    _, rr = req("POST", f"/api/tenants/{tid_a}/exam-orders/{ord_ref_id}/rule-refresh",
                "/api/tenants/{tenantId}/exam-orders/{orderId}/rule-refresh", "ADMIN_A", "刷新任务单规则版本",
                {"expectedRevision": 1, "items": [{"id": item_ref_id, "examItemId": exam_id, "prerequisiteItemIds": []}]},
                token=tok_a, expected=(200,))
    assert int(rr["revision"]) == 2
    req("POST", f"/api/tenants/{tid_a}/exam-orders/{ord_ref_id}/plans",
        "/api/tenants/{tenantId}/exam-orders/{orderId}/plans", "PATIENT_Q", "旧修订号1调plans被拒409",
        {"expectedRevision": 1, "windowStart": d_g2_start, "windowEnd": d_g2_end, "topK": 3},
        token=tok_q, expected=(409,), note="stale-order-revision")
    print("RULE_REFRESH_OK: newRev=", rr["revision"])

    # Save ledger & shared ids for Groups 3-5
    (OUT_DIR / "04-http-ledger-g1-g2.json").write_text(json.dumps(LEDGER, ensure_ascii=False, indent=2), encoding="utf-8")
    g12_state = {
        "consumableId": cons_id,
        "dagExamAId": ex_a_id,
        "dagExamBId": ex_b_id,
        "dagExamAVersion": ex_a_v,
        "dagExamBVersion": ex_b_v,
        "secondStaffId": st2["id"],
        "dG2": d_g2,
        "refreshOrderId": ord_ref_id,
    }
    (OUT_DIR / "g12-state.json").write_text(json.dumps(g12_state, ensure_ascii=False, indent=2), encoding="utf-8")
    bad = [k for k, v in LEDGER.items() if not v["ok"]]
    assert not bad, f"Some operations failed: {bad}"
    print(f"G1_G2_PASS: uniqueOpsRecorded={len(LEDGER)}")


if __name__ == "__main__":
    main()
