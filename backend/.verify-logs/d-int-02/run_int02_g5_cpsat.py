from __future__ import annotations

import json
import sys
import urllib.error
import urllib.request
import uuid
from datetime import datetime, timedelta, timezone
from pathlib import Path
from typing import Any, Optional

REPO = Path(__file__).resolve().parents[3]
CREDS = json.loads((REPO / "deploy/.secrets/int01_creds.json").read_text(encoding="utf-8"))
STATE01 = json.loads((REPO / "backend/.verify-logs/d-int-01/int01-state.json").read_text(encoding="utf-8"))
OUT_DIR = Path(__file__).resolve().parent
SHANGHAI = timezone(timedelta(hours=8))


def req(base: str, method: str, path: str, body: Any = None, token: Optional[str] = None,
        headers: Optional[dict[str, str]] = None, expected: tuple[int, ...] = (200,)) -> tuple[int, Any]:
    hdrs = {"Accept": "application/json"}
    if token:
        hdrs["Authorization"] = f"Bearer {token}"
    if headers:
        hdrs.update(headers)
    data = None
    if body is not None:
        data = json.dumps(body, ensure_ascii=False).encode("utf-8")
        hdrs["Content-Type"] = "application/json"
    r = urllib.request.Request(base + path, data=data, headers=hdrs, method=method)
    status, raw = 0, ""
    try:
        with urllib.request.urlopen(r, timeout=60) as resp:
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
            parsed = raw[:400]
    if status not in expected:
        raise AssertionError(f"{method} {path} expected {expected} got {status}: {str(parsed)[:500]}")
    return status, parsed


def main() -> None:
    mode = sys.argv[1] if len(sys.argv) > 1 else "main"
    if mode == "timeout_probe":
        base = sys.argv[2]
        st_g5 = json.loads((OUT_DIR / "g5-state.json").read_text(encoding="utf-8"))
        tid_a = STATE01["tenantAId"]
        _, lp = req(base, "POST", "/api/auth/login",
                    {"tenantKey": CREDS["tenantAKey"], "username": CREDS["patientPUser"], "password": CREDS["patientPPass"]})
        tok_p = lp["token"]
        sc, body = req(base, "POST", f"/api/tenants/{tid_a}/exam-orders/{st_g5['orderTimeoutId']}/plans",
                       {"expectedRevision": 1, "windowStart": st_g5["winStart"], "windowEnd": st_g5["winEnd"], "topK": 3},
                       token=tok_p, expected=(200, 408, 429, 503))
        print("G5_TIMEOUT_PROBE:", json.dumps({"http": sc, "status": body.get("status") if isinstance(body, dict) else body,
                                                "solverPath": body.get("solverPath") if isinstance(body, dict) else None,
                                                "limitations": body.get("limitations") if isinstance(body, dict) else None}, ensure_ascii=False))
        if sc == 200:
            st_val = str(body.get("status", ""))
            assert "INFEASIBLE" not in st_val, f"Timeout MUST NOT report INFEASIBLE! got {body}"
        return

    base = sys.argv[2] if len(sys.argv) > 2 else "http://127.0.0.1:18082"
    tid_a = STATE01["tenantAId"]
    dept_id = STATE01["departmentId"]
    pat_p_id = STATE01["patientPId"]
    pat_q_id = STATE01["patientQId"]
    tag = uuid.uuid4().hex[:6]
    today_local = datetime.now(SHANGHAI).date()
    day5 = (today_local + timedelta(days=6)).isoformat()
    ws = datetime.fromisoformat(day5 + "T08:00:00+08:00").astimezone(timezone.utc).strftime("%Y-%m-%dT%H:%M:%SZ")
    we = datetime.fromisoformat(day5 + "T18:00:00+08:00").astimezone(timezone.utc).strftime("%Y-%m-%dT%H:%M:%SZ")
    # Split shift into 3 open windows (with two breaks) -> multiplies finite start points so prod >> 200,000 -> AUTO escalates to CPSAT!
    open_wins = [
        {"start": datetime.fromisoformat(day5 + "T08:00:00+08:00").astimezone(timezone.utc).strftime("%Y-%m-%dT%H:%M:%SZ"),
         "end": datetime.fromisoformat(day5 + "T10:30:00+08:00").astimezone(timezone.utc).strftime("%Y-%m-%dT%H:%M:%SZ")},
        {"start": datetime.fromisoformat(day5 + "T11:00:00+08:00").astimezone(timezone.utc).strftime("%Y-%m-%dT%H:%M:%SZ"),
         "end": datetime.fromisoformat(day5 + "T14:00:00+08:00").astimezone(timezone.utc).strftime("%Y-%m-%dT%H:%M:%SZ")},
        {"start": datetime.fromisoformat(day5 + "T14:30:00+08:00").astimezone(timezone.utc).strftime("%Y-%m-%dT%H:%M:%SZ"),
         "end": datetime.fromisoformat(day5 + "T18:00:00+08:00").astimezone(timezone.utc).strftime("%Y-%m-%dT%H:%M:%SZ")},
    ]
    # Tiny infeasible window (5 min < 600s duration)
    ws_inf = datetime.fromisoformat(day5 + "T08:00:00+08:00").astimezone(timezone.utc).strftime("%Y-%m-%dT%H:%M:%SZ")
    we_inf = datetime.fromisoformat(day5 + "T08:05:00+08:00").astimezone(timezone.utc).strftime("%Y-%m-%dT%H:%M:%SZ")

    _, la = req(base, "POST", "/api/auth/login",
                {"tenantKey": CREDS["tenantAKey"], "username": CREDS["adminAUser"], "password": CREDS["adminAPass"]})
    tok_a = la["token"]
    _, lp = req(base, "POST", "/api/auth/login",
                {"tenantKey": CREDS["tenantAKey"], "username": CREDS["patientPUser"], "password": CREDS["patientPPass"]})
    tok_p = lp["token"]
    _, lq = req(base, "POST", "/api/auth/login",
                {"tenantKey": CREDS["tenantAKey"], "username": CREDS["patientQUser"], "password": CREDS["patientQPass"]})
    tok_q = lq["token"]

    print("=== GROUP 5: Linux Docker OR-Tools CP-SAT 5-Item Complex DAG ===")
    cap = f"cp{tag}"
    units = []
    for idx in (1, 2, 3):
        _, st = req(base, "POST", f"/api/tenants/{tid_a}/departments/{dept_id}/staff",
                    {"code": f"g5s{idx}-{tag}", "name": f"CP技师{idx}"}, token=tok_a, expected=(201,))
        _, sr = req(base, "POST", f"/api/tenants/{tid_a}/departments/{dept_id}/staff/{st['id']}/resource",
                    {"kind": "TECHNICIAN"}, token=tok_a, expected=(201,))
        _, eq = req(base, "POST", f"/api/tenants/{tid_a}/departments/{dept_id}/equipment",
                    {"code": f"g5e{idx}-{tag}", "name": f"CP设备{idx}", "typeCode": cap}, token=tok_a, expected=(201,))
        _, eqc = req(base, "PUT", f"/api/tenants/{tid_a}/departments/{dept_id}/equipment/{eq['id']}/capabilities",
                     {"expectedVersion": int(eq["version"]), "codes": [cap]}, token=tok_a)
        _, rm = req(base, "POST", f"/api/tenants/{tid_a}/departments/{dept_id}/rooms",
                    {"code": f"g5r{idx}-{tag}", "name": f"CP房间{idx}"}, token=tok_a, expected=(201,))
        _, rme = req(base, "PUT", f"/api/tenants/{tid_a}/departments/{dept_id}/rooms/{rm['id']}/compatible-equipment",
                     {"expectedVersion": int(rm["version"]), "equipmentIds": [eq["id"]]}, token=tok_a)
        ev, rv, sv = int(eqc["version"]), int(rme["version"]), int(sr["version"])
        for k, rid, ver in [("EQUIPMENT", eq["id"], ev), ("ROOM", rm["id"], rv), ("STAFF", sr["id"], sv)]:
            _, cv = req(base, "PUT", f"/api/tenants/{tid_a}/resources/{k}/{rid}/capacity",
                        {"expectedVersion": ver, "unitCount": 1}, token=tok_a)
            _, cal = req(base, "PUT", f"/api/tenants/{tid_a}/resources/{k}/{rid}/calendar/{day5}",
                         {"expectedVersion": int(cv["version"]), "zoneId": "Asia/Shanghai",
                          "openWindows": open_wins, "breaks": []}, token=tok_a)
            req(base, "PUT", f"/api/tenants/{tid_a}/resources/{k}/{rid}/daily-quotas/{day5}",
                {"expectedVersion": 0, "zoneId": "Asia/Shanghai", "generalCapacity": 20, "reservedCapacity": 0}, token=tok_a)
            if k == "EQUIPMENT": ev = int(cal["version"])
            elif k == "ROOM": rv = int(cal["version"])
            else: sv = int(cal["version"])
        units.append({"st": st["id"], "sr": sr["id"], "sv": sv, "eq": eq["id"], "ev": ev, "rm": rm["id"], "rv": rv})

    cons_id = str(uuid.uuid4())
    req(base, "POST", f"/api/tenants/{tid_a}/consumables",
        {"id": cons_id, "departmentId": dept_id, "code": f"g5-dye-{tag}", "name": "CP造影剂", "quantityUnit": "ml", "initialQuantity": 5},
        token=tok_a, expected=(201,))
    req(base, "PUT", f"/api/tenants/{tid_a}/resources/CONSUMABLE/{cons_id}/daily-quotas/{day5}",
        {"expectedVersion": 0, "zoneId": "Asia/Shanghai", "generalCapacity": 5, "reservedCapacity": 0}, token=tok_a)

    # 5 exam items: I1 -> I2 -> I3 -> I4 -> I5 (triggers CP-SAT escalation!)
    exams = []
    for i in range(5):
        _, ex = req(base, "POST", f"/api/tenants/{tid_a}/exam-items",
                    {"code": f"g5-i{i+1}-{tag}", "name": f"CP检查{i+1}", "categoryCode": "imaging", "description": "cpsat"},
                    token=tok_a, expected=(201,))
        exams.append(ex)
    ex_ids = [e["id"] for e in exams]
    for u in units:
        req(base, "PUT", f"/api/tenants/{tid_a}/departments/{dept_id}/rooms/{u['rm']}/supported-exam-items",
            {"expectedVersion": u["rv"], "examItemIds": ex_ids}, token=tok_a)
        req(base, "PUT", f"/api/tenants/{tid_a}/departments/{dept_id}/staff/{u['st']}/resource/qualifications",
            {"expectedVersion": u["sv"], "examItemIds": ex_ids, "equipmentIds": [u["eq"]]}, token=tok_a)

    for i, ex in enumerate(exams):
        ev = int(ex["version"])
        _, r = req(base, "PUT", f"/api/tenants/{tid_a}/exam-items/{ex['id']}/service-duration",
                   {"expectedVersion": ev, "serviceDurationSeconds": 600}, token=tok_a)
        ev = int(r["version"])
        _, r = req(base, "PUT", f"/api/tenants/{tid_a}/exam-items/{ex['id']}/occupation-offsets",
                   {"expectedVersion": ev, "offsets": [
                       {"resourceKind": "EQUIPMENT", "beforeSeconds": 0, "afterSeconds": 0},
                       {"resourceKind": "ROOM", "beforeSeconds": 0, "afterSeconds": 0},
                       {"resourceKind": "STAFF", "beforeSeconds": 0, "afterSeconds": 0},
                       {"resourceKind": "PATIENT", "beforeSeconds": 0, "afterSeconds": 0},
                   ]}, token=tok_a)
        ev = int(r["version"])
        _, r = req(base, "PUT", f"/api/tenants/{tid_a}/exam-items/{ex['id']}/resource-requirements",
                   {"expectedVersion": ev, "roomQuantity": 1,
                    "equipment": [{"capabilityCode": cap, "quantity": 1}],
                    "staff": [{"kind": "TECHNICIAN", "quantity": 1}]}, token=tok_a)
        ev = int(r["version"])
        _, r = req(base, "PUT", f"/api/tenants/{tid_a}/exam-items/{ex['id']}/consumables",
                   {"expectedVersion": ev, "needs": [{"consumableId": cons_id, "quantity": 1}]}, token=tok_a)
        ev = int(r["version"])
        if i in (1, 3):
            _, r = req(base, "PUT", f"/api/tenants/{tid_a}/exam-items/{ex['id']}/dependencies",
                       {"expectedVersion": ev, "prerequisites": [{"prerequisiteExamItemId": ex_ids[i - 1], "minGapSeconds": 60}]}, token=tok_a)
            ev = int(r["version"])
        # Two alternative resource combos -> ensures >= 2 candidates for Rank #2 selection!
        combos = [{"id": str(uuid.uuid4()), "equipmentIds": [u["eq"]], "staffResourceIds": [u["sr"]], "roomIds": [u["rm"]]} for u in units]
        _, r = req(base, "PUT", f"/api/tenants/{tid_a}/exam-items/{ex['id']}/resource-policy",
                   {"expectedVersion": ev, "combinations": combos, "substitutions": []}, token=tok_a)
        ev = int(r["version"])
        _, r = req(base, "PUT", f"/api/tenants/{tid_a}/exam-items/{ex['id']}/booking-policy",
                   {"expectedVersion": ev, "rules": {
                       "zoneId": "Asia/Shanghai",
                       "firstDate": (today_local - timedelta(days=1)).isoformat(),
                       "lastDate": (today_local + timedelta(days=30)).isoformat(),
                       "minLeadSeconds": 0, "maxLeadSeconds": 86400 * 30,
                       "cancellationAllowed": True, "cancellationNoticeSeconds": 0,
                       "rescheduleAllowed": True, "rescheduleNoticeSeconds": 0,
                       "waitlistAllowed": False, "existingBookingWaitlistAllowed": False,
                       "invitationTtlSeconds": 300, "waitlistNoticeSeconds": 0,
                       "waitlistOrder": "REGISTRATION_ORDER",
                   }}, token=tok_a)
        ev = int(r["version"])
        req(base, "POST", f"/api/tenants/{tid_a}/exam-items/{ex['id']}/rules",
            {"expectedVersion": ev, "changeReason": "D-INT-02 G5 CPSAT"}, token=tok_a, expected=(201,))

    def mk_order(pat_id: str):
        oid = str(uuid.uuid4())
        iids = [str(uuid.uuid4()) for _ in range(5)]
        items = [{"id": iids[i], "examItemId": ex_ids[i], "prerequisiteItemIds": [iids[i - 1]] if i in (1, 3) else []} for i in range(5)]
        req(base, "POST", f"/api/tenants/{tid_a}/exam-orders", {"id": oid, "patientId": pat_id, "items": items},
            token=tok_a, expected=(201,))
        return oid, iids

    ord_q_id, q_iids = mk_order(pat_q_id)
    ord_p_to, _ = mk_order(pat_p_id)

    # 1. Solve 5-item order -> MUST use CPSAT and return >= 2 plans!
    _, res = req(base, "POST", f"/api/tenants/{tid_a}/exam-orders/{ord_q_id}/plans",
                 {"expectedRevision": 1, "windowStart": ws, "windowEnd": we, "topK": 3}, token=tok_q)
    print("G5_CPSAT_SOLVE:", json.dumps({
        "status": res.get("status"), "solverPath": res.get("solverPath"),
        "planCount": len(res.get("plans", [])), "degraded": res.get("degraded"),
    }, ensure_ascii=False))
    assert res.get("status") == "FEASIBLE", f"Expected FEASIBLE, got {res}"
    assert res.get("solverPath") == "CPSAT", f"Expected CPSAT engine, got {res.get('solverPath')}"
    assert len(res.get("plans", [])) >= 2, f"Expected >= 2 plans for Rank #2 test, got {len(res.get('plans', []))}"

    # 2. Explicitly choose Rank #2!
    rank2 = res["plans"][1]
    _, h2 = req(base, "POST", f"/api/tenants/{tid_a}/holds",
                {"planId": rank2["planId"], "planDigest": rank2["planDigest"]},
                token=tok_q, headers={"Idempotency-Key": str(uuid.uuid4())}, expected=(201,))
    _, ap2 = req(base, "POST", f"/api/tenants/{tid_a}/holds/{h2['holdId']}/confirm",
                 {"expectedHoldVersion": 1, "planDigest": rank2["planDigest"]},
                 token=tok_q, headers={"Idempotency-Key": str(uuid.uuid4())}, expected=(201,))
    print(f"G5_RANK2_CONFIRMED: apptId={ap2['appointmentId']} planId={rank2['planId']} tasks={len(ap2['tasks'])}")

    # 3. True infeasible window (5-minute window cannot fit 5x10min DAG) -> infeasible & 0 persisted plans
    _, inf = req(base, "POST", f"/api/tenants/{tid_a}/exam-orders/{ord_p_to}/plans",
                 {"expectedRevision": 1, "windowStart": ws_inf, "windowEnd": we_inf, "topK": 3}, token=tok_p)
    print("G5_TRUE_INFEASIBLE:", json.dumps({"status": inf.get("status"), "planCount": len(inf.get("plans", []))}, ensure_ascii=False))
    assert inf.get("status") != "FEASIBLE" and len(inf.get("plans", [])) == 0

    g5_state = {
        "consumableId": cons_id,
        "day5": day5,
        "winStart": ws,
        "winEnd": we,
        "orderRank2Id": ord_q_id,
        "orderTimeoutId": ord_p_to,
        "rank2PlanId": rank2["planId"],
        "rank2PlanDigest": rank2["planDigest"],
        "rank2AppointmentId": ap2["appointmentId"],
        "rank2Items": rank2["items"],
    }
    (OUT_DIR / "g5-state.json").write_text(json.dumps(g5_state, ensure_ascii=False, indent=2), encoding="utf-8")
    print("G5_MAIN_PASS")


if __name__ == "__main__":
    main()
