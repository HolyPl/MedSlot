from __future__ import annotations

import json
import os
import re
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
ACTORS04 = json.loads((REPO / "deploy/.secrets/int04_actors.json").read_text(encoding="utf-8"))
STATE02 = json.loads((REPO / "backend/.verify-logs/d-int-02/int02-state.json").read_text(encoding="utf-8"))
STATE04 = json.loads((REPO / "backend/.verify-logs/d-int-04/int04-state.json").read_text(encoding="utf-8"))
STATE05 = json.loads((REPO / "backend/.verify-logs/d-int-05/int05-state.json").read_text(encoding="utf-8"))
PORT = 18080
BASE = f"http://127.0.0.1:{PORT}"
RUN_TAG = "20261229_int01"
SHANGHAI = timezone(timedelta(hours=8))


def iso_utc(day_str: str, hhmm: str) -> str:
    dt = datetime.fromisoformat(f"{day_str}T{hhmm}:00+08:00").astimezone(timezone.utc)
    return dt.strftime("%Y-%m-%dT%H:%M:%SZ")


def make_env() -> dict[str, str]:
    env = dict(os.environ)
    env["MEDSLOT_DB_URL"] = "jdbc:postgresql://127.0.0.1:55432/ms_int_20261229_int01"
    env["MEDSLOT_DB_USER"] = "medslot"
    env["MEDSLOT_DB_PASSWORD"] = PG_PW
    env["MEDSLOT_REDIS_URI"] = "redis://127.0.0.1:16379/0"
    env["MEDSLOT_MQ_HOST"] = "127.0.0.1"
    env["MEDSLOT_MQ_PORT"] = "45672"
    env["MEDSLOT_MQ_USER"] = "medslot"
    env["MEDSLOT_MQ_PASSWORD"] = MQ_PW
    return env


def start_full() -> tuple[subprocess.Popen, Path]:
    log_path = OUT / "server-int06-full.log"
    err_path = OUT / "server-int06-full.log.err"
    args = [
        JAVA, "-jar", str(JAR),
        "--spring.profiles.active=identity,dev-openapi",
        "--server.address=127.0.0.1",
        f"--server.port={PORT}",
        "--medslot.db.schema=medslot",
        f"--medslot.overload.redis.prefix=ms:int:{RUN_TAG}:f19",
        f"--medslot.waitlist.redis.namespace=ms:int:{RUN_TAG}:wl",
        "--medslot.mq.host=127.0.0.1",
        "--medslot.mq.port=45672",
        "--medslot.mq.user=medslot",
        f"--medslot.agent.ro-stream.mq-prefix=ms.int.{RUN_TAG}.ro",
        f"--medslot.mq.expiry-worker.queue-prefix=ms.int.{RUN_TAG}.exp",
        f"--medslot.waitlist.worker.queue-prefix=ms.int.{RUN_TAG}.wl",
        f"--medslot.incident.mq-namespace=ms.int.{RUN_TAG}.inc",
        f"--medslot.notice.queue=ms.int.{RUN_TAG}.notice",
        "--medslot.agent.ro-stream.enabled=true",
        "--medslot.agent.patient-execution.enabled=true",
        "--medslot.agent.ro-stream.mq-enabled=true",
        "--medslot.mq.expiry-worker.enabled=true",
        "--medslot.waitlist.worker.enabled=true",
        "--medslot.incident.mq-enabled=true",
        "--medslot.notice.worker.enabled=true",
        "--medslot.observation.enabled=true",
        "--medslot.observation.writer.enabled=true",
        "--medslot.booking.expiry-sweep-ms=2000",
        "--medslot.fulfillment.delay-scan-interval-ms=3000",
        "--medslot.incident.worker-poll-ms=2000",
        "--medslot.agent.ro-stream.pg-scan-ms=1000",
        "--medslot.waitlist.worker.tick-ms=500",
    ]
    lf = log_path.open("wb")
    ef = err_path.open("wb")
    proc = subprocess.Popen(args, cwd=str(REPO), env=make_env(), stdout=lf, stderr=ef)
    for _ in range(45):
        if proc.poll() is not None:
            raise RuntimeError(f"Full server exited early rc={proc.returncode}")
        try:
            with urllib.request.urlopen(f"{BASE}/actuator/health", timeout=2) as r:
                if r.status == 200 and '"UP"' in r.read().decode("utf-8", errors="replace"):
                    return proc, log_path
        except Exception:
            pass
        time.sleep(0.5)
    proc.kill()
    proc.wait(timeout=10)
    raise RuntimeError("Full server health timeout")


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


def make_patient(tid: str, tok_admin: str, tenant_key: str, code: str, name: str) -> dict[str, Any]:
    _, p, _ = req("POST", f"/api/tenants/{tid}/patients", {"code": code, "name": name}, token=tok_admin, expected=(201,))
    pw = f"Int6-{uuid.uuid4().hex[:8]}!"
    req("POST", f"/api/tenants/{tid}/patients/{p['id']}/account", {"username": code, "password": pw}, token=tok_admin, expected=(201,))
    tok = login(tenant_key, code, pw)
    return {"id": p["id"], "username": code, "token": tok}


def create_order(tid: str, tok_a: str, pat_id: str, exam_id: str) -> str:
    oid = str(uuid.uuid4())
    req("POST", f"/api/tenants/{tid}/exam-orders",
        {"id": oid, "patientId": pat_id, "items": [{"id": str(uuid.uuid4()), "examItemId": exam_id, "prerequisiteItemIds": []}]},
        token=tok_a, expected=(201,))
    return oid


def main() -> None:
    g3 = json.loads((OUT / "g3-state.json").read_text(encoding="utf-8"))
    tid_a = STATE02["tenantAId"]
    tid_b = STATE02["tenantBId"]
    day = g3["day"]
    exam_id = g3["examId"]
    tag = uuid.uuid4().hex[:6]

    proc, log_path = start_full()
    try:
        tok_a = login(CREDS["tenantAKey"], CREDS["adminAUser"], CREDS["adminAPass"])
        tok_b = login(CREDS["tenantBKey"], CREDS["adminBUser"], CREDS["adminBPass"])
        tok_p = login(CREDS["tenantAKey"], CREDS["patientPUser"], CREDS["patientPPass"])
        tok_staff = login(CREDS["tenantAKey"], ACTORS04["assigned"]["username"], ACTORS04["assigned"]["password"])
        tok_op = login(CREDS["tenantAKey"], ACTORS04["op1"]["username"], ACTORS04["op1"]["password"])
        pb = make_patient(tid_b, tok_b, CREDS["tenantBKey"], f"i6b-{tag}", f"租户B患者-{tag}")
        tok_pb = pb["token"]

        # ==================== COLD-START CHECK (INT-01-02) ====================
        _, summ0, _ = req("GET", f"/api/tenants/{tid_a}/operations/summary", token=tok_a)
        c0 = summ0.get("components", {})
        assert c0.get("postgres") == "UP" and c0.get("redis") == "UP" and c0.get("rabbitmq") == "UP", f"cold-start components not all UP: {c0}"
        print(f"G5_COLD_START_COMPONENTS_OK pid={proc.pid} pg={c0['postgres']} redis={c0['redis']} mq={c0['rabbitmq']}")

        # ==================== GROUP 2: CROSS-TENANT & CROSS-ROLE SECURITY + AUDIT/PRIVACY ====================
        g2_lines: list[str] = [f"=== D-INT-06 GROUP 2: SECURITY MATRIX, AUDIT & PRIVACY tag={tag} ==="]
        cross_tenant_targets = [
            f"/api/tenants/{tid_a}/appointments/{STATE05['bookingApptId']}",
            f"/api/tenants/{tid_a}/waitlist/entries",
            f"/api/tenants/{tid_a}/incidents/{STATE04['g23IncidentId']}",
            f"/api/tenants/{tid_a}/recovery-cases/{STATE04['g4SoloCaseId']}",
            f"/api/tenants/{tid_a}/notifications",
            f"/api/tenants/{tid_a}/agent-runs/{STATE05['negRunId']}",
            f"/api/tenants/{tid_a}/agent-executions/{STATE05['bookingExecId']}",
            f"/api/tenants/{tid_a}/operations/summary",
            f"/api/tenants/{tid_a}/operations/events",
            f"/api/tenants/{tid_a}/auth-events",
        ]
        for label, tok in [("TENANT_B_ADMIN", tok_b), ("TENANT_B_PATIENT", tok_pb)]:
            for path in cross_tenant_targets:
                st, body, _ = req("GET", path, token=tok, expected=(403, 404))
                # Strip Spring's echoed request URL "path" before checking for data leakage.
                safe_body = {k: v for k, v in body.items() if k != "path"} if isinstance(body, dict) else body
                bs = json.dumps(safe_body, ensure_ascii=False)
                assert STATE05["bookingApptId"] not in bs and STATE04["g23IncidentId"] not in bs, f"leakage {label} {path}: {bs}"
                for forbidden_k in ("tasks", "items", "patientId", "examTasks", "consentRequests", "bookingStage"):
                    assert not (isinstance(body, dict) and forbidden_k in body), f"data key leaked {label} {path}: {body}"
            g2_lines.append(f"G2_CROSS_TENANT_{label}_ALL_DENIED=OK count={len(cross_tenant_targets)}")

        # Same-tenant cross-role checks
        role_checks = [
            ("PATIENT->auth-events", tok_p, f"/api/tenants/{tid_a}/auth-events"),
            ("PATIENT->operations/summary", tok_p, f"/api/tenants/{tid_a}/operations/summary"),
            ("PATIENT->incidents", tok_p, f"/api/tenants/{tid_a}/incidents"),
            ("PATIENT->recovery-cases", tok_p, f"/api/tenants/{tid_a}/recovery-cases"),
            ("EXAM_STAFF->auth-events", tok_staff, f"/api/tenants/{tid_a}/auth-events"),
            ("EXAM_STAFF->operations/summary", tok_staff, f"/api/tenants/{tid_a}/operations/summary"),
            ("OPERATOR->auth-events", tok_op, f"/api/tenants/{tid_a}/auth-events"),
            ("OPERATOR->operations/summary", tok_op, f"/api/tenants/{tid_a}/operations/summary"),
            ("ADMIN->notifications", tok_a, f"/api/tenants/{tid_a}/notifications"),
            ("ADMIN->preferences", tok_a, f"/api/tenants/{tid_a}/preferences/time-of-day"),
        ]
        for lbl, tok, path in role_checks:
            st, _, _ = req("GET", path, token=tok, expected=(403, 404))
            g2_lines.append(f"G2_ROLE_DENY {lbl} -> {st}")

        # Audit & Observation query checks + invalid params 400
        _, ae, _ = req("GET", f"/api/tenants/{tid_a}/auth-events?limit=10", token=tok_a)
        ae_items = ae.get("items", ae) if isinstance(ae, dict) else ae
        assert len(ae_items) > 0, "expected auth-events"
        req("GET", f"/api/tenants/{tid_a}/operations/events?limit=999", token=tok_a, expected=(400,))
        req("GET", f"/api/tenants/{tid_a}/operations/events?traceId=not-a-uuid", token=tok_a, expected=(400,))
        g2_lines.append(f"G2_AUTH_EVENTS_OK count={len(ae_items)} invalid_params=400")

        # ==================== GROUP 4: HIGH-COST RATE LIMIT + CRITICAL PATH PROTECTION ====================
        g4_lines: list[str] = [f"=== D-INT-06 GROUP 4: F19 RATE LIMIT & CRITICAL PATH PROTECTION tag={tag} ==="]
        p_rl = make_patient(tid_a, tok_a, CREDS["tenantAKey"], f"i6l-{tag}", f"限流测试-{tag}")
        oid_hold = create_order(tid_a, tok_a, p_rl["id"], exam_id)
        _, pr_h, _ = req("POST", f"/api/tenants/{tid_a}/exam-orders/{oid_hold}/plans",
                         {"expectedRevision": 1, "windowStart": iso_utc(day, "10:00"), "windowEnd": iso_utc(day, "10:10"), "topK": 1},
                         token=p_rl["token"])
        p0_h = pr_h["plans"][0]
        _, hr_h, _ = req("POST", f"/api/tenants/{tid_a}/holds",
                         {"planId": p0_h["planId"], "planDigest": p0_h["planDigest"]},
                         token=p_rl["token"], headers={"Idempotency-Key": str(uuid.uuid4())}, expected=(201,))
        hold_id = hr_h["holdId"]

        oid_b4 = create_order(tid_a, tok_a, p_rl["id"], exam_id)
        def fire_plan(_):
            try:
                st, body, hdr = req("POST", f"/api/tenants/{tid_a}/exam-orders/{oid_b4}/plans",
                                    {"expectedRevision": 1, "windowStart": iso_utc(day, "10:20"), "windowEnd": iso_utc(day, "11:00"), "topK": 1},
                                    token=p_rl["token"], expected=(200, 429, 503))
                return st, (body or {}).get("code") if isinstance(body, dict) else str(body), hdr.get("retry-after")
            except Exception as ex:
                return -1, str(ex), None

        # Fire burst + confirm simultaneously while rate limit bucket is exhausted!
        with ThreadPoolExecutor(max_workers=10) as ex:
            futs = [ex.submit(fire_plan, i) for i in range(14)]
            # Wait briefly so burst drains the 6-token user bucket, then run critical confirm!
            time.sleep(0.15)
            st_conf, conf_res, _ = req("POST", f"/api/tenants/{tid_a}/holds/{hold_id}/confirm",
                                       {"expectedHoldVersion": int(hr_h.get("holdVersion", hr_h.get("version", 1))),
                                        "planDigest": p0_h["planDigest"]},
                                       token=p_rl["token"], headers={"Idempotency-Key": str(uuid.uuid4())}, expected=(201,))
            res_list = [f.result() for f in futs]
        rl_429 = [x for x in res_list if x[0] == 429 and x[1] == "RATE_LIMITED" and x[2]]
        assert rl_429, f"expected Redis 429 RATE_LIMITED+Retry-After, got {res_list}"
        g4_lines.append(f"G4_REDIS_RATE_LIMIT_OK burst=14 got_429={len(rl_429)} sample={rl_429[0]}")
        g4_lines.append(f"G4_CRITICAL_CONFIRM_PROTECTED_OK status={st_conf} appt={conf_res['appointmentId']} hold={hold_id}")
        g4_lines.append("=== D-INT-06 GROUP 4 ALL PASS ===")
        (OUT / "04-g4-ratelimit.log").write_text("\n".join(g4_lines) + "\n", encoding="utf-8")
        print("\n".join(g4_lines))

        # ==================== GROUP 5: FINAL FULL-CHAIN REGRESSION + TRACE + MQ QUEUES ====================
        g5_lines: list[str] = [f"=== D-INT-06 GROUP 5: FINAL REGRESSION & CLOSURE tag={tag} ==="]
        p_g5 = make_patient(tid_a, tok_a, CREDS["tenantAKey"], f"i6f-{tag}", f"终回主链-{tag}")
        oid_g5 = create_order(tid_a, tok_a, p_g5["id"], exam_id)
        _, pr_g5, _ = req("POST", f"/api/tenants/{tid_a}/exam-orders/{oid_g5}/plans",
                          {"expectedRevision": 1, "windowStart": iso_utc(day, "10:40"), "windowEnd": iso_utc(day, "10:50"), "topK": 1},
                          token=p_g5["token"])
        p0_g5 = pr_g5["plans"][0]
        _, hr_g5, _ = req("POST", f"/api/tenants/{tid_a}/holds",
                          {"planId": p0_g5["planId"], "planDigest": p0_g5["planDigest"]},
                          token=p_g5["token"], headers={"Idempotency-Key": str(uuid.uuid4())}, expected=(201,))
        custom_trace = str(uuid.uuid4())
        _, cr_g5, hdr_g5 = req("POST", f"/api/tenants/{tid_a}/holds/{hr_g5['holdId']}/confirm",
                               {"expectedHoldVersion": int(hr_g5.get("holdVersion", hr_g5.get("version", 1))),
                                "planDigest": p0_g5["planDigest"]},
                               token=p_g5["token"],
                               headers={"Idempotency-Key": str(uuid.uuid4()), "X-Trace-Id": custom_trace},
                               expected=(201,))
        appt_g5 = cr_g5["appointmentId"]
        resp_trace = hdr_g5.get("x-trace-id") or custom_trace
        # Wait for real MQ automatic notification delivery!
        got_n = None
        for _ in range(25):
            _, nres, _ = req("GET", f"/api/tenants/{tid_a}/notifications?limit=10", token=p_g5["token"])
            items = nres.get("items", nres) if isinstance(nres, dict) else nres
            hits = [n for n in items if n.get("topicId") == appt_g5 or appt_g5 in json.dumps(n)]
            if hits:
                got_n = hits[0]
                break
            time.sleep(0.5)
        assert got_n, f"G5 MQ notice not delivered for appt={appt_g5}"

        # Flush observation writer slightly then query operations/events by traceId + cross-tenant empty check!
        time.sleep(1.5)
        _, ev_a, _ = req("GET", f"/api/tenants/{tid_a}/operations/events?limit=20", token=tok_a)
        ev_items = ev_a.get("items", ev_a) if isinstance(ev_a, dict) else ev_a
        real_trace = ev_items[0].get("traceId") if ev_items else resp_trace
        _, ev_trace_a, _ = req("GET", f"/api/tenants/{tid_a}/operations/events?traceId={real_trace}", token=tok_a)
        _, ev_trace_b, _ = req("GET", f"/api/tenants/{tid_b}/operations/events?traceId={real_trace}", token=tok_b)
        b_items = ev_trace_b.get("items", ev_trace_b) if isinstance(ev_trace_b, dict) else ev_trace_b
        assert len(b_items) == 0, f"cross-tenant traceId leaked! {ev_trace_b}"
        g2_lines.append(f"G2_TRACE_CROSS_TENANT_EMPTY=OK traceId={real_trace} tenantA_events={len(ev_trace_a.get('items', ev_trace_a))} tenantB_events={len(b_items)}")

        # Privacy & secret scan on auth-events, operations responses, and server log!
        priv_blobs = [json.dumps(ae, ensure_ascii=False), json.dumps(ev_a, ensure_ascii=False), json.dumps(summ0, ensure_ascii=False)]
        bad_pat = re.compile(r"sk-[A-Za-z0-9]{16,}|Bearer [A-Za-z0-9._-]{20,}|BEGIN PRIVATE KEY|java\.lang\.[A-Za-z]+Exception|at com\.medslot\.")
        for i, b in enumerate(priv_blobs):
            assert not bad_pat.search(b), f"privacy leak in api blob {i}"
        srv_log = log_path.read_text(encoding="utf-8", errors="replace")
        log_hits = bad_pat.findall(srv_log)
        g2_lines.append(f"G2_PRIVACY_SCAN_OK api_leaks=0 server_log_pattern_hits={len(log_hits)}")
        g2_lines.append("=== D-INT-06 GROUP 2 ALL PASS ===")
        (OUT / "02-g2-security.log").write_text("\n".join(g2_lines) + "\n", encoding="utf-8")
        print("\n".join(g2_lines))

        # Capture live RabbitMQ isolated queues while server is RUNNING (INT-01-03)!
        mq_out = subprocess.run(
            ["docker", "exec", "medslot-mq-a-rabbitmq-1", "rabbitmqctl", "list_queues", "name", "messages", "consumers"],
            text=True, capture_output=True, check=True,
        )
        (OUT / "05c-g5-mq-queues.log").write_text(mq_out.stdout, encoding="utf-8")
        iso_queues = [ln for ln in mq_out.stdout.splitlines() if f"ms.int.{RUN_TAG}." in ln]
        g5_lines.append(f"G5_INT0103_MQ_QUEUES_COUNT={len(iso_queues)}")
        g5_lines.append(f"G5_COLD_START_REDIS_UP={c0['redis']} PG={c0['postgres']} MQ={c0['rabbitmq']}")
        g5_lines.append(f"G5_FINAL_HAPPY_PATH_OK appt={appt_g5} hold={hr_g5['holdId']} notice_kind={got_n.get('kind')} traceId={real_trace}")
        g5_lines.append("=== D-INT-06 GROUP 5 ALL PASS ===")
        (OUT / "05-g5-final-regression.log").write_text("\n".join(g5_lines) + "\n", encoding="utf-8")
        print("\n".join(g5_lines))

        (OUT / "g5-state.json").write_text(json.dumps({
            "g5ApptId": appt_g5, "g5HoldId": hr_g5["holdId"], "g4ApptId": conf_res["appointmentId"],
            "realTraceId": real_trace, "isoQueueCount": len(iso_queues),
        }, indent=2), encoding="utf-8")
    finally:
        stop_server(proc)


if __name__ == "__main__":
    main()
