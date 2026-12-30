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
        with urllib.request.urlopen(r, timeout=25) as resp:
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


def iso_utc(day_str: str, hhmm: str) -> str:
    return datetime.fromisoformat(f"{day_str}T{hhmm}:00+08:00").astimezone(timezone.utc).strftime("%Y-%m-%dT%H:%M:%SZ")


def make_unit(tid: str, tok_a: str, dept_id: str, suffix: str, tag: str, open_day: str,
              start_hhmm: str, end_hhmm: str, quota_cap: int = 10,
              closed_days: Optional[list[str]] = None) -> dict[str, Any]:
    cap = f"c3{suffix}{tag}"[:16].lower()
    _, st, _ = req("POST", f"/api/tenants/{tid}/departments/{dept_id}/staff",
                   {"code": f"i3s-{suffix}-{tag}", "name": f"技师{suffix}"}, token=tok_a, expected=(201,))
    _, sr, _ = req("POST", f"/api/tenants/{tid}/departments/{dept_id}/staff/{st['id']}/resource",
                   {"kind": "TECHNICIAN"}, token=tok_a, expected=(201,))
    _, eq, _ = req("POST", f"/api/tenants/{tid}/departments/{dept_id}/equipment",
                   {"code": f"i3e-{suffix}-{tag}", "name": f"设备{suffix}", "typeCode": cap}, token=tok_a, expected=(201,))
    _, eqc, _ = req("PUT", f"/api/tenants/{tid}/departments/{dept_id}/equipment/{eq['id']}/capabilities",
                    {"expectedVersion": int(eq["version"]), "codes": [cap]}, token=tok_a)
    _, rm, _ = req("POST", f"/api/tenants/{tid}/departments/{dept_id}/rooms",
                   {"code": f"i3r-{suffix}-{tag}", "name": f"房间{suffix}"}, token=tok_a, expected=(201,))
    _, rme, _ = req("PUT", f"/api/tenants/{tid}/departments/{dept_id}/rooms/{rm['id']}/compatible-equipment",
                    {"expectedVersion": int(rm["version"]), "equipmentIds": [eq["id"]]}, token=tok_a)
    ev, rv, sv = int(eqc["version"]), int(rme["version"]), int(sr["version"])
    os_utc = iso_utc(open_day, start_hhmm)
    oe_utc = iso_utc(open_day, end_hhmm)
    for k, rid, ver in [("EQUIPMENT", eq["id"], ev), ("ROOM", rm["id"], rv), ("STAFF", sr["id"], sv)]:
        _, cv, _ = req("PUT", f"/api/tenants/{tid}/resources/{k}/{rid}/capacity",
                       {"expectedVersion": ver, "unitCount": 1}, token=tok_a)
        _, cal, _ = req("PUT", f"/api/tenants/{tid}/resources/{k}/{rid}/calendar/{open_day}",
                        {"expectedVersion": int(cv["version"]), "zoneId": "Asia/Shanghai",
                         "openWindows": [{"start": os_utc, "end": oe_utc}], "breaks": []}, token=tok_a)
        req("PUT", f"/api/tenants/{tid}/resources/{k}/{rid}/daily-quotas/{open_day}",
            {"expectedVersion": 0, "zoneId": "Asia/Shanghai", "generalCapacity": quota_cap, "reservedCapacity": 0}, token=tok_a)
        cur_v = int(cal["version"])
        for cd in (closed_days or []):
            _, cal2, _ = req("PUT", f"/api/tenants/{tid}/resources/{k}/{rid}/calendar/{cd}",
                             {"expectedVersion": cur_v, "zoneId": "Asia/Shanghai", "openWindows": [], "breaks": []}, token=tok_a)
            req("PUT", f"/api/tenants/{tid}/resources/{k}/{rid}/daily-quotas/{cd}",
                {"expectedVersion": 0, "zoneId": "Asia/Shanghai", "generalCapacity": 0, "reservedCapacity": 0}, token=tok_a)
            cur_v = int(cal2["version"])
        if k == "EQUIPMENT":
            ev = cur_v
        elif k == "ROOM":
            rv = cur_v
        else:
            sv = cur_v
    return {
        "cap": cap, "staffId": st["id"], "staffResId": sr["id"], "staffResVersion": sv,
        "equipmentId": eq["id"], "equipmentVersion": ev, "roomId": rm["id"], "roomVersion": rv,
    }


def make_consumable(tid: str, tok_a: str, dept_id: str, suffix: str, tag: str,
                    initial_qty: int, open_day: str, quota_cap: int = 10,
                    closed_days: Optional[list[str]] = None) -> str:
    cid = str(uuid.uuid4())
    req("POST", f"/api/tenants/{tid}/consumables",
        {"id": cid, "departmentId": dept_id, "code": f"i3c-{suffix}-{tag}", "name": f"耗材{suffix}",
         "quantityUnit": "unit", "initialQuantity": initial_qty},
        token=tok_a, expected=(201,))
    req("PUT", f"/api/tenants/{tid}/resources/CONSUMABLE/{cid}/daily-quotas/{open_day}",
        {"expectedVersion": 0, "zoneId": "Asia/Shanghai", "generalCapacity": quota_cap, "reservedCapacity": 0}, token=tok_a)
    for cd in (closed_days or []):
        req("PUT", f"/api/tenants/{tid}/resources/CONSUMABLE/{cid}/daily-quotas/{cd}",
            {"expectedVersion": 0, "zoneId": "Asia/Shanghai", "generalCapacity": 0, "reservedCapacity": 0}, token=tok_a)
    return cid


def make_exam(tid: str, tok_a: str, dept_id: str, suffix: str, tag: str, unit: dict[str, Any],
              cons_id: Optional[str], cons_qty: int, today_local,
              duration_sec: int = 600, invitation_ttl: int = 30) -> dict[str, Any]:
    _, ex, _ = req("POST", f"/api/tenants/{tid}/exam-items",
                   {"code": f"i3x-{suffix}-{tag}", "name": f"检查{suffix}", "categoryCode": "imaging", "description": f"INT-03 {suffix}"},
                   token=tok_a, expected=(201,))
    eid, ev = ex["id"], int(ex["version"])
    req("PUT", f"/api/tenants/{tid}/departments/{dept_id}/rooms/{unit['roomId']}/supported-exam-items",
        {"expectedVersion": unit["roomVersion"], "examItemIds": [eid]}, token=tok_a)
    req("PUT", f"/api/tenants/{tid}/departments/{dept_id}/staff/{unit['staffId']}/resource/qualifications",
        {"expectedVersion": unit["staffResVersion"], "examItemIds": [eid], "equipmentIds": [unit["equipmentId"]]}, token=tok_a)
    _, r, _ = req("PUT", f"/api/tenants/{tid}/exam-items/{eid}/service-duration",
                  {"expectedVersion": ev, "serviceDurationSeconds": duration_sec}, token=tok_a)
    ev = int(r["version"])
    _, r, _ = req("PUT", f"/api/tenants/{tid}/exam-items/{eid}/occupation-offsets",
                  {"expectedVersion": ev, "offsets": [
                      {"resourceKind": "EQUIPMENT", "beforeSeconds": 0, "afterSeconds": 0},
                      {"resourceKind": "ROOM", "beforeSeconds": 0, "afterSeconds": 0},
                      {"resourceKind": "STAFF", "beforeSeconds": 0, "afterSeconds": 0},
                      {"resourceKind": "PATIENT", "beforeSeconds": 0, "afterSeconds": 0},
                  ]}, token=tok_a)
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
    _, r, _ = req("PUT", f"/api/tenants/{tid}/exam-items/{eid}/resource-policy",
                  {"expectedVersion": ev, "combinations": [{
                      "id": str(uuid.uuid4()),
                      "equipmentIds": [unit["equipmentId"]],
                      "staffResourceIds": [unit["staffResId"]],
                      "roomIds": [unit["roomId"]],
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
                      "invitationTtlSeconds": invitation_ttl, "waitlistNoticeSeconds": 0,
                      "waitlistOrder": "REGISTRATION_ORDER",
                  }}, token=tok_a)
    ev = int(r["version"])
    _, pub, _ = req("POST", f"/api/tenants/{tid}/exam-items/{eid}/rules",
                    {"expectedVersion": ev, "changeReason": "D-INT-03 publish"}, token=tok_a, expected=(201,))
    return {"id": eid, "version": ev, "ruleId": pub.get("id") or pub.get("ruleRef")}


def create_order_and_book(tid: str, tok_a: str, tok_pat: str, pat_id: str, exam_id: str,
                          win_start_utc: str, win_end_utc: str, top_k: int = 1) -> dict[str, Any]:
    oid = str(uuid.uuid4())
    item_id = str(uuid.uuid4())
    req("POST", f"/api/tenants/{tid}/exam-orders",
        {"id": oid, "patientId": pat_id,
         "items": [{"id": item_id, "examItemId": exam_id, "prerequisiteItemIds": []}]},
        token=tok_a, expected=(201,))
    orev = 1
    _, plans_res, _ = req("POST", f"/api/tenants/{tid}/exam-orders/{oid}/plans",
                          {"expectedRevision": orev, "windowStart": win_start_utc, "windowEnd": win_end_utc, "topK": top_k},
                          token=tok_pat)
    assert plans_res["status"] == "FEASIBLE" and plans_res["plans"], f"no plan: {plans_res}"
    p0 = plans_res["plans"][0]
    hkey = str(uuid.uuid4())
    _, hres, _ = req("POST", f"/api/tenants/{tid}/holds",
                     {"planId": p0["planId"], "planDigest": p0["planDigest"]},
                     token=tok_pat, headers={"Idempotency-Key": hkey}, expected=(201,))
    ckey = str(uuid.uuid4())
    _, cres, _ = req("POST", f"/api/tenants/{tid}/holds/{hres['holdId']}/confirm",
                     {"expectedHoldVersion": int(hres.get("holdVersion", hres.get("version", 1))), "planDigest": p0["planDigest"]},
                     token=tok_pat, headers={"Idempotency-Key": ckey}, expected=(201,))
    _, appt, _ = req("GET", f"/api/tenants/{tid}/appointments/{cres['appointmentId']}", token=tok_pat)
    return {
        "orderId": oid, "itemId": item_id, "orderRevision": orev, "planId": p0["planId"],
        "holdId": hres["holdId"], "appointmentId": cres["appointmentId"],
        "appointment": appt,
    }


def wait_for_notice(tid: str, tok_pat: str, kind: str, topic_id: Optional[str] = None,
                    timeout_sec: int = 30) -> dict[str, Any]:
    deadline = time.time() + timeout_sec
    while time.time() < deadline:
        _, page, _ = req("GET", f"/api/tenants/{tid}/notifications?limit=50", token=tok_pat)
        for item in page["items"]:
            if item["kind"] == kind and (topic_id is None or item["objectId"] == topic_id):
                return item
        time.sleep(1.0)
    raise AssertionError(f"timed out waiting for notice kind={kind} topic={topic_id}")


def wait_for_entry_offer(tid: str, tok_pat: str, entry_id: str, timeout_sec: int = 35) -> dict[str, Any]:
    deadline = time.time() + timeout_sec
    last = None
    while time.time() < deadline:
        _, detail, _ = req("GET", f"/api/tenants/{tid}/waitlist/entries/{entry_id}", token=tok_pat)
        last = detail
        if detail.get("activeOffer"):
            return detail
        offers = detail.get("offers") or detail.get("offerHistory") or []
        for o in offers:
            if o.get("state") == "PENDING":
                return detail
        time.sleep(1.0)
    raise AssertionError(f"timed out waiting for offer on entry {entry_id}, last={json.dumps(last, ensure_ascii=False)[:500]}")


def extract_active_offer(detail: dict[str, Any]) -> dict[str, Any]:
    if detail.get("activeOffer"):
        return detail["activeOffer"]
    for o in (detail.get("offers") or detail.get("offerHistory") or []):
        if o.get("state") == "PENDING":
            return o
    raise AssertionError(f"no active offer in detail: {detail}")


def main() -> None:
    tid = STATE02["tenantAId"]
    dept_id = STATE02["departmentId"]
    pat_p_id = STATE02["patientPId"]
    pat_q_id = STATE02["patientQId"]
    tag = uuid.uuid4().hex[:6]
    today_local = datetime.now(SHANGHAI).date()
    day_g1 = (today_local + timedelta(days=20)).isoformat()
    day_g2 = (today_local + timedelta(days=21)).isoformat()

    _, la, _ = req("POST", "/api/auth/login", {"tenantKey": CREDS["tenantAKey"], "username": CREDS["adminAUser"], "password": CREDS["adminAPass"]})
    tok_a = la["token"]
    _, lp, _ = req("POST", "/api/auth/login", {"tenantKey": CREDS["tenantAKey"], "username": CREDS["patientPUser"], "password": CREDS["patientPPass"]})
    tok_p = lp["token"]
    _, lq, _ = req("POST", "/api/auth/login", {"tenantKey": CREDS["tenantAKey"], "username": CREDS["patientQUser"], "password": CREDS["patientQPass"]})
    tok_q = lq["token"]

    print(f"=== D-INT-03 GROUPS 1 & 2 START tag={tag} day_g1={day_g1} day_g2={day_g2} ===")

    # ==================== GROUP 1: RESCHEDULE, FAILURE-PRESERVES-OLD, NOTICE CORRECTION ====================
    print("\n--- GROUP 1: RESCHEDULE ---")
    u1 = make_unit(tid, tok_a, dept_id, "g1", tag, day_g1, "09:00", "12:00", quota_cap=10)
    c1 = make_consumable(tid, tok_a, dept_id, "g1", tag, initial_qty=5, open_day=day_g1, quota_cap=10)
    x1 = make_exam(tid, tok_a, dept_id, "g1", tag, u1, c1, 1, today_local, duration_sec=600, invitation_ttl=30)

    # Book P at 09:00-09:10
    b1 = create_order_and_book(tid, tok_a, tok_p, pat_p_id, x1["id"], iso_utc(day_g1, "09:00"), iso_utc(day_g1, "09:10"))
    appt1_id = b1["appointmentId"]
    appt1_v = int(b1["appointment"]["version"])
    task1_id = b1["appointment"]["tasks"][0]["taskId"]
    old_start = b1["appointment"]["tasks"][0]["serviceStart"]
    print(f"G1_BOOKED appt={appt1_id} v={appt1_v} task={task1_id} start={old_start}")

    # Wait for initial AppointmentConfirmed notice
    n_conf = wait_for_notice(tid, tok_p, "APPOINTMENT_CONFIRMED", appt1_id, timeout_sec=25)
    print(f"G1_NOTICE_CONFIRMED id={n_conf['id']} current={n_conf['current']}")

    # Unauthorized Q tries change-plans / reschedule / cancel on P's appointment
    req("POST", f"/api/tenants/{tid}/appointments/{appt1_id}/change-plans",
        {"action": "RESCHEDULE", "expectedVersion": appt1_v, "reason": "unauth",
         "taskIds": [task1_id], "windowStart": iso_utc(day_g1, "09:05"), "windowEnd": iso_utc(day_g1, "09:30"), "topK": 1},
        token=tok_q, expected=(403, 404))
    req("POST", f"/api/tenants/{tid}/appointments/{appt1_id}/reschedule",
        {"planId": str(uuid.uuid4()), "planDigest": "0" * 64, "expectedVersion": appt1_v},
        token=tok_q, headers={"Idempotency-Key": str(uuid.uuid4())}, expected=(403, 404))
    req("POST", f"/api/tenants/{tid}/appointments/{appt1_id}/cancel",
        {"planId": str(uuid.uuid4()), "planDigest": "0" * 64, "expectedVersion": appt1_v},
        token=tok_q, headers={"Idempotency-Key": str(uuid.uuid4())}, expected=(403, 404))
    print("G1_UNAUTH_Q_REJECTED=OK")

    # Reschedule with self-overlap (09:00-09:10 -> 09:05-09:15)
    _, cp1, _ = req("POST", f"/api/tenants/{tid}/appointments/{appt1_id}/change-plans",
                    {"action": "RESCHEDULE", "expectedVersion": appt1_v, "reason": "self-overlap reschedule",
                     "taskIds": [task1_id], "windowStart": iso_utc(day_g1, "09:05"), "windowEnd": iso_utc(day_g1, "09:15"), "topK": 2},
                    token=tok_p)
    assert cp1["status"] == "FEASIBLE" and cp1["plans"], f"reschedule preview failed: {cp1}"
    rp1 = cp1["plans"][0]
    rp1_id = rp1["planId"]
    rp1_digest = rp1["planDigest"]
    print(f"G1_RESCHED_PREVIEW plan={rp1_id} status={cp1['status']} count={len(cp1['plans'])}")

    # Negative: tampered planDigest -> 409
    bad_digest = ("a" if rp1_digest[0] != "a" else "b") + rp1_digest[1:]
    req("POST", f"/api/tenants/{tid}/appointments/{appt1_id}/reschedule",
        {"planId": rp1_id, "planDigest": bad_digest, "expectedVersion": appt1_v},
        token=tok_p, headers={"Idempotency-Key": str(uuid.uuid4())}, expected=(409,))
    # Negative: stale expectedVersion -> 409
    req("POST", f"/api/tenants/{tid}/appointments/{appt1_id}/reschedule",
        {"planId": rp1_id, "planDigest": rp1_digest, "expectedVersion": appt1_v + 5},
        token=tok_p, headers={"Idempotency-Key": str(uuid.uuid4())}, expected=(409,))
    print("G1_TAMPER_AND_STALE_REJECTED=OK")

    # Commit reschedule (self-overlap)
    rs_key = str(uuid.uuid4())
    s_rs, rs_res, _ = req("POST", f"/api/tenants/{tid}/appointments/{appt1_id}/reschedule",
                          {"planId": rp1_id, "planDigest": rp1_digest, "expectedVersion": appt1_v},
                          token=tok_p, headers={"Idempotency-Key": rs_key}, expected=(200, 201))
    assert rs_res.get("replayed") is False, f"expected fresh reschedule: {rs_res}"
    # Same-key replay -> 200 replayed=true
    s_rp, rp_res, _ = req("POST", f"/api/tenants/{tid}/appointments/{appt1_id}/reschedule",
                          {"planId": rp1_id, "planDigest": rp1_digest, "expectedVersion": appt1_v},
                          token=tok_p, headers={"Idempotency-Key": rs_key}, expected=(200,))
    assert rp_res.get("replayed") is True, f"expected replayed=true: {rp_res}"
    # Same key, different payload -> 409 IDEMPOTENCY_KEY_REUSED
    _, err_reuse, _ = req("POST", f"/api/tenants/{tid}/appointments/{appt1_id}/reschedule",
                          {"planId": rp1_id, "planDigest": rp1_digest, "expectedVersion": appt1_v + 1},
                          token=tok_p, headers={"Idempotency-Key": rs_key}, expected=(409,))
    assert err_reuse.get("code") == "IDEMPOTENCY_KEY_REUSED", f"expected IDEMPOTENCY_KEY_REUSED got {err_reuse}"
    print(f"G1_RESCHEDULE_COMMIT status={s_rs} replay={s_rp} reuse_code={err_reuse.get('code')}")

    # Verify booking-operations recovery for RESCHEDULE
    _, op_rs, _ = req("GET", f"/api/tenants/{tid}/booking-operations/RESCHEDULE",
                      token=tok_p, headers={"Idempotency-Key": rs_key})
    assert op_rs["status"] == "COMMITTED", f"expected COMMITTED op: {op_rs}"

    # Verify appointment updated + notice correction chain
    _, appt1_after, _ = req("GET", f"/api/tenants/{tid}/appointments/{appt1_id}", token=tok_p)
    appt1_v2 = int(appt1_after["version"])
    new_start = appt1_after["tasks"][0]["serviceStart"]
    assert appt1_v2 > appt1_v and new_start != old_start, f"appointment did not advance: v {appt1_v}->{appt1_v2}, start {old_start}->{new_start}"
    n_resched = wait_for_notice(tid, tok_p, "APPOINTMENT_RESCHEDULED", appt1_id, timeout_sec=25)
    assert n_resched.get("correctionOf") == n_conf["id"] and n_resched["current"] is True, f"bad notice chain: new={n_resched}, old={n_conf}"
    _, np_check, _ = req("GET", f"/api/tenants/{tid}/notifications?limit=50", token=tok_p)
    old_n_now = [i for i in np_check["items"] if i["id"] == n_conf["id"]][0]
    assert old_n_now["current"] is False, f"old notice should have current=false: {old_n_now}"
    print(f"G1_NOTICE_CORRECTION_OK new={n_resched['id']} correctionOf={n_resched['correctionOf']} old_current={old_n_now['current']}")

    # Failure preserves old (INV-05): generate preview -> equipment UNAVAILABLE -> commit must fail 409 -> original intact
    _, cp_fail, _ = req("POST", f"/api/tenants/{tid}/appointments/{appt1_id}/change-plans",
                        {"action": "RESCHEDULE", "expectedVersion": appt1_v2, "reason": "fail-preserve-old",
                         "taskIds": [task1_id], "windowStart": iso_utc(day_g1, "10:00"), "windowEnd": iso_utc(day_g1, "10:15"), "topK": 1},
                        token=tok_p)
    assert cp_fail["status"] == "FEASIBLE" and cp_fail["plans"]
    rpf = cp_fail["plans"][0]
    # Take equipment UNAVAILABLE
    _, eq_now, _ = req("GET", f"/api/tenants/{tid}/resources/EQUIPMENT/{u1['equipmentId']}/safety", token=tok_a)
    eq_v_now = int(eq_now["version"])
    _, eq_down, _ = req("PUT", f"/api/tenants/{tid}/resources/EQUIPMENT/{u1['equipmentId']}/operating-status",
                        {"expectedVersion": eq_v_now, "status": "UNAVAILABLE"}, token=tok_a)
    eq_v_down = int(eq_down["version"])
    # Commit reschedule must fail 409
    req("POST", f"/api/tenants/{tid}/appointments/{appt1_id}/reschedule",
        {"planId": rpf["planId"], "planDigest": rpf["planDigest"], "expectedVersion": appt1_v2},
        token=tok_p, headers={"Idempotency-Key": str(uuid.uuid4())}, expected=(409,))
    # Original appointment completely intact!
    _, appt1_intact, _ = req("GET", f"/api/tenants/{tid}/appointments/{appt1_id}", token=tok_p)
    assert int(appt1_intact["version"]) == appt1_v2
    assert appt1_intact["tasks"][0]["serviceStart"] == new_start
    assert appt1_intact["status"] == "CONFIRMED"
    # Restore equipment: UNAVAILABLE -> RECOVERY_PENDING -> AVAILABLE
    _, eq_rp, _ = req("PUT", f"/api/tenants/{tid}/resources/EQUIPMENT/{u1['equipmentId']}/operating-status",
                      {"expectedVersion": eq_v_down, "status": "RECOVERY_PENDING"}, token=tok_a)
    req("PUT", f"/api/tenants/{tid}/resources/EQUIPMENT/{u1['equipmentId']}/operating-status",
        {"expectedVersion": int(eq_rp["version"]), "status": "AVAILABLE"}, token=tok_a)
    print(f"G1_INV05_PRESERVE_OLD_OK intact_v={appt1_intact['version']} start={appt1_intact['tasks'][0]['serviceStart']} eq_restored=AVAILABLE")

    # ==================== GROUP 2: CANCEL -> WAITLIST NEW -> MQ OFFER -> ACCEPT ====================
    print("\n--- GROUP 2: CANCEL + WAITLIST NEW + ACCEPT ---")
    u2 = make_unit(tid, tok_a, dept_id, "g2", tag, day_g2, "09:00", "09:10", quota_cap=5)
    c2 = make_consumable(tid, tok_a, dept_id, "g2", tag, initial_qty=5, open_day=day_g2, quota_cap=5)
    x2 = make_exam(tid, tok_a, dept_id, "g2", tag, u2, c2, 1, today_local, duration_sec=600, invitation_ttl=60)

    # P books the ONLY 10-min slot (09:00-09:10)
    b2 = create_order_and_book(tid, tok_a, tok_p, pat_p_id, x2["id"], iso_utc(day_g2, "09:00"), iso_utc(day_g2, "09:10"))
    appt2_id = b2["appointmentId"]
    appt2_v = int(b2["appointment"]["version"])
    print(f"G2_P_BOOKED appt={appt2_id} v={appt2_v}")
    wait_for_notice(tid, tok_p, "APPOINTMENT_CONFIRMED", appt2_id, timeout_sec=25)

    # Create order for Q on same exam item, then Q registers NEW waitlist entry
    q_oid = str(uuid.uuid4())
    q_item_id = str(uuid.uuid4())
    req("POST", f"/api/tenants/{tid}/exam-orders",
        {"id": q_oid, "patientId": pat_q_id,
         "items": [{"id": q_item_id, "examItemId": x2["id"], "prerequisiteItemIds": []}]},
        token=tok_a, expected=(201,))
    q_orev = 1
    wl_q_key = str(uuid.uuid4())
    _, wl_q, _ = req("POST", f"/api/tenants/{tid}/waitlist/entries",
                     {"orderId": q_oid, "orderRevision": q_orev, "mode": "NEW",
                      "itemConditions": [{"itemId": q_item_id,
                                          "earliestDate": day_g2, "latestDate": day_g2,
                                          "allowedWindows": [{"start": iso_utc(day_g2, "09:00"), "end": iso_utc(day_g2, "09:10")}]}]},
                     token=tok_q, headers={"Idempotency-Key": wl_q_key}, expected=(201,))
    entry_q_id = wl_q["entryId"]
    # Replay create waitlist entry -> 200 replayed
    s_wlr, wl_qr, _ = req("POST", f"/api/tenants/{tid}/waitlist/entries",
                          {"orderId": q_oid, "orderRevision": q_orev, "mode": "NEW",
                           "itemConditions": [{"itemId": q_item_id,
                                               "earliestDate": day_g2, "latestDate": day_g2,
                                               "allowedWindows": [{"start": iso_utc(day_g2, "09:00"), "end": iso_utc(day_g2, "09:10")}]}]},
                          token=tok_q, headers={"Idempotency-Key": wl_q_key}, expected=(200,))
    assert wl_qr.get("replayed") is True
    # GET list & detail as Q
    _, wl_list, _ = req("GET", f"/api/tenants/{tid}/waitlist/entries?limit=20", token=tok_q)
    assert any(e["entryId"] == entry_q_id for e in wl_list["items"]), f"entry missing in list: {wl_list}"
    _, wl_det, _ = req("GET", f"/api/tenants/{tid}/waitlist/entries/{entry_q_id}", token=tok_q)
    assert wl_det["entry"]["state"] == "WAITING", f"expected WAITING: {wl_det}"
    # P reading Q's waitlist entry -> 404
    req("GET", f"/api/tenants/{tid}/waitlist/entries/{entry_q_id}", token=tok_p, expected=(404,))
    print(f"G2_WAITLIST_Q_REGISTERED entry={entry_q_id} replay={s_wlr} p_read_404=OK")

    # P generates CANCEL plan and commits cancel
    _, cp_can, _ = req("POST", f"/api/tenants/{tid}/appointments/{appt2_id}/change-plans",
                       {"action": "CANCEL", "expectedVersion": appt2_v, "reason": "INT-03 cancel release"},
                       token=tok_p)
    assert cp_can["status"] == "FEASIBLE" and cp_can["plans"]
    can_p0 = cp_can["plans"][0]
    can_key = str(uuid.uuid4())
    _, can_res, _ = req("POST", f"/api/tenants/{tid}/appointments/{appt2_id}/cancel",
                        {"planId": can_p0["planId"], "planDigest": can_p0["planDigest"], "expectedVersion": appt2_v},
                        token=tok_p, headers={"Idempotency-Key": can_key}, expected=(200, 201))
    assert can_res.get("replayed") is False
    # Same-key replay cancel -> 200 replayed=true
    _, can_rep, _ = req("POST", f"/api/tenants/{tid}/appointments/{appt2_id}/cancel",
                        {"planId": can_p0["planId"], "planDigest": can_p0["planDigest"], "expectedVersion": appt2_v},
                        token=tok_p, headers={"Idempotency-Key": can_key}, expected=(200,))
    assert can_rep.get("replayed") is True
    # Repeat cancel on CANCELLED appointment -> 409
    can_new_v = int(can_res.get("appointmentVersion", can_res.get("resultVersion", appt2_v + 1)))
    req("POST", f"/api/tenants/{tid}/appointments/{appt2_id}/change-plans",
        {"action": "CANCEL", "expectedVersion": can_new_v, "reason": "second cancel"},
        token=tok_p, expected=(409,))
    req("POST", f"/api/tenants/{tid}/appointments/{appt2_id}/cancel",
        {"planId": can_p0["planId"], "planDigest": can_p0["planDigest"], "expectedVersion": can_new_v},
        token=tok_p, headers={"Idempotency-Key": str(uuid.uuid4())}, expected=(409,))
    n_can = wait_for_notice(tid, tok_p, "APPOINTMENT_CANCELLED", appt2_id, timeout_sec=25)
    print(f"G2_P_CANCELLED notice={n_can['id']} repeat_rejected_409=OK")

    # Wait for WaitlistWorker (via MQ outbox->inbox) to issue NEW offer to Q
    det_offered = wait_for_entry_offer(tid, tok_q, entry_q_id, timeout_sec=35)
    offer_q = extract_active_offer(det_offered)
    offer_q_id = offer_q["offerId"]
    offer_q_v = int(offer_q["version"])
    offer_q_digest = offer_q["planDigest"]
    n_off = wait_for_notice(tid, tok_q, "WAITLIST_INVITATION", offer_q_id, timeout_sec=25)
    print(f"G2_Q_OFFERED offer={offer_q_id} v={offer_q_v} notice={n_off['id']}")

    # P tries to accept Q's offer -> 403/404
    req("POST", f"/api/tenants/{tid}/waitlist/offers/{offer_q_id}/accept",
        {"expectedVersion": offer_q_v, "planDigest": offer_q_digest},
        token=tok_p, headers={"Idempotency-Key": str(uuid.uuid4())}, expected=(403, 404))
    # Q accepts offer + replay
    acc_key = str(uuid.uuid4())
    _, acc_res, _ = req("POST", f"/api/tenants/{tid}/waitlist/offers/{offer_q_id}/accept",
                        {"expectedVersion": offer_q_v, "planDigest": offer_q_digest},
                        token=tok_q, headers={"Idempotency-Key": acc_key}, expected=(200, 201))
    assert acc_res.get("replayed") is False
    _, acc_rep, _ = req("POST", f"/api/tenants/{tid}/waitlist/offers/{offer_q_id}/accept",
                        {"expectedVersion": offer_q_v, "planDigest": offer_q_digest},
                        token=tok_q, headers={"Idempotency-Key": acc_key}, expected=(200,))
    assert acc_rep.get("replayed") is True
    q_appt_id = acc_res["appointmentId"]
    n_qconf = wait_for_notice(tid, tok_q, "APPOINTMENT_CONFIRMED", q_appt_id, timeout_sec=25)
    print(f"G2_Q_ACCEPTED appt={q_appt_id} notice={n_qconf['id']} replay=OK")

    out = {
        "tag": tag,
        "dayG1": day_g1,
        "dayG2": day_g2,
        "g1Unit": u1,
        "g1ConsumableId": c1,
        "g1ExamId": x1["id"],
        "g1AppointmentId": appt1_id,
        "g1RescheduleKey": rs_key,
        "g1NoticeConfirmedId": n_conf["id"],
        "g1NoticeRescheduledId": n_resched["id"],
        "g2Unit": u2,
        "g2ConsumableId": c2,
        "g2ExamId": x2["id"],
        "g2CancelledAppointmentId": appt2_id,
        "g2CancelKey": can_key,
        "g2WaitlistEntryQId": entry_q_id,
        "g2OfferQId": offer_q_id,
        "g2AcceptedAppointmentQId": q_appt_id,
    }
    (OUT_DIR / "g1-g2-state.json").write_text(json.dumps(out, indent=2, ensure_ascii=False), encoding="utf-8")
    print("=== D-INT-03 GROUPS 1 & 2 ALL PASS ===")


if __name__ == "__main__":
    main()
