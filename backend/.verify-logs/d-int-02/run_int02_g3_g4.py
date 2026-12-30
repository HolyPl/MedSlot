from __future__ import annotations

import json
import threading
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
STATE01 = json.loads((REPO / "backend/.verify-logs/d-int-01/int01-state.json").read_text(encoding="utf-8"))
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
        raise AssertionError(f"{method} {path} expected {expected} got {status}: {str(parsed)[:400]}")
    return status, parsed, rh


def setup_exam(tid: str, tok_a: str, ex_id: str, ex_v: int, room_id: str, eq_id: str, st_res_id: str,
               cap_code: str, cons_id: Optional[str], cons_qty: int, prereqs: list[dict[str, Any]],
               today_local) -> tuple[int, str]:
    ev = ex_v
    _, r, _ = req("PUT", f"/api/tenants/{tid}/exam-items/{ex_id}/service-duration",
                  {"expectedVersion": ev, "serviceDurationSeconds": 600}, token=tok_a)
    ev = int(r["version"])
    _, r, _ = req("PUT", f"/api/tenants/{tid}/exam-items/{ex_id}/occupation-offsets",
                  {"expectedVersion": ev, "offsets": [
                      {"resourceKind": "EQUIPMENT", "beforeSeconds": 0, "afterSeconds": 0},
                      {"resourceKind": "ROOM", "beforeSeconds": 0, "afterSeconds": 0},
                      {"resourceKind": "STAFF", "beforeSeconds": 0, "afterSeconds": 0},
                      {"resourceKind": "PATIENT", "beforeSeconds": 0, "afterSeconds": 0},
                  ]}, token=tok_a)
    ev = int(r["version"])
    _, r, _ = req("PUT", f"/api/tenants/{tid}/exam-items/{ex_id}/resource-requirements",
                  {"expectedVersion": ev, "roomQuantity": 1,
                   "equipment": [{"capabilityCode": cap_code, "quantity": 1}],
                   "staff": [{"kind": "TECHNICIAN", "quantity": 1}]}, token=tok_a)
    ev = int(r["version"])
    if cons_id:
        _, r, _ = req("PUT", f"/api/tenants/{tid}/exam-items/{ex_id}/consumables",
                      {"expectedVersion": ev, "needs": [{"consumableId": cons_id, "quantity": cons_qty}]}, token=tok_a)
        ev = int(r["version"])
    if prereqs:
        _, r, _ = req("PUT", f"/api/tenants/{tid}/exam-items/{ex_id}/dependencies",
                      {"expectedVersion": ev, "prerequisites": prereqs}, token=tok_a)
        ev = int(r["version"])
    _, r, _ = req("PUT", f"/api/tenants/{tid}/exam-items/{ex_id}/resource-policy",
                  {"expectedVersion": ev, "combinations": [{
                      "id": str(uuid.uuid4()),
                      "equipmentIds": [eq_id],
                      "staffResourceIds": [st_res_id],
                      "roomIds": [room_id],
                  }], "substitutions": []}, token=tok_a)
    ev = int(r["version"])
    _, r, _ = req("PUT", f"/api/tenants/{tid}/exam-items/{ex_id}/booking-policy",
                  {"expectedVersion": ev, "rules": {
                      "zoneId": "Asia/Shanghai",
                      "firstDate": (today_local - timedelta(days=1)).isoformat(),
                      "lastDate": (today_local + timedelta(days=30)).isoformat(),
                      "minLeadSeconds": 0, "maxLeadSeconds": 86400 * 30,
                      "cancellationAllowed": True, "cancellationNoticeSeconds": 0,
                      "rescheduleAllowed": True, "rescheduleNoticeSeconds": 0,
                      "waitlistAllowed": True, "existingBookingWaitlistAllowed": True,
                      "invitationTtlSeconds": 300, "waitlistNoticeSeconds": 0,
                      "waitlistOrder": "REGISTRATION_ORDER",
                  }}, token=tok_a)
    ev = int(r["version"])
    _, pub, _ = req("POST", f"/api/tenants/{tid}/exam-items/{ex_id}/rules",
                    {"expectedVersion": ev, "changeReason": "D-INT-02 G3/G4 publish"}, token=tok_a, expected=(201,))
    return ev, pub.get("id") or pub.get("ruleRef")


def main() -> None:
    tid_a = STATE01["tenantAId"]
    dept_id = STATE01["departmentId"]
    pat_p_id = STATE01["patientPId"]
    pat_q_id = STATE01["patientQId"]
    tag = uuid.uuid4().hex[:6]
    today_local = datetime.now(SHANGHAI).date()
    d1 = (today_local + timedelta(days=4)).isoformat()
    d2 = (today_local + timedelta(days=5)).isoformat()
    d1_s = datetime.fromisoformat(d1 + "T09:00:00+08:00").astimezone(timezone.utc).strftime("%Y-%m-%dT%H:%M:%SZ")
    d1_e = datetime.fromisoformat(d1 + "T10:00:00+08:00").astimezone(timezone.utc).strftime("%Y-%m-%dT%H:%M:%SZ")
    d2_s = datetime.fromisoformat(d2 + "T09:00:00+08:00").astimezone(timezone.utc).strftime("%Y-%m-%dT%H:%M:%SZ")
    d2_e = datetime.fromisoformat(d2 + "T10:00:00+08:00").astimezone(timezone.utc).strftime("%Y-%m-%dT%H:%M:%SZ")

    _, la, _ = req("POST", "/api/auth/login", {"tenantKey": CREDS["tenantAKey"], "username": CREDS["adminAUser"], "password": CREDS["adminAPass"]})
    tok_a = la["token"]
    _, lp, _ = req("POST", "/api/auth/login", {"tenantKey": CREDS["tenantAKey"], "username": CREDS["patientPUser"], "password": CREDS["patientPPass"]})
    tok_p = lp["token"]
    _, lq, _ = req("POST", "/api/auth/login", {"tenantKey": CREDS["tenantAKey"], "username": CREDS["patientQUser"], "password": CREDS["patientQPass"]})
    tok_q = lq["token"]

    print("=== SETUP DEDICATED RESOURCES FOR G3 (CROSS-DAY DAG + CONSUMABLE + QUOTA) & G4 ===")
    # Dedicated resources: unit A (open D1 09:00-10:00) and unit B (open D2 09:00-10:00) -> forces cross-day!
    def mk_unit(suffix: str, cap: str, open_day: str, os_utc: str, oe_utc: str, quota_cap: int = 5, closed_day: Optional[str] = None):
        _, st, _ = req("POST", f"/api/tenants/{tid_a}/departments/{dept_id}/staff",
                       {"code": f"g3s-{suffix}-{tag}", "name": f"技师{suffix}"}, token=tok_a, expected=(201,))
        _, sr, _ = req("POST", f"/api/tenants/{tid_a}/departments/{dept_id}/staff/{st['id']}/resource",
                       {"kind": "TECHNICIAN"}, token=tok_a, expected=(201,))
        _, eq, _ = req("POST", f"/api/tenants/{tid_a}/departments/{dept_id}/equipment",
                       {"code": f"g3e-{suffix}-{tag}", "name": f"设备{suffix}", "typeCode": cap}, token=tok_a, expected=(201,))
        _, eqc, _ = req("PUT", f"/api/tenants/{tid_a}/departments/{dept_id}/equipment/{eq['id']}/capabilities",
                        {"expectedVersion": int(eq["version"]), "codes": [cap]}, token=tok_a)
        _, rm, _ = req("POST", f"/api/tenants/{tid_a}/departments/{dept_id}/rooms",
                       {"code": f"g3r-{suffix}-{tag}", "name": f"房间{suffix}"}, token=tok_a, expected=(201,))
        _, rme, _ = req("PUT", f"/api/tenants/{tid_a}/departments/{dept_id}/rooms/{rm['id']}/compatible-equipment",
                        {"expectedVersion": int(rm["version"]), "equipmentIds": [eq["id"]]}, token=tok_a)
        ev, rv, sv = int(eqc["version"]), int(rme["version"]), int(sr["version"])
        for k, rid, ver in [("EQUIPMENT", eq["id"], ev), ("ROOM", rm["id"], rv), ("STAFF", sr["id"], sv)]:
            _, cv, _ = req("PUT", f"/api/tenants/{tid_a}/resources/{k}/{rid}/capacity",
                           {"expectedVersion": ver, "unitCount": 1}, token=tok_a)
            _, cal, _ = req("PUT", f"/api/tenants/{tid_a}/resources/{k}/{rid}/calendar/{open_day}",
                            {"expectedVersion": int(cv["version"]), "zoneId": "Asia/Shanghai",
                             "openWindows": [{"start": os_utc, "end": oe_utc}], "breaks": []}, token=tok_a)
            req("PUT", f"/api/tenants/{tid_a}/resources/{k}/{rid}/daily-quotas/{open_day}",
                {"expectedVersion": 0, "zoneId": "Asia/Shanghai", "generalCapacity": quota_cap, "reservedCapacity": 0}, token=tok_a)
            cur_v = int(cal["version"])
            if closed_day:
                _, cal2, _ = req("PUT", f"/api/tenants/{tid_a}/resources/{k}/{rid}/calendar/{closed_day}",
                                 {"expectedVersion": cur_v, "zoneId": "Asia/Shanghai", "openWindows": [], "breaks": []}, token=tok_a)
                req("PUT", f"/api/tenants/{tid_a}/resources/{k}/{rid}/daily-quotas/{closed_day}",
                    {"expectedVersion": 0, "zoneId": "Asia/Shanghai", "generalCapacity": 0, "reservedCapacity": 0}, token=tok_a)
                cur_v = int(cal2["version"])
            if k == "EQUIPMENT": ev = cur_v
            elif k == "ROOM": rv = cur_v
            else: sv = cur_v
        return st["id"], sr["id"], sv, eq["id"], ev, rm["id"], rv

    stA, srA, svA, eqA, evA, rmA, rvA = mk_unit("a", f"capa{tag}", d1, d1_s, d1_e, quota_cap=5, closed_day=d2)
    stB, srB, svB, eqB, evB, rmB, rvB = mk_unit("b", f"capb{tag}", d2, d2_s, d2_e, quota_cap=5, closed_day=d1)
    # Consumable with initialQuantity=2 (1 consumed by G3 confirm, 1 by G4 expiry/race/exhaustion!)
    cons_id = str(uuid.uuid4())
    req("POST", f"/api/tenants/{tid_a}/consumables",
        {"id": cons_id, "departmentId": dept_id, "code": f"g3-dye-{tag}", "name": "组合造影剂", "quantityUnit": "ml", "initialQuantity": 2},
        token=tok_a, expected=(201,))
    # Daily quotas required for CONSUMABLE on every queried business day!
    for qday in (d1, d2):
        req("PUT", f"/api/tenants/{tid_a}/resources/CONSUMABLE/{cons_id}/daily-quotas/{qday}",
            {"expectedVersion": 0, "zoneId": "Asia/Shanghai", "generalCapacity": 5, "reservedCapacity": 0}, token=tok_a)
    _, exA, _ = req("POST", f"/api/tenants/{tid_a}/exam-items",
                    {"code": f"g3-exa-{tag}", "name": "跨日项A", "categoryCode": "imaging", "description": "G3 A"}, token=tok_a, expected=(201,))
    _, exB, _ = req("POST", f"/api/tenants/{tid_a}/exam-items",
                    {"code": f"g3-exb-{tag}", "name": "跨日项B", "categoryCode": "imaging", "description": "G3 B"}, token=tok_a, expected=(201,))
    req("PUT", f"/api/tenants/{tid_a}/departments/{dept_id}/rooms/{rmA}/supported-exam-items",
        {"expectedVersion": rvA, "examItemIds": [exA["id"]]}, token=tok_a)
    req("PUT", f"/api/tenants/{tid_a}/departments/{dept_id}/rooms/{rmB}/supported-exam-items",
        {"expectedVersion": rvB, "examItemIds": [exB["id"]]}, token=tok_a)
    req("PUT", f"/api/tenants/{tid_a}/departments/{dept_id}/staff/{stA}/resource/qualifications",
        {"expectedVersion": svA, "examItemIds": [exA["id"]], "equipmentIds": [eqA]}, token=tok_a)
    req("PUT", f"/api/tenants/{tid_a}/departments/{dept_id}/staff/{stB}/resource/qualifications",
        {"expectedVersion": svB, "examItemIds": [exB["id"]], "equipmentIds": [eqB]}, token=tok_a)
    setup_exam(tid_a, tok_a, exA["id"], int(exA["version"]), rmA, eqA, srA, f"capa{tag}", cons_id, 1, [], today_local)
    setup_exam(tid_a, tok_a, exB["id"], int(exB["version"]), rmB, eqB, srB, f"capb{tag}", None, 0,
               [{"prerequisiteExamItemId": exA["id"], "minGapSeconds": 300}], today_local)

    # Create DAG order for P (and extra order for Q for racing)
    ord_p_dag = str(uuid.uuid4())
    it_pA, it_pB = str(uuid.uuid4()), str(uuid.uuid4())
    req("POST", f"/api/tenants/{tid_a}/exam-orders",
        {"id": ord_p_dag, "patientId": pat_p_id,
         "items": [{"id": it_pA, "examItemId": exA["id"], "prerequisiteItemIds": []},
                   {"id": it_pB, "examItemId": exB["id"], "prerequisiteItemIds": [it_pA]}]},
        token=tok_a, expected=(201,))

    print("=== GROUP 3: sameDayRequired vs allowCrossDay + X-Progress-Id SSE + DAG/Stock/Quota Confirm ===")
    # 1. sameDayRequired=true MUST be infeasible because A is only D1 and B is only D2
    _, p_same, _ = req("POST", f"/api/tenants/{tid_a}/exam-orders/{ord_p_dag}/plans",
                       {"expectedRevision": 1, "windowStart": d1_s, "windowEnd": d2_e, "topK": 3,
                        "constraints": {"sameDayRequired": True, "allowCrossDay": False}}, token=tok_p)
    assert not p_same.get("plans"), f"sameDayRequired=true should yield 0 plans across D1/D2, got {p_same}"
    print(f"SAME_DAY_REJECTED_OK: status={p_same.get('status')}")

    # 2. allowCrossDay=true WITH X-Progress-Id header -> SSE frames + Last-Event-ID + 204 + Q forbidden!
    prog_id = str(uuid.uuid4())
    _, p_cross, _ = req("POST", f"/api/tenants/{tid_a}/exam-orders/{ord_p_dag}/plans",
                        {"expectedRevision": 1, "windowStart": d1_s, "windowEnd": d2_e, "topK": 3,
                         "constraints": {"sameDayRequired": False, "allowCrossDay": True}},
                        token=tok_p, headers={"X-Progress-Id": prog_id})
    assert p_cross.get("plans"), f"allowCrossDay=true must yield feasible plans, got {p_cross}"
    cand = p_cross["plans"][0]
    items_by_id = {x["itemId"]: x for x in cand["items"]}
    tA_end = datetime.fromisoformat(items_by_id[it_pA]["serviceEnd"].replace("Z", "+00:00"))
    tB_start = datetime.fromisoformat(items_by_id[it_pB]["serviceStart"].replace("Z", "+00:00"))
    gap_sec = (tB_start - tA_end).total_seconds()
    assert gap_sec >= 300, f"DAG minGap violated: {gap_sec}"
    print(f"CROSS_DAY_DAG_OK: gapSec={gap_sec} tA_end={tA_end.isoformat()} tB_start={tB_start.isoformat()}")

    # Read SSE progress stream (Accept: text/event-stream)
    sse_st, sse_raw, sse_hdr = req("GET", f"/api/tenants/{tid_a}/exam-orders/{ord_p_dag}/plan-progress/{prog_id}/events",
                                   token=tok_p, headers={"Accept": "text/event-stream"}, expected=(200,))
    assert "data:" in sse_raw and "id:" in sse_raw, f"Expected SSE frames, got: {sse_raw[:300]}"
    ids = [ln.split(":", 1)[1].strip() for ln in sse_raw.splitlines() if ln.startswith("id:")]
    print(f"SSE_PROGRESS_OK: frames={len(ids)} firstId={ids[0]} lastId={ids[-1]}")
    # Reconnect with Last-Event-ID = lastId -> must return 204 terminal catch-up!
    req("GET", f"/api/tenants/{tid_a}/exam-orders/{ord_p_dag}/plan-progress/{prog_id}/events",
        token=tok_p, headers={"Accept": "text/event-stream", "Last-Event-ID": ids[-1]}, expected=(204,))
    print("SSE_LAST_EVENT_ID_204_OK")
    # Reconnect from firstId (replay test) -> must succeed (200)
    if len(ids) >= 2:
        req("GET", f"/api/tenants/{tid_a}/exam-orders/{ord_p_dag}/plan-progress/{prog_id}/events",
            token=tok_p, headers={"Accept": "text/event-stream", "Last-Event-ID": ids[0]}, expected=(200,))
    # Q cannot read P's progressId
    req("GET", f"/api/tenants/{tid_a}/exam-orders/{ord_p_dag}/plan-progress/{prog_id}/events",
        token=tok_q, headers={"Accept": "text/event-stream"}, expected=(403, 404))
    print("SSE_Q_ISOLATION_403_404_OK")

    # Confirm P's cross-day DAG + consumable order
    hold_p_key = str(uuid.uuid4())
    _, hp, _ = req("POST", f"/api/tenants/{tid_a}/holds",
                   {"planId": cand["planId"], "planDigest": cand["planDigest"]},
                   token=tok_p, headers={"Idempotency-Key": hold_p_key}, expected=(201,))
    # Tamper tests (Group 4): idempotency key reused with wrong payload, tampered planDigest, stale expectedHoldVersion
    req("POST", f"/api/tenants/{tid_a}/holds",
        {"planId": str(uuid.uuid4()), "planDigest": cand["planDigest"]},
        token=tok_p, headers={"Idempotency-Key": hold_p_key}, expected=(409,))
    req("POST", f"/api/tenants/{tid_a}/holds",
        {"planId": cand["planId"], "planDigest": "0" * 64},
        token=tok_p, headers={"Idempotency-Key": str(uuid.uuid4())}, expected=(409,))
    req("POST", f"/api/tenants/{tid_a}/holds/{hp['holdId']}/confirm",
        {"expectedHoldVersion": 999, "planDigest": cand["planDigest"]},
        token=tok_p, headers={"Idempotency-Key": str(uuid.uuid4())}, expected=(409,))
    conf_p_key = str(uuid.uuid4())
    _, ap, _ = req("POST", f"/api/tenants/{tid_a}/holds/{hp['holdId']}/confirm",
                   {"expectedHoldVersion": 1, "planDigest": cand["planDigest"]},
                   token=tok_p, headers={"Idempotency-Key": conf_p_key}, expected=(201,))
    # Confirm key reused with wrong payload -> 409!
    req("POST", f"/api/tenants/{tid_a}/holds/{hp['holdId']}/confirm",
        {"expectedHoldVersion": 2, "planDigest": cand["planDigest"]},
        token=tok_p, headers={"Idempotency-Key": conf_p_key}, expected=(409,))
    print(f"G3_DAG_CONFIRM_OK: apptId={ap['appointmentId']} tasks={len(ap['tasks'])}")

    print("=== GROUP 4: Concurrent Barrier Race, Stock Exhaustion, & Natural Hold Expiry ===")
    # Setup fresh single-capacity unit C with consumable (1 remaining out of 2!) on D1
    stC, srC, svC, eqC, evC, rmC, rvC = mk_unit("c", f"capc{tag}", d1, d1_s, d1_e, quota_cap=5)
    _, exC, _ = req("POST", f"/api/tenants/{tid_a}/exam-items",
                    {"code": f"g4-exc-{tag}", "name": "并发耗材项C", "categoryCode": "imaging", "description": "G4 race"}, token=tok_a, expected=(201,))
    req("PUT", f"/api/tenants/{tid_a}/departments/{dept_id}/rooms/{rmC}/supported-exam-items",
        {"expectedVersion": rvC, "examItemIds": [exC["id"]]}, token=tok_a)
    req("PUT", f"/api/tenants/{tid_a}/departments/{dept_id}/staff/{stC}/resource/qualifications",
        {"expectedVersion": svC, "examItemIds": [exC["id"]], "equipmentIds": [eqC]}, token=tok_a)
    setup_exam(tid_a, tok_a, exC["id"], int(exC["version"]), rmC, eqC, srC, f"capc{tag}", cons_id, 1, [], today_local)

    # Create orders for P & Q targeting the single remaining unit of consumable (initial=2, 1 reserved by G3 -> 1 left!)
    ord_rp, ord_rq = str(uuid.uuid4()), str(uuid.uuid4())
    req("POST", f"/api/tenants/{tid_a}/exam-orders",
        {"id": ord_rp, "patientId": pat_p_id, "items": [{"id": str(uuid.uuid4()), "examItemId": exC["id"], "prerequisiteItemIds": []}]},
        token=tok_a, expected=(201,))
    req("POST", f"/api/tenants/{tid_a}/exam-orders",
        {"id": ord_rq, "patientId": pat_q_id, "items": [{"id": str(uuid.uuid4()), "examItemId": exC["id"], "prerequisiteItemIds": []}]},
        token=tok_a, expected=(201,))
    _, prp, _ = req("POST", f"/api/tenants/{tid_a}/exam-orders/{ord_rp}/plans",
                    {"expectedRevision": 1, "windowStart": d1_s, "windowEnd": d1_e, "topK": 1}, token=tok_p)
    _, prq, _ = req("POST", f"/api/tenants/{tid_a}/exam-orders/{ord_rq}/plans",
                    {"expectedRevision": 1, "windowStart": d1_s, "windowEnd": d1_e, "topK": 1}, token=tok_q)
    cp, cq = prp["plans"][0], prq["plans"][0]

    # Barrier race!
    barrier = threading.Barrier(2)
    race_results: list[tuple[str, int, Any, str]] = []
    def racer(label: str, tok: str, plan: dict[str, Any]):
        k = str(uuid.uuid4())
        barrier.wait()
        hdr = {"Content-Type": "application/json", "Authorization": f"Bearer {tok}", "Idempotency-Key": k}
        r = urllib.request.Request(BASE + f"/api/tenants/{tid_a}/holds",
                                   json.dumps({"planId": plan["planId"], "planDigest": plan["planDigest"]}).encode(),
                                   hdr, method="POST")
        try:
            with urllib.request.urlopen(r, timeout=20) as resp:
                race_results.append((label, resp.status, json.loads(resp.read().decode()), k))
        except urllib.error.HTTPError as e:
            race_results.append((label, e.code, e.read().decode()[:200], k))
    t1 = threading.Thread(target=racer, args=("P", tok_p, cp))
    t2 = threading.Thread(target=racer, args=("Q", tok_q, cq))
    t1.start(); t2.start(); t1.join(); t2.join()
    statuses = sorted(x[1] for x in race_results)
    print("RACE_RESULTS:", [(x[0], x[1]) for x in race_results])
    assert statuses == [201, 409], f"Expected exactly [201, 409], got {statuses}"
    winner = next(x for x in race_results if x[1] == 201)
    win_tok = tok_p if winner[0] == "P" else tok_q
    win_plan = cp if winner[0] == "P" else cq
    win_hold_id = winner[2]["holdId"]
    # Winner idempotent replay -> 200
    _, win_rep, _ = req("POST", f"/api/tenants/{tid_a}/holds",
                        {"planId": win_plan["planId"], "planDigest": win_plan["planDigest"]},
                        token=win_tok, headers={"Idempotency-Key": winner[3]}, expected=(200,))
    assert win_rep["holdId"] == win_hold_id and win_rep.get("replayed") is True
    # Stock exhaustion check: now 2/2 reserved! Create a 3rd order using cons_id -> POST /plans should be infeasible (0 left)!
    ord_exh = str(uuid.uuid4())
    req("POST", f"/api/tenants/{tid_a}/exam-orders",
        {"id": ord_exh, "patientId": pat_q_id if winner[0] == "P" else pat_p_id,
         "items": [{"id": str(uuid.uuid4()), "examItemId": exC["id"], "prerequisiteItemIds": []}]},
        token=tok_a, expected=(201,))
    _, p_exh, _ = req("POST", f"/api/tenants/{tid_a}/exam-orders/{ord_exh}/plans",
                      {"expectedRevision": 1, "windowStart": d1_s, "windowEnd": d1_e, "topK": 1},
                      token=tok_q if winner[0] == "P" else tok_p)
    assert not p_exh.get("plans"), f"Exhausted consumable MUST reject plans, got {p_exh}"
    print(f"STOCK_EXHAUSTION_OK: status={p_exh.get('status')}")

    # Wait for winner's unconfirmed hold to EXPIRE naturally (~120s TTL -> poll up to 140s!)
    print(f"WAITING_FOR_NATURAL_HOLD_EXPIRY holdId={win_hold_id} ...")
    expired = False
    for _ in range(75):
        time.sleep(2)
        _, hd, _ = req("GET", f"/api/tenants/{tid_a}/holds/{win_hold_id}", token=win_tok)
        if hd.get("state") == "EXPIRED":
            expired = True
            break
    assert expired, f"Hold {win_hold_id} did not expire naturally within 150s!"
    # Attempt to confirm expired hold -> MUST be rejected (409)!
    req("POST", f"/api/tenants/{tid_a}/holds/{win_hold_id}/confirm",
        {"expectedHoldVersion": 1, "planDigest": win_plan["planDigest"]},
        token=win_tok, headers={"Idempotency-Key": str(uuid.uuid4())}, expected=(409,))
    print("HOLD_EXPIRY_AND_REJECT_CONFIRM_OK")

    # Verify already-confirmed D-INT-01 & G3 holds are still CONFIRMED (not swept!)
    _, d01_appt, _ = req("GET", f"/api/tenants/{tid_a}/appointments/{STATE01['appointmentId']}", token=tok_p)
    assert d01_appt.get("status") == "CONFIRMED"
    _, g3_appt, _ = req("GET", f"/api/tenants/{tid_a}/appointments/{ap['appointmentId']}", token=tok_p)
    assert g3_appt.get("status") == "CONFIRMED"

    state_g34 = {
        "consumableId": cons_id,
        "dagOrderId": ord_p_dag,
        "dagAppointmentId": ap["appointmentId"],
        "dagItemAId": it_pA,
        "dagItemBId": it_pB,
        "dagExamAId": exA["id"],
        "dagExamBId": exB["id"],
        "dagDay1": d1,
        "dagDay2": d2,
        "progressId": prog_id,
        "expiredHoldId": win_hold_id,
        "raceWinner": winner[0],
        "unitCEq": eqC, "unitCRm": rmC, "unitCSr": srC,
    }
    (OUT_DIR / "g34-state.json").write_text(json.dumps(state_g34, ensure_ascii=False, indent=2), encoding="utf-8")
    print("G3_G4_ALL_PASS")


if __name__ == "__main__":
    main()
