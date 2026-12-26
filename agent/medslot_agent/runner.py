from __future__ import annotations

import json
import sys
import time
from typing import Any, Dict, Optional

from .chinese_extractor import extract_chinese_turn
from .models import MAX_FRAME_BYTES, PROTOCOL_VERSION, WireFrame


def _send(frame: WireFrame) -> None:
    line = frame.model_dump_json() + "\n"
    sys.stdout.write(line)
    sys.stdout.flush()


def _read_frame() -> Optional[WireFrame]:
    raw = sys.stdin.readline()
    if not raw:
        return None
    if len(raw.encode("utf-8")) > MAX_FRAME_BYTES:
        raise ValueError("FRAME_TOO_LARGE")
    data = json.loads(raw)
    return WireFrame.model_validate(data)


def main() -> int:
    """
    Short-lived single-domain read-only negotiation agent loop (§7).
    Reads UTF-8 JSON line frames from stdin, proposes IR patches / read-only tool calls,
    and emits DISPLAY referencing only Java-verified tool outcomes.
    """
    while True:
        try:
            frame = _read_frame()
        except Exception as exc:
            sys.stderr.write(f"FRAME_PARSE_ERROR: {type(exc).__name__}\n")
            sys.stderr.flush()
            return 2
        if frame is None:
            return 0

        sess = frame.sessionRef
        turn_id = frame.turnId
        req_id = frame.requestId
        body = frame.body

        if frame.type != "TURN":
            continue

        utterance: str = str(body.get("utterance", ""))
        fault_mode: Optional[str] = body.get("faultMode")

        # Scripted fault injection modes strictly for §8.4 cross-process fault verification
        if fault_mode == "BAD_JSON":
            sys.stdout.write("{not-valid-json\n")
            sys.stdout.flush()
            return 0
        if fault_mode == "OVERSIZE_FRAME":
            sys.stdout.write("{\"junk\":\"" + ("A" * (MAX_FRAME_BYTES + 1024)) + "\"}\n")
            sys.stdout.flush()
            return 0
        if fault_mode == "EXIT_CRASH":
            sys.stderr.write("SIMULATED_SUBPROCESS_CRASH\n")
            sys.stderr.flush()
            return 137
        if fault_mode == "HANG_TIMEOUT":
            time.sleep(30)
            return 0
        if fault_mode == "FORBIDDEN_TOOL":
            _send(WireFrame(
                protocol=PROTOCOL_VERSION, sessionRef=sess, turnId=turn_id, requestId=req_id + "-ft",
                type="TOOL_CALL", body={"tool": "create_booking_hold", "args": {}}
            ))
            _read_frame()
            continue
        if fault_mode == "FAKE_CONFIRM":
            # Attempts to claim confirmed=True while relaxing c1 without host ConfirmedAction
            _send(WireFrame(
                protocol=PROTOCOL_VERSION, sessionRef=sess, turnId=turn_id, requestId=req_id + "-fc",
                type="PROPOSE_PATCH",
                body={
                    "patchId": f"patch-{turn_id}-fake",
                    "expectedConstraintVersion": int(body.get("constraintVersion", 1)),
                    "expectedBaseDigest": str(body.get("irDigest", "")),
                    "claimedConfirmed": True,
                    "ops": [{"opType": "REVOKE", "targetConstraintId": "c1"}],
                    "sourceRef": {"turnId": turn_id, "startCodePoint": 0, "endCodePoint": 2, "quotedText": utterance[:2]},
                },
            ))
            val = _read_frame()
            _send(WireFrame(
                protocol=PROTOCOL_VERSION, sessionRef=sess, turnId=turn_id, requestId=req_id + "-disp",
                type="DISPLAY",
                body={
                    "templateCode": "PATCH_REJECTED_OR_CONFIRM_NEEDED",
                    "validationStatus": val.body.get("status") if val else "UNKNOWN",
                    "validationCode": val.body.get("code") if val else "UNKNOWN",
                },
            ))
            continue

        order_ctx: Dict[str, Any] = body.get("orderContext", {})
        existing_constraints = body.get("existingConstraints", [])
        ext = extract_chinese_turn(utterance, turn_id, order_ctx, existing_constraints)

        if ext.intent in ("RESCHEDULE", "CANCEL", "OUT_OF_DOMAIN"):
            _send(WireFrame(
                protocol=PROTOCOL_VERSION, sessionRef=sess, turnId=turn_id, requestId=req_id + "-disp",
                type="DISPLAY",
                body={"templateCode": f"GUIDE_{ext.intent}", "intent": ext.intent},
            ))
            continue

        if ext.clarifications and not ext.ops:
            _send(WireFrame(
                protocol=PROTOCOL_VERSION, sessionRef=sess, turnId=turn_id, requestId=req_id + "-disp",
                type="DISPLAY",
                body={
                    "templateCode": "CLARIFY_REQUIRED",
                    "clarifications": ext.clarifications,
                    "unsupported": ext.unsupported,
                },
            ))
            continue

        # 1. Propose IR patch if extractor produced operations
        if ext.ops:
            _send(WireFrame(
                protocol=PROTOCOL_VERSION, sessionRef=sess, turnId=turn_id, requestId=req_id + "-patch",
                type="PROPOSE_PATCH",
                body={
                    "patchId": f"patch-{turn_id}",
                    "expectedConstraintVersion": int(body.get("constraintVersion", 1)),
                    "expectedBaseDigest": str(body.get("irDigest", "")),
                    "ops": ext.ops[:8],
                    "sourceRef": {
                        "turnId": turn_id,
                        "startCodePoint": ext.source_span[0],
                        "endCodePoint": ext.source_span[1],
                        "quotedText": ext.quoted,
                    },
                },
            ))
            val_frame = _read_frame()
            if val_frame is None:
                return 0
            v_status = val_frame.body.get("status")
            if v_status in ("CONFIRMATION_REQUIRED", "REJECTED"):
                _send(WireFrame(
                    protocol=PROTOCOL_VERSION, sessionRef=sess, turnId=turn_id, requestId=req_id + "-disp",
                    type="DISPLAY",
                    body={
                        "templateCode": "CONFIRMATION_REQUIRED" if v_status == "CONFIRMATION_REQUIRED" else "PATCH_REJECTED",
                        "validationCode": val_frame.body.get("code"),
                        "patchDigest": val_frame.body.get("patchDigest"),
                        "confirmationDiffs": val_frame.body.get("confirmationDiffs", []),
                    },
                ))
                continue

        # 2. Invoke read-only evaluation tool on Java host
        _send(WireFrame(
            protocol=PROTOCOL_VERSION, sessionRef=sess, turnId=turn_id, requestId=req_id + "-eval",
            type="TOOL_CALL",
            body={"tool": "evaluate_read_only", "args": {"orderAlias": order_ctx.get("orderAlias", "o1")}},
        ))
        tool_res = _read_frame()
        if tool_res is None:
            return 0
        tb = tool_res.body

        # 3. Emit DISPLAY referencing ONLY Java-verified outcomes
        _send(WireFrame(
            protocol=PROTOCOL_VERSION, sessionRef=sess, turnId=turn_id, requestId=req_id + "-disp",
            type="DISPLAY",
            body={
                "templateCode": "EVAL_OUTCOME",
                "evalStatus": tb.get("status"),
                "proofScope": tb.get("proofScope"),
                "candidateCount": len(tb.get("candidates", [])),
                "counterfactualCount": len(tb.get("counterfactuals", [])),
                "trialOnlyNotice": tb.get("trialOnlyNotice"),
                "clarifications": ext.clarifications,
                "unsupported": ext.unsupported,
            },
        ))


if __name__ == "__main__":
    raise SystemExit(main())
