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
ACTORS = json.loads((REPO / "deploy/.secrets/int04_actors.json").read_text(encoding="utf-8"))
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
        raise AssertionError(f"{method} {path} expected {expected} got {status}: {str(parsed)[:600]}")
    return status, parsed, rh


def login(username: str, password: str) -> str:
    _, res, _ = req("POST", "/api/auth/login", {"tenantKey": CREDS["tenantAKey"], "username": username, "password": password})
    return res["token"]


def iso_utc(day_str: str, hhmm: str) -> str:
    return datetime.fromisoformat(f"{day_str}T{hhmm}:00+08:00").astimezone(timezone.utc).strftime("%Y-%m-%dT%H:%M:%SZ")


def make_staff_res(tid: str, tok_a: str, dept_id: str, suffix: str, tag: str) -> dict[str, Any]:
    _, st, _ = req("POST", f"/api/tenants/{tid}/departments/{dept_id}/staff",
                   {"code": f"i4rs-{suffix}-{tag}", "name": f"技师{suffix}"}, token=tok_a, expected=(201,))
    _, sr, _ = req("POST", f"/api/tenants/{tid}/departments/{dept_id}/staff/{st['id']}/resource",
                   {"kind": "TECHNICIAN"}, token=tok_a, expected=(201,))
    return {"staffId": st["id"], "staffResId": sr["id"], "staffResVersion": int(sr["version"])}


def make_unit(tid: str, tok_a: str, dept_id: str, suffix: str, tag: str, cap: str,
              day_str: str, start_hhmm: str, end_hhmm: str, quota_cap: int = 20) -> dict[str, Any]:
    st = make_staff_res(tid, tok_a, dept_id, suffix, tag)
    _, eq, _ = req("POST", f"/api/tenants/{tid}/departments/{dept_id}/equipment",
                   {"code": f"i4re-{suffix}-{tag}", "name": f"设备{suffix}", "typeCode": cap}, token=tok_a, expected=(201,))
    _, eqc, _ = req("PUT", f"/api/tenants/{tid}/departments/{dept_id}/equipment/{eq['id']}/capabilities",
                    {"expectedVersion": int(eq["version"]), "codes": [cap]}, token=tok_a)
    _, rm, _ = req("POST", f"/api/tenants/{tid}/departments/{dept_id}/rooms",
                   {"code": f"i4rr-{suffix}-{tag}", "name": f"房间{suffix}"}, token=tok_a, expected=(201,))
    _, rme, _ = req("PUT", f"/api/tenants/{tid}/departments/{dept_id}/rooms/{rm['id']}/compatible-equipment",
                    {"expectedVersion": int(rm["version"]), "equipmentIds": [eq["id"]]}, token=tok_a)
    ev, rv, sv = int(eqc["version"]), int(rme["version"]), st["staffResVersion"]
    for k, rid, ver in [("EQUIPMENT", eq["id"], ev), ("ROOM", rm["id"], rv), ("STAFF", st["staffResId"], sv)]:
        _, cv, _ = req("PUT", f"/api/tenants/{tid}/resources/{k}/{rid}/capacity",
                       {"expectedVersion": ver, "unitCount": 1}, token=tok_a)
        _, cal, _ = req("PUT", f"/api/tenants/{tid}/resources/{k}/{rid}/calendar/{day_str}",
                        {"expectedVersion": int(cv["version"]), "zoneId": "Asia/Shanghai",
                         "openWindows": [{"start": iso_utc(day_str, start_hhmm), "end": iso_utc(day_str, end_hhmm)}], "breaks": []}, token=tok_a)
        req("PUT", f"/api/tenants/{tid}/resources/{k}/{rid}/daily-quotas/{day_str}",
            {"expectedVersion": 0, "zoneId": "Asia/Shanghai", "generalCapacity": quota_cap, "reservedCapacity": 0}, token=tok_a)
        if k == "EQUIPMENT": ev = int(cal["version"])
        elif k == "ROOM": rv = int(cal["version"])
        else: sv = int(cal["version"])
    return {
        "cap": cap, "staffId": st["staffId"], "staffResId": st["staffResId"], "staffResVersion": sv,
        "equipmentId": eq["id"], "equipmentVersion": ev, "roomId": rm["id"], "roomVersion": rv,
    }


def make_consumable(tid: str, tok_a: str, dept_id: str, suffix: str, tag: str, initial_qty: int, day_str: str) -> str:
    cid = str(uuid.uuid4())
    req("POST", f"/api/tenants/{tid}/consumables",
        {"id": cid, "departmentId": dept_id, "code": f"i4rc-{suffix}-{tag}", "name": f"耗材{suffix}",
         "quantityUnit": "unit", "initialQuantity": initial_qty}, token=tok_a, expected=(201,))
    req("PUT", f"/api/tenants/{tid}/resources/CONSUMABLE/{cid}/daily-quotas/{day_str}",
        {"expectedVersion": 0, "zoneId": "Asia/Shanghai", "generalCapacity": 20, "reservedCapacity": 0}, token=tok_a)
    return cid


def book_on(tid: str, tok_a: str, tok_pat: str, pat_id: str, exam_id: str, day_str: str, s_hhmm: str, e_hhmm: str,
            req_eq_id: Optional[str] = None) -> dict[str, Any]:
    oid, item_id = str(uuid.uuid4()), str(uuid.uuid4())
    req("POST", f"/api/tenants/{tid}/exam-orders",
        {"id": oid, "patientId": pat_id, "items": [{"id": item_id, "examItemId": exam_id, "prerequisiteItemIds": []}]},
        token=tok_a, expected=(201,))
    body: dict[str, Any] = {
        "expectedRevision": 1, "windowStart": iso_utc(day_str, s_hhmm), "windowEnd": iso_utc(day_str, e_hhmm), "topK": 1,
    }
    if req_eq_id:
        body["constraints"] = {"requiredEquipmentIds": {item_id: [req_eq_id]}}
    _, pr, _ = req("POST", f"/api/tenants/{tid}/exam-orders/{oid}/plans", body, token=tok_pat)
    assert pr["status"] == "FEASIBLE" and pr["plans"], f"no plan: {pr}"
    p0 = pr["plans"][0]
    _, hr, _ = req("POST", f"/api/tenants/{tid}/holds",
                   {"planId": p0["planId"], "planDigest": p0["planDigest"]},
                   token=tok_pat, headers={"Idempotency-Key": str(uuid.uuid4())}, expected=(201,))
    _, cr, _ = req("POST", f"/api/tenants/{tid}/holds/{hr['holdId']}/confirm",
                   {"expectedHoldVersion": int(hr.get("holdVersion", hr.get("version", 1))), "planDigest": p0["planDigest"]},
                   token=tok_pat, headers={"Idempotency-Key": str(uuid.uuid4())}, expected=(201,))
    _, appt, _ = req("GET", f"/api/tenants/{tid}/appointments/{cr['appointmentId']}", token=tok_pat)
    return {"orderId": oid, "itemId": item_id, "appointmentId": cr["appointmentId"], "appointment": appt, "plan": p0}


def poll_incident_ready(tid: str, tok_op: str, inc_id: str, timeout_sec: int = 30) -> dict[str, Any]:
    deadline = time.time() + timeout_sec
    last = None
    while time.time() < deadline:
        _, det, _ = req("GET", f"/api/tenants/{tid}/incidents/{inc_id}?impactLimit=20", token=tok_op)
        last = det
        if det.get("groupStatus") in ("READY", "ANALYZED", "INPUT_READY") and det.get("workState") in ("SUCCEEDED", "COMPLETED", "DONE", "READY"):
            return det
        if det.get("impacts") and len(det["impacts"]) >= 2 and not det.get("inputStale"):
            return det
        time.sleep(0.8)
    raise AssertionError(f"incident {inc_id} analysis not ready: {json.dumps(last, ensure_ascii=False)[:800]}")


def poll_recovery_job(tid: str, tok_op: str, inc_id: str, job_id: str, timeout_sec: int = 45) -> dict[str, Any]:
    deadline = time.time() + timeout_sec
    last = None
    while time.time() < deadline:
        _, jd, _ = req("GET", f"/api/tenants/{tid}/incidents/{inc_id}/recovery-plans/{job_id}", token=tok_op)
        last = jd
        if jd.get("state") in ("READY", "SUCCEEDED", "COMPLETED", "PARTIAL", "MANUAL_REQUIRED", "FAILED", "INFEASIBLE", "NO_FEASIBLE_PLAN", "UNKNOWN"):
            return jd
        time.sleep(1.0)
    raise AssertionError(f"recovery job {job_id} did not finish: {json.dumps(last, ensure_ascii=False)[:800]}")


def make_patient(tid: str, tok_a: str, code: str, name: str) -> dict[str, str]:
    _, pat, _ = req("POST", f"/api/tenants/{tid}/patients", {"code": code, "name": name}, token=tok_a, expected=(201,))
    uname = f"u_{code}"
    pw = "Syn4R-" + uuid.uuid4().hex[:14]
    req("POST", f"/api/tenants/{tid}/patients/{pat['id']}/account", {"username": uname, "password": pw}, token=tok_a, expected=(201,))
    return {"id": pat["id"], "token": login(uname, pw), "code": code}


def main() -> None:
    tid = STATE02["tenantAId"]
    dept_id = STATE02["departmentId"]
    tag = uuid.uuid4().hex[:6]
    today_local = datetime.now(SHANGHAI).date()
    day_r = (today_local + timedelta(days=14)).isoformat()

    tok_a = login(CREDS["adminAUser"], CREDS["adminAPass"])
    p_obj = make_patient(tid, tok_a, f"i4rp-{tag}", f"恢复患者P-{tag}")
    q_obj = make_patient(tid, tok_a, f"i4rq-{tag}", f"恢复患者Q-{tag}")
    pat_p_id, tok_p = p_obj["id"], p_obj["token"]
    pat_q_id, tok_q = q_obj["id"], q_obj["token"]
    tok_op1 = login(ACTORS["op1"]["username"], ACTORS["op1"]["password"])
    tok_op2 = login(ACTORS["op2"]["username"], ACTORS["op2"]["password"])

    print(f"=== D-INT-04 GROUPS 2 & 3 START tag={tag} day={day_r} ===")

    # Dedicated dual-unit scenario: EQ1 opens 09:00-11:00, EQ2 opens 09:40-11:00 (so P & Q naturally land on EQ1
    # WITHOUT pinning requiredEquipmentIds=[EQ1], leaving EQ2 as a 100% legal hard-constraint-safe recovery target!)
    cap = f"c4rec{tag}"[:16].lower()
    u1 = make_unit(tid, tok_a, dept_id, "eq1", tag, cap, day_r, "09:00", "11:00", quota_cap=20)
    u2 = make_unit(tid, tok_a, dept_id, "eq2", tag, cap, day_r, "09:40", "11:00", quota_cap=20)
    cons_id = make_consumable(tid, tok_a, dept_id, "rec", tag, initial_qty=10, day_str=day_r)

    _, ex, _ = req("POST", f"/api/tenants/{tid}/exam-items",
                   {"code": f"i4rx-{tag}", "name": "事故恢复检查", "categoryCode": "imaging", "description": "INT-04 G2/G3"},
                   token=tok_a, expected=(201,))
    eid, ev = ex["id"], int(ex["version"])
    for u in (u1, u2):
        req("PUT", f"/api/tenants/{tid}/departments/{dept_id}/rooms/{u['roomId']}/supported-exam-items",
            {"expectedVersion": u["roomVersion"], "examItemIds": [eid]}, token=tok_a)
        req("PUT", f"/api/tenants/{tid}/departments/{dept_id}/staff/{u['staffId']}/resource/qualifications",
            {"expectedVersion": u["staffResVersion"], "examItemIds": [eid], "equipmentIds": [u["equipmentId"]]}, token=tok_a)
    _, r, _ = req("PUT", f"/api/tenants/{tid}/exam-items/{eid}/service-duration",
                  {"expectedVersion": ev, "serviceDurationSeconds": 600}, token=tok_a); ev = int(r["version"])
    _, r, _ = req("PUT", f"/api/tenants/{tid}/exam-items/{eid}/occupation-offsets",
                  {"expectedVersion": ev, "offsets": [
                      {"resourceKind": k, "beforeSeconds": 0, "afterSeconds": 0}
                      for k in ("EQUIPMENT", "ROOM", "STAFF", "PATIENT")
                  ]}, token=tok_a); ev = int(r["version"])
    _, r, _ = req("PUT", f"/api/tenants/{tid}/exam-items/{eid}/resource-requirements",
                  {"expectedVersion": ev, "roomQuantity": 1,
                   "equipment": [{"capabilityCode": cap, "quantity": 1}],
                   "staff": [{"kind": "TECHNICIAN", "quantity": 1}]}, token=tok_a); ev = int(r["version"])
    _, r, _ = req("PUT", f"/api/tenants/{tid}/exam-items/{eid}/consumables",
                  {"expectedVersion": ev, "needs": [{"consumableId": cons_id, "quantity": 1}]}, token=tok_a); ev = int(r["version"])
    _, r, _ = req("PUT", f"/api/tenants/{tid}/exam-items/{eid}/resource-policy",
                  {"expectedVersion": ev, "combinations": [
                      {"id": str(uuid.uuid4()), "equipmentIds": [u1["equipmentId"]], "staffResourceIds": [u1["staffResId"]], "roomIds": [u1["roomId"]]},
                      {"id": str(uuid.uuid4()), "equipmentIds": [u2["equipmentId"]], "staffResourceIds": [u2["staffResId"]], "roomIds": [u2["roomId"]]},
                  ], "substitutions": []}, token=tok_a); ev = int(r["version"])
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
                  }}, token=tok_a); ev = int(r["version"])
    req("POST", f"/api/tenants/{tid}/exam-items/{eid}/rules",
        {"expectedVersion": ev, "changeReason": "D-INT-04 G2/G3 publish"}, token=tok_a, expected=(201,))

    # Book P (09:00-09:10) and Q (09:20-09:30) naturally on EQ1 (NO requiredEquipmentIds pin!)
    bp = book_on(tid, tok_a, tok_p, pat_p_id, eid, day_r, "09:00", "09:10")
    bq = book_on(tid, tok_a, tok_q, pat_q_id, eid, day_r, "09:20", "09:30")
    print(f"G2_BOOKED_ON_EQ1 apptP={bp['appointmentId']} apptQ={bq['appointmentId']} eq1={u1['equipmentId']} eq2={u2['equipmentId']}")

    # Prepare an extra unconfirmed plan on EQ1 BEFORE reporting incident to test immediate hold block (INV-06)!
    ord_blk = str(uuid.uuid4())
    it_blk = str(uuid.uuid4())
    req("POST", f"/api/tenants/{tid}/exam-orders",
        {"id": ord_blk, "patientId": pat_p_id, "items": [{"id": it_blk, "examItemId": eid, "prerequisiteItemIds": []}]},
        token=tok_a, expected=(201,))
    _, pr_blk, _ = req("POST", f"/api/tenants/{tid}/exam-orders/{ord_blk}/plans",
                       {"expectedRevision": 1, "windowStart": iso_utc(day_r, "10:00"), "windowEnd": iso_utc(day_r, "10:10"), "topK": 1,
                        "constraints": {"requiredEquipmentIds": {it_blk: [u1["equipmentId"]]}}}, token=tok_p)
    assert pr_blk["plans"]
    blk_plan = pr_blk["plans"][0]

    # ---------- GROUP 2: REPORT INCIDENT, IMMEDIATE BLOCK, IMPACT, LINUX CP-SAT SOLVE + SSE ----------
    # PATIENT 403 on POST /incidents
    inc_body = {
        "kind": "EQUIPMENT_FAILURE", "resourceKind": "EQUIPMENT", "resourceId": u1["equipmentId"],
        "effectiveFrom": iso_utc(day_r, "08:50"), "effectiveTo": iso_utc(day_r, "11:10"),
        "reason": "INT-04 EQ1 planned outage simulation",
    }
    req("POST", f"/api/tenants/{tid}/incidents", inc_body, token=tok_p,
        headers={"Idempotency-Key": str(uuid.uuid4())}, expected=(403,))

    inc_key = str(uuid.uuid4())
    s_inc, inc_res, _ = req("POST", f"/api/tenants/{tid}/incidents", inc_body, token=tok_op1,
                            headers={"Idempotency-Key": inc_key}, expected=(201,))
    inc_id = inc_res["incidentId"]
    # Same-key replay -> returns same incidentId (200 or original 201)
    _, inc_rep, _ = req("POST", f"/api/tenants/{tid}/incidents", inc_body, token=tok_op1,
                        headers={"Idempotency-Key": inc_key}, expected=(200, 201))
    assert inc_rep["incidentId"] == inc_id, f"replay returned different incident: {inc_rep}"
    print(f"G2_INCIDENT_REPORTED inc={inc_id} status={s_inc} replay_id_match=OK")

    # INV-06: Immediate blocking BEFORE recovery solve completes!
    _, saf_eq1, _ = req("GET", f"/api/tenants/{tid}/resources/EQUIPMENT/{u1['equipmentId']}/safety", token=tok_a)
    eq1_st = saf_eq1.get("operatingStatus") or saf_eq1.get("status")
    assert eq1_st == "UNAVAILABLE", f"EQ1 should be UNAVAILABLE immediately: {saf_eq1}"
    req("POST", f"/api/tenants/{tid}/holds",
        {"planId": blk_plan["planId"], "planDigest": blk_plan["planDigest"]},
        token=tok_p, headers={"Idempotency-Key": str(uuid.uuid4())}, expected=(409,))
    print("G2_INV06_IMMEDIATE_BLOCK_OK eq1=UNAVAILABLE hold_rejected=409")

    # GET /incidents list & poll GET /incidents/{id} until background worker finishes impact analysis
    _, inc_list, _ = req("GET", f"/api/tenants/{tid}/incidents?limit=20", token=tok_op1)
    assert any(x["incidentId"] == inc_id for x in inc_list["items"]), f"incident missing in list: {inc_list}"
    inc_det = poll_incident_ready(tid, tok_op1, inc_id, timeout_sec=35)
    gen = int(inc_det.get("groupGeneration", inc_det.get("generation", 1)))
    print(f"G2_IMPACT_ANALYZED gen={gen} groupStatus={inc_det.get('groupStatus')} workState={inc_det.get('workState')}")

    # Request recovery plans (Linux Docker OR-Tools CP-SAT!)
    _, rp_req, _ = req("POST", f"/api/tenants/{tid}/incidents/{inc_id}/recovery-plans",
                       {"expectedGeneration": gen}, token=tok_op1,
                       headers={"Idempotency-Key": str(uuid.uuid4())}, expected=(202,))
    job_id = rp_req["jobId"]
    jd = poll_recovery_job(tid, tok_op1, inc_id, job_id, timeout_sec=60)
    print(f"G2_RECOVERY_JOB_DONE job={job_id} state={jd.get('state')} eff={jd.get('effectiveState')} plans={len(jd.get('plans') or [])} proof={jd.get('proofLevel')} statusReason={jd.get('statusReason')}")
    assert jd.get("plans"), f"expected feasible recovery plans: {json.dumps(jd, ensure_ascii=False)[:800]}"
    assert "CPSAT" in str(jd.get("proofLevel", "")), f"expected real Linux CP-SAT proofLevel: {jd.get('proofLevel')}"
    plan0 = jd["plans"][0]
    plan_id, plan_dig = plan0["planId"], plan0["planDigest"]

    # SSE progress stream + Last-Event-ID 204 + PATIENT 403
    req("GET", f"/api/tenants/{tid}/incidents/{inc_id}/recovery-plans/{job_id}/events",
        token=tok_p, headers={"Accept": "text/event-stream"}, expected=(403,))
    _, sse_raw, _ = req("GET", f"/api/tenants/{tid}/incidents/{inc_id}/recovery-plans/{job_id}/events",
                        token=tok_op1, headers={"Accept": "text/event-stream"}, expected=(200,))
    ids = [ln.split(":", 1)[1].strip() for ln in sse_raw.splitlines() if ln.startswith("id:")]
    assert ids, f"expected SSE frames: {sse_raw[:300]}"
    req("GET", f"/api/tenants/{tid}/incidents/{inc_id}/recovery-plans/{job_id}/events",
        token=tok_op1, headers={"Accept": "text/event-stream", "Last-Event-ID": ids[-1]}, expected=(204,))
    print(f"G2_SSE_OK frames={len(ids)} first={ids[0]} last={ids[-1]} catchup=204 p403=OK")

    # ---------- GROUP 3: DUAL APPROVAL, PATIENT CONSENT, REJECT, FACT-DRIFT INV-09, ATOMIC PUBLISH ----------
    # Submit Review #1 -> uses plans[0], test op1 self-approve 409, op2 APPROVE, missing-consent commit 409, patient P DECLINE -> commit 409
    def submit_rev(p_obj, j_id=job_id):
        _, rv, _ = req("POST", f"/api/tenants/{tid}/recovery-reviews",
                       {"incidentId": inc_id, "jobId": j_id, "planId": p_obj["planId"], "planDigest": p_obj["planDigest"], "expectedGeneration": gen},
                       token=tok_op1, headers={"Idempotency-Key": str(uuid.uuid4())}, expected=(201,))
        return rv

    rv1 = submit_rev(plan0)
    rv1_id, rv1_dig, rv1_v = rv1["reviewId"], rv1["authDigest"], int(rv1["version"])
    req("GET", f"/api/tenants/{tid}/recovery-reviews?limit=20", token=tok_p, expected=(403,))
    _, rv_list, _ = req("GET", f"/api/tenants/{tid}/recovery-reviews?limit=20", token=tok_op1)
    assert any(x["reviewId"] == rv1_id for x in rv_list["items"])
    _, rv1_det, _ = req("GET", f"/api/tenants/{tid}/recovery-reviews/{rv1_id}", token=tok_op1)
    print(f"G3_REVIEW1_SUBMITTED id={rv1_id} status={rv1_det['status']} consents={len(rv1_det['consentProgress'])}")

    # Initiator op1 cannot approve own review -> 403/409
    req("POST", f"/api/tenants/{tid}/recovery-reviews/{rv1_id}/decisions",
        {"action": "APPROVE", "authDigest": rv1_dig, "expectedVersion": rv1_v},
        token=tok_op1, headers={"Idempotency-Key": str(uuid.uuid4())}, expected=(403, 409))
    # op2 approves -> 200
    _, ap1, _ = req("POST", f"/api/tenants/{tid}/recovery-reviews/{rv1_id}/decisions",
                    {"action": "APPROVE", "authDigest": rv1_dig, "expectedVersion": rv1_v},
                    token=tok_op2, headers={"Idempotency-Key": str(uuid.uuid4())})
    rv1_v = int(ap1["version"])
    # Cannot commit WITHOUT patient consents -> 409!
    req("POST", f"/api/tenants/{tid}/recovery-reviews/{rv1_id}/commit",
        {"authDigest": rv1_dig, "expectedVersion": rv1_v},
        token=tok_op1, headers={"Idempotency-Key": str(uuid.uuid4())}, expected=(409,))
    print("G3_SOD_AND_MISSING_CONSENT_GATE=OK")

    # Fetch P & Q consents -> cross-patient isolation 403/404 -> P DECLINES -> commit 409
    _, cp_list, _ = req("GET", f"/api/tenants/{tid}/me/recovery-consents?limit=20", token=tok_p)
    _, cq_list, _ = req("GET", f"/api/tenants/{tid}/me/recovery-consents?limit=20", token=tok_q)
    cp_item = next(x for x in cp_list["items"] if x["decision"] == "PENDING")
    cq_item = next(x for x in cq_list["items"] if x["decision"] == "PENDING")
    _, cp_det, _ = req("GET", f"/api/tenants/{tid}/me/recovery-consents/{cp_item['requestId']}", token=tok_p)
    req("GET", f"/api/tenants/{tid}/me/recovery-consents/{cq_item['requestId']}", token=tok_p, expected=(403, 404))
    req("POST", f"/api/tenants/{tid}/me/recovery-consents/{cq_item['requestId']}/decisions",
        {"action": "ACCEPT", "viewDigest": cq_item["viewDigest"], "expectedVersion": int(cq_item["version"])},
        token=tok_p, headers={"Idempotency-Key": str(uuid.uuid4())}, expected=(403, 404))
    # P declines with reasonCode
    req("POST", f"/api/tenants/{tid}/me/recovery-consents/{cp_det['requestId']}/decisions",
        {"action": "DECLINE", "viewDigest": cp_det["viewDigest"], "expectedVersion": int(cp_det["version"]),
         "reasonCode": "PATIENT_UNAVAILABLE", "reasonDetail": "INT-04 decline test"},
        token=tok_p, headers={"Idempotency-Key": str(uuid.uuid4())})
    # Review1 commit MUST fail 409!
    _, rv1_after, _ = req("GET", f"/api/tenants/{tid}/recovery-reviews/{rv1_id}", token=tok_op1)
    req("POST", f"/api/tenants/{tid}/recovery-reviews/{rv1_id}/commit",
        {"authDigest": rv1_dig, "expectedVersion": int(rv1_after["version"])},
        token=tok_op1, headers={"Idempotency-Key": str(uuid.uuid4())}, expected=(409,))
    print("G3_PATIENT_DECLINE_AND_CROSS_ISOLATION=OK")

    # Submit Review #2 -> uses plans[1], approve + BOTH accept -> FACT-DRIFT (EQ2 UNAVAILABLE) -> commit MUST rollback 409 (INV-09) -> restore EQ2
    plan1 = jd["plans"][1] if len(jd["plans"]) > 1 else plan0
    rv2 = submit_rev(plan1)
    rv2_id, rv2_dig, rv2_v = rv2["reviewId"], rv2["authDigest"], int(rv2["version"])
    _, ap2, _ = req("POST", f"/api/tenants/{tid}/recovery-reviews/{rv2_id}/decisions",
                    {"action": "APPROVE", "authDigest": rv2_dig, "expectedVersion": rv2_v},
                    token=tok_op2, headers={"Idempotency-Key": str(uuid.uuid4())})
    rv2_v = int(ap2["version"])
    for tok_pat in (tok_p, tok_q):
        _, cl, _ = req("GET", f"/api/tenants/{tid}/me/recovery-consents?decision=PENDING&limit=20", token=tok_pat)
        ci = cl["items"][0]
        req("POST", f"/api/tenants/{tid}/me/recovery-consents/{ci['requestId']}/decisions",
            {"action": "ACCEPT", "viewDigest": ci["viewDigest"], "expectedVersion": int(ci["version"])},
            token=tok_pat, headers={"Idempotency-Key": str(uuid.uuid4())})
    _, rv2_ready, _ = req("GET", f"/api/tenants/{tid}/recovery-reviews/{rv2_id}", token=tok_op1)
    rv2_v = int(rv2_ready["version"])
    # Induce fact drift: EQ2 UNAVAILABLE before commit!
    _, saf_eq2, _ = req("GET", f"/api/tenants/{tid}/resources/EQUIPMENT/{u2['equipmentId']}/safety", token=tok_a)
    _, eq2_down, _ = req("PUT", f"/api/tenants/{tid}/resources/EQUIPMENT/{u2['equipmentId']}/operating-status",
                         {"expectedVersion": int(saf_eq2["version"]), "status": "UNAVAILABLE"}, token=tok_a)
    req("POST", f"/api/tenants/{tid}/recovery-reviews/{rv2_id}/commit",
        {"authDigest": rv2_dig, "expectedVersion": rv2_v},
        token=tok_op1, headers={"Idempotency-Key": str(uuid.uuid4())}, expected=(409,))
    # Original P & Q appointments MUST still be intact v1!
    _, appt_p_intact, _ = req("GET", f"/api/tenants/{tid}/appointments/{bp['appointmentId']}", token=tok_p)
    _, appt_q_intact, _ = req("GET", f"/api/tenants/{tid}/appointments/{bq['appointmentId']}", token=tok_q)
    assert int(appt_p_intact["version"]) == 1 and int(appt_q_intact["version"]) == 1
    # Restore EQ2: UNAVAILABLE -> RECOVERY_PENDING -> AVAILABLE
    _, eq2_rp, _ = req("PUT", f"/api/tenants/{tid}/resources/EQUIPMENT/{u2['equipmentId']}/operating-status",
                       {"expectedVersion": int(eq2_down["version"]), "status": "RECOVERY_PENDING"}, token=tok_a)
    req("PUT", f"/api/tenants/{tid}/resources/EQUIPMENT/{u2['equipmentId']}/operating-status",
        {"expectedVersion": int(eq2_rp["version"]), "status": "AVAILABLE"}, token=tok_a)
    print("G3_INV09_FACT_DRIFT_ROLLBACK_OK p_v=1 q_v=1 eq2_restored=AVAILABLE")

    # Submit Review #3 (or commit fresh review after EQ2 restored) -> BOTH accept -> ATOMIC COMMIT + replay!
    # Re-plan fresh job after EQ2 restoration version bump
    _, rp3_req, _ = req("POST", f"/api/tenants/{tid}/incidents/{inc_id}/recovery-plans",
                        {"expectedGeneration": gen}, token=tok_op1,
                        headers={"Idempotency-Key": str(uuid.uuid4())}, expected=(202,))
    job3_id = rp3_req["jobId"]
    jd3 = poll_recovery_job(tid, tok_op1, inc_id, job3_id, timeout_sec=60)
    assert jd3.get("plans"), f"job3 no plans: {jd3}"
    p3 = jd3["plans"][0]
    _, rv3, _ = req("POST", f"/api/tenants/{tid}/recovery-reviews",
                    {"incidentId": inc_id, "jobId": job3_id, "planId": p3["planId"], "planDigest": p3["planDigest"], "expectedGeneration": gen},
                    token=tok_op1, headers={"Idempotency-Key": str(uuid.uuid4())}, expected=(201,))
    rv3_id, rv3_dig, rv3_v = rv3["reviewId"], rv3["authDigest"], int(rv3["version"])
    req("POST", f"/api/tenants/{tid}/recovery-reviews/{rv3_id}/decisions",
        {"action": "APPROVE", "authDigest": rv3_dig, "expectedVersion": rv3_v},
        token=tok_op2, headers={"Idempotency-Key": str(uuid.uuid4())})
    for tok_pat in (tok_p, tok_q):
        _, cl, _ = req("GET", f"/api/tenants/{tid}/me/recovery-consents?decision=PENDING&limit=20", token=tok_pat)
        ci = cl["items"][0]
        req("POST", f"/api/tenants/{tid}/me/recovery-consents/{ci['requestId']}/decisions",
            {"action": "ACCEPT", "viewDigest": ci["viewDigest"], "expectedVersion": int(ci["version"])},
            token=tok_pat, headers={"Idempotency-Key": str(uuid.uuid4())})
    _, rv3_ready, _ = req("GET", f"/api/tenants/{tid}/recovery-reviews/{rv3_id}", token=tok_op1)
    cm_key = str(uuid.uuid4())
    s_cm1, cm1, _ = req("POST", f"/api/tenants/{tid}/recovery-reviews/{rv3_id}/commit",
                        {"authDigest": rv3_dig, "expectedVersion": int(rv3_ready["version"])},
                        token=tok_op1, headers={"Idempotency-Key": cm_key}, expected=(200, 201))
    s_cm2, cm2, _ = req("POST", f"/api/tenants/{tid}/recovery-reviews/{rv3_id}/commit",
                        {"authDigest": rv3_dig, "expectedVersion": int(rv3_ready["version"])},
                        token=tok_op1, headers={"Idempotency-Key": cm_key}, expected=(200,))
    print(f"G3_ATOMIC_PUBLISH_OK s1={s_cm1} s2={s_cm2} review={rv3_id} res={cm1}")

    out = {
        "tag": tag, "day": day_r, "eq1Id": u1["equipmentId"], "eq2Id": u2["equipmentId"],
        "consumableId": cons_id, "examId": eid,
        "incidentId": inc_id, "generation": gen, "jobId": job_id, "job3Id": job3_id,
        "review1Id": rv1_id, "review2Id": rv2_id, "review3Id": rv3_id,
        "apptPId": bp["appointmentId"], "apptQId": bq["appointmentId"],
    }
    (OUT_DIR / "g2-g3-state.json").write_text(json.dumps(out, indent=2), encoding="utf-8")
    print("=== D-INT-04 GROUPS 2 & 3 ALL PASS ===")


if __name__ == "__main__":
    main()
