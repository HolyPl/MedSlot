from __future__ import annotations

import json
import sys
from pathlib import Path
from typing import Any, Callable, Dict, List, Optional

from .chinese_extractor import ExtractionResult
from .deepseek_proposal import (
    ProposalValidationError,
    digest_text,
    parse_and_validate_proposal,
    proposal_to_extraction_result,
)


def _match_bundle_entry(
    entries: List[Dict[str, Any]],
    group_id: Optional[str],
    turn_num: int,
    utt_digest: str,
    prev_prop_digest: str,
) -> Optional[Dict[str, Any]]:
    for entry in entries:
        cid = entry.get("caseId")
        eturn = entry.get("turn")
        eutt = entry.get("utteranceDigest")
        eprev = entry.get("prevProposalDigest")
        if not isinstance(cid, str) or not cid:
            continue
        if not isinstance(eturn, int) or eturn < 1:
            continue
        if not isinstance(eutt, str) or not isinstance(eprev, str):
            continue
        if group_id is not None and entry.get("groupId", cid) != group_id and cid != group_id:
            continue
        if eturn == turn_num and eutt == utt_digest and eprev == prev_prop_digest:
            return entry
    return None


def _load_state(state_path: Optional[Path]) -> Dict[str, Any]:
    if state_path is None or not state_path.exists():
        return {"turn": 1, "prevProposalDigest": ""}
    return json.loads(state_path.read_text(encoding="utf-8"))


def _save_state(state_path: Optional[Path], state: Dict[str, Any]) -> None:
    if state_path is None:
        return
    state_path.parent.mkdir(parents=True, exist_ok=True)
    tmp = state_path.with_suffix(".tmp")
    tmp.write_text(json.dumps(state, ensure_ascii=False), encoding="utf-8")
    tmp.replace(state_path)


def run_from_bundle_file(
    bundle_path: Path,
    read_fn: Optional[Callable[[], Any]] = None,
    send_fn: Optional[Callable[[Any], None]] = None,
    emit_fn: Optional[Callable[..., bool]] = None,
    group_id: Optional[str] = None,
    state_path: Optional[Path] = None,
) -> int:
    """
    Test-only offline replay runner (§7):
    Every bundle entry MUST provide non-empty caseId, integer turn (>=1), utteranceDigest,
    and prevProposalDigest ("" for turn 1, previous proposal digest for turn 2+).
    Supports cross-process multi-turn verification via optional state_path (NEVER relies
    on in-process turn_idx alone). Rejects any binding mismatch with REPLAY_BINDING_MISMATCH.
    """
    if read_fn is None or send_fn is None or emit_fn is None:
        from .runner import _read_frame, _send, emit_turn_from_extraction
        read_fn = read_fn or _read_frame
        send_fn = send_fn or _send
        emit_fn = emit_fn or emit_turn_from_extraction

    bundle = json.loads(bundle_path.read_text(encoding="utf-8"))
    entries: List[Dict[str, Any]] = bundle.get("turns", [])
    state = _load_state(state_path)
    turn_num = int(state.get("turn", 1))
    prev_prop_digest = str(state.get("prevProposalDigest", ""))

    while True:
        try:
            frame = read_fn()
        except Exception as exc:
            sys.stderr.write(f"FRAME_PARSE_ERROR: {type(exc).__name__}\n")
            sys.stderr.flush()
            return 2
        if frame is None:
            return 0
        if frame.type != "TURN":
            continue

        body = frame.body
        utterance = str(body.get("utterance", ""))
        order_ctx: Dict[str, Any] = body.get("orderContext", {})
        existing_constraints = body.get("existingConstraints", [])
        utt_digest = digest_text("UTT_REPLAY_V1", utterance)

        matched = _match_bundle_entry(entries, group_id, turn_num, utt_digest, prev_prop_digest)
        if matched is None:
            ext = ExtractionResult(intent="CLARIFY", clarifications=["REPLAY_BINDING_MISMATCH"])
            if not emit_fn(ext, frame, body, send_fn=send_fn, read_fn=read_fn):
                return 0
            continue

        raw_proposal = matched.get("rawProposalJson", "")
        next_prev = digest_text("PROP_REPLAY_V1", raw_proposal)
        try:
            validated = parse_and_validate_proposal(raw_proposal, utterance, existing_constraints)
            ext = proposal_to_extraction_result(validated, utterance, frame.turnId, order_ctx, existing_constraints)
            turn_num += 1
            prev_prop_digest = next_prev
            _save_state(state_path, {"turn": turn_num, "prevProposalDigest": prev_prop_digest})
        except ProposalValidationError as pve:
            ext = ExtractionResult(intent="CLARIFY", clarifications=[f"PROPOSAL_REJECTED:{pve.code}"])

        if not emit_fn(ext, frame, body, send_fn=send_fn, read_fn=read_fn):
            return 0
