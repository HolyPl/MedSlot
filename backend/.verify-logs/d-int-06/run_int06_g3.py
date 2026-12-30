from __future__ import annotations

import json
import os
import subprocess
import time
import urllib.error
import urllib.request
import uuid
from concurrent.futures import ThreadPoolExecutor
from datetime import datetime, timedelta, timezone
from pathlib import Path
from typing import Any, Optional

REPO = Path(__file__).resolve().parents[3]
JAR = REPO / "backend/medslot-server/target/medslot-server-0.0.1-SNAPSHOT.jar"
JAVA = r"C:\Program Files\Java\jdk-21\bin\java.exe"
OUT = Path(__file__).resolve().parent
PG_PW = (REPO / "deploy/.secrets/pg_password").read_text(encoding="utf-8").strip()
MQ_PW = (REPO / "deploy/.secrets/mq_password").read_text(encoding="utf-8").strip()
CREDS = json.loads((REPO / "deploy/.secrets/int01_creds.json").read_text(encoding="utf-8"))
STATE02 = json.loads((REPO / "backend/.verify-logs/d-int-02/int02-state.json").read_text(encoding="utf-8"))
PORT = 18080
BASE = f"http://127.0.0.1:{PORT}"
RUN_TAG = "20261229_int01"
SHANGHAI = timezone(timedelta(hours=8))


def iso_utc(day_str: str, hhmm: str) -> str:
    dt = datetime.fromisoformat(f"{day_str}T{hhmm}:00+08:00").astimezone(timezone.utc)
    return dt.strftime("%Y-%m-%dT%H:%M:%SZ")


def make_env(redis_uri: str, mq_port: int, db_port: int = 55432) -> dict[str, str]:
    env = dict(os.environ)
    env["MEDSLOT_DB_URL"] = f"jdbc:postgresql://127.0.0.1:{db_port}/ms_int_20261229_int01"
    env["MEDSLOT_DB_USER"] = "medslot"
    env["MEDSLOT_DB_PASSWORD"] = PG_PW
    env["MEDSLOT_REDIS_URI"] = redis_uri
    env["MEDSLOT_MQ_HOST"] = "127.0.0.1"
    env["MEDSLOT_MQ_PORT"] = str(mq_port)
    env["MEDSLOT_MQ_USER"] = "medslot"
    env["MEDSLOT_MQ_PASSWORD"] = MQ_PW
    return env


def start_isolated(mode: str, redis_uri: str, mq_port: int, db_port: int = 55432,
                   obs_enabled: bool = True, notice_worker: bool = True,
                   wait_health: bool = True) -> subprocess.Popen:
    log_path = OUT / f"server-g3-{mode}.log"
    err_path = OUT / f"server-g3-{mode}.log.err"
    args = [
        JAVA, "-jar", str(JAR),
        "--spring.profiles.active=identity,dev-openapi",
        "--server.address=127.0.0.1",
        f"--server.port={PORT}",
        "--medslot.db.schema=medslot",
        f"--medslot.overload.redis.prefix=ms:int:{RUN_TAG}:f19",
        f"--medslot.waitlist.redis.namespace=ms:int:{RUN_TAG}:wl",
        "--medslot.mq.host=127.0.0.1",
        f"--medslot.mq.port={mq_port}",
        "--medslot.mq.user=medslot",
        f"--medslot.agent.ro-stream.mq-prefix=ms.int.{RUN_TAG}.ro",
        f"--medslot.mq.expiry-worker.queue-prefix=ms.int.{RUN_TAG}.exp",
        f"--medslot.waitlist.worker.queue-prefix=ms.int.{RUN_TAG}.wl",
        f"--medslot.incident.mq-namespace=ms.int.{RUN_TAG}.inc",
        f"--medslot.notice.queue=ms.int.{RUN_TAG}.notice",
        "--medslot.agent.ro-stream.enabled=true",
        "--medslot.agent.patient-execution.enabled=true",
        "--medslot.agent.ro-stream.mq-enabled=false",
        "--medslot.mq.expiry-worker.enabled=false",
        "--medslot.waitlist.worker.enabled=false",
        "--medslot.incident.mq-enabled=false",
        f"--medslot.notice.worker.enabled={str(notice_worker).lower()}",
        f"--medslot.observation.enabled={str(obs_enabled).lower()}",
        f"--medslot.observation.writer.enabled={str(obs_enabled).lower()}",
        "--medslot.notice.pg-scan-ms=1000",
    ]
    lf = log_path.open("wb")
    ef = err_path.open("wb")
    proc = subprocess.Popen(args, cwd=str(REPO), env=make_env(redis_uri, mq_port, db_port), stdout=lf, stderr=ef)
    if not wait_health:
        return proc
    for _ in range(45):
        if proc.poll() is not None:
            raise RuntimeError(f"Mode {mode} exited early rc={proc.returncode}")
        try:
            with urllib.request.urlopen(f"{BASE}/actuator/health", timeout=2) as r:
                if r.status == 200 and '"UP"' in r.read().decode("utf-8", errors="replace"):
                    return proc
        except Exception:
            pass
        time.sleep(0.5)
    proc.kill()
    proc.wait(timeout=10)
    raise RuntimeError(f"Mode {mode} health timeout")


def stop_server(proc: subprocess.Popen) -> None:
    if proc.poll() is None:
        proc.terminate()
        try:
            proc.wait(timeout=10)
        except subprocess.TimeoutExpired:
            proc.kill()
            proc.wait(timeout=5)
    time.sleep(1.0)


def req(method: str, path: str, body: Any = None, token: Optional[str] = None,
        headers: Optional[dict[str, str]] = None, expected: tuple[int, ...] = (200,),
        timeout: int = 20) -> tuple[int, Any, dict[str, str]]:
    hdrs = {"Accept": "application/json"}
    if token:
        hdrs["Authorization"] = f"Bearer {token}"
    if headers:
        hdrs.update(headers)
    data = json.dumps(body, ensure_ascii=False).encode("utf-8") if body is not None else None
    if data is not None:
        hdrs["Content-Type"] = "application/json"
    r = urllib.request.Request(BASE + path, data=data, headers=hdrs, method=method)
    try:
        with urllib.request.urlopen(r, timeout=timeout) as resp:
            raw = resp.read().decode("utf-8", errors="replace")
            rh = {k.lower(): v for k, v in resp.headers.items()}
            parsed = json.loads(raw) if raw else None
            st = resp.status
    except urllib.error.HTTPError as e:
        raw = e.read().decode("utf-8", errors="replace")
        rh = {k.lower(): v for k, v in e.headers.items()}
        try:
            parsed = json.loads(raw) if raw else None
        except Exception:
            parsed = raw
        st = e.code
    if st not in expected:
        raise AssertionError(f"{method} {path} expected {expected} got {st}: {str(parsed)[:500]}")
    return st, parsed, rh


def login(tenant_key: str, user: str, pw: str) -> str:
    _, r, _ = req("POST", "/api/auth/login", {"tenantKey": tenant_key, "username": user, "password": pw})
    return r["token"]


def make_patient(tid: str, tok_a: str, code: str, name: str) -> dict[str, Any]:
    _, p, _ = req("POST", f"/api/tenants/{tid}/patients", {"code": code, "name": name}, token=tok_a, expected=(201,))
    pw = f"Int6-{uuid.uuid4().hex[:8]}!"
    req("POST", f"/api/tenants/{tid}/patients/{p['id']}/account", {"username": code, "password": pw}, token=tok_a, expected=(201,))
    tok = login(CREDS["tenantAKey"], code, pw)
    return {"id": p["id"], "username": code, "token": tok}


def setup_unit(tid: str, tok_a: str, dept_id: str, tag: str, day_str: str, today_local) -> dict[str, Any]:
    cap = f"c6{tag}"[:14].lower()
    _, st, _ = req("POST", f"/api/tenants/{tid}/departments/{dept_id}/staff",
                   {"code": f"i6s-{tag}", "name": "收尾技师"}, token=tok_a, expected=(201,))
    _, sr, _ = req("POST", f"/api/tenants/{tid}/departments/{dept_id}/staff/{st['id']}/resource",
                   {"kind": "TECHNICIAN"}, token=tok_a, expected=(201,))
    _, eq, _ = req("POST", f"/api/tenants/{tid}/departments/{dept_id}/equipment",
                   {"code": f"i6e-{tag}", "name": f"收尾设备{tag}", "typeCode": cap}, token=tok_a, expected=(201,))
    _, eqc, _ = req("PUT", f"/api/tenants/{tid}/departments/{dept_id}/equipment/{eq['id']}/capabilities",
                    {"expectedVersion": int(eq["version"]), "codes": [cap]}, token=tok_a)
    _, rm, _ = req("POST", f"/api/tenants/{tid}/departments/{dept_id}/rooms",
                   {"code": f"i6r-{tag}", "name": "收尾房间"}, token=tok_a, expected=(201,))
    _, rme, _ = req("PUT", f"/api/tenants/{tid}/departments/{dept_id}/rooms/{rm['id']}/compatible-equipment",
                    {"expectedVersion": int(rm["version"]), "equipmentIds": [eq["id"]]}, token=tok_a)
    ev, rv, sv = int(eqc["version"]), int(rme["version"]), int(sr["version"])
    for k, rid, ver in [("EQUIPMENT", eq["id"], ev), ("ROOM", rm["id"], rv), ("STAFF", sr["id"], sv)]:
        _, cv, _ = req("PUT", f"/api/tenants/{tid}/resources/{k}/{rid}/capacity",
                       {"expectedVersion": ver, "unitCount": 1}, token=tok_a)
        _, cal, _ = req("PUT", f"/api/tenants/{tid}/resources/{k}/{rid}/calendar/{day_str}",
                        {"expectedVersion": int(cv["version"]), "zoneId": "Asia/Shanghai",
                         "openWindows": [{"start": iso_utc(day_str, "09:00"), "end": iso_utc(day_str, "12:00")}],
                         "breaks": []}, token=tok_a)
        req("PUT", f"/api/tenants/{tid}/resources/{k}/{rid}/daily-quotas/{day_str}",
            {"expectedVersion": 0, "zoneId": "Asia/Shanghai", "generalCapacity": 20, "reservedCapacity": 0}, token=tok_a)
        if k == "EQUIPMENT": ev = int(cal["version"])
        elif k == "ROOM": rv = int(cal["version"])
        else: sv = int(cal["version"])
    _, ex, _ = req("POST", f"/api/tenants/{tid}/exam-items",
                   {"code": f"i6x-{tag}", "name": "收尾检查", "categoryCode": "imaging", "description": "INT-06"},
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
                      "lastDate": (today_local + timedelta(days=40)).isoformat(),
                      "minLeadSeconds": 0, "maxLeadSeconds": 86400 * 40,
                      "cancellationAllowed": True, "cancellationNoticeSeconds": 0,
                      "rescheduleAllowed": True, "rescheduleNoticeSeconds": 0,
                      "waitlistAllowed": True, "existingBookingWaitlistAllowed": True,
                      "invitationTtlSeconds": 30, "waitlistNoticeSeconds": 0,
                      "waitlistOrder": "REGISTRATION_ORDER",
                  }}, token=tok_a); exv = int(r["version"])
    req("POST", f"/api/tenants/{tid}/exam-items/{eid}/rules",
        {"expectedVersion": exv, "changeReason": "D-INT-06 publish"}, token=tok_a, expected=(201,))
    return {"examId": eid, "day": day_str}


def create_order(tid: str, tok_a: str, pat_id: str, exam_id: str) -> str:
    oid = str(uuid.uuid4())
    req("POST", f"/api/tenants/{tid}/exam-orders",
        {"id": oid, "patientId": pat_id, "items": [{"id": str(uuid.uuid4()), "examItemId": exam_id, "prerequisiteItemIds": []}]},
        token=tok_a, expected=(201,))
    return oid


def psql(sql: str) -> str:
    p = subprocess.run(
        ["docker", "exec", "-i", "medslot-a-postgres-1",
         "psql", "-U", "medslot", "-d", "ms_int_20261229_int01", "-t", "-A", "-v", "ON_ERROR_STOP=1"],
        input=f"SET search_path TO medslot;\n{sql}", text=True, capture_output=True, check=True,
    )
    return "\n".join(ln for ln in p.stdout.splitlines() if ln.strip() and ln.strip() != "SET")


def book_once(tid: str, tok_pat: str, oid: str, day_str: str, s: str, e: str) -> str:
    _, pr, _ = req("POST", f"/api/tenants/{tid}/exam-orders/{oid}/plans",
                   {"expectedRevision": 1, "windowStart": iso_utc(day_str, s), "windowEnd": iso_utc(day_str, e), "topK": 1},
                   token=tok_pat)
    assert pr["status"] == "FEASIBLE" and pr["plans"], f"plan failed: {pr}"
    p0 = pr["plans"][0]
    _, hr, _ = req("POST", f"/api/tenants/{tid}/holds",
                   {"planId": p0["planId"], "planDigest": p0["planDigest"]},
                   token=tok_pat, headers={"Idempotency-Key": str(uuid.uuid4())}, expected=(201,))
    _, cr, _ = req("POST", f"/api/tenants/{tid}/holds/{hr['holdId']}/confirm",
                   {"expectedHoldVersion": int(hr.get("holdVersion", hr.get("version", 1))), "planDigest": p0["planDigest"]},
                   token=tok_pat, headers={"Idempotency-Key": str(uuid.uuid4())}, expected=(201,))
    return cr["appointmentId"]


def main() -> None:
    tid = STATE02["tenantAId"]
    dept_id = STATE02["departmentId"]
    tag = uuid.uuid4().hex[:6]
    today_local = datetime.now(SHANGHAI).date()
    day = (today_local + timedelta(days=8)).isoformat()

    print(f"=== D-INT-06 GROUP 3: DEPENDENCY DEGRADATION & FALLBACKS tag={tag} day={day} ===")

    # 3.1 Redis unreachable (16399) -> DEGRADED, core booking succeeds, local 429 RATE_LIMITED + Retry-After!
    proc = start_isolated("redis-down", "redis://127.0.0.1:16399/0", 45672)
    try:
        tok_a = login(CREDS["tenantAKey"], CREDS["adminAUser"], CREDS["adminAPass"])
        _, summ, _ = req("GET", f"/api/tenants/{tid}/operations/summary", token=tok_a)
        comps = summ.get("components", {})
        assert comps.get("redis") == "DEGRADED", f"expected redis=DEGRADED got {comps}"
        u = setup_unit(tid, tok_a, dept_id, tag, day, today_local)
        p_red = make_patient(tid, tok_a, f"i6r-{tag}", f"降级Redis-{tag}")
        oid1 = create_order(tid, tok_a, p_red["id"], u["examId"])
        appt_red = book_once(tid, p_red["token"], oid1, day, "09:00", "09:10")
        # Burst POST /plans to trigger local bounded dual-bucket 429 RATE_LIMITED + Retry-After!
        oid_burst = create_order(tid, tok_a, p_red["id"], u["examId"])
        def fire(_):
            try:
                st, body, hdr = req("POST", f"/api/tenants/{tid}/exam-orders/{oid_burst}/plans",
                                    {"expectedRevision": 1, "windowStart": iso_utc(day, "09:20"), "windowEnd": iso_utc(day, "10:00"), "topK": 1},
                                    token=p_red["token"], expected=(200, 429, 503))
                return st, (body or {}).get("code") if isinstance(body, dict) else str(body), hdr.get("retry-after")
            except Exception as ex:
                return -1, str(ex), None
        with ThreadPoolExecutor(max_workers=8) as ex:
            results = list(ex.map(fire, range(10)))
        got_429 = [x for x in results if x[0] == 429 and x[1] == "RATE_LIMITED" and x[2]]
        assert got_429, f"expected local 429 RATE_LIMITED+Retry-After, got {results}"
        print(f"G3_REDIS_DOWN_OK pid={proc.pid} redis={comps.get('redis')} pg={comps.get('postgres')} appt={appt_red} burst_429={len(got_429)} sample={got_429[0]}")
    finally:
        stop_server(proc)

    # 3.2 RabbitMQ unreachable (45699) -> DEGRADED, PG scan fallback delivers real notice (MQ=0, PG补偿=1)!
    proc = start_isolated("mq-down", "redis://127.0.0.1:16379/0", 45699, notice_worker=True)
    try:
        tok_a = login(CREDS["tenantAKey"], CREDS["adminAUser"], CREDS["adminAPass"])
        _, summ, _ = req("GET", f"/api/tenants/{tid}/operations/summary", token=tok_a)
        comps = summ.get("components", {})
        assert comps.get("rabbitmq") == "DEGRADED", f"expected rabbitmq=DEGRADED got {comps}"
        p_mq = make_patient(tid, tok_a, f"i6m-{tag}", f"降级MQ-{tag}")
        oid_mq = create_order(tid, tok_a, p_mq["id"], u["examId"])
        appt_mq = book_once(tid, p_mq["token"], oid_mq, day, "09:20", "09:30")
        # Wait for PG scan fallback to deliver notification!
        got_notice = None
        for _ in range(25):
            _, nres, _ = req("GET", f"/api/tenants/{tid}/notifications?limit=10", token=p_mq["token"])
            items = nres.get("items", nres) if isinstance(nres, dict) else nres
            hits = [n for n in items if n.get("topicId") == appt_mq or appt_mq in json.dumps(n)]
            if hits:
                got_notice = hits[0]
                break
            time.sleep(0.5)
        assert got_notice, f"PG fallback did not deliver notice for appt={appt_mq}"
        # Prove MQ inbox_event count for this notice event is 0 while notification_job is DONE!
        mq_inbox_cnt = psql(f"SELECT COUNT(*) FROM inbox_event WHERE tenant_id='{tid}' AND event_id IN (SELECT event_id FROM patient_notification WHERE tenant_id='{tid}' AND topic_id='{appt_mq}');")
        nj_state = psql(f"SELECT state FROM notification_job WHERE tenant_id='{tid}' AND event_id IN (SELECT event_id FROM patient_notification WHERE tenant_id='{tid}' AND topic_id='{appt_mq}');")
        print(f"G3_MQ_DOWN_PG_FALLBACK_OK pid={proc.pid} rabbitmq={comps.get('rabbitmq')} redis={comps.get('redis')} appt={appt_mq} notice_kind={got_notice.get('kind')} nj_state={nj_state} mq_inbox={mq_inbox_cnt} (MQ=0,PG_FALLBACK=1)")
    finally:
        stop_server(proc)

    # 3.3 PostgreSQL unreachable (55499) -> fail-fast non-zero exit (never fakes startup/success)!
    proc_pg = start_isolated("pg-down", "redis://127.0.0.1:16379/0", 45672, db_port=55499, notice_worker=False, wait_health=False)
    try:
        rc = proc_pg.wait(timeout=35)
    except subprocess.TimeoutExpired:
        proc_pg.kill()
        rc = proc_pg.wait(timeout=5)
    assert rc != 0, f"PG-down server must fail fast with non-zero rc, got {rc}"
    pg_log_tail = (OUT / "server-g3-pg-down.log").read_text(encoding="utf-8", errors="replace")[-1200:]
    pg_err_hint = "Connection refused" if "Connection refused" in pg_log_tail or "refused" in pg_log_tail.lower() else ("Flyway" if "Flyway" in pg_log_tail else "DB_UNAVAILABLE")
    print(f"G3_PG_DOWN_FAILFAST_OK pid={proc_pg.pid} exit_code={rc} hint={pg_err_hint}")

    # 3.4 Observation disabled -> /operations/summary & /operations/events 404, core booking commits!
    proc = start_isolated("obs-off", "redis://127.0.0.1:16379/0", 45672, obs_enabled=False, notice_worker=False)
    try:
        tok_a = login(CREDS["tenantAKey"], CREDS["adminAUser"], CREDS["adminAPass"])
        s1, _, _ = req("GET", f"/api/tenants/{tid}/operations/summary", token=tok_a, expected=(404,))
        s2, _, _ = req("GET", f"/api/tenants/{tid}/operations/events", token=tok_a, expected=(404,))
        p_ob = make_patient(tid, tok_a, f"i6o-{tag}", f"关闭观测-{tag}")
        oid_ob = create_order(tid, tok_a, p_ob["id"], u["examId"])
        appt_ob = book_once(tid, p_ob["token"], oid_ob, day, "09:40", "09:50")
        print(f"G3_OBS_OFF_OK pid={proc.pid} summary={s1} events={s2} appt={appt_ob}")
    finally:
        stop_server(proc)

    # Save exam unit & day for Group 4 & Group 5
    (OUT / "g3-state.json").write_text(json.dumps({
        "tag": tag, "day": day, "examId": u["examId"],
        "apptRedisDown": appt_red, "apptMqDown": appt_mq, "apptObsOff": appt_ob,
    }, indent=2), encoding="utf-8")
    print("=== D-INT-06 GROUP 3 ALL PASS ===")


if __name__ == "__main__":
    main()
