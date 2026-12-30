from __future__ import annotations

import json
import math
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
STATE02 = json.loads((REPO / "backend/.verify-logs/d-int-02/int02-state.json").read_text(encoding="utf-8"))
OUT_DIR = Path(__file__).resolve().parent
SHANGHAI = timezone(timedelta(hours=8))


def req(method: str, path: str, body: Any = None, token: Optional[str] = None,
        headers: Optional[dict[str, str]] = None, expected: tuple[int, ...] = (200,)) -> tuple[int, Any, dict[str, str]]:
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
    status, raw, rh = 0, "", {}
    try:
        with urllib.request.urlopen(r, timeout=30) as resp:
            status = resp.status
            rh = {k.lower(): v for k, v in resp.headers.items()}
            raw = resp.read().decode("utf-8", errors="replace")
    except urllib.error.HTTPError as e:
        status = e.code
        rh = {k.lower(): v for k, v in e.headers.items()}
        raw = e.read().decode("utf-8", errors="replace")
    parsed = None
    if raw:
        try:
            parsed = json.loads(raw)
        except Exception:
            parsed = raw
    if status not in expected:
        raise AssertionError(f"{method} {path} expected {expected} got {status}: {str(parsed)[:600]}")
    return status, parsed, rh


def login(tenant_key: str, username: str, password: str) -> str:
    _, res, _ = req("POST", "/api/auth/login", {"tenantKey": tenant_key, "username": username, "password": password})
    return res["token"]


def make_staff_account(tid: str, tok_a: str, dept_id: str, code: str, name: str, roles: list[str]) -> dict[str, str]:
    _, st, _ = req("POST", f"/api/tenants/{tid}/departments/{dept_id}/staff",
                   {"code": code, "name": name}, token=tok_a, expected=(201,))
    _, sr, _ = req("POST", f"/api/tenants/{tid}/departments/{dept_id}/staff/{st['id']}/resource",
                   {"kind": "TECHNICIAN"}, token=tok_a, expected=(201,))
    uname = f"u_{code}"
    pw = "Syn4-" + uuid.uuid4().hex[:14]
    _, acc, _ = req("POST", f"/api/tenants/{tid}/staff/{st['id']}/account",
                    {"username": uname, "password": pw}, token=tok_a, expected=(201,))
    pid = acc["principalId"]
    _, ac_det, _ = req("GET", f"/api/tenants/{tid}/accounts/{pid}", token=tok_a)
    req("PUT", f"/api/tenants/{tid}/accounts/{pid}/roles",
        {"roles": roles, "expectedVersion": int(ac_det["version"])}, token=tok_a)
    tok = login(CREDS["tenantAKey"], uname, pw)
    return {
        "staffId": st["id"], "staffResId": sr["id"], "staffResVersion": int(sr["version"]),
        "principalId": pid, "username": uname, "password": pw, "token": tok, "roles": roles,
    }


def make_unit_live(tid: str, tok_a: str, dept_id: str, st: dict[str, Any], suffix: str, tag: str,
                   today_str: str, open_s_utc: str, open_e_utc: str, quota_cap: int = 20) -> dict[str, Any]:
    cap = f"c4{suffix}{tag}"[:16].lower()
    _, eq, _ = req("POST", f"/api/tenants/{tid}/departments/{dept_id}/equipment",
                   {"code": f"i4e-{suffix}-{tag}", "name": f"设备{suffix}", "typeCode": cap}, token=tok_a, expected=(201,))
    _, eqc, _ = req("PUT", f"/api/tenants/{tid}/departments/{dept_id}/equipment/{eq['id']}/capabilities",
                    {"expectedVersion": int(eq["version"]), "codes": [cap]}, token=tok_a)
    _, rm, _ = req("POST", f"/api/tenants/{tid}/departments/{dept_id}/rooms",
                   {"code": f"i4r-{suffix}-{tag}", "name": f"房间{suffix}"}, token=tok_a, expected=(201,))
    _, rme, _ = req("PUT", f"/api/tenants/{tid}/departments/{dept_id}/rooms/{rm['id']}/compatible-equipment",
                    {"expectedVersion": int(rm["version"]), "equipmentIds": [eq["id"]]}, token=tok_a)
    # Query current staff resource version
    _, sr_now, _ = req("GET", f"/api/tenants/{tid}/departments/{dept_id}/staff/{st['staffId']}/resource", token=tok_a)
    ev, rv, sv = int(eqc["version"]), int(rme["version"]), int(sr_now["version"])
    for k, rid, ver in [("EQUIPMENT", eq["id"], ev), ("ROOM", rm["id"], rv), ("STAFF", st["staffResId"], sv)]:
        _, cv, _ = req("PUT", f"/api/tenants/{tid}/resources/{k}/{rid}/capacity",
                       {"expectedVersion": ver, "unitCount": 1}, token=tok_a)
        _, cal, _ = req("PUT", f"/api/tenants/{tid}/resources/{k}/{rid}/calendar/{today_str}",
                        {"expectedVersion": int(cv["version"]), "zoneId": "Asia/Shanghai",
                         "openWindows": [{"start": open_s_utc, "end": open_e_utc}], "breaks": []}, token=tok_a)
        req("PUT", f"/api/tenants/{tid}/resources/{k}/{rid}/daily-quotas/{today_str}",
            {"expectedVersion": 0, "zoneId": "Asia/Shanghai", "generalCapacity": quota_cap, "reservedCapacity": 0}, token=tok_a)
        if k == "EQUIPMENT": ev = int(cal["version"])
        elif k == "ROOM": rv = int(cal["version"])
        else: sv = int(cal["version"])
    return {
        "cap": cap, "staffId": st["staffId"], "staffResId": st["staffResId"], "staffResVersion": sv,
        "equipmentId": eq["id"], "equipmentVersion": ev, "roomId": rm["id"], "roomVersion": rv,
    }


def make_consumable(tid: str, tok_a: str, dept_id: str, suffix: str, tag: str, initial_qty: int, today_str: str) -> str:
    cid = str(uuid.uuid4())
    req("POST", f"/api/tenants/{tid}/consumables",
        {"id": cid, "departmentId": dept_id, "code": f"i4c-{suffix}-{tag}", "name": f"耗材{suffix}",
         "quantityUnit": "unit", "initialQuantity": initial_qty}, token=tok_a, expected=(201,))
    req("PUT", f"/api/tenants/{tid}/resources/CONSUMABLE/{cid}/daily-quotas/{today_str}",
        {"expectedVersion": 0, "zoneId": "Asia/Shanghai", "generalCapacity": 20, "reservedCapacity": 0}, token=tok_a)
    return cid


def make_exam(tid: str, tok_a: str, dept_id: str, suffix: str, tag: str, unit: dict[str, Any],
              cons_id: Optional[str], cons_qty: int, today_local, duration_sec: int = 60,
              buffer_sec: int = 0, prereqs: Optional[list[dict[str, Any]]] = None) -> str:
    _, ex, _ = req("POST", f"/api/tenants/{tid}/exam-items",
                   {"code": f"i4x-{suffix}-{tag}", "name": f"检查{suffix}", "categoryCode": "imaging", "description": f"INT-04 {suffix}"},
                   token=tok_a, expected=(201,))
    eid, ev = ex["id"], int(ex["version"])
    unit.setdefault("supportedExams", []).append(eid)
    unit.setdefault("qualifiedEquipments", [unit["equipmentId"]])
    _, rm_sup, _ = req("PUT", f"/api/tenants/{tid}/departments/{dept_id}/rooms/{unit['roomId']}/supported-exam-items",
                       {"expectedVersion": unit["roomVersion"], "examItemIds": list(unit["supportedExams"])}, token=tok_a)
    unit["roomVersion"] = int(rm_sup["version"])
    _, sr_q, _ = req("PUT", f"/api/tenants/{tid}/departments/{dept_id}/staff/{unit['staffId']}/resource/qualifications",
                     {"expectedVersion": unit["staffResVersion"],
                      "examItemIds": list(unit["supportedExams"]),
                      "equipmentIds": list(unit["qualifiedEquipments"])}, token=tok_a)
    unit["staffResVersion"] = int(sr_q["version"])
    _, r, _ = req("PUT", f"/api/tenants/{tid}/exam-items/{eid}/service-duration",
                  {"expectedVersion": ev, "serviceDurationSeconds": duration_sec}, token=tok_a)
    ev = int(r["version"])
    offsets = []
    for rk in ("EQUIPMENT", "ROOM", "STAFF", "PATIENT"):
        item: dict[str, Any] = {"resourceKind": rk, "beforeSeconds": 0, "afterSeconds": 0}
        if buffer_sec > 0 and rk != "PATIENT":
            item["bufferSeconds"] = buffer_sec
        elif buffer_sec > 0:
            item["bufferSeconds"] = buffer_sec
        offsets.append(item)
    _, r, _ = req("PUT", f"/api/tenants/{tid}/exam-items/{eid}/occupation-offsets",
                  {"expectedVersion": ev, "offsets": offsets}, token=tok_a)
    ev = int(r["version"])
    _, r, _ = req("PUT", f"/api/tenants/{tid}/exam-items/{eid}/resource-requirements",
                  {"expectedVersion": ev, "roomQuantity": 1,
                   "equipment": [{"capabilityCode": unit["cap"], "quantity": 1}],
                   "staff": [{"kind": "TECHNICIAN", "quantity": 1}]}, token=tok_a)
    ev = int(r["version"])
    if cons_id:
        _, r, _ = req("PUT", f"/api/tenants/{tid}/exam-items/{eid}/consumables",
                      {"expectedVersion": ev, "needs": [{"consumableId": cons_id, "quantity": cons_qty}]}, token=tok_a)
        ev = int(r["version"])
    if prereqs:
        _, r, _ = req("PUT", f"/api/tenants/{tid}/exam-items/{eid}/dependencies",
                      {"expectedVersion": ev, "prerequisites": prereqs}, token=tok_a)
        ev = int(r["version"])
    _, r, _ = req("PUT", f"/api/tenants/{tid}/exam-items/{eid}/resource-policy",
                  {"expectedVersion": ev, "combinations": [{
                      "id": str(uuid.uuid4()), "equipmentIds": [unit["equipmentId"]],
                      "staffResourceIds": [unit["staffResId"]], "roomIds": [unit["roomId"]],
                  }], "substitutions": []}, token=tok_a)
    ev = int(r["version"])
    _, r, _ = req("PUT", f"/api/tenants/{tid}/exam-items/{eid}/booking-policy",
                  {"expectedVersion": ev, "rules": {
                      "zoneId": "Asia/Shanghai",
                      "firstDate": (today_local - timedelta(days=1)).isoformat(),
                      "lastDate": (today_local + timedelta(days=30)).isoformat(),
                      "minLeadSeconds": 0, "maxLeadSeconds": 86400 * 30,
                      "cancellationAllowed": True, "cancellationNoticeSeconds": 0,
                      "rescheduleAllowed": True, "rescheduleNoticeSeconds": 0,
                      "waitlistAllowed": True, "existingBookingWaitlistAllowed": True,
                      "invitationTtlSeconds": 30, "waitlistNoticeSeconds": 0,
                      "waitlistOrder": "REGISTRATION_ORDER",
                  }}, token=tok_a)
    ev = int(r["version"])
    req("POST", f"/api/tenants/{tid}/exam-items/{eid}/rules",
        {"expectedVersion": ev, "changeReason": "D-INT-04 G1 publish"}, token=tok_a, expected=(201,))
    return eid


def utc_iso(dt: datetime) -> str:
    return dt.astimezone(timezone.utc).strftime("%Y-%m-%dT%H:%M:%SZ")


def book_items(tid: str, tok_a: str, tok_pat: str, pat_id: str, items_spec: list[dict[str, Any]],
               win_s: datetime, win_e: datetime) -> dict[str, Any]:
    oid = str(uuid.uuid4())
    req("POST", f"/api/tenants/{tid}/exam-orders",
        {"id": oid, "patientId": pat_id, "items": items_spec}, token=tok_a, expected=(201,))
    _, pr, _ = req("POST", f"/api/tenants/{tid}/exam-orders/{oid}/plans",
                   {"expectedRevision": 1, "windowStart": utc_iso(win_s), "windowEnd": utc_iso(win_e), "topK": 1},
                   token=tok_pat)
    assert pr["status"] == "FEASIBLE" and pr["plans"], f"no plan: {pr}"
    p0 = pr["plans"][0]
    _, hr, _ = req("POST", f"/api/tenants/{tid}/holds",
                   {"planId": p0["planId"], "planDigest": p0["planDigest"]},
                   token=tok_pat, headers={"Idempotency-Key": str(uuid.uuid4())}, expected=(201,))
    _, cr, _ = req("POST", f"/api/tenants/{tid}/holds/{hr['holdId']}/confirm",
                   {"expectedHoldVersion": int(hr.get("holdVersion", hr.get("version", 1))), "planDigest": p0["planDigest"]},
                   token=tok_pat, headers={"Idempotency-Key": str(uuid.uuid4())}, expected=(201,))
    _, appt, _ = req("GET", f"/api/tenants/{tid}/appointments/{cr['appointmentId']}", token=tok_pat)
    return {"orderId": oid, "appointmentId": cr["appointmentId"], "appointment": appt}


def wait_until(target: datetime) -> None:
    rem = (target - datetime.now(timezone.utc)).total_seconds()
    if rem > 0:
        time.sleep(rem)


def make_patient(tid: str, tok_a: str, code: str, name: str) -> dict[str, str]:
    _, pat, _ = req("POST", f"/api/tenants/{tid}/patients", {"code": code, "name": name}, token=tok_a, expected=(201,))
    uname = f"u_{code}"
    pw = "Syn4P-" + uuid.uuid4().hex[:14]
    req("POST", f"/api/tenants/{tid}/patients/{pat['id']}/account", {"username": uname, "password": pw}, token=tok_a, expected=(201,))
    tok = login(CREDS["tenantAKey"], uname, pw)
    return {"id": pat["id"], "token": tok, "code": code}


def main() -> None:
    tid = STATE02["tenantAId"]
    dept_id = STATE02["departmentId"]
    tag = uuid.uuid4().hex[:6]

    tok_a = login(CREDS["tenantAKey"], CREDS["adminAUser"], CREDS["adminAPass"])
    pat_p_obj = make_patient(tid, tok_a, f"i4p1-{tag}", f"现场患者P-{tag}")
    pat_q_obj = make_patient(tid, tok_a, f"i4q1-{tag}", f"现场患者Q-{tag}")
    pat_p_id, tok_p = pat_p_obj["id"], pat_p_obj["token"]
    pat_q_id, tok_q = pat_q_obj["id"], pat_q_obj["token"]

    # Provision synthetic staff accounts for ALL of D-INT-04 (assigned, unassigned, op1, op2)
    st_assigned = make_staff_account(tid, tok_a, dept_id, f"i4sa-{tag}", "分派技师", ["EXAM_STAFF"])
    st_unassigned = make_staff_account(tid, tok_a, dept_id, f"i4su-{tag}", "未分派技师", ["EXAM_STAFF"])
    op1 = make_staff_account(tid, tok_a, dept_id, f"i4op1-{tag}", "运营审批1", ["OPERATOR"])
    op2 = make_staff_account(tid, tok_a, dept_id, f"i4op2-{tag}", "运营审批2", ["OPERATOR"])
    actors_file = REPO / "deploy/.secrets/int04_actors.json"
    actors_public = {
        "tag": tag,
        "assignedStaffId": st_assigned["staffId"], "assignedStaffResId": st_assigned["staffResId"], "assignedPrincipalId": st_assigned["principalId"],
        "unassignedStaffId": st_unassigned["staffId"], "unassignedPrincipalId": st_unassigned["principalId"],
        "op1StaffId": op1["staffId"], "op1PrincipalId": op1["principalId"],
        "op2StaffId": op2["staffId"], "op2PrincipalId": op2["principalId"],
    }
    actors_secret = {
        "tag": tag,
        "assigned": {k: st_assigned[k] for k in ("staffId", "staffResId", "principalId", "username", "password")},
        "unassigned": {k: st_unassigned[k] for k in ("staffId", "staffResId", "principalId", "username", "password")},
        "op1": {k: op1[k] for k in ("staffId", "staffResId", "principalId", "username", "password")},
        "op2": {k: op2[k] for k in ("staffId", "staffResId", "principalId", "username", "password")},
    }
    actors_file.write_text(json.dumps(actors_secret, indent=2), encoding="utf-8")
    print(f"=== D-INT-04 GROUP 1 START tag={tag} ACTORS_PROVISIONED=OK ===")

    now_utc = datetime.now(timezone.utc)
    today_local = now_utc.astimezone(SHANGHAI).date()
    today_str = today_local.isoformat()
    # Live window aligned to whole minute: start at ceil(now) so tasks can be checked-in and started promptly
    base_min = (now_utc + timedelta(seconds=15)).replace(second=0, microsecond=0)
    if base_min < now_utc + timedelta(seconds=5):
        base_min = base_min + timedelta(minutes=1)
    open_s = now_utc - timedelta(minutes=5)
    open_e = base_min + timedelta(minutes=40)

    # Dedicated unit + consumable (5) + 2-item DAG (Task A 60s, buffer=15s -> Task B 60s)
    u1 = make_unit_live(tid, tok_a, dept_id, st_assigned, "g1", tag, today_str, utc_iso(open_s), utc_iso(open_e), quota_cap=20)
    c1 = make_consumable(tid, tok_a, dept_id, "g1", tag, initial_qty=5, today_str=today_str)
    ex_a = make_exam(tid, tok_a, dept_id, "a", tag, u1, c1, 1, today_local, duration_sec=60, buffer_sec=15)
    ex_b = make_exam(tid, tok_a, dept_id, "b", tag, u1, None, 0, today_local, duration_sec=60, buffer_sec=0,
                     prereqs=[{"prerequisiteExamItemId": ex_a, "minGapSeconds": 120}])

    it_a, it_b = str(uuid.uuid4()), str(uuid.uuid4())
    dag_b = book_items(tid, tok_a, tok_p, pat_p_id, [
        {"id": it_a, "examItemId": ex_a, "prerequisiteItemIds": []},
        {"id": it_b, "examItemId": ex_b, "prerequisiteItemIds": [it_a]},
    ], base_min, base_min + timedelta(minutes=10))
    dag_appt_id = dag_b["appointmentId"]
    tasks_by_item = {t["itemId"]: t for t in dag_b["appointment"]["tasks"]}
    ta, tb = tasks_by_item[it_a], tasks_by_item[it_b]
    ta_id, tb_id = ta["taskId"], tb["taskId"]
    ta_v, tb_v = int(ta["version"]), int(tb["version"])
    ta_start = datetime.fromisoformat(ta["serviceStart"].replace("Z", "+00:00"))
    ta_end = datetime.fromisoformat(ta["serviceEnd"].replace("Z", "+00:00"))
    print(f"G1_DAG_BOOKED appt={dag_appt_id} ta={ta_id}({ta['serviceStart']}..{ta['serviceEnd']}) tb={tb_id}({tb['serviceStart']}..{tb['serviceEnd']})")

    # Also book Q right after Task A's planned+buffer window (inside Task B's 120s gap!) on SAME equipment for INV-07 & F08-08/09!
    q_win_s = ta_end + timedelta(seconds=15)
    q_b = book_items(tid, tok_a, tok_q, pat_q_id,
                     [{"id": str(uuid.uuid4()), "examItemId": ex_a, "prerequisiteItemIds": []}],
                     q_win_s, q_win_s + timedelta(seconds=90))
    tq = q_b["appointment"]["tasks"][0]
    tq_id, tq_v = tq["taskId"], int(tq["version"])
    tq_start = datetime.fromisoformat(tq["serviceStart"].replace("Z", "+00:00"))
    print(f"G1_Q_DOWNSTREAM_BOOKED appt={q_b['appointmentId']} tq={tq_id}({tq['serviceStart']}..{tq['serviceEnd']})")

    # 1. GET /exam-tasks auth check (PATIENT 403; assigned staff 200 after check-in since ALL_ACTIVE covers WAITING/IN_SERVICE)
    req("GET", f"/api/tenants/{tid}/exam-tasks?day={today_str}&status=ALL_ACTIVE", token=tok_p, expected=(403,))
    req("GET", f"/api/tenants/{tid}/exam-tasks?day={today_str}&status=ALL_ACTIVE&limit=20", token=st_assigned["token"])
    print("G1_GET_EXAM_TASKS_AUTH_PRE=OK")

    # 2. Safety negatives BEFORE check-in
    req("POST", f"/api/tenants/{tid}/exam-tasks/{ta_id}/start",
        {"expectedTaskVersion": ta_v}, token=st_assigned["token"],
        headers={"Idempotency-Key": str(uuid.uuid4())}, expected=(409,))
    req("POST", f"/api/tenants/{tid}/exam-tasks/{ta_id}/check-in",
        {"expectedTaskVersion": ta_v}, token=tok_q,
        headers={"Idempotency-Key": str(uuid.uuid4())}, expected=(403, 404))
    print("G1_PRE_CHECKIN_NEGATIVES=OK")

    # 3. Task A check-in (idempotent replay!) + Task B check-in
    ci_a_key = str(uuid.uuid4())
    _, ci_a, _ = req("POST", f"/api/tenants/{tid}/exam-tasks/{ta_id}/check-in",
                     {"expectedTaskVersion": ta_v}, token=tok_p, headers={"Idempotency-Key": ci_a_key})
    assert ci_a["taskStatus"] == "WAITING" and ci_a["replayed"] is False
    _, ci_a_rep, _ = req("POST", f"/api/tenants/{tid}/exam-tasks/{ta_id}/check-in",
                         {"expectedTaskVersion": ta_v}, token=tok_p, headers={"Idempotency-Key": ci_a_key})
    assert ci_a_rep["replayed"] is True
    ta_v = int(ci_a["taskVersion"])

    _, ci_b, _ = req("POST", f"/api/tenants/{tid}/exam-tasks/{tb_id}/check-in",
                     {"expectedTaskVersion": tb_v}, token=tok_p, headers={"Idempotency-Key": str(uuid.uuid4())})
    tb_v = int(ci_b["taskVersion"])
    _, ci_q, _ = req("POST", f"/api/tenants/{tid}/exam-tasks/{tq_id}/check-in",
                     {"expectedTaskVersion": tq_v}, token=tok_q, headers={"Idempotency-Key": str(uuid.uuid4())})
    tq_v = int(ci_q["taskVersion"])
    # Now Task A/B/Q are WAITING -> GET /exam-tasks MUST include Task A!
    _, et_pg, _ = req("GET", f"/api/tenants/{tid}/exam-tasks?day={today_str}&status=ALL_ACTIVE&limit=50", token=st_assigned["token"])
    assert any(x["taskId"] == ta_id for x in et_pg["items"]), f"Task A missing in /exam-tasks after check-in: {et_pg}"
    print(f"G1_CHECKED_IN ta_v={ta_v} tb_v={tb_v} tq_v={tq_v} GET_EXAM_TASKS_HAS_TA=OK")

    # 4. Unauthorized start/complete + prereq B before A -> rejected
    req("POST", f"/api/tenants/{tid}/exam-tasks/{ta_id}/start",
        {"expectedTaskVersion": ta_v}, token=tok_p, headers={"Idempotency-Key": str(uuid.uuid4())}, expected=(403,))
    req("POST", f"/api/tenants/{tid}/exam-tasks/{ta_id}/start",
        {"expectedTaskVersion": ta_v}, token=st_unassigned["token"], headers={"Idempotency-Key": str(uuid.uuid4())}, expected=(403, 409))
    req("POST", f"/api/tenants/{tid}/exam-tasks/{tb_id}/start",
        {"expectedTaskVersion": tb_v}, token=st_assigned["token"], headers={"Idempotency-Key": str(uuid.uuid4())}, expected=(409,))
    print("G1_UNAUTH_AND_PREREQ_NEGATIVES=OK")

    # 5. Wait until ta_start + 1s, then start Task A
    wait_until(ta_start + timedelta(seconds=1))
    st_a_key = str(uuid.uuid4())
    _, st_a, _ = req("POST", f"/api/tenants/{tid}/exam-tasks/{ta_id}/start",
                     {"expectedTaskVersion": ta_v}, token=st_assigned["token"], headers={"Idempotency-Key": st_a_key})
    assert st_a["taskStatus"] == "IN_SERVICE"
    _, st_a_rep, _ = req("POST", f"/api/tenants/{tid}/exam-tasks/{ta_id}/start",
                         {"expectedTaskVersion": ta_v}, token=st_assigned["token"], headers={"Idempotency-Key": st_a_key})
    assert st_a_rep["replayed"] is True
    ta_v = int(st_a["taskVersion"])
    print(f"G1_TASK_A_STARTED ta_v={ta_v} at={utc_iso(datetime.now(timezone.utc))}")

    # Unassigned & PATIENT cannot complete IN_SERVICE Task A; normal cancel cannot cancel IN_SERVICE Task A!
    req("POST", f"/api/tenants/{tid}/exam-tasks/{ta_id}/complete",
        {"expectedTaskVersion": ta_v}, token=tok_p, headers={"Idempotency-Key": str(uuid.uuid4())}, expected=(403,))
    req("POST", f"/api/tenants/{tid}/exam-tasks/{ta_id}/complete",
        {"expectedTaskVersion": ta_v}, token=st_unassigned["token"], headers={"Idempotency-Key": str(uuid.uuid4())}, expected=(403, 409))
    req("POST", f"/api/tenants/{tid}/appointments/{dag_appt_id}/change-plans",
        {"action": "CANCEL", "expectedVersion": int(st_a["appointmentVersion"]), "reason": "cannot cancel in-service"},
        token=tok_p, expected=(409,))
    print("G1_IN_SERVICE_GUARDS=OK")

    # 6. Wait slightly past ta_end (+5s, STILL inside 15s buffer!) -> check INV-07 & no premature buffer breach!
    wait_until(ta_end + timedelta(seconds=5))
    # Inside buffer (before tq_start = ta_end + 15s): record timestamp for PG audit
    mid_buffer_at = utc_iso(datetime.now(timezone.utc))
    # Wait until past buffer (tq_start + 5s -> DelayImpactBackgroundScanner runs every 2s!)
    wait_until(tq_start + timedelta(seconds=6))
    # INV-07: while Task A is STILL IN_SERVICE, Q on same exclusive EQ MUST NOT start (409)!
    req("POST", f"/api/tenants/{tid}/exam-tasks/{tq_id}/start",
        {"expectedTaskVersion": tq_v}, token=st_assigned["token"],
        headers={"Idempotency-Key": str(uuid.uuid4())}, expected=(409,))
    print(f"G1_INV07_CONCURRENT_START_REJECTED_409=OK midBuffer={mid_buffer_at} pastBuffer={utc_iso(datetime.now(timezone.utc))}")

    # 7. Complete Task A + INV-08 check (completed fact immutable!)
    comp_a_key = str(uuid.uuid4())
    _, cp_a, _ = req("POST", f"/api/tenants/{tid}/exam-tasks/{ta_id}/complete",
                     {"expectedTaskVersion": ta_v}, token=st_assigned["token"], headers={"Idempotency-Key": comp_a_key})
    assert cp_a["taskStatus"] == "COMPLETED"
    _, cp_a_rep, _ = req("POST", f"/api/tenants/{tid}/exam-tasks/{ta_id}/complete",
                         {"expectedTaskVersion": ta_v}, token=st_assigned["token"], headers={"Idempotency-Key": comp_a_key})
    assert cp_a_rep["replayed"] is True
    ta_v = int(cp_a["taskVersion"])
    # Cannot reschedule completed Task A (INV-08)
    req("POST", f"/api/tenants/{tid}/appointments/{dag_appt_id}/change-plans",
        {"action": "RESCHEDULE", "expectedVersion": int(cp_a["appointmentVersion"]), "reason": "cannot move completed",
         "taskIds": [ta_id], "windowStart": utc_iso(base_min + timedelta(minutes=10)), "windowEnd": utc_iso(base_min + timedelta(minutes=15)), "topK": 1},
        token=tok_p, expected=(409,))
    print(f"G1_TASK_A_COMPLETED ta_v={ta_v} INV08_RESCHEDULE_REJECTED_409=OK")

    # 8. Complete Task B (note: Task B plannedStart is after Task A end + buffer, check-in already done)
    tb_start_dt = datetime.fromisoformat(tb["serviceStart"].replace("Z", "+00:00"))
    wait_until(tb_start_dt + timedelta(seconds=1))
    _, st_b, _ = req("POST", f"/api/tenants/{tid}/exam-tasks/{tb_id}/start",
                     {"expectedTaskVersion": tb_v}, token=st_assigned["token"], headers={"Idempotency-Key": str(uuid.uuid4())})
    assert st_b["taskStatus"] == "IN_SERVICE"
    _, cp_b, _ = req("POST", f"/api/tenants/{tid}/exam-tasks/{tb_id}/complete",
                     {"expectedTaskVersion": int(st_b["taskVersion"])}, token=st_assigned["token"], headers={"Idempotency-Key": str(uuid.uuid4())})
    assert cp_b["taskStatus"] == "COMPLETED" and cp_b["appointmentStatus"] == "COMPLETED", f"expected COMPLETED appt: {cp_b}"
    print(f"G1_DAG_COMPLETED appt={dag_appt_id} status={cp_b['appointmentStatus']}")

    out = {
        "tag": tag, "today": today_str, "actors": actors_public,
        "g1Unit": u1, "g1ConsumableId": c1,
        "g1DagAppointmentId": dag_appt_id, "g1TaskAId": ta_id, "g1TaskBId": tb_id,
        "g1QAppointmentId": q_b["appointmentId"], "g1TaskQId": tq_id,
        "g1MidBufferAt": mid_buffer_at, "g1TaEnd": ta["serviceEnd"], "g1TqStart": tq["serviceStart"],
    }
    (OUT_DIR / "g1-state.json").write_text(json.dumps(out, indent=2), encoding="utf-8")
    print("=== D-INT-04 GROUP 1 ALL PASS ===")


if __name__ == "__main__":
    main()
