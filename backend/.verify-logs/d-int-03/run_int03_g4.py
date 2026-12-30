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


def login(tenant_key: str, user: str, pw: str) -> str:
    _, res, _ = req("POST", "/api/auth/login", {"tenantKey": tenant_key, "username": user, "password": pw})
    return res["token"]


def cmd_auth() -> None:
    tid_a = STATE02["tenantAId"]
    tid_b = STATE02["tenantBId"]
    tok_a = login(CREDS["tenantAKey"], CREDS["adminAUser"], CREDS["adminAPass"])
    tok_b = login(CREDS["tenantBKey"], CREDS["adminBUser"], CREDS["adminBPass"])
    tok_p = login(CREDS["tenantAKey"], CREDS["patientPUser"], CREDS["patientPPass"])

    # GET /notification-jobs auth & negative matrix
    req("GET", f"/api/tenants/{tid_a}/notification-jobs?state=DONE", token=tok_p, expected=(403,))
    req("GET", f"/api/tenants/{tid_a}/notification-jobs?state=DONE", token=tok_b, expected=(403,))
    req("GET", f"/api/tenants/{tid_a}/notification-jobs?state=BOGUS", token=tok_a, expected=(400,))
    req("GET", f"/api/tenants/{tid_a}/notification-jobs?state=DONE&cursor=not-valid-base64!!!", token=tok_a, expected=(400,))
    _, pg, _ = req("GET", f"/api/tenants/{tid_a}/notification-jobs?state=DONE&limit=2", token=tok_a)
    assert pg["items"], f"expected DONE notification jobs: {pg}"
    done_job = pg["items"][0]
    if pg.get("nextCursor"):
        _, pg2, _ = req("GET", f"/api/tenants/{tid_a}/notification-jobs?state=DONE&limit=2&cursor={pg['nextCursor']}", token=tok_a)
        assert pg2["items"] is not None
        print(f"G4_LIST_DONE_PAGINATED page1={len(pg['items'])} page2={len(pg2['items'])}")
    else:
        print(f"G4_LIST_DONE_SINGLE page1={len(pg['items'])}")

    # POST /notification-jobs/{jobRef}/retry negative matrix
    # DONE job -> 409
    req("POST", f"/api/tenants/{tid_a}/notification-jobs/{done_job['jobRef']}/retry",
        {"expectedFence": done_job["fence"]}, token=tok_a,
        headers={"Idempotency-Key": str(uuid.uuid4())}, expected=(409,))
    # Wrong expectedFence -> 409
    wrong_fence = str(int(done_job["fence"]) + 99)
    req("POST", f"/api/tenants/{tid_a}/notification-jobs/{done_job['jobRef']}/retry",
        {"expectedFence": wrong_fence}, token=tok_a,
        headers={"Idempotency-Key": str(uuid.uuid4())}, expected=(409,))
    # Missing jobRef -> 404
    req("POST", f"/api/tenants/{tid_a}/notification-jobs/{uuid.uuid4()}/retry",
        {"expectedFence": "1"}, token=tok_a,
        headers={"Idempotency-Key": str(uuid.uuid4())}, expected=(404,))
    # PATIENT -> 403
    req("POST", f"/api/tenants/{tid_a}/notification-jobs/{done_job['jobRef']}/retry",
        {"expectedFence": done_job["fence"]}, token=tok_p,
        headers={"Idempotency-Key": str(uuid.uuid4())}, expected=(403,))
    print("G4_AUTH_NEGATIVE_MATRIX=OK")


def cmd_prepare_dead_trigger() -> None:
    tid = STATE02["tenantAId"]
    dept_id = STATE02["departmentId"]
    pat_p_id = STATE02["patientPId"]
    tag = uuid.uuid4().hex[:6]
    today_local = datetime.now(SHANGHAI).date()
    day_g4 = (today_local + timedelta(days=25)).isoformat()
    tok_a = login(CREDS["tenantAKey"], CREDS["adminAUser"], CREDS["adminAPass"])
    tok_p = login(CREDS["tenantAKey"], CREDS["patientPUser"], CREDS["patientPPass"])

    cap = f"c4g4{tag}"[:16].lower()
    _, st, _ = req("POST", f"/api/tenants/{tid}/departments/{dept_id}/staff",
                   {"code": f"i3s-g4-{tag}", "name": "技师G4"}, token=tok_a, expected=(201,))
    _, sr, _ = req("POST", f"/api/tenants/{tid}/departments/{dept_id}/staff/{st['id']}/resource",
                   {"kind": "TECHNICIAN"}, token=tok_a, expected=(201,))
    _, eq, _ = req("POST", f"/api/tenants/{tid}/departments/{dept_id}/equipment",
                   {"code": f"i3e-g4-{tag}", "name": "设备G4", "typeCode": cap}, token=tok_a, expected=(201,))
    _, eqc, _ = req("PUT", f"/api/tenants/{tid}/departments/{dept_id}/equipment/{eq['id']}/capabilities",
                    {"expectedVersion": int(eq["version"]), "codes": [cap]}, token=tok_a)
    _, rm, _ = req("POST", f"/api/tenants/{tid}/departments/{dept_id}/rooms",
                   {"code": f"i3r-g4-{tag}", "name": "房间G4"}, token=tok_a, expected=(201,))
    _, rme, _ = req("PUT", f"/api/tenants/{tid}/departments/{dept_id}/rooms/{rm['id']}/compatible-equipment",
                    {"expectedVersion": int(rm["version"]), "equipmentIds": [eq["id"]]}, token=tok_a)
    ev, rv, sv = int(eqc["version"]), int(rme["version"]), int(sr["version"])
    for k, rid, ver in [("EQUIPMENT", eq["id"], ev), ("ROOM", rm["id"], rv), ("STAFF", sr["id"], sv)]:
        _, cv, _ = req("PUT", f"/api/tenants/{tid}/resources/{k}/{rid}/capacity",
                       {"expectedVersion": ver, "unitCount": 1}, token=tok_a)
        _, cal, _ = req("PUT", f"/api/tenants/{tid}/resources/{k}/{rid}/calendar/{day_g4}",
                        {"expectedVersion": int(cv["version"]), "zoneId": "Asia/Shanghai",
                         "openWindows": [{"start": iso_utc(day_g4, "09:00"), "end": iso_utc(day_g4, "10:00")}], "breaks": []}, token=tok_a)
        req("PUT", f"/api/tenants/{tid}/resources/{k}/{rid}/daily-quotas/{day_g4}",
            {"expectedVersion": 0, "zoneId": "Asia/Shanghai", "generalCapacity": 5, "reservedCapacity": 0}, token=tok_a)
        if k == "ROOM":
            rv = int(cal["version"])
        elif k == "STAFF":
            sv = int(cal["version"])

    _, ex, _ = req("POST", f"/api/tenants/{tid}/exam-items",
                   {"code": f"i3x-g4-{tag}", "name": "检查G4", "categoryCode": "imaging", "description": "INT-03 G4"},
                   token=tok_a, expected=(201,))
    eid, exv = ex["id"], int(ex["version"])
    req("PUT", f"/api/tenants/{tid}/departments/{dept_id}/rooms/{rm['id']}/supported-exam-items",
        {"expectedVersion": rv, "examItemIds": [eid]}, token=tok_a)
    req("PUT", f"/api/tenants/{tid}/departments/{dept_id}/staff/{st['id']}/resource/qualifications",
        {"expectedVersion": sv, "examItemIds": [eid], "equipmentIds": [eq["id"]]}, token=tok_a)
    _, r, _ = req("PUT", f"/api/tenants/{tid}/exam-items/{eid}/service-duration",
                  {"expectedVersion": exv, "serviceDurationSeconds": 600}, token=tok_a)
    exv = int(r["version"])
    _, r, _ = req("PUT", f"/api/tenants/{tid}/exam-items/{eid}/occupation-offsets",
                  {"expectedVersion": exv, "offsets": [
                      {"resourceKind": "EQUIPMENT", "beforeSeconds": 0, "afterSeconds": 0},
                      {"resourceKind": "ROOM", "beforeSeconds": 0, "afterSeconds": 0},
                      {"resourceKind": "STAFF", "beforeSeconds": 0, "afterSeconds": 0},
                      {"resourceKind": "PATIENT", "beforeSeconds": 0, "afterSeconds": 0},
                  ]}, token=tok_a)
    exv = int(r["version"])
    _, r, _ = req("PUT", f"/api/tenants/{tid}/exam-items/{eid}/resource-requirements",
                  {"expectedVersion": exv, "roomQuantity": 1,
                   "equipment": [{"capabilityCode": cap, "quantity": 1}],
                   "staff": [{"kind": "TECHNICIAN", "quantity": 1}]}, token=tok_a)
    exv = int(r["version"])
    _, r, _ = req("PUT", f"/api/tenants/{tid}/exam-items/{eid}/resource-policy",
                  {"expectedVersion": exv, "combinations": [{
                      "id": str(uuid.uuid4()), "equipmentIds": [eq["id"]],
                      "staffResourceIds": [sr["id"]], "roomIds": [rm["id"]],
                  }], "substitutions": []}, token=tok_a)
    exv = int(r["version"])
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
                  }}, token=tok_a)
    exv = int(r["version"])
    req("POST", f"/api/tenants/{tid}/exam-items/{eid}/rules",
        {"expectedVersion": exv, "changeReason": "D-INT-03 G4 publish"}, token=tok_a, expected=(201,))

    oid, item_id = str(uuid.uuid4()), str(uuid.uuid4())
    req("POST", f"/api/tenants/{tid}/exam-orders",
        {"id": oid, "patientId": pat_p_id, "items": [{"id": item_id, "examItemId": eid, "prerequisiteItemIds": []}]},
        token=tok_a, expected=(201,))
    _, pr, _ = req("POST", f"/api/tenants/{tid}/exam-orders/{oid}/plans",
                   {"expectedRevision": 1, "windowStart": iso_utc(day_g4, "09:00"), "windowEnd": iso_utc(day_g4, "09:10"), "topK": 1},
                   token=tok_p)
    assert pr["status"] == "FEASIBLE" and pr["plans"]
    p0 = pr["plans"][0]
    _, hr, _ = req("POST", f"/api/tenants/{tid}/holds",
                   {"planId": p0["planId"], "planDigest": p0["planDigest"]},
                   token=tok_p, headers={"Idempotency-Key": str(uuid.uuid4())}, expected=(201,))
    # Save prepared hold so PowerShell can lock patient_notification BEFORE calling confirm!
    (OUT_DIR / "g4-prepared.json").write_text(json.dumps({
        "tenantId": tid, "holdId": hr["holdId"], "holdVersion": int(hr.get("holdVersion", hr.get("version", 1))),
        "planDigest": p0["planDigest"], "examId": eid, "day": day_g4,
    }, indent=2), encoding="utf-8")
    print(f"G4_PREPARED hold={hr['holdId']} day={day_g4}")


def cmd_fire_confirm() -> None:
    prep = json.loads((OUT_DIR / "g4-prepared.json").read_text(encoding="utf-8"))
    tok_p = login(CREDS["tenantAKey"], CREDS["patientPUser"], CREDS["patientPPass"])
    _, cr, _ = req("POST", f"/api/tenants/{prep['tenantId']}/holds/{prep['holdId']}/confirm",
                   {"expectedHoldVersion": prep["holdVersion"], "planDigest": prep["planDigest"]},
                   token=tok_p, headers={"Idempotency-Key": str(uuid.uuid4())}, expected=(201,))
    prep["appointmentId"] = cr["appointmentId"]
    (OUT_DIR / "g4-prepared.json").write_text(json.dumps(prep, indent=2), encoding="utf-8")
    print(f"G4_CONFIRMED appt={cr['appointmentId']}")


def cmd_retry_and_verify() -> None:
    prep = json.loads((OUT_DIR / "g4-prepared.json").read_text(encoding="utf-8"))
    tid = prep["tenantId"]
    tok_a = login(CREDS["tenantAKey"], CREDS["adminAUser"], CREDS["adminAPass"])
    tok_p = login(CREDS["tenantAKey"], CREDS["patientPUser"], CREDS["patientPPass"])

    # List DEAD jobs -> find canRetry=true
    _, dead_pg, _ = req("GET", f"/api/tenants/{tid}/notification-jobs?state=DEAD&limit=50", token=tok_a)
    retryable = [j for j in dead_pg["items"] if j["canRetry"]]
    assert retryable, f"expected at least 1 retryable DEAD job, got: {dead_pg}"
    job = retryable[-1]
    job_ref = job["jobRef"]
    old_fence = job["fence"]
    print(f"G4_FOUND_DEAD jobRef={job_ref} attempts={job['attempts']} fence={old_fence} reason={job['reason']} canRetry={job['canRetry']}")

    # Retry once (202)
    rkey = str(uuid.uuid4())
    s1, r1, _ = req("POST", f"/api/tenants/{tid}/notification-jobs/{job_ref}/retry",
                    {"expectedFence": old_fence}, token=tok_a,
                    headers={"Idempotency-Key": rkey}, expected=(202,))
    assert r1["replayed"] is False and int(r1["newFence"]) > int(old_fence), f"bad retry receipt: {r1}"
    # Same-key replay (200 replayed=true)
    s2, r2, _ = req("POST", f"/api/tenants/{tid}/notification-jobs/{job_ref}/retry",
                    {"expectedFence": old_fence}, token=tok_a,
                    headers={"Idempotency-Key": rkey}, expected=(200,))
    assert r2["replayed"] is True and r2["newFence"] == r1["newFence"]
    print(f"G4_RETRY_RECEIPT s1={s1} s2={s2} oldFence={r1['oldFence']} newFence={r1['newFence']} decision={r1['decision']}")

    # Wait for PatientNoticeWorker to deliver real notification -> DONE
    appt_id = prep["appointmentId"]
    deadline = time.time() + 25
    delivered_notice = None
    while time.time() < deadline:
        _, npg, _ = req("GET", f"/api/tenants/{tid}/notifications?limit=50", token=tok_p)
        for it in npg["items"]:
            if it["kind"] == "APPOINTMENT_CONFIRMED" and it["objectId"] == appt_id:
                delivered_notice = it
                break
        if delivered_notice:
            break
        time.sleep(0.8)
    assert delivered_notice, f"notification for appt {appt_id} was not delivered after retry!"
    print(f"G4_DELIVERED_AFTER_RETRY notice={delivered_notice['id']} appt={appt_id}")

    # Second retry with NEW UUID key -> 409 (single-retry cap)
    req("POST", f"/api/tenants/{tid}/notification-jobs/{job_ref}/retry",
        {"expectedFence": r1["newFence"]}, token=tok_a,
        headers={"Idempotency-Key": str(uuid.uuid4())}, expected=(409,))
    # Also try with old fence -> 409
    req("POST", f"/api/tenants/{tid}/notification-jobs/{job_ref}/retry",
        {"expectedFence": old_fence}, token=tok_a,
        headers={"Idempotency-Key": str(uuid.uuid4())}, expected=(409,))
    print("G4_SECOND_RETRY_REJECTED_409=OK")

    out = {
        "deadJobRef": job_ref, "oldFence": r1["oldFence"], "newFence": r1["newFence"],
        "retryKey": rkey, "deliveredNoticeId": delivered_notice["id"],
        "appointmentId": appt_id, "day": prep["day"],
    }
    (OUT_DIR / "g4-state.json").write_text(json.dumps(out, indent=2), encoding="utf-8")
    print("=== D-INT-03 GROUP 4 HTTP CHECKS ALL PASS ===")


if __name__ == "__main__":
    mode = sys.argv[1] if len(sys.argv) > 1 else "auth"
    if mode == "auth":
        cmd_auth()
    elif mode == "prepare":
        cmd_prepare_dead_trigger()
    elif mode == "confirm":
        cmd_fire_confirm()
    elif mode == "retry":
        cmd_retry_and_verify()
    else:
        raise ValueError(mode)
