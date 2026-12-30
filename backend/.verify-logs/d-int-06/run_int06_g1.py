from __future__ import annotations

import json
import subprocess
import time
import urllib.error
import urllib.request
from pathlib import Path

REPO = Path(__file__).resolve().parents[3]
JAR = REPO / "backend/medslot-server/target/medslot-server-0.0.1-SNAPSHOT.jar"
JAVA = r"C:\Program Files\Java\jdk-21\bin\java.exe"
OUT = Path(__file__).resolve().parent
PG_PW = (REPO / "deploy/.secrets/pg_password").read_text(encoding="utf-8").strip()
MQ_PW = (REPO / "deploy/.secrets/mq_password").read_text(encoding="utf-8").strip()
PORT = 18080
BASE = f"http://127.0.0.1:{PORT}"
RUN_TAG = "20261229_int01"


def base_env() -> dict[str, str]:
    import os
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


def start_server(mode_name: str, profiles: str, ro: bool, exec_en: bool) -> tuple[subprocess.Popen, Path]:
    log_path = OUT / f"server-g1-{mode_name}.log"
    err_path = OUT / f"server-g1-{mode_name}.log.err"
    args = [
        JAVA, "-jar", str(JAR),
        f"--spring.profiles.active={profiles}",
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
        f"--medslot.agent.ro-stream.enabled={str(ro).lower()}",
        f"--medslot.agent.patient-execution.enabled={str(exec_en).lower()}",
        "--medslot.agent.ro-stream.mq-enabled=false",
        "--medslot.mq.expiry-worker.enabled=false",
        "--medslot.waitlist.worker.enabled=false",
        "--medslot.incident.mq-enabled=false",
        "--medslot.notice.worker.enabled=false",
        "--medslot.observation.enabled=true",
        "--medslot.observation.writer.enabled=false",
    ]
    lf = log_path.open("wb")
    ef = err_path.open("wb")
    proc = subprocess.Popen(args, cwd=str(REPO), env=base_env(), stdout=lf, stderr=ef)
    for _ in range(45):
        if proc.poll() is not None:
            raise RuntimeError(f"Mode {mode_name} exited early rc={proc.returncode}")
        try:
            with urllib.request.urlopen(f"{BASE}/actuator/health", timeout=2) as r:
                body = r.read().decode("utf-8", errors="replace")
                if r.status == 200 and '"UP"' in body:
                    return proc, log_path
        except Exception:
            pass
        time.sleep(0.5)
    proc.kill()
    proc.wait(timeout=10)
    raise RuntimeError(f"Mode {mode_name} health timeout")


def stop_server(proc: subprocess.Popen) -> None:
    if proc.poll() is None:
        proc.terminate()
        try:
            proc.wait(timeout=10)
        except subprocess.TimeoutExpired:
            proc.kill()
            proc.wait(timeout=5)
    time.sleep(1.0)


def login_token(tenant_key: str, username: str, password: str) -> str:
    req = urllib.request.Request(
        f"{BASE}/api/auth/login",
        data=json.dumps({"tenantKey": tenant_key, "username": username, "password": password}).encode("utf-8"),
        headers={"Content-Type": "application/json", "Accept": "application/json"},
        method="POST",
    )
    with urllib.request.urlopen(req, timeout=10) as r:
        return json.loads(r.read().decode("utf-8"))["token"]


def http_get(path: str, token: str | None = None) -> tuple[int, str]:
    hdrs = {"Accept": "application/json"}
    if token:
        hdrs["Authorization"] = f"Bearer {token}"
    req = urllib.request.Request(f"{BASE}{path}", headers=hdrs, method="GET")
    try:
        with urllib.request.urlopen(req, timeout=10) as r:
            return r.status, r.read().decode("utf-8", errors="replace")
    except urllib.error.HTTPError as e:
        return e.code, e.read().decode("utf-8", errors="replace")


def http_post(path: str, token: str | None = None) -> tuple[int, str]:
    hdrs = {"Content-Type": "application/json", "Accept": "application/json"}
    if token:
        hdrs["Authorization"] = f"Bearer {token}"
    req = urllib.request.Request(f"{BASE}{path}", data=b"{}", headers=hdrs, method="POST")
    try:
        with urllib.request.urlopen(req, timeout=10) as r:
            return r.status, r.read().decode("utf-8", errors="replace")
    except urllib.error.HTTPError as e:
        return e.code, e.read().decode("utf-8", errors="replace")


def op_set(doc: dict) -> tuple[int, int, set[tuple[str, str]]]:
    paths = doc.get("paths", {})
    ops = {(p, m.lower()) for p, v in paths.items() for m in v.keys() if m.lower() in ("get", "post", "put", "patch", "delete")}
    return len(paths), len(ops), ops


def main() -> None:
    creds = json.loads((REPO / "deploy/.secrets/int01_creds.json").read_text(encoding="utf-8"))
    tid = json.loads((REPO / "backend/.verify-logs/d-int-02/int02-state.json").read_text(encoding="utf-8"))["tenantAId"]
    base_contract = json.loads((REPO / "contracts/http/接口定义.json").read_text(encoding="utf-8"))
    ro_contract = json.loads((REPO / "contracts/http/接口定义-只读协商.json").read_text(encoding="utf-8"))
    b_paths, b_ops, b_set = op_set(base_contract)
    r_paths, r_ops, r_set = op_set(ro_contract)

    print("=== D-INT-06 GROUP 1: THREE-STATE SWITCHES, MISMATCH GUARD & PROD DOCS ===")

    # 1. Default state
    proc, _ = start_server("default", "identity,dev-openapi", False, False)
    try:
        tok_p = login_token(creds["tenantAKey"], creds["patientPUser"], creds["patientPPass"])
        st, raw = http_get("/v3/api-docs")
        assert st == 200, f"default api-docs={st}"
        lp, lo, lset = op_set(json.loads(raw))
        diff = sorted(lset ^ b_set)
        assert lp == 101 and lo == 139 and not diff, f"default mismatch: {lp}/{lo} diff={diff[:10]}"
        st_ar, _ = http_post(f"/api/tenants/{tid}/agent-runs", tok_p)
        st_pf, _ = http_get(f"/api/tenants/{tid}/preferences/time-of-day", tok_p)
        st_ex, _ = http_post(f"/api/tenants/{tid}/agent-executions/bookings", tok_p)
        assert (st_ar, st_pf, st_ex) == (404, 404, 404), f"default routes leaked: {st_ar},{st_pf},{st_ex}"
        print(f"G1_DEFAULT_OK pid={proc.pid} paths={lp} ops={lo} diff=[] routes_404=({st_ar},{st_pf},{st_ex})")
    finally:
        stop_server(proc)

    # 2. RO-Stream state
    proc, _ = start_server("ro", "identity,dev-openapi", True, False)
    try:
        tok_p = login_token(creds["tenantAKey"], creds["patientPUser"], creds["patientPPass"])
        st, raw = http_get("/v3/api-docs")
        assert st == 200, f"ro api-docs={st}"
        lp, lo, lset = op_set(json.loads(raw))
        diff = sorted(lset ^ r_set)
        assert lp == 108 and lo == 148 and not diff, f"ro mismatch: {lp}/{lo} diff={diff[:10]}"
        st_ex, _ = http_post(f"/api/tenants/{tid}/agent-executions/bookings", tok_p)
        assert st_ex == 404, f"ro exec route leaked: {st_ex}"
        print(f"G1_RO_STREAM_OK pid={proc.pid} paths={lp} ops={lo} diff=[] exec_404={st_ex}")
    finally:
        stop_server(proc)

    # 3. Mismatch guard: ro-stream=false, patient-execution=true
    proc, _ = start_server("mismatch", "identity,dev-openapi", False, True)
    try:
        tok_p = login_token(creds["tenantAKey"], creds["patientPUser"], creds["patientPPass"])
        st, raw = http_get("/v3/api-docs")
        assert st == 200, f"mismatch api-docs={st}"
        lp, lo, lset = op_set(json.loads(raw))
        diff = sorted(lset ^ b_set)
        assert lp == 101 and lo == 139 and not diff, f"mismatch guard failed: {lp}/{lo} diff={diff[:10]}"
        st_ex, _ = http_post(f"/api/tenants/{tid}/agent-executions/bookings", tok_p)
        assert st_ex == 404, f"mismatch exec route leaked: {st_ex}"
        print(f"G1_MISMATCH_GUARD_OK pid={proc.pid} paths={lp} ops={lo} diff=[] exec_404={st_ex}")
    finally:
        stop_server(proc)

    # 4. Production docs disabled (identity only, NO dev-openapi)
    proc, _ = start_server("prod", "identity", True, True)
    try:
        st_docs, _ = http_get("/v3/api-docs")
        st_ui, _ = http_get("/swagger-ui/index.html")
        assert st_docs in (401, 403, 404), f"prod /v3/api-docs exposed: {st_docs}"
        assert st_ui in (401, 403, 404), f"prod /swagger-ui exposed: {st_ui}"
        st_h, body_h = http_get("/actuator/health")
        assert st_h == 200, f"prod health={st_h}"
        hj = json.loads(body_h)
        assert hj.get("status") == "UP", f"prod health not UP: {hj}"
        assert "components" not in hj and "details" not in hj and "127.0.0.1" not in body_h and "55432" not in body_h, f"prod health leaked internals: {body_h}"
        st_env, _ = http_get("/actuator/env")
        st_beans, _ = http_get("/actuator/beans")
        st_metrics, _ = http_get("/actuator/metrics")
        assert all(s in (401, 403, 404) for s in (st_env, st_beans, st_metrics)), f"prod actuators exposed: {st_env},{st_beans},{st_metrics}"
        print(f"G1_PROD_DOCS_OFF_OK pid={proc.pid} apiDocs={st_docs} swaggerUi={st_ui} health={hj} env={st_env} beans={st_beans} metrics={st_metrics}")
    finally:
        stop_server(proc)

    print("=== D-INT-06 GROUP 1 ALL PASS ===")


if __name__ == "__main__":
    main()
