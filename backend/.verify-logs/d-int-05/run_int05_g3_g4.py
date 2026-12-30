from __future__ import annotations

import json
import subprocess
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
        headers: Optional[dict[str, str]] = None, expected: tuple[int, ...] = (200,),
        timeout: int = 35) -> tuple[int, Any, dict[str, str]]:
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
        with urllib.request.urlopen(r, timeout=timeout) as resp:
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
        raise AssertionError(f"{method} {path} expected {expected} got {status}: {str(parsed)[:700]}")
    return status, parsed, rh


def login(username: str, password: str) -> str:
    _, res, _ = req("POST", "/api/auth/login", {"tenantKey": CREDS["tenantAKey"], "username": username, "password": password})
    return res["token"]


def iso_utc(day_str: str, hhmm: str) -> str:
    return datetime.fromisoformat(f"{day_str}T{hhmm}:00+08:00").astimezone(timezone.utc).strftime("%Y-%m-%dT%H:%M:%SZ")


def make_patient(tid: str, tok_a: str, code: str, name: str) -> dict[str, str]:
    _, pat, _ = req("POST", f"/api/tenants/{tid}/patients", {"code": code, "name": name}, token=tok_a, expected=(201,))
    uname = f"u_{code}"
    pw = "Syn5E-" + uuid.uuid4().hex[:14]
    req("POST", f"/api/tenants/{tid}/patients/{pat['id']}/account", {"username": uname, "password": pw}, token=tok_a, expected=(201,))
    return {"id": pat["id"], "username": uname, "password": pw, "token": login(uname, pw), "code": code}


def poll_run(tid: str, tok: str, run_id: str, stop_phases: set[str], timeout_sec: int = 40) -> dict[str, Any]:
    deadline = time.time() + timeout_sec
    last = None
    while time.time() < deadline:
        _, snap, _ = req("GET", f"/api/tenants/{tid}/agent-runs/{run_id}", token=tok)
        last = snap
        if snap.get("phase") in stop_phases:
            return snap
        time.sleep(0.8)
    raise AssertionError(f"run {run_id} did not reach {stop_phases}; last={json.dumps(last, ensure_ascii=False)[:600]}")


def setup_unit_with_consumable(tid: str, tok_a: str, dept_id: str, suffix: str, tag: str, day_str: str,
                               open_windows: list[tuple[str, str]], cons_qty: int = 10, today_local=None) -> dict[str, Any]:
    cap = f"c5{suffix}{tag}"[:16].lower()
    _, st, _ = req("POST", f"/api/tenants/{tid}/departments/{dept_id}/staff",
                   {"code": f"i5s-{suffix}-{tag}", "name": f"技师{suffix}"}, token=tok_a, expected=(201,))
    _, sr, _ = req("POST", f"/api/tenants/{tid}/departments/{dept_id}/staff/{st['id']}/resource",
                   {"kind": "TECHNICIAN"}, token=tok_a, expected=(201,))
    _, eq, _ = req("POST", f"/api/tenants/{tid}/departments/{dept_id}/equipment",
                   {"code": f"i5e-{suffix}-{tag}", "name": f"设备{suffix}", "typeCode": cap}, token=tok_a, expected=(201,))
    _, eqc, _ = req("PUT", f"/api/tenants/{tid}/departments/{dept_id}/equipment/{eq['id']}/capabilities",
                    {"expectedVersion": int(eq["version"]), "codes": [cap]}, token=tok_a)
    _, rm, _ = req("POST", f"/api/tenants/{tid}/departments/{dept_id}/rooms",
                   {"code": f"i5r-{suffix}-{tag}", "name": f"房间{suffix}"}, token=tok_a, expected=(201,))
    _, rme, _ = req("PUT", f"/api/tenants/{tid}/departments/{dept_id}/rooms/{rm['id']}/compatible-equipment",
                    {"expectedVersion": int(rm["version"]), "equipmentIds": [eq["id"]]}, token=tok_a)
    ev, rv, sv = int(eqc["version"]), int(rme["version"]), int(sr["version"])
    wins = [{"start": iso_utc(day_str, s), "end": iso_utc(day_str, e)} for s, e in open_windows]
    for k, rid, ver in [("EQUIPMENT", eq["id"], ev), ("ROOM", rm["id"], rv), ("STAFF", sr["id"], sv)]:
        _, cv, _ = req("PUT", f"/api/tenants/{tid}/resources/{k}/{rid}/capacity",
                       {"expectedVersion": ver, "unitCount": 1}, token=tok_a)
        _, cal, _ = req("PUT", f"/api/tenants/{tid}/resources/{k}/{rid}/calendar/{day_str}",
                        {"expectedVersion": int(cv["version"]), "zoneId": "Asia/Shanghai",
                         "openWindows": wins, "breaks": []}, token=tok_a)
        req("PUT", f"/api/tenants/{tid}/resources/{k}/{rid}/daily-quotas/{day_str}",
            {"expectedVersion": 0, "zoneId": "Asia/Shanghai", "generalCapacity": 10, "reservedCapacity": 0}, token=tok_a)
        if k == "EQUIPMENT": ev = int(cal["version"])
        elif k == "ROOM": rv = int(cal["version"])
        else: sv = int(cal["version"])
    cid = str(uuid.uuid4())
    req("POST", f"/api/tenants/{tid}/consumables",
        {"id": cid, "departmentId": dept_id, "code": f"i5c-{suffix}-{tag}", "name": f"耗材{suffix}",
         "quantityUnit": "unit", "initialQuantity": cons_qty}, token=tok_a, expected=(201,))
    req("PUT", f"/api/tenants/{tid}/resources/CONSUMABLE/{cid}/daily-quotas/{day_str}",
        {"expectedVersion": 0, "zoneId": "Asia/Shanghai", "generalCapacity": 10, "reservedCapacity": 0}, token=tok_a)
    return {"cap": cap, "staffId": st["id"], "staffResId": sr["id"], "staffResVersion": sv,
            "equipmentId": eq["id"], "equipmentVersion": ev, "roomId": rm["id"], "roomVersion": rv,
            "consumableId": cid, "supportedExams": [], "day": day_str}


def add_exam_to_unit(tid: str, tok_a: str, dept_id: str, unit: dict[str, Any], suffix: str, tag: str, today_local,
                     cons_qty: int = 1, duration_sec: int = 600) -> str:
    _, ex, _ = req("POST", f"/api/tenants/{tid}/exam-items",
                   {"code": f"i5x-{suffix}-{tag}", "name": f"检查{suffix}", "categoryCode": "imaging", "description": "INT-05"},
                   token=tok_a, expected=(201,))
    eid, exv = ex["id"], int(ex["version"])
    unit["supportedExams"].append(eid)
    _, rms, _ = req("PUT", f"/api/tenants/{tid}/departments/{dept_id}/rooms/{unit['roomId']}/supported-exam-items",
                    {"expectedVersion": unit["roomVersion"], "examItemIds": unit["supportedExams"]}, token=tok_a)
    unit["roomVersion"] = int(rms["version"])
    _, srq, _ = req("PUT", f"/api/tenants/{tid}/departments/{dept_id}/staff/{unit['staffId']}/resource/qualifications",
                    {"expectedVersion": unit["staffResVersion"], "examItemIds": unit["supportedExams"], "equipmentIds": [unit["equipmentId"]]}, token=tok_a)
    unit["staffResVersion"] = int(srq["version"])
    _, r, _ = req("PUT", f"/api/tenants/{tid}/exam-items/{eid}/service-duration",
                  {"expectedVersion": exv, "serviceDurationSeconds": duration_sec}, token=tok_a); exv = int(r["version"])
    _, r, _ = req("PUT", f"/api/tenants/{tid}/exam-items/{eid}/occupation-offsets",
                  {"expectedVersion": exv, "offsets": [
                      {"resourceKind": k, "beforeSeconds": 0, "afterSeconds": 0}
                      for k in ("EQUIPMENT", "ROOM", "STAFF", "PATIENT")
                  ]}, token=tok_a); exv = int(r["version"])
    _, r, _ = req("PUT", f"/api/tenants/{tid}/exam-items/{eid}/resource-requirements",
                  {"expectedVersion": exv, "roomQuantity": 1,
                   "equipment": [{"capabilityCode": unit["cap"], "quantity": 1}],
                   "staff": [{"kind": "TECHNICIAN", "quantity": 1}]}, token=tok_a); exv = int(r["version"])
    if cons_qty > 0:
        _, r, _ = req("PUT", f"/api/tenants/{tid}/exam-items/{eid}/consumables",
                      {"expectedVersion": exv, "needs": [{"consumableId": unit["consumableId"], "quantity": cons_qty}]}, token=tok_a); exv = int(r["version"])
    _, r, _ = req("PUT", f"/api/tenants/{tid}/exam-items/{eid}/resource-policy",
                  {"expectedVersion": exv, "combinations": [{
                      "id": str(uuid.uuid4()), "equipmentIds": [unit["equipmentId"]],
                      "staffResourceIds": [unit["staffResId"]], "roomIds": [unit["roomId"]],
                  }], "substitutions": []}, token=tok_a); exv = int(r["version"])
    _, r, _ = req("PUT", f"/api/tenants/{tid}/exam-items/{eid}/booking-policy",
                  {"expectedVersion": exv, "rules": {
                      "zoneId": "Asia/Shanghai",
                      "firstDate": (today_local - timedelta(days=1)).isoformat(),
                      "lastDate": (today_local + timedelta(days=40)).isoformat(),
                      "minLeadSeconds": 0, "maxLeadSeconds": 86400 * 40,
                      "cancellationAllowed": True, "cancellationNoticeSeconds": 0,
                      "rescheduleAllowed": True, "rescheduleNoticeSeconds": 0,
                      "waitlistAllowed": True, "existingBookingWaitlistAllowed": True,
                      "invitationTtlSeconds": 30, "waitlistNoticeSeconds": 0,
                      "waitlistOrder": "REGISTRATION_ORDER",
                  }}, token=tok_a); exv = int(r["version"])
    req("POST", f"/api/tenants/{tid}/exam-items/{eid}/rules",
        {"expectedVersion": exv, "changeReason": "D-INT-05 exec publish"}, token=tok_a, expected=(201,))
    return eid


def ordinary_book(tid: str, tok_a: str, tok_pat: str, pat_id: str, exam_ids: list[str],
                  day_str: str, s_hhmm: str, e_hhmm: str) -> dict[str, Any]:
    oid = str(uuid.uuid4())
    items = [{"id": str(uuid.uuid4()), "examItemId": eid, "prerequisiteItemIds": []} for eid in exam_ids]
    req("POST", f"/api/tenants/{tid}/exam-orders",
        {"id": oid, "patientId": pat_id, "items": items}, token=tok_a, expected=(201,))
    _, pr, _ = req("POST", f"/api/tenants/{tid}/exam-orders/{oid}/plans",
                   {"expectedRevision": 1, "windowStart": iso_utc(day_str, s_hhmm), "windowEnd": iso_utc(day_str, e_hhmm), "topK": 1},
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
    return {"orderId": oid, "appointmentId": cr["appointmentId"], "appointment": appt, "plan": p0}


def extract_exec(res: dict[str, Any]) -> dict[str, Any]:
    return res.get("execution") or res


def extract_challenge(res: dict[str, Any]) -> dict[str, Any]:
    return res.get("challenge") or res


def part1() -> None:
    tid = STATE02["tenantAId"]
    dept_id = STATE02["departmentId"]
    tag = uuid.uuid4().hex[:6]
    today_local = datetime.now(SHANGHAI).date()
    day_b = (today_local + timedelta(days=2)).isoformat()  # Inside 7-day window!
    day_c = (today_local + timedelta(days=3)).isoformat()
    day_d = (today_local + timedelta(days=4)).isoformat()

    tok_a = login(CREDS["adminAUser"], CREDS["adminAPass"])
    pe = make_patient(tid, tok_a, f"i5ep-{tag}", f"执行患者P-{tag}")
    qe = make_patient(tid, tok_a, f"i5eq-{tag}", f"执行患者Q-{tag}")
    tok_pe, tok_qe = pe["token"], qe["token"]

    print(f"=== D-INT-05 GROUPS 3 & 4 PART 1 START tag={tag} dayB={day_b} dayC={day_c} dayD={day_d} ===")

    # ==================== GROUP 3: NEW BOOKING TWO-STEP EXPLICIT AUTH ====================
    print("\n--- GROUP 3: TWO-STEP BOOKING EXECUTION ---")
    ub = setup_unit_with_consumable(tid, tok_a, dept_id, "gb", tag, day_b, [("09:00", "10:00")], cons_qty=5, today_local=today_local)
    exb = add_exam_to_unit(tid, tok_a, dept_id, ub, "gb", tag, today_local, cons_qty=1, duration_sec=600)
    oid_b = str(uuid.uuid4())
    req("POST", f"/api/tenants/{tid}/exam-orders",
        {"id": oid_b, "patientId": pe["id"], "items": [{"id": str(uuid.uuid4()), "examItemId": exb, "prerequisiteItemIds": []}]},
        token=tok_a, expected=(201,))

    # Start read-only negotiation -> TRIAL_READY
    _, r_ro, _ = req("POST", f"/api/tenants/{tid}/agent-runs",
                     {"orderId": oid_b, "utterance": f"必须{day_b}10点前完成"},
                     token=tok_pe, headers={"Idempotency-Key": str(uuid.uuid4())}, expected=(200, 201, 202))
    ro_id = r_ro["run"]["runId"]
    ro_snap = poll_run(tid, tok_pe, ro_id, {"TRIAL_READY", "WAITING_USER", "PROVEN_INFEASIBLE", "FAILED"})
    assert ro_snap["phase"] == "TRIAL_READY", f"RO run not TRIAL_READY: {ro_snap}"
    ro_ver = int(ro_snap["runVersion"])
    print(f"G3_RO_READY run={ro_id} v={ro_ver} cands={len(ro_snap.get('trialCandidates') or [])}")

    # Prepare booking execution (201 + replay 200)
    bk_key = str(uuid.uuid4())
    s_bk1, bk1, _ = req("POST", f"/api/tenants/{tid}/agent-executions/bookings",
                        {"sourceRunId": ro_id, "expectedRunVersion": ro_ver},
                        token=tok_pe, headers={"Idempotency-Key": bk_key}, expected=(200, 201))
    s_bk2, bk2, _ = req("POST", f"/api/tenants/{tid}/agent-executions/bookings",
                        {"sourceRunId": ro_id, "expectedRunVersion": ro_ver},
                        token=tok_pe, headers={"Idempotency-Key": bk_key}, expected=(200, 201))
    ex_snap = extract_exec(bk1)
    exec_id = ex_snap["executionId"]
    st_ver = int(ex_snap["stageVersion"])
    options = ex_snap.get("options") or []
    assert options, f"expected plan options in booking execution: {json.dumps(ex_snap, ensure_ascii=False)[:800]}"
    opt0 = options[0]
    opt0_id = opt0["optionId"]
    print(f"G3_BOOKING_PREPARED exec={exec_id} s1={s_bk1} s2={s_bk2} v={st_ver} opts={len(options)} stage={ex_snap.get('stage')}")

    # Purpose isolation check: AGENT plan MUST be rejected by ordinary POST /holds!
    # OptionView.optionId for PLAN options IS the real schedule_plan.id.
    agent_plan_id = opt0.get("optionId")
    agent_plan_dig = opt0.get("digest")
    if agent_plan_id and agent_plan_dig:
        s_iso, iso_err, _ = req("POST", f"/api/tenants/{tid}/holds",
                                {"planId": agent_plan_id, "planDigest": agent_plan_dig},
                                token=tok_pe, headers={"Idempotency-Key": str(uuid.uuid4())}, expected=(400, 403, 409))
        print(f"G3_PURPOSE_ISOLATION_OK agent_plan={agent_plan_id} kind={opt0.get('optionKind')} status={s_iso} code={iso_err.get('code')}")

    # GET /agent-executions/{id} + cross-session & other-patient 403/404!
    _, gx, _ = req("GET", f"/api/tenants/{tid}/agent-executions/{exec_id}", token=tok_pe)
    tok_pe_new = login(pe["username"], pe["password"])
    req("GET", f"/api/tenants/{tid}/agent-executions/{exec_id}", token=tok_pe_new, expected=(403, 404))
    req("GET", f"/api/tenants/{tid}/agent-executions/{exec_id}", token=tok_qe, expected=(403, 404))
    print("G3_EXEC_SESSION_AND_PATIENT_ISOLATION=OK")

    # Step 1 Auth: CREATE_HOLD challenge -> tampered viewDigest 409 -> ACCEPT + replay + reuse 409
    _, ch_h, _ = req("POST", f"/api/tenants/{tid}/agent-executions/{exec_id}/challenges",
                     {"expectedStageVersion": st_ver, "action": "CREATE_HOLD", "optionId": opt0_id},
                     token=tok_pe, headers={"Idempotency-Key": str(uuid.uuid4())}, expected=(200, 201))
    ch_h_obj = extract_challenge(ch_h)
    ch_h_id, ch_h_dig = ch_h_obj["challengeId"], ch_h_obj["viewDigest"]
    st_ver = int(ch_h_obj.get("stageVersion", st_ver))
    bad_dig = ("a" if ch_h_dig[0] != "a" else "b") + ch_h_dig[1:]
    req("POST", f"/api/tenants/{tid}/agent-executions/{exec_id}/decisions",
        {"expectedStageVersion": st_ver, "challengeId": ch_h_id, "viewDigest": bad_dig, "decision": "ACCEPT"},
        token=tok_pe, headers={"Idempotency-Key": str(uuid.uuid4())}, expected=(409,))
    dh_key = str(uuid.uuid4())
    _, dh1, _ = req("POST", f"/api/tenants/{tid}/agent-executions/{exec_id}/decisions",
                    {"expectedStageVersion": st_ver, "challengeId": ch_h_id, "viewDigest": ch_h_dig, "decision": "ACCEPT"},
                    token=tok_pe, headers={"Idempotency-Key": dh_key}, expected=(200, 201))
    _, dh2, _ = req("POST", f"/api/tenants/{tid}/agent-executions/{exec_id}/decisions",
                    {"expectedStageVersion": st_ver, "challengeId": ch_h_id, "viewDigest": ch_h_dig, "decision": "ACCEPT"},
                    token=tok_pe, headers={"Idempotency-Key": dh_key}, expected=(200,))
    # Same key different payload -> 409
    req("POST", f"/api/tenants/{tid}/agent-executions/{exec_id}/decisions",
        {"expectedStageVersion": st_ver, "challengeId": ch_h_id, "viewDigest": ch_h_dig, "decision": "REJECT"},
        token=tok_pe, headers={"Idempotency-Key": dh_key}, expected=(409,))
    dh_snap = extract_exec(dh1)
    st_ver = int(dh_snap["stageVersion"])
    hold_id = dh_snap.get("activeHoldId")
    print(f"G3_HOLD_AUTHORIZED exec={exec_id} stage={dh_snap.get('stage')} holdId={hold_id} v={st_ver}")

    # Step 2 Auth: CONFIRM challenge -> ACCEPT + replay
    conf_opt_id = (dh_snap.get("options") or [{}])[0].get("optionId") or hold_id or opt0_id
    _, ch_c, _ = req("POST", f"/api/tenants/{tid}/agent-executions/{exec_id}/challenges",
                     {"expectedStageVersion": st_ver, "action": "CONFIRM", "optionId": conf_opt_id},
                     token=tok_pe, headers={"Idempotency-Key": str(uuid.uuid4())}, expected=(200, 201))
    ch_c_obj = extract_challenge(ch_c)
    ch_c_id, ch_c_dig = ch_c_obj["challengeId"], ch_c_obj["viewDigest"]
    st_ver = int(ch_c_obj.get("stageVersion", st_ver))
    dc_key = str(uuid.uuid4())
    _, dc1, _ = req("POST", f"/api/tenants/{tid}/agent-executions/{exec_id}/decisions",
                    {"expectedStageVersion": st_ver, "challengeId": ch_c_id, "viewDigest": ch_c_dig, "decision": "ACCEPT"},
                    token=tok_pe, headers={"Idempotency-Key": dc_key}, expected=(200, 201))
    _, dc2, _ = req("POST", f"/api/tenants/{tid}/agent-executions/{exec_id}/decisions",
                    {"expectedStageVersion": st_ver, "challengeId": ch_c_id, "viewDigest": ch_c_dig, "decision": "ACCEPT"},
                    token=tok_pe, headers={"Idempotency-Key": dc_key}, expected=(200,))
    dc_snap = extract_exec(dc1)
    appt_id = dc_snap.get("bookedAppointmentId")
    st_ver = int(dc_snap["stageVersion"])
    print(f"G3_CONFIRM_AUTHORIZED exec={exec_id} stage={dc_snap.get('stage')} apptId={appt_id} v={st_ver}")

    # Ordinary form cross-check
    _, ord_appt, _ = req("GET", f"/api/tenants/{tid}/appointments/{appt_id}", token=tok_pe)
    assert ord_appt["status"] == "CONFIRMED", f"ordinary GET appt mismatch: {ord_appt}"

    # Cross-check ordinary booking-operations/{type} using real CONFIRM idempotency_key from operation_receipt
    sql = (f"SET search_path TO medslot; "
           f"SELECT idempotency_key FROM operation_receipt "
           f"WHERE tenant_id='{tid}' AND operation_type='CONFIRM' AND hold_id='{hold_id}' "
           f"ORDER BY created_at DESC LIMIT 1;")
    pr = subprocess.run(
        ["docker", "exec", "-i", "medslot-a-postgres-1",
         "psql", "-U", "medslot", "-d", "ms_int_20261229_int01", "-t", "-A", "-v", "ON_ERROR_STOP=1"],
        input=sql, text=True, capture_output=True, check=True,
    )
    confirm_idem_key = [ln.strip() for ln in pr.stdout.splitlines() if ln.strip() and ln.strip() != "SET"][0]
    _, ops_res, _ = req("GET", f"/api/tenants/{tid}/booking-operations/CONFIRM",
                        token=tok_pe, headers={"Idempotency-Key": confirm_idem_key})
    ops_dump = json.dumps(ops_res, ensure_ascii=False)
    assert appt_id in ops_dump, f"booking-operations/CONFIRM missing appt_id={appt_id}: {ops_dump[:500]}"
    print(f"G3_ORDINARY_APPT_AND_OPS_OK appt={appt_id} status={ord_appt['status']} receipt_key={confirm_idem_key[:8]}...")

    # F13-10: STOP execution MUST NOT cancel committed appointment!
    _, stop_res, _ = req("POST", f"/api/tenants/{tid}/agent-executions/{exec_id}/controls",
                         {"expectedStageVersion": st_ver, "action": "STOP"},
                         token=tok_pe, headers={"Idempotency-Key": str(uuid.uuid4())}, expected=(200, 409))
    _, ord_appt_after_stop, _ = req("GET", f"/api/tenants/{tid}/appointments/{appt_id}", token=tok_pe)
    assert ord_appt_after_stop["status"] == "CONFIRMED", f"STOP cancelled appointment! {ord_appt_after_stop}"
    print(f"G3_F13_10_STOP_PRESERVED_APPT=OK appt={appt_id} status={ord_appt_after_stop['status']}")

    # Third-party race invalidates open CREATE_HOLD challenge!
    uc = setup_unit_with_consumable(tid, tok_a, dept_id, "gr", tag, day_c, [("09:00", "09:10")], cons_qty=5, today_local=today_local)
    exc = add_exam_to_unit(tid, tok_a, dept_id, uc, "gr", tag, today_local, cons_qty=1, duration_sec=600)
    oid_r = str(uuid.uuid4())
    req("POST", f"/api/tenants/{tid}/exam-orders",
        {"id": oid_r, "patientId": pe["id"], "items": [{"id": str(uuid.uuid4()), "examItemId": exc, "prerequisiteItemIds": []}]},
        token=tok_a, expected=(201,))
    _, rr_ro, _ = req("POST", f"/api/tenants/{tid}/agent-runs",
                      {"orderId": oid_r, "utterance": f"必须{day_c}10点前完成"},
                      token=tok_pe, headers={"Idempotency-Key": str(uuid.uuid4())}, expected=(200, 201, 202))
    rr_snap = poll_run(tid, tok_pe, rr_ro["run"]["runId"], {"TRIAL_READY", "WAITING_USER", "PROVEN_INFEASIBLE"})
    _, rb_exec, _ = req("POST", f"/api/tenants/{tid}/agent-executions/bookings",
                        {"sourceRunId": rr_snap["runId"], "expectedRunVersion": int(rr_snap["runVersion"])},
                        token=tok_pe, headers={"Idempotency-Key": str(uuid.uuid4())}, expected=(200, 201))
    re_s = extract_exec(rb_exec)
    re_id, re_v, re_opt = re_s["executionId"], int(re_s["stageVersion"]), re_s["options"][0]["optionId"]
    _, r_ch, _ = req("POST", f"/api/tenants/{tid}/agent-executions/{re_id}/challenges",
                     {"expectedStageVersion": re_v, "action": "CREATE_HOLD", "optionId": re_opt},
                     token=tok_pe, headers={"Idempotency-Key": str(uuid.uuid4())}, expected=(200, 201))
    r_ch_o = extract_challenge(r_ch)
    # Q5 snatches the ONLY slot via ordinary booking!
    q_won = ordinary_book(tid, tok_a, tok_qe, qe["id"], [exc], day_c, "09:00", "09:10")
    # Now P5 tries to ACCEPT the stale challenge -> MUST reject cleanly (zero oversell!)
    s_race, race_res, _ = req("POST", f"/api/tenants/{tid}/agent-executions/{re_id}/decisions",
                              {"expectedStageVersion": int(r_ch_o.get("stageVersion", re_v)),
                               "challengeId": r_ch_o["challengeId"], "viewDigest": r_ch_o["viewDigest"], "decision": "ACCEPT"},
                              token=tok_pe, headers={"Idempotency-Key": str(uuid.uuid4())}, expected=(200, 409))
    race_ex = extract_exec(race_res) if isinstance(race_res, dict) else {}
    assert s_race == 409 or not race_ex.get("activeHoldId"), f"race allowed double-hold! s={s_race} res={race_res}"
    print(f"G3_THIRD_PARTY_RACE_BLOCKED_OK q_appt={q_won['appointmentId']} p_status={s_race} p_stage={race_ex.get('stage')}")

    # ==================== GROUP 4: AGENT CHANGE (AMBIGUOUS, REJECT, RESCHEDULE, CANCEL) ====================
    print("\n--- GROUP 4: AGENT CHANGES ---")
    ud = setup_unit_with_consumable(tid, tok_a, dept_id, "gd", tag, day_d, [("09:00", "11:00")], cons_qty=10, today_local=today_local)
    exd1 = add_exam_to_unit(tid, tok_a, dept_id, ud, "d1", tag, today_local, cons_qty=1, duration_sec=600)
    exd2 = add_exam_to_unit(tid, tok_a, dept_id, ud, "d2", tag, today_local, cons_qty=1, duration_sec=600)

    # 4.1 Ambiguous / partial cancel on 2-item ordinary appointment -> NEEDS_CLARIFICATION
    b_multi = ordinary_book(tid, tok_a, tok_pe, pe["id"], [exd1, exd2], day_d, "09:00", "09:30")
    _, amb_res, _ = req("POST", f"/api/tenants/{tid}/agent-executions/changes",
                        {"appointmentId": b_multi["appointmentId"], "expectedAppointmentVersion": 1,
                         "utterance": "帮我取消其中一项检查"},
                        token=tok_pe, headers={"Idempotency-Key": str(uuid.uuid4())}, expected=(200, 201, 400, 409))
    _, b_multi_check, _ = req("GET", f"/api/tenants/{tid}/appointments/{b_multi['appointmentId']}", token=tok_pe)
    assert b_multi_check["status"] == "CONFIRMED" and int(b_multi_check["version"]) == 1
    print(f"G4_AMBIGUOUS_PARTIAL_CANCEL_SAFE_OK appt_still_v1=OK stage={extract_exec(amb_res).get('stage') if isinstance(amb_res, dict) else amb_res}")

    # 4.2 Explicit-auth RESCHEDULE: first REJECT (zero change), then ACCEPT (atomic update + correction_of)
    b_chg = ordinary_book(tid, tok_a, tok_pe, pe["id"], [exd1], day_d, "09:40", "09:50")
    chg_appt_id = b_chg["appointmentId"]
    chg_task0 = b_chg["appointment"]["tasks"][0]
    chg_task_id = chg_task0.get("taskId") or chg_task0.get("id")
    wk_names = ["周一", "周二", "周三", "周四", "周五", "周六", "周日"]
    wk_d = wk_names[datetime.fromisoformat(day_d).weekday()]
    # REJECT flow
    _, chg_rj, _ = req("POST", f"/api/tenants/{tid}/agent-executions/changes",
                       {"appointmentId": chg_appt_id, "expectedAppointmentVersion": 1,
                        "utterance": f"把全部检查改约到{wk_d}上午",
                        "targetTaskIds": [chg_task_id]},
                       token=tok_pe, headers={"Idempotency-Key": str(uuid.uuid4())}, expected=(200, 201))
    rj_s = extract_exec(chg_rj)
    assert rj_s.get("options"), f"RESCHEDULE REJECT prep returned no options: {json.dumps(rj_s, ensure_ascii=False)[:600]}"
    rj_id, rj_v, rj_opt = rj_s["executionId"], int(rj_s["stageVersion"]), rj_s["options"][0]["optionId"]
    _, rj_ch, _ = req("POST", f"/api/tenants/{tid}/agent-executions/{rj_id}/challenges",
                      {"expectedStageVersion": rj_v, "action": "RESCHEDULE", "optionId": rj_opt},
                      token=tok_pe, headers={"Idempotency-Key": str(uuid.uuid4())}, expected=(200, 201))
    rj_co = extract_challenge(rj_ch)
    req("POST", f"/api/tenants/{tid}/agent-executions/{rj_id}/decisions",
        {"expectedStageVersion": int(rj_co.get("stageVersion", rj_v)),
         "challengeId": rj_co["challengeId"], "viewDigest": rj_co["viewDigest"], "decision": "REJECT"},
        token=tok_pe, headers={"Idempotency-Key": str(uuid.uuid4())})
    _, appt_after_rj, _ = req("GET", f"/api/tenants/{tid}/appointments/{chg_appt_id}", token=tok_pe)
    assert int(appt_after_rj["version"]) == 1, f"REJECT modified appointment! {appt_after_rj}"
    print(f"G4_CHANGE_REJECT_ZERO_MUTATION_OK appt={chg_appt_id} v=1")

    # ACCEPT reschedule flow
    _, chg_ok, _ = req("POST", f"/api/tenants/{tid}/agent-executions/changes",
                       {"appointmentId": chg_appt_id, "expectedAppointmentVersion": 1,
                        "utterance": f"把全部检查改约到{wk_d}上午",
                        "targetTaskIds": [chg_task_id]},
                       token=tok_pe, headers={"Idempotency-Key": str(uuid.uuid4())}, expected=(200, 201))
    ok_s = extract_exec(chg_ok)
    assert ok_s.get("options"), f"RESCHEDULE ACCEPT prep returned no options: {json.dumps(ok_s, ensure_ascii=False)[:600]}"
    ok_id, ok_v, ok_opt = ok_s["executionId"], int(ok_s["stageVersion"]), ok_s["options"][0]["optionId"]
    _, ok_ch, _ = req("POST", f"/api/tenants/{tid}/agent-executions/{ok_id}/challenges",
                      {"expectedStageVersion": ok_v, "action": "RESCHEDULE", "optionId": ok_opt},
                      token=tok_pe, headers={"Idempotency-Key": str(uuid.uuid4())}, expected=(200, 201))
    ok_co = extract_challenge(ok_ch)
    req("POST", f"/api/tenants/{tid}/agent-executions/{ok_id}/decisions",
        {"expectedStageVersion": int(ok_co.get("stageVersion", ok_v)),
         "challengeId": ok_co["challengeId"], "viewDigest": ok_co["viewDigest"], "decision": "ACCEPT"},
        token=tok_pe, headers={"Idempotency-Key": str(uuid.uuid4())})
    _, appt_after_rs, _ = req("GET", f"/api/tenants/{tid}/appointments/{chg_appt_id}", token=tok_pe)
    assert int(appt_after_rs["version"]) == 2, f"expected v2 after agent reschedule: {appt_after_rs}"
    print(f"G4_CHANGE_RESCHEDULE_OK appt={chg_appt_id} v=2 newStart={appt_after_rs['tasks'][0]['serviceStart']}")

    # 4.3 Explicit-auth CANCEL flow
    _, chg_can, _ = req("POST", f"/api/tenants/{tid}/agent-executions/changes",
                        {"appointmentId": chg_appt_id, "expectedAppointmentVersion": 2,
                         "utterance": "取消全部预约"},
                        token=tok_pe, headers={"Idempotency-Key": str(uuid.uuid4())}, expected=(200, 201))
    cn_s = extract_exec(chg_can)
    assert cn_s.get("options"), f"CANCEL prep returned no options: {json.dumps(cn_s, ensure_ascii=False)[:600]}"
    cn_id, cn_v, cn_opt = cn_s["executionId"], int(cn_s["stageVersion"]), cn_s["options"][0]["optionId"]
    _, cn_ch, _ = req("POST", f"/api/tenants/{tid}/agent-executions/{cn_id}/challenges",
                      {"expectedStageVersion": cn_v, "action": "CANCEL", "optionId": cn_opt},
                      token=tok_pe, headers={"Idempotency-Key": str(uuid.uuid4())}, expected=(200, 201))
    cn_co = extract_challenge(cn_ch)
    req("POST", f"/api/tenants/{tid}/agent-executions/{cn_id}/decisions",
        {"expectedStageVersion": int(cn_co.get("stageVersion", cn_v)),
         "challengeId": cn_co["challengeId"], "viewDigest": cn_co["viewDigest"], "decision": "ACCEPT"},
        token=tok_pe, headers={"Idempotency-Key": str(uuid.uuid4())})
    _, appt_after_cn, _ = req("GET", f"/api/tenants/{tid}/appointments/{chg_appt_id}", token=tok_pe)
    assert appt_after_cn["status"] == "CANCELLED", f"expected CANCELLED: {appt_after_cn}"
    print(f"G4_CHANGE_CANCEL_OK appt={chg_appt_id} status={appt_after_cn['status']}")

    # Save state for Part 2 (post-restart RECOVER + tombstone non-revival!)
    p5_sec = json.loads((REPO / "deploy/.secrets/int05_actors.json").read_text(encoding="utf-8"))
    (REPO / "deploy/.secrets/int05_exec_state.json").write_text(json.dumps({
        "peToken": tok_pe,
        "p5Token": p5_sec["p5"]["token"],
        "execId": exec_id, "apptId": appt_id,
        "reschedExecId": ok_id, "cancelExecId": cn_id,
    }, indent=2), encoding="utf-8")

    out = {
        "tag": tag, "dayB": day_b, "dayC": day_c, "dayD": day_d,
        "bookingExecId": exec_id, "bookingApptId": appt_id, "bookingHoldId": hold_id,
        "bookingConsumableId": ub["consumableId"], "raceQApptId": q_won["appointmentId"],
        "raceExecId": re_id, "multiApptId": b_multi["appointmentId"],
        "changeApptId": chg_appt_id, "changeRejectExecId": rj_id,
        "changeReschedExecId": ok_id, "changeCancelExecId": cn_id,
        "changeConsumableId": ud["consumableId"],
    }
    (OUT_DIR / "g3-g4-state.json").write_text(json.dumps(out, indent=2), encoding="utf-8")
    print("=== D-INT-05 GROUPS 3 & 4 PART 1 ALL PASS ===")


def part2_after_restart() -> None:
    tid = STATE02["tenantAId"]
    sec = json.loads((REPO / "deploy/.secrets/int05_exec_state.json").read_text(encoding="utf-8"))
    # 1. Verify revoked preference did NOT revive after server restart!
    _, pref_now, _ = req("GET", f"/api/tenants/{tid}/preferences/time-of-day", token=sec["p5Token"])
    assert pref_now["state"] == "REVOKED" and pref_now["value"] is None and int(pref_now["version"]) >= 2, f"tombstone revived! {pref_now}"
    print(f"POST_RESTART_PREF_TOMBSTONE_OK state={pref_now['state']} v={pref_now['version']} value={pref_now['value']}")

    # 2. Verify GET & RECOVER on committed execution after server restart (dupCommits=0)
    _, ex_now, _ = req("GET", f"/api/tenants/{tid}/agent-executions/{sec['execId']}", token=sec["peToken"])
    s_rec, rec_res, _ = req("POST", f"/api/tenants/{tid}/agent-executions/{sec['execId']}/controls",
                            {"expectedStageVersion": int(ex_now["stageVersion"]), "action": "RECOVER"},
                            token=sec["peToken"], headers={"Idempotency-Key": str(uuid.uuid4())}, expected=(200, 409))
    _, ord_appt, _ = req("GET", f"/api/tenants/{tid}/appointments/{sec['apptId']}", token=sec["peToken"])
    assert ord_appt["status"] == "CONFIRMED"
    print(f"POST_RESTART_RECOVER_OK exec={sec['execId']} stage={ex_now.get('stage')} recover_http={s_rec} appt={ord_appt['status']}")
    print("=== D-INT-05 POST-RESTART CHECKS ALL PASS ===")


if __name__ == "__main__":
    mode = sys.argv[1] if len(sys.argv) > 1 else "part1"
    if mode == "part1":
        part1()
    elif mode == "part2":
        part2_after_restart()
    else:
        raise ValueError(mode)
