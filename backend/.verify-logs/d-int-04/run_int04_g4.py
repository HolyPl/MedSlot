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


def make_patient(tid: str, tok_a: str, code: str, name: str) -> dict[str, str]:
    _, pat, _ = req("POST", f"/api/tenants/{tid}/patients", {"code": code, "name": name}, token=tok_a, expected=(201,))
    uname = f"u_{code}"
    pw = "Syn4G4-" + uuid.uuid4().hex[:14]
    req("POST", f"/api/tenants/{tid}/patients/{pat['id']}/account", {"username": uname, "password": pw}, token=tok_a, expected=(201,))
    return {"id": pat["id"], "token": login(uname, pw), "code": code}


def main() -> None:
    tid = STATE02["tenantAId"]
    dept_id = STATE02["departmentId"]
    tag = uuid.uuid4().hex[:6]
    today_local = datetime.now(SHANGHAI).date()
    day_g4 = (today_local + timedelta(days=16)).isoformat()

    tok_a = login(CREDS["adminAUser"], CREDS["adminAPass"])
    tok_op1 = login(ACTORS["op1"]["username"], ACTORS["op1"]["password"])
    tok_op2 = login(ACTORS["op2"]["username"], ACTORS["op2"]["password"])
    tok_staff = login(ACTORS["assigned"]["username"], ACTORS["assigned"]["password"])
    pat_m = make_patient(tid, tok_a, f"i4m-{tag}", f"工单患者M-{tag}")

    print(f"=== D-INT-04 GROUP 4 START tag={tag} day={day_g4} ===")

    # Single-unit SOLO equipment (NO alternate device, narrow 10-min slot -> guaranteed MANUAL_REQUIRED!)
    cap = f"c4solo{tag}"[:16].lower()
    _, st, _ = req("POST", f"/api/tenants/{tid}/departments/{dept_id}/staff",
                   {"code": f"i4ms-{tag}", "name": "单机技师"}, token=tok_a, expected=(201,))
    _, sr, _ = req("POST", f"/api/tenants/{tid}/departments/{dept_id}/staff/{st['id']}/resource",
                   {"kind": "TECHNICIAN"}, token=tok_a, expected=(201,))
    _, eq, _ = req("POST", f"/api/tenants/{tid}/departments/{dept_id}/equipment",
                   {"code": f"i4me-{tag}", "name": "单机设备", "typeCode": cap}, token=tok_a, expected=(201,))
    _, eqc, _ = req("PUT", f"/api/tenants/{tid}/departments/{dept_id}/equipment/{eq['id']}/capabilities",
                    {"expectedVersion": int(eq["version"]), "codes": [cap]}, token=tok_a)
    _, rm, _ = req("POST", f"/api/tenants/{tid}/departments/{dept_id}/rooms",
                   {"code": f"i4mr-{tag}", "name": "单机房间"}, token=tok_a, expected=(201,))
    _, rme, _ = req("PUT", f"/api/tenants/{tid}/departments/{dept_id}/rooms/{rm['id']}/compatible-equipment",
                    {"expectedVersion": int(rm["version"]), "equipmentIds": [eq["id"]]}, token=tok_a)
    ev, rv, sv = int(eqc["version"]), int(rme["version"]), int(sr["version"])
    for k, rid, ver in [("EQUIPMENT", eq["id"], ev), ("ROOM", rm["id"], rv), ("STAFF", sr["id"], sv)]:
        _, cv, _ = req("PUT", f"/api/tenants/{tid}/resources/{k}/{rid}/capacity",
                       {"expectedVersion": ver, "unitCount": 1}, token=tok_a)
        _, cal, _ = req("PUT", f"/api/tenants/{tid}/resources/{k}/{rid}/calendar/{day_g4}",
                        {"expectedVersion": int(cv["version"]), "zoneId": "Asia/Shanghai",
                         "openWindows": [{"start": iso_utc(day_g4, "09:00"), "end": iso_utc(day_g4, "09:10")}], "breaks": []}, token=tok_a)
        req("PUT", f"/api/tenants/{tid}/resources/{k}/{rid}/daily-quotas/{day_g4}",
            {"expectedVersion": 0, "zoneId": "Asia/Shanghai", "generalCapacity": 5, "reservedCapacity": 0}, token=tok_a)
        if k == "EQUIPMENT": ev = int(cal["version"])
        elif k == "ROOM": rv = int(cal["version"])
        else: sv = int(cal["version"])

    _, ex, _ = req("POST", f"/api/tenants/{tid}/exam-items",
                   {"code": f"i4mx-{tag}", "name": "单机检查", "categoryCode": "imaging", "description": "INT-04 G4 solo"},
                   token=tok_a, expected=(201,))
    eid, exv = ex["id"], int(ex["version"])
    req("PUT", f"/api/tenants/{tid}/departments/{dept_id}/rooms/{rm['id']}/supported-exam-items",
        {"expectedVersion": rv, "examItemIds": [eid]}, token=tok_a)
    req("PUT", f"/api/tenants/{tid}/departments/{dept_id}/staff/{st['id']}/resource/qualifications",
        {"expectedVersion": sv, "examItemIds": [eid], "equipmentIds": [eq["id"]]}, token=tok_a)
    _, r, _ = req("PUT", f"/api/tenants/{tid}/exam-items/{eid}/service-duration",
                  {"expectedVersion": exv, "serviceDurationSeconds": 600}, token=tok_a); exv = int(r["version"])
    _, r, _ = req("PUT", f"/api/tenants/{tid}/exam-items/{eid}/occupation-offsets",
                  {"expectedVersion": exv, "offsets": [
                      {"resourceKind": k, "beforeSeconds": 0, "afterSeconds": 0}
                      for k in ("EQUIPMENT", "ROOM", "STAFF", "PATIENT")
                  ]}, token=tok_a); exv = int(r["version"])
    _, r, _ = req("PUT", f"/api/tenants/{tid}/exam-items/{eid}/resource-requirements",
                  {"expectedVersion": exv, "roomQuantity": 1,
                   "equipment": [{"capabilityCode": cap, "quantity": 1}],
                   "staff": [{"kind": "TECHNICIAN", "quantity": 1}]}, token=tok_a); exv = int(r["version"])
    _, r, _ = req("PUT", f"/api/tenants/{tid}/exam-items/{eid}/resource-policy",
                  {"expectedVersion": exv, "combinations": [{
                      "id": str(uuid.uuid4()), "equipmentIds": [eq["id"]],
                      "staffResourceIds": [sr["id"]], "roomIds": [rm["id"]],
                  }], "substitutions": []}, token=tok_a); exv = int(r["version"])
    _, r, _ = req("PUT", f"/api/tenants/{tid}/exam-items/{eid}/booking-policy",
                  {"expectedVersion": exv, "rules": {
                      "zoneId": "Asia/Shanghai",
                      "firstDate": (today_local - timedelta(days=1)).isoformat(),
                      "lastDate": (today_local + timedelta(days=30)).isoformat(),
                      "minLeadSeconds": 0, "maxLeadSeconds": 86400 * 30,
                      "cancellationAllowed": True, "cancellationNoticeSeconds": 0,
                      "rescheduleAllowed": True, "rescheduleNoticeSeconds": 0,
                      "waitlistAllowed": True, "existingBookingWaitlistAllowed": True,
                      "invitationTtlSeconds": 30, "waitlistNoticeSeconds": 0,
                      "waitlistOrder": "REGISTRATION_ORDER",
                  }}, token=tok_a); exv = int(r["version"])
    req("POST", f"/api/tenants/{tid}/exam-items/{eid}/rules",
        {"expectedVersion": exv, "changeReason": "D-INT-04 G4 solo publish"}, token=tok_a, expected=(201,))

    # Book Patient M on EQ_solo
    oid, item_id = str(uuid.uuid4()), str(uuid.uuid4())
    req("POST", f"/api/tenants/{tid}/exam-orders",
        {"id": oid, "patientId": pat_m["id"], "items": [{"id": item_id, "examItemId": eid, "prerequisiteItemIds": []}]},
        token=tok_a, expected=(201,))
    _, pr, _ = req("POST", f"/api/tenants/{tid}/exam-orders/{oid}/plans",
                   {"expectedRevision": 1, "windowStart": iso_utc(day_g4, "09:00"), "windowEnd": iso_utc(day_g4, "09:10"), "topK": 1},
                   token=pat_m["token"])
    p0 = pr["plans"][0]
    _, hr, _ = req("POST", f"/api/tenants/{tid}/holds",
                   {"planId": p0["planId"], "planDigest": p0["planDigest"]},
                   token=pat_m["token"], headers={"Idempotency-Key": str(uuid.uuid4())}, expected=(201,))
    _, cr, _ = req("POST", f"/api/tenants/{tid}/holds/{hr['holdId']}/confirm",
                   {"expectedHoldVersion": int(hr.get("holdVersion", hr.get("version", 1))), "planDigest": p0["planDigest"]},
                   token=pat_m["token"], headers={"Idempotency-Key": str(uuid.uuid4())}, expected=(201,))
    appt_id = cr["appointmentId"]
    print(f"G4_SOLO_BOOKED appt={appt_id} eq={eq['id']}")

    # Report incident on EQ_solo
    _, inc_res, _ = req("POST", f"/api/tenants/{tid}/incidents", {
        "kind": "EQUIPMENT_FAILURE", "resourceKind": "EQUIPMENT", "resourceId": eq["id"],
        "effectiveFrom": iso_utc(day_g4, "08:50"), "effectiveTo": iso_utc(day_g4, "09:20"),
        "reason": "INT-04 solo outage manual case test",
    }, token=tok_op1, headers={"Idempotency-Key": str(uuid.uuid4())}, expected=(201,))
    inc_id = inc_res["incidentId"]

    # Wait for impact analysis
    deadline = time.time() + 30
    gen = 0
    inc_det = None
    while time.time() < deadline:
        _, inc_det, _ = req("GET", f"/api/tenants/{tid}/incidents/{inc_id}?impactLimit=20", token=tok_op1)
        if inc_det.get("groupStatus") in ("READY", "ANALYZED", "INPUT_READY") or inc_det.get("impacts") or inc_det.get("directImpactCount", 0) >= 1:
            gen = int(inc_det.get("groupGeneration", inc_det.get("generation", 1)))
            break
        time.sleep(0.8)
    assert gen >= 1, f"impact analysis not ready: {inc_det}"

    # Request recovery plans -> NO alternate -> MANUAL_REQUIRED -> auto-opens recovery_case!
    _, rp_req, _ = req("POST", f"/api/tenants/{tid}/incidents/{inc_id}/recovery-plans",
                       {"expectedGeneration": gen}, token=tok_op1,
                       headers={"Idempotency-Key": str(uuid.uuid4())}, expected=(202,))
    job_id = rp_req["jobId"]
    deadline = time.time() + 45
    jd = None
    while time.time() < deadline:
        _, jd, _ = req("GET", f"/api/tenants/{tid}/incidents/{inc_id}/recovery-plans/{job_id}", token=tok_op1)
        if jd.get("state") in ("MANUAL_REQUIRED", "NO_FEASIBLE_PLAN", "INFEASIBLE", "COMPLETED", "SUCCEEDED", "FAILED", "UNKNOWN"):
            break
        time.sleep(0.8)
    print(f"G4_SOLO_JOB_DONE job={job_id} state={jd.get('state')} eff={jd.get('effectiveState')} plans={len(jd.get('plans') or [])}")

    # GET /recovery-cases & PATIENT 403
    req("GET", f"/api/tenants/{tid}/recovery-cases?incidentId={inc_id}", token=pat_m["token"], expected=(403,))
    _, cases_pg, _ = req("GET", f"/api/tenants/{tid}/recovery-cases?incidentId={inc_id}&limit=20", token=tok_op1)
    assert cases_pg["items"], f"expected open recovery_case for inc {inc_id}: {cases_pg}"
    case0 = cases_pg["items"][0]
    case_id = case0["caseId"]
    case_v = int(case0["version"])
    _, case_det, _ = req("GET", f"/api/tenants/{tid}/recovery-cases/{case_id}", token=tok_op1)
    req("GET", f"/api/tenants/{tid}/recovery-cases/{case_id}", token=pat_m["token"], expected=(403,))
    print(f"G4_CASE_OPENED case={case_id} status={case_det['summary']['status']} v={case_v}")

    # F10-18 Guard: resolve MUST return 409 while case is OPEN / appointment unresolved!
    _, inc_now, _ = req("GET", f"/api/tenants/{tid}/incidents/{inc_id}", token=tok_op1)
    req("POST", f"/api/tenants/{tid}/incidents/{inc_id}/resolve",
        {"expectedFactVersion": int(inc_now["factVersion"]), "expectedGeneration": gen},
        token=tok_op1, headers={"Idempotency-Key": str(uuid.uuid4())}, expected=(409,))
    print("G4_F10_18_PREMATURE_RESOLVE_REJECTED_409=OK")

    # Confirm failed equipment did NOT auto-recover to AVAILABLE
    time.sleep(2.0)
    _, eq_saf, _ = req("GET", f"/api/tenants/{tid}/resources/EQUIPMENT/{eq['id']}/safety", token=tok_a)
    assert (eq_saf.get("operatingStatus") or eq_saf.get("status")) == "UNAVAILABLE", f"EQ must not auto-recover: {eq_saf}"

    # Non-authorized roles calling resource-recovery -> 403
    req("POST", f"/api/tenants/{tid}/incidents/{inc_id}/resource-recovery",
        {"targetStatus": "RECOVERY_PENDING", "expectedIncidentVersion": int(inc_now["factVersion"]),
         "expectedResourceVersion": int(eq_saf["version"]), "reason": "unauth"},
        token=pat_m["token"], headers={"Idempotency-Key": str(uuid.uuid4())}, expected=(403,))
    req("POST", f"/api/tenants/{tid}/incidents/{inc_id}/resource-recovery",
        {"targetStatus": "RECOVERY_PENDING", "expectedIncidentVersion": int(inc_now["factVersion"]),
         "expectedResourceVersion": int(eq_saf["version"]), "reason": "unauth staff"},
        token=tok_staff, headers={"Idempotency-Key": str(uuid.uuid4())}, expected=(403,))
    print("G4_UNAUTH_RESOURCE_RECOVERY_403=OK")

    # Authorized OPERATOR recovers EQ_solo: UNAVAILABLE -> RECOVERY_PENDING -> AVAILABLE
    _, rr1, _ = req("POST", f"/api/tenants/{tid}/incidents/{inc_id}/resource-recovery",
                    {"targetStatus": "RECOVERY_PENDING", "expectedIncidentVersion": int(inc_now["factVersion"]),
                     "expectedResourceVersion": int(eq_saf["version"]), "reason": "INT-04 repair started"},
                    token=tok_op1, headers={"Idempotency-Key": str(uuid.uuid4())})
    _, inc_mid, _ = req("GET", f"/api/tenants/{tid}/incidents/{inc_id}", token=tok_op1)
    _, eq_mid, _ = req("GET", f"/api/tenants/{tid}/resources/EQUIPMENT/{eq['id']}/safety", token=tok_a)
    _, rr2, _ = req("POST", f"/api/tenants/{tid}/incidents/{inc_id}/resource-recovery",
                    {"targetStatus": "AVAILABLE", "expectedIncidentVersion": int(inc_mid["factVersion"]),
                     "expectedResourceVersion": int(eq_mid["version"]), "reason": "INT-04 repair verified"},
                    token=tok_op1, headers={"Idempotency-Key": str(uuid.uuid4())})
    final_eq_st = rr2.get("finalResourceStatus") or rr2.get("resourceOperatingStatus") or rr2.get("resourceStatus")
    assert final_eq_st == "AVAILABLE", f"expected AVAILABLE: {rr2}"
    print(f"G4_RESOURCE_RECOVERED eq={eq['id']} status={final_eq_st}")

    # Patient M cancels appointment -> manual coordination closes case (ASSIGN -> ACCEPT -> CLOSE)
    _, appt_m, _ = req("GET", f"/api/tenants/{tid}/appointments/{appt_id}", token=pat_m["token"])
    _, cp_can, _ = req("POST", f"/api/tenants/{tid}/appointments/{appt_id}/change-plans",
                       {"action": "CANCEL", "expectedVersion": int(appt_m["version"]), "reason": "manual coord cancel"},
                       token=pat_m["token"])
    can_p0 = cp_can["plans"][0]
    req("POST", f"/api/tenants/{tid}/appointments/{appt_id}/cancel",
        {"planId": can_p0["planId"], "planDigest": can_p0["planDigest"], "expectedVersion": int(appt_m["version"])},
        token=pat_m["token"], headers={"Idempotency-Key": str(uuid.uuid4())})

    # ASSIGN -> ACCEPT -> NOTE -> CLOSE
    _, a1, _ = req("POST", f"/api/tenants/{tid}/recovery-cases/{case_id}/actions",
                   {"action": "ASSIGN", "expectedVersion": case_v, "targetPrincipalId": ACTORS["op2"]["principalId"], "note": "assign op2"},
                   token=tok_op1, headers={"Idempotency-Key": str(uuid.uuid4())})
    _, a2, _ = req("POST", f"/api/tenants/{tid}/recovery-cases/{case_id}/actions",
                   {"action": "ACCEPT", "expectedVersion": int(a1["version"]), "note": "accepted"},
                   token=tok_op2, headers={"Idempotency-Key": str(uuid.uuid4())})
    _, a3, _ = req("POST", f"/api/tenants/{tid}/recovery-cases/{case_id}/actions",
                   {"action": "CLOSE", "expectedVersion": int(a2["version"]),
                    "resolutionType": "PATIENT_CANCELLED", "note": "patient cancelled after coord"},
                   token=tok_op2, headers={"Idempotency-Key": str(uuid.uuid4())})
    assert a3["status"] == "CLOSED", f"expected CLOSED case: {a3}"
    print(f"G4_CASE_CLOSED case={case_id} status={a3['status']} resolutionType={a3['resolutionType']}")

    # Now resolve solo incident explicitly + replay!
    _, inc_fin, _ = req("GET", f"/api/tenants/{tid}/incidents/{inc_id}", token=tok_op1)
    rs_key = str(uuid.uuid4())
    s_rs1, rs1, _ = req("POST", f"/api/tenants/{tid}/incidents/{inc_id}/resolve",
                        {"expectedFactVersion": int(inc_fin["factVersion"]), "expectedGeneration": gen},
                        token=tok_op1, headers={"Idempotency-Key": rs_key}, expected=(200, 201))
    s_rs2, rs2, _ = req("POST", f"/api/tenants/{tid}/incidents/{inc_id}/resolve",
                        {"expectedFactVersion": int(inc_fin["factVersion"]), "expectedGeneration": gen},
                        token=tok_op1, headers={"Idempotency-Key": rs_key}, expected=(200,))
    assert rs1["status"] == "RESOLVED" and rs2["status"] == "RESOLVED"
    print(f"G4_SOLO_INCIDENT_RESOLVED inc={inc_id} s1={s_rs1} s2={s_rs2}")

    # Also close any remaining cases & resolve G2/G3 incident if present
    g23_path = OUT_DIR / "g2-g3-state.json"
    g23_resolved = False
    if g23_path.exists():
        g23 = json.loads(g23_path.read_text(encoding="utf-8"))
        inc2 = g23["incidentId"]
        gen2 = int(g23["generation"])
        _, inc2_now, _ = req("GET", f"/api/tenants/{tid}/incidents/{inc2}", token=tok_op1)
        _, eq1_saf, _ = req("GET", f"/api/tenants/{tid}/resources/EQUIPMENT/{g23['eq1Id']}/safety", token=tok_a)
        if (eq1_saf.get("operatingStatus") or eq1_saf.get("status")) == "UNAVAILABLE":
            req("POST", f"/api/tenants/{tid}/incidents/{inc2}/resource-recovery",
                {"targetStatus": "RECOVERY_PENDING", "expectedIncidentVersion": int(inc2_now["factVersion"]),
                 "expectedResourceVersion": int(eq1_saf["version"]), "reason": "INT-04 g23 repair"},
                token=tok_op1, headers={"Idempotency-Key": str(uuid.uuid4())})
            _, inc2_now, _ = req("GET", f"/api/tenants/{tid}/incidents/{inc2}", token=tok_op1)
            _, eq1_saf, _ = req("GET", f"/api/tenants/{tid}/resources/EQUIPMENT/{g23['eq1Id']}/safety", token=tok_a)
            req("POST", f"/api/tenants/{tid}/incidents/{inc2}/resource-recovery",
                {"targetStatus": "AVAILABLE", "expectedIncidentVersion": int(inc2_now["factVersion"]),
                 "expectedResourceVersion": int(eq1_saf["version"]), "reason": "INT-04 g23 ready"},
                token=tok_op1, headers={"Idempotency-Key": str(uuid.uuid4())})
        # Close any open cases from Review #1 decline / Review #2 drift if still OPEN
        _, c2_pg, _ = req("GET", f"/api/tenants/{tid}/recovery-cases?incidentId={inc2}&limit=50", token=tok_op1)
        for c in c2_pg["items"]:
            if c["status"] != "CLOSED":
                cv = int(c["version"])
                cid = c["caseId"]
                if c["status"] == "OPEN":
                    _, aa, _ = req("POST", f"/api/tenants/{tid}/recovery-cases/{cid}/actions",
                                   {"action": "ASSIGN", "expectedVersion": cv, "targetPrincipalId": ACTORS["op2"]["principalId"], "note": "close after rv3 commit"},
                                   token=tok_op1, headers={"Idempotency-Key": str(uuid.uuid4())})
                    cv = int(aa["version"])
                _, ab, _ = req("POST", f"/api/tenants/{tid}/recovery-cases/{cid}/actions",
                               {"action": "ACCEPT", "expectedVersion": cv, "note": "verified recovered"},
                               token=tok_op2, headers={"Idempotency-Key": str(uuid.uuid4())})
                req("POST", f"/api/tenants/{tid}/recovery-cases/{cid}/actions",
                    {"action": "CLOSE", "expectedVersion": int(ab["version"]),
                     "resolutionType": "RECOVERY_COMMITTED", "resolutionRefId": g23["review3Id"],
                     "note": "closed via rv3 atomic publish"},
                    token=tok_op2, headers={"Idempotency-Key": str(uuid.uuid4())})
        _, inc2_fin, _ = req("GET", f"/api/tenants/{tid}/incidents/{inc2}", token=tok_op1)
        req("POST", f"/api/tenants/{tid}/incidents/{inc2}/resolve",
            {"expectedFactVersion": int(inc2_fin["factVersion"]), "expectedGeneration": gen2},
            token=tok_op1, headers={"Idempotency-Key": str(uuid.uuid4())}, expected=(200, 201))
        g23_resolved = True
        print(f"G4_G23_INCIDENT_RESOLVED inc={inc2}")

    out = {
        "tag": tag, "day": day_g4, "soloEqId": eq["id"], "soloApptId": appt_id,
        "soloIncidentId": inc_id, "soloJobId": job_id, "soloCaseId": case_id,
        "g23IncidentResolved": g23_resolved,
    }
    (OUT_DIR / "g4-state.json").write_text(json.dumps(out, indent=2), encoding="utf-8")
    print("=== D-INT-04 GROUP 4 ALL PASS ===")


if __name__ == "__main__":
    main()
