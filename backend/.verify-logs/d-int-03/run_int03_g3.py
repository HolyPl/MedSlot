from __future__ import annotations

import json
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


def make_patient(tid: str, tok_a: str, code: str, name: str) -> dict[str, str]:
    _, pat, _ = req("POST", f"/api/tenants/{tid}/patients", {"code": code, "name": name}, token=tok_a, expected=(201,))
    uname = f"u_{code}"
    pw = "SynR-" + uuid.uuid4().hex[:14]
    req("POST", f"/api/tenants/{tid}/patients/{pat['id']}/account", {"username": uname, "password": pw}, token=tok_a, expected=(201,))
    _, login, _ = req("POST", "/api/auth/login", {"tenantKey": CREDS["tenantAKey"], "username": uname, "password": pw})
    return {"id": pat["id"], "token": login["token"], "code": code}


def make_unit(tid: str, tok_a: str, dept_id: str, suffix: str, tag: str, open_day: str,
              start_hhmm: str, end_hhmm: str, quota_cap: int = 10) -> dict[str, Any]:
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
    for k, rid, ver in [("EQUIPMENT", eq["id"], ev), ("ROOM", rm["id"], rv), ("STAFF", sr["id"], sv)]:
        _, cv, _ = req("PUT", f"/api/tenants/{tid}/resources/{k}/{rid}/capacity",
                       {"expectedVersion": ver, "unitCount": 1}, token=tok_a)
        _, cal, _ = req("PUT", f"/api/tenants/{tid}/resources/{k}/{rid}/calendar/{open_day}",
                        {"expectedVersion": int(cv["version"]), "zoneId": "Asia/Shanghai",
                         "openWindows": [{"start": iso_utc(open_day, start_hhmm), "end": iso_utc(open_day, end_hhmm)}], "breaks": []}, token=tok_a)
        req("PUT", f"/api/tenants/{tid}/resources/{k}/{rid}/daily-quotas/{open_day}",
            {"expectedVersion": 0, "zoneId": "Asia/Shanghai", "generalCapacity": quota_cap, "reservedCapacity": 0}, token=tok_a)
        if k == "EQUIPMENT":
            ev = int(cal["version"])
        elif k == "ROOM":
            rv = int(cal["version"])
        else:
            sv = int(cal["version"])
    return {
        "cap": cap, "staffId": st["id"], "staffResId": sr["id"], "staffResVersion": sv,
        "equipmentId": eq["id"], "equipmentVersion": ev, "roomId": rm["id"], "roomVersion": rv,
    }


def make_consumable(tid: str, tok_a: str, dept_id: str, suffix: str, tag: str,
                    initial_qty: int, open_day: str, quota_cap: int = 10) -> str:
    cid = str(uuid.uuid4())
    req("POST", f"/api/tenants/{tid}/consumables",
        {"id": cid, "departmentId": dept_id, "code": f"i3c-{suffix}-{tag}", "name": f"耗材{suffix}",
         "quantityUnit": "unit", "initialQuantity": initial_qty},
        token=tok_a, expected=(201,))
    req("PUT", f"/api/tenants/{tid}/resources/CONSUMABLE/{cid}/daily-quotas/{open_day}",
        {"expectedVersion": 0, "zoneId": "Asia/Shanghai", "generalCapacity": quota_cap, "reservedCapacity": 0}, token=tok_a)
    return cid


def make_exam(tid: str, tok_a: str, dept_id: str, suffix: str, tag: str, unit: dict[str, Any],
              cons_id: Optional[str], cons_qty: int, today_local, invitation_ttl: int = 30) -> dict[str, Any]:
    _, ex, _ = req("POST", f"/api/tenants/{tid}/exam-items",
                   {"code": f"i3x-{suffix}-{tag}", "name": f"检查{suffix}", "categoryCode": "imaging", "description": f"INT-03 {suffix}"},
                   token=tok_a, expected=(201,))
    eid, ev = ex["id"], int(ex["version"])
    req("PUT", f"/api/tenants/{tid}/departments/{dept_id}/rooms/{unit['roomId']}/supported-exam-items",
        {"expectedVersion": unit["roomVersion"], "examItemIds": [eid]}, token=tok_a)
    req("PUT", f"/api/tenants/{tid}/departments/{dept_id}/staff/{unit['staffId']}/resource/qualifications",
        {"expectedVersion": unit["staffResVersion"], "examItemIds": [eid], "equipmentIds": [unit["equipmentId"]]}, token=tok_a)
    _, r, _ = req("PUT", f"/api/tenants/{tid}/exam-items/{eid}/service-duration",
                  {"expectedVersion": ev, "serviceDurationSeconds": 600}, token=tok_a)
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
    req("POST", f"/api/tenants/{tid}/exam-items/{eid}/rules",
        {"expectedVersion": ev, "changeReason": "D-INT-03 G3 publish"}, token=tok_a, expected=(201,))
    return {"id": eid}


def book(tid: str, tok_a: str, tok_pat: str, pat_id: str, exam_id: str, day_s: str, s_hhmm: str, e_hhmm: str) -> dict[str, Any]:
    oid, item_id = str(uuid.uuid4()), str(uuid.uuid4())
    req("POST", f"/api/tenants/{tid}/exam-orders",
        {"id": oid, "patientId": pat_id, "items": [{"id": item_id, "examItemId": exam_id, "prerequisiteItemIds": []}]},
        token=tok_a, expected=(201,))
    _, pr, _ = req("POST", f"/api/tenants/{tid}/exam-orders/{oid}/plans",
                   {"expectedRevision": 1, "windowStart": iso_utc(day_s, s_hhmm), "windowEnd": iso_utc(day_s, e_hhmm), "topK": 1},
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
    return {"orderId": oid, "itemId": item_id, "appointmentId": cr["appointmentId"], "appointment": appt}


def cancel_appt(tid: str, tok_pat: str, appt_id: str, appt_ver: int) -> None:
    _, cp, _ = req("POST", f"/api/tenants/{tid}/appointments/{appt_id}/change-plans",
                   {"action": "CANCEL", "expectedVersion": appt_ver, "reason": "INT-03 G3 release"}, token=tok_pat)
    p0 = cp["plans"][0]
    req("POST", f"/api/tenants/{tid}/appointments/{appt_id}/cancel",
        {"planId": p0["planId"], "planDigest": p0["planDigest"], "expectedVersion": appt_ver},
        token=tok_pat, headers={"Idempotency-Key": str(uuid.uuid4())}, expected=(200, 201))


def new_waitlist(tid: str, tok_a: str, tok_pat: str, pat_id: str, exam_id: str, day_s: str, s_hhmm: str, e_hhmm: str) -> str:
    oid, item_id = str(uuid.uuid4()), str(uuid.uuid4())
    req("POST", f"/api/tenants/{tid}/exam-orders",
        {"id": oid, "patientId": pat_id, "items": [{"id": item_id, "examItemId": exam_id, "prerequisiteItemIds": []}]},
        token=tok_a, expected=(201,))
    _, wl, _ = req("POST", f"/api/tenants/{tid}/waitlist/entries",
                   {"orderId": oid, "orderRevision": 1, "mode": "NEW",
                    "itemConditions": [{"itemId": item_id, "earliestDate": day_s, "latestDate": day_s,
                                        "allowedWindows": [{"start": iso_utc(day_s, s_hhmm), "end": iso_utc(day_s, e_hhmm)}]}]},
                   token=tok_pat, headers={"Idempotency-Key": str(uuid.uuid4())}, expected=(201,))
    return wl["entryId"]


def wait_offer(tid: str, tok_pat: str, entry_id: str, timeout_sec: int = 35) -> tuple[dict[str, Any], dict[str, Any]]:
    deadline = time.time() + timeout_sec
    last = None
    while time.time() < deadline:
        _, det, _ = req("GET", f"/api/tenants/{tid}/waitlist/entries/{entry_id}", token=tok_pat)
        last = det
        if det.get("activeOffer"):
            return det, det["activeOffer"]
        for o in (det.get("offers") or det.get("offerHistory") or []):
            if o.get("state") == "PENDING":
                return det, o
        time.sleep(0.8)
    raise AssertionError(f"timed out waiting for offer entry={entry_id}: {str(last)[:400]}")


def wait_notice(tid: str, tok_pat: str, kind: str, obj_id: Optional[str] = None, timeout_sec: int = 30) -> dict[str, Any]:
    deadline = time.time() + timeout_sec
    while time.time() < deadline:
        _, pg, _ = req("GET", f"/api/tenants/{tid}/notifications?limit=50", token=tok_pat)
        for it in pg["items"]:
            if it["kind"] == kind and (obj_id is None or it["objectId"] == obj_id):
                return it
        time.sleep(0.8)
    raise AssertionError(f"timed out waiting for notice kind={kind} obj={obj_id}")


def main() -> None:
    tid = STATE02["tenantAId"]
    dept_id = STATE02["departmentId"]
    pat_p_id = STATE02["patientPId"]
    tag = uuid.uuid4().hex[:6]
    today_local = datetime.now(SHANGHAI).date()
    d_decl = (today_local + timedelta(days=26)).isoformat()
    d_exp = (today_local + timedelta(days=27)).isoformat()
    d_wdr = (today_local + timedelta(days=28)).isoformat()
    d_chg = (today_local + timedelta(days=29)).isoformat()

    _, la, _ = req("POST", "/api/auth/login", {"tenantKey": CREDS["tenantAKey"], "username": CREDS["adminAUser"], "password": CREDS["adminAPass"]})
    tok_a = la["token"]
    _, lp, _ = req("POST", "/api/auth/login", {"tenantKey": CREDS["tenantAKey"], "username": CREDS["patientPUser"], "password": CREDS["patientPPass"]})
    tok_p = lp["token"]

    pat_r = make_patient(tid, tok_a, f"i3r-{tag}", f"合成患者R-{tag}")
    pat_s = make_patient(tid, tok_a, f"i3s-{tag}", f"合成患者S-{tag}")
    print(f"=== D-INT-03 GROUP 3 START tag={tag} patR={pat_r['id']} patS={pat_s['id']} ===")

    # ---------- 3.1 DECLINE + FIFO PROMOTION ----------
    print("\n--- 3.1 DECLINE & FIFO PROMOTION ---")
    u_dec = make_unit(tid, tok_a, dept_id, "dc", tag, d_decl, "09:00", "09:10", quota_cap=5)
    c_dec = make_consumable(tid, tok_a, dept_id, "dc", tag, 5, d_decl, quota_cap=5)
    x_dec = make_exam(tid, tok_a, dept_id, "dc", tag, u_dec, c_dec, 1, today_local, invitation_ttl=60)
    b_dec = book(tid, tok_a, tok_p, pat_p_id, x_dec["id"], d_decl, "09:00", "09:10")
    er_dec = new_waitlist(tid, tok_a, pat_r["token"], pat_r["id"], x_dec["id"], d_decl, "09:00", "09:10")
    time.sleep(0.3)
    es_dec = new_waitlist(tid, tok_a, pat_s["token"], pat_s["id"], x_dec["id"], d_decl, "09:00", "09:10")
    cancel_appt(tid, tok_p, b_dec["appointmentId"], int(b_dec["appointment"]["version"]))

    _, off_r = wait_offer(tid, pat_r["token"], er_dec)
    print(f"G3_DECLINE_R_OFFERED offer={off_r['offerId']} v={off_r['version']}")
    dec_key = str(uuid.uuid4())
    _, dec_res, _ = req("POST", f"/api/tenants/{tid}/waitlist/offers/{off_r['offerId']}/decline",
                        {"expectedVersion": int(off_r["version"])},
                        token=pat_r["token"], headers={"Idempotency-Key": dec_key})
    # Replay decline -> 200
    req("POST", f"/api/tenants/{tid}/waitlist/offers/{off_r['offerId']}/decline",
        {"expectedVersion": int(off_r["version"])},
        token=pat_r["token"], headers={"Idempotency-Key": dec_key})
    # S gets promoted automatically!
    _, off_s = wait_offer(tid, pat_s["token"], es_dec)
    print(f"G3_DECLINE_S_PROMOTED offer={off_s['offerId']} v={off_s['version']}")
    # R must NOT have a second offer in same release chain
    _, det_r_after, _ = req("GET", f"/api/tenants/{tid}/waitlist/entries/{er_dec}", token=pat_r["token"])
    r_offers = det_r_after.get("offerHistory") or []
    assert det_r_after.get("activeOffer") is None and sum(1 for o in r_offers if o.get("state") == "PENDING") == 0, f"R should have no PENDING offer: {det_r_after}"
    # S accepts cleanly
    _, acc_s, _ = req("POST", f"/api/tenants/{tid}/waitlist/offers/{off_s['offerId']}/accept",
                      {"expectedVersion": int(off_s["version"]), "planDigest": off_s["planDigest"]},
                      token=pat_s["token"], headers={"Idempotency-Key": str(uuid.uuid4())})
    print(f"G3_DECLINE_OK s_appt={acc_s['appointmentId']} r_offers={len(r_offers)}")

    # ---------- 3.2 ACTIVE WITHDRAWAL (DELETE entry while OFFERED) ----------
    print("\n--- 3.2 ACTIVE WITHDRAWAL ---")
    u_wdr = make_unit(tid, tok_a, dept_id, "wd", tag, d_wdr, "09:00", "09:10", quota_cap=5)
    c_wdr = make_consumable(tid, tok_a, dept_id, "wd", tag, 5, d_wdr, quota_cap=5)
    x_wdr = make_exam(tid, tok_a, dept_id, "wd", tag, u_wdr, c_wdr, 1, today_local, invitation_ttl=60)
    b_wdr = book(tid, tok_a, tok_p, pat_p_id, x_wdr["id"], d_wdr, "09:00", "09:10")
    er_wdr = new_waitlist(tid, tok_a, pat_r["token"], pat_r["id"], x_wdr["id"], d_wdr, "09:00", "09:10")
    time.sleep(0.3)
    es_wdr = new_waitlist(tid, tok_a, pat_s["token"], pat_s["id"], x_wdr["id"], d_wdr, "09:00", "09:10")
    cancel_appt(tid, tok_p, b_wdr["appointmentId"], int(b_wdr["appointment"]["version"]))

    det_r_w, off_r_w = wait_offer(tid, pat_r["token"], er_wdr)
    entry_ver = int(det_r_w["entry"]["version"])
    wdr_key = str(uuid.uuid4())
    _, wdr_res, _ = req("DELETE", f"/api/tenants/{tid}/waitlist/entries/{er_wdr}",
                        token=pat_r["token"], headers={"If-Match": str(entry_ver), "Idempotency-Key": wdr_key})
    # Replay DELETE -> 200
    _, wdr_rep, _ = req("DELETE", f"/api/tenants/{tid}/waitlist/entries/{er_wdr}",
                        token=pat_r["token"], headers={"If-Match": str(entry_ver), "Idempotency-Key": wdr_key})
    _, det_r_wd, _ = req("GET", f"/api/tenants/{tid}/waitlist/entries/{er_wdr}", token=pat_r["token"])
    assert det_r_wd["entry"]["state"] in ("WITHDRAWN", "EXITED"), f"unexpected withdrawn state: {det_r_wd['entry']['state']}"
    # S gets promoted automatically after R withdraws!
    _, off_s_w = wait_offer(tid, pat_s["token"], es_wdr)
    _, acc_s_w = req("POST", f"/api/tenants/{tid}/waitlist/offers/{off_s_w['offerId']}/accept",
                     {"expectedVersion": int(off_s_w["version"]), "planDigest": off_s_w["planDigest"]},
                     token=pat_s["token"], headers={"Idempotency-Key": str(uuid.uuid4())})[:2]
    print(f"G3_WITHDRAW_OK r_state={det_r_wd['entry']['state']} s_promoted_offer={off_s_w['offerId']} s_appt={acc_s_w['appointmentId']}")

    # ---------- 3.3 CHANGE DELTA WAITLIST & CHAINED PROMOTION ----------
    print("\n--- 3.3 CHANGE DELTA WAITLIST & CHAINED PROMOTION ---")
    u_chg = make_unit(tid, tok_a, dept_id, "ch", tag, d_chg, "09:00", "09:30", quota_cap=10)
    c_chg = make_consumable(tid, tok_a, dept_id, "ch", tag, 5, d_chg, quota_cap=10)
    x_chg = make_exam(tid, tok_a, dept_id, "ch", tag, u_chg, c_chg, 1, today_local, invitation_ttl=60)
    # P books Early (09:00-09:10); R books Late (09:20-09:30)
    b_early = book(tid, tok_a, tok_p, pat_p_id, x_chg["id"], d_chg, "09:00", "09:10")
    b_late = book(tid, tok_a, pat_r["token"], pat_r["id"], x_chg["id"], d_chg, "09:20", "09:30")
    r_appt_id = b_late["appointmentId"]
    r_appt_v = int(b_late["appointment"]["version"])
    r_item_id = b_late["itemId"]
    r_conf_notice = wait_notice(tid, pat_r["token"], "APPOINTMENT_CONFIRMED", r_appt_id)
    # R registers CHANGE waitlist (EARLIER -> 09:00-09:10)
    _, wl_chg, _ = req("POST", f"/api/tenants/{tid}/waitlist/entries",
                       {"mode": "CHANGE",
                        "appointmentId": r_appt_id,
                        "expectedAppointmentVersion": r_appt_v,
                        "targetItemIds": [r_item_id],
                        "improvementMode": "EARLIER",
                        "itemConditions": [{"itemId": r_item_id, "earliestDate": d_chg, "latestDate": d_chg,
                                            "allowedWindows": [{"start": iso_utc(d_chg, "09:00"), "end": iso_utc(d_chg, "09:10")}]}]},
                       token=pat_r["token"], headers={"Idempotency-Key": str(uuid.uuid4())}, expected=(201,))
    entry_r_chg = wl_chg["entryId"]
    # S registers NEW waitlist for Late (09:20-09:30)
    es_chg = new_waitlist(tid, tok_a, pat_s["token"], pat_s["id"], x_chg["id"], d_chg, "09:20", "09:30")
    # P cancels Early -> R gets CHANGE offer
    cancel_appt(tid, tok_p, b_early["appointmentId"], int(b_early["appointment"]["version"]))
    _, off_r_chg = wait_offer(tid, pat_r["token"], entry_r_chg)
    # Before accept: R's Late appointment MUST still be CONFIRMED at 09:20!
    _, r_appt_before, _ = req("GET", f"/api/tenants/{tid}/appointments/{r_appt_id}", token=pat_r["token"])
    assert r_appt_before["status"] == "CONFIRMED" and r_appt_before["tasks"][0]["serviceStart"] == iso_utc(d_chg, "09:20")
    print(f"G3_CHANGE_OFFERED offer={off_r_chg['offerId']} r_late_intact=OK")
    # R accepts CHANGE offer -> atomic swap to Early!
    chg_digest = off_r_chg.get("offerDigest") or off_r_chg["planDigest"]
    _, acc_chg, _ = req("POST", f"/api/tenants/{tid}/waitlist/offers/{off_r_chg['offerId']}/accept",
                        {"expectedVersion": int(off_r_chg["version"]), "planDigest": chg_digest},
                        token=pat_r["token"], headers={"Idempotency-Key": str(uuid.uuid4())})
    _, r_appt_after, _ = req("GET", f"/api/tenants/{tid}/appointments/{r_appt_id}", token=pat_r["token"])
    assert r_appt_after["tasks"][0]["serviceStart"] == iso_utc(d_chg, "09:00"), f"R did not move to Early: {r_appt_after}"
    n_r_resched = wait_notice(tid, pat_r["token"], "APPOINTMENT_RESCHEDULED", r_appt_id)
    assert n_r_resched.get("correctionOf") == r_conf_notice["id"]
    # Net-released Late (09:20-09:30) promotes S!
    _, off_s_chg = wait_offer(tid, pat_s["token"], es_chg, timeout_sec=35)
    _, acc_s_chg = req("POST", f"/api/tenants/{tid}/waitlist/offers/{off_s_chg['offerId']}/accept",
                       {"expectedVersion": int(off_s_chg["version"]), "planDigest": off_s_chg["planDigest"]},
                       token=pat_s["token"], headers={"Idempotency-Key": str(uuid.uuid4())})[:2]
    print(f"G3_CHANGE_CHAIN_OK r_moved=09:00 s_promoted_offer={off_s_chg['offerId']} s_appt={acc_s_chg['appointmentId']} notice_corr=OK")

    # ---------- 3.4 NATURAL EXPIRY & ANTI-RESURRECTION (30s TTL) ----------
    print("\n--- 3.4 NATURAL EXPIRY (30s TTL) ---")
    u_exp = make_unit(tid, tok_a, dept_id, "ex", tag, d_exp, "09:00", "09:10", quota_cap=5)
    c_exp = make_consumable(tid, tok_a, dept_id, "ex", tag, 5, d_exp, quota_cap=5)
    x_exp = make_exam(tid, tok_a, dept_id, "ex", tag, u_exp, c_exp, 1, today_local, invitation_ttl=30)
    b_exp = book(tid, tok_a, tok_p, pat_p_id, x_exp["id"], d_exp, "09:00", "09:10")
    er_exp = new_waitlist(tid, tok_a, pat_r["token"], pat_r["id"], x_exp["id"], d_exp, "09:00", "09:10")
    cancel_appt(tid, tok_p, b_exp["appointmentId"], int(b_exp["appointment"]["version"]))
    _, off_exp = wait_offer(tid, pat_r["token"], er_exp)
    exp_offer_id = off_exp["offerId"]
    exp_offer_v = int(off_exp["version"])
    exp_offer_dig = off_exp["planDigest"]
    exp_at = datetime.fromisoformat(off_exp["expiresAt"].replace("Z", "+00:00"))
    wait_s = max(2.0, (exp_at - datetime.now(timezone.utc)).total_seconds() + 6.0)
    print(f"G3_EXPIRY_WAITING offer={exp_offer_id} expiresAt={off_exp['expiresAt']} sleep={wait_s:.1f}s")
    time.sleep(wait_s)
    # Wait until Worker marks offer EXPIRED
    deadline = time.time() + 20
    expired_ok = False
    while time.time() < deadline:
        _, det_e, _ = req("GET", f"/api/tenants/{tid}/waitlist/entries/{er_exp}", token=pat_r["token"])
        hist = det_e.get("offers") or det_e.get("offerHistory") or []
        if any(o.get("offerId") == exp_offer_id and o.get("state") == "EXPIRED" for o in hist):
            expired_ok = True
            break
        time.sleep(1.0)
    assert expired_ok, f"offer {exp_offer_id} did not expire naturally"
    # Anti-resurrection: accept expired offer -> 409
    req("POST", f"/api/tenants/{tid}/waitlist/offers/{exp_offer_id}/accept",
        {"expectedVersion": exp_offer_v, "planDigest": exp_offer_dig},
        token=pat_r["token"], headers={"Idempotency-Key": str(uuid.uuid4())}, expected=(409,))
    n_exp = wait_notice(tid, pat_r["token"], "WAITLIST_OFFER_EXPIRED", exp_offer_id, timeout_sec=25)
    # Slot is now re-bookable by S!
    b_rebook = book(tid, tok_a, pat_s["token"], pat_s["id"], x_exp["id"], d_exp, "09:00", "09:10")
    print(f"G3_EXPIRY_OK offer={exp_offer_id} notice={n_exp['id']} accept_409=OK rebooked_by_s={b_rebook['appointmentId']}")

    out = {
        "tag": tag,
        "patRId": pat_r["id"], "patSId": pat_s["id"],
        "declineExamId": x_dec["id"], "declineOfferR": off_r["offerId"], "declineOfferS": off_s["offerId"], "declineApptS": acc_s["appointmentId"],
        "withdrawEntryR": er_wdr, "withdrawStateR": det_r_wd["entry"]["state"], "withdrawOfferS": off_s_w["offerId"],
        "changeEntryR": entry_r_chg, "changeApptR": r_appt_id, "changeOfferS": off_s_chg["offerId"],
        "expiryOfferR": exp_offer_id, "expiryRebookedApptS": b_rebook["appointmentId"],
        "expiryConsumableId": c_exp, "changeConsumableId": c_chg,
    }
    (OUT_DIR / "g3-state.json").write_text(json.dumps(out, indent=2, ensure_ascii=False), encoding="utf-8")
    print("=== D-INT-03 GROUP 3 ALL PASS ===")


if __name__ == "__main__":
    main()
