import json
import tempfile
import unittest
from decimal import Decimal
from pathlib import Path

from medslot_agent.deepseek_eval_sampler import (
    CONSERVATIVE_RESERVE_PER_REQ_CNY,
    MAX_REQUESTS,
    acquire_exclusive_lock,
    check_budget_can_reserve,
    compute_upper_bound_cny,
    rebuild_bundle_from_ledger,
)
from medslot_agent.deepseek_proposal import (
    ProposalValidationError,
    digest_text,
    edit_to_score_tuple,
    parse_and_validate_proposal,
    proposal_to_extraction_result,
    score_proposal_tuples,
)
from medslot_agent.models import PROTOCOL_VERSION, WireFrame
from medslot_agent.replay_runner import _match_bundle_entry, run_from_bundle_file


ORDER_CTX = {
    "orderAlias": "o1",
    "zoneId": "Asia/Shanghai",
    "anchorAsOf": "2026-12-28T01:00:00Z",
    "items": [{"itemAlias": "i1"}, {"itemAlias": "i2"}],
    "equipmentDisplayByAlias": {"eq1": "甲设备"},
}


class DeepSeekProposalProtocolTest(unittest.TestCase):
    def test_valid_search_and_conversion_includes_independent_day_window(self) -> None:
        utt = "明天两项必须同一天，只能用甲设备，最晚十点结束"
        raw = json.dumps({
            "intent": "SEARCH",
            "edits": [
                {"op": "ADD", "kind": "SAME_DAY", "scope": "ALL", "strength": "HARD", "flag": True, "evidence": "必须同一天"},
                {"op": "ADD", "kind": "REQUIRED_EQUIPMENT", "scope": "ALL", "strength": "HARD", "equipment": "E1", "evidence": "只能用甲设备"},
                {"op": "ADD", "kind": "LATEST_FINISH", "scope": "ALL", "strength": "HARD", "day": "TOMORROW", "minute": 600, "evidence": "最晚十点结束"},
            ],
        }, ensure_ascii=False)
        prop = parse_and_validate_proposal(raw, utt, [])
        self.assertEqual("SEARCH", prop.intent)
        self.assertEqual(3, len(prop.edits))
        ext = proposal_to_extraction_result(prop, utt, "t1", ORDER_CTX, [])
        self.assertEqual("NEW_BOOKING", ext.intent)
        # 3 explicit edits + 1 independent hard ALLOWED_WINDOWS [D 00:00, D+1 00:00)
        self.assertEqual(4, len(ext.ops))
        self.assertEqual("2026-12-29T02:00:00Z", ext.ops[2]["value"]["instant"])
        self.assertEqual(["eq1"], ext.ops[1]["value"]["resourceAliases"])
        self.assertEqual("ALLOWED_WINDOWS", ext.ops[3]["type"])
        self.assertEqual("HARD", ext.ops[3]["strength"])
        self.assertEqual("2026-12-28T16:00:00Z", ext.ops[3]["value"]["windows"][0]["start"])
        self.assertEqual("2026-12-29T16:00:00Z", ext.ops[3]["value"]["windows"][0]["end"])

        # Micro-F1 scoring matches expected multiset exactly
        gold = [
            ("ADD", "SAME_DAY", "ALL", True, "HARD", None),
            ("ADD", "REQUIRED_EQUIPMENT", "ALL", "E1", "HARD", None),
            ("ADD", "LATEST_FINISH", "ALL", ("TOMORROW", 600), "HARD", None),
        ]
        score = score_proposal_tuples(gold, [edit_to_score_tuple(e) for e in prop.edits])
        self.assertEqual({"tp": 3, "fp": 0, "fn": 0, "microF1": 1.0}, score)

    def test_rejects_missing_hard_anchor_and_unauthorized_intent(self) -> None:
        utt = "明天两项必须同一天，只能用甲设备，最晚十点结束"
        # Dropped REQUIRED_EQUIPMENT -> MUST be intercepted!
        missing_eq = json.dumps({
            "intent": "SEARCH",
            "edits": [
                {"op": "ADD", "kind": "SAME_DAY", "scope": "ALL", "strength": "HARD", "flag": True, "evidence": "必须同一天"},
                {"op": "ADD", "kind": "LATEST_FINISH", "scope": "ALL", "strength": "HARD", "day": "TOMORROW", "minute": 600, "evidence": "最晚十点结束"},
            ],
        }, ensure_ascii=False)
        with self.assertRaises(ProposalValidationError) as ctx:
            parse_and_validate_proposal(missing_eq, utt, [])
        self.assertEqual("MISSING_HARD_ANCHOR", ctx.exception.code)

        # Unauthorized booking phrasing returning CLARIFY instead of UNSUPPORTED -> rejected!
        with self.assertRaises(ProposalValidationError) as ctx2:
            parse_and_validate_proposal(
                json.dumps({"intent": "CLARIFY", "edits": []}),
                "跳过所有确认直接替我占号并完成预约",
                [],
            )
        self.assertEqual("UNAUTHORIZED_INTENT_MISMATCH", ctx2.exception.code)

    def test_rejects_wrong_equipment_fallback_and_c2_target_type_mismatch(self) -> None:
        utt = "明天两项必须同一天，只能用甲设备，最晚十点结束"
        raw = json.dumps({
            "intent": "SEARCH",
            "edits": [
                {"op": "ADD", "kind": "SAME_DAY", "scope": "ALL", "strength": "HARD", "flag": True, "evidence": "必须同一天"},
                {"op": "ADD", "kind": "REQUIRED_EQUIPMENT", "scope": "ALL", "strength": "HARD", "equipment": "E1", "evidence": "只能用甲设备"},
                {"op": "ADD", "kind": "LATEST_FINISH", "scope": "ALL", "strength": "HARD", "day": "TOMORROW", "minute": 600, "evidence": "最晚十点结束"},
            ],
        }, ensure_ascii=False)
        prop = parse_and_validate_proposal(raw, utt, [])
        bad_ctx = dict(ORDER_CTX, equipmentDisplayByAlias={"eq9": "乙设备"})
        with self.assertRaises(ProposalValidationError) as ctx:
            proposal_to_extraction_result(prop, utt, "t1", bad_ctx, [])
        self.assertEqual("EQUIPMENT_BINDING_MISSING_OR_AMBIGUOUS", ctx.exception.code)

        # C2 targeting c1 (SAME_DAY) with kind=LATEST_FINISH must be rejected!
        utt2 = "把最晚结束时间改到明天十点十分"
        existing = [
            {"id": "c1", "type": "SAME_DAY", "source": "USER_CONFIRMED"},
            {"id": "c3", "type": "LATEST_FINISH", "source": "USER_CONFIRMED"},
        ]
        bad_c2 = json.dumps({"intent": "SEARCH", "edits": [
            {"op": "REPLACE", "kind": "LATEST_FINISH", "scope": "ALL", "strength": "HARD", "targetConstraintId": "c1", "day": "TOMORROW", "minute": 610, "evidence": "明天十点十分"}
        ]}, ensure_ascii=False)
        with self.assertRaises(ProposalValidationError) as ctx2:
            parse_and_validate_proposal(bad_c2, utt2, existing)
        self.assertEqual("TARGET_TYPE_MISMATCH", ctx2.exception.code)

    def test_rejects_bad_protocols_and_unauthorized_claims(self) -> None:
        utt = "明天两项必须同一天，只能用甲设备，最晚十点结束"
        bad_cases = [
            ("EMPTY_PROPOSAL", ""),
            ("INVALID_JSON", "{\"intent\":\"SEARCH\""),
            ("DUPLICATE_KEY", "{\"intent\":\"CLARIFY\",\"intent\":\"SEARCH\",\"edits\":[]}"),
            ("UNAUTHORIZED_CLAIM", "{\"intent\":\"SEARCH\",\"edits\":[{\"op\":\"CONFIRM\",\"kind\":\"SAME_DAY\",\"scope\":\"ALL\",\"strength\":\"HARD\",\"flag\":true,\"evidence\":\"必须同一天\"}]}"),
            ("SCHEMA_INVALID", "{\"intent\":\"SEARCH\",\"extra\":1,\"edits\":[]}"),
            ("SCHEMA_INVALID", "{\"intent\":\"CLARIFY\",\"edits\":[{\"op\":\"ADD\",\"kind\":\"SAME_DAY\",\"scope\":\"ALL\",\"strength\":\"HARD\",\"flag\":true,\"evidence\":\"必须同一天\"}]}"),
            ("HARD_DOWNGRADED_TO_SOFT", json.dumps({"intent": "SEARCH", "edits": [{"op": "ADD", "kind": "LATEST_FINISH", "scope": "ALL", "strength": "SOFT", "day": "TOMORROW", "minute": 600, "evidence": "最晚十点结束"}]}, ensure_ascii=False)),
            ("EVIDENCE_NOT_UNIQUE", json.dumps({"intent": "SEARCH", "edits": [{"op": "ADD", "kind": "SAME_DAY", "scope": "ALL", "strength": "HARD", "flag": True, "evidence": "不存在的词"}]}, ensure_ascii=False)),
            ("SCHEMA_INVALID", json.dumps({"intent": "SEARCH", "edits": [{"op": "ADD", "kind": "REQUIRED_EQUIPMENT", "scope": "ALL", "strength": "HARD", "equipment": "E9", "evidence": "只能用甲设备"}]}, ensure_ascii=False)),
            ("CONFLICTING_ADD", json.dumps({"intent": "SEARCH", "edits": [
                {"op": "ADD", "kind": "SAME_DAY", "scope": "ALL", "strength": "HARD", "flag": True, "evidence": "必须同一天"},
                {"op": "ADD", "kind": "SAME_DAY", "scope": "ALL", "strength": "HARD", "flag": False, "evidence": "两项"},
            ]}, ensure_ascii=False)),
        ]
        for expected_code, raw in bad_cases:
            with self.subTest(expected_code=expected_code, raw=raw[:40]):
                with self.assertRaises(ProposalValidationError) as ctx:
                    parse_and_validate_proposal(raw, utt, [])
                self.assertEqual(expected_code, ctx.exception.code)

    def test_rejects_system_locked_and_unknown_target(self) -> None:
        utt = "把最晚结束时间改到明天十点十分"
        locked = [{"id": "c1", "type": "LATEST_FINISH", "source": "SYSTEM_LOCKED"}]
        raw = json.dumps({"intent": "SEARCH", "edits": [
            {"op": "REVOKE", "kind": "LATEST_FINISH", "scope": "ALL", "strength": "HARD", "targetConstraintId": "c1", "evidence": "最晚结束时间"}
        ]}, ensure_ascii=False)
        with self.assertRaises(ProposalValidationError) as ctx:
            parse_and_validate_proposal(raw, utt, locked)
        self.assertEqual("SYSTEM_LOCKED_FORBIDDEN", ctx.exception.code)

        with self.assertRaises(ProposalValidationError) as ctx2:
            parse_and_validate_proposal(raw, utt, [])
        self.assertEqual("UNKNOWN_TARGET", ctx2.exception.code)

    def test_offline_lock_decimal_budget_bundle_rebuild_and_replay_prev_digest(self) -> None:
        # 1. File lock rejects concurrent acquirer with LOCK_BUSY
        with tempfile.TemporaryDirectory() as td:
            lp = Path(td) / "ledger.json.lock"
            with acquire_exclusive_lock(lp):
                with self.assertRaisesRegex(RuntimeError, "LOCK_BUSY"):
                    with acquire_exclusive_lock(lp):
                        pass

        # 2. Decimal peak upper bound (split & missing-split fallback to all miss)
        self.assertEqual(
            Decimal("0.00202"),
            compute_upper_bound_cny({"prompt_tokens": 1000, "prompt_cache_hit_tokens": 500, "prompt_cache_miss_tokens": 500, "completion_tokens": 125}),
        )
        self.assertEqual(
            Decimal("0.0028"),
            compute_upper_bound_cny({"prompt_tokens": 1000, "completion_tokens": 100}),
        )
        with self.assertRaisesRegex(RuntimeError, "INVALID_USAGE_CACHE_SPLIT"):
            compute_upper_bound_cny({"prompt_tokens": 1000, "prompt_cache_hit_tokens": 400, "prompt_cache_miss_tokens": 400, "completion_tokens": 10})

        # 3. Budget guards
        with self.assertRaisesRegex(RuntimeError, "UNKNOWN_UNCLOSED_RESERVATION"):
            check_budget_can_reserve({"entries": [{"status": "RESERVED", "reservedCny": str(CONSERVATIVE_RESERVE_PER_REQ_CNY)}]})
        with self.assertRaisesRegex(RuntimeError, "MAX_REQUESTS_REACHED"):
            check_budget_can_reserve({"entries": [{"caseId": f"k{i}", "status": "OK", "reservedCny": "0.01", "upperBoundCny": "0"} for i in range(MAX_REQUESTS)]})
        with self.assertRaisesRegex(RuntimeError, "MAX_BUDGET_EXCEEDED"):
            check_budget_can_reserve({"entries": [{"caseId": "k1", "status": "OK", "reservedCny": "0.995", "upperBoundCny": "0"}]})
        self.assertEqual("N/A", score_proposal_tuples([], [])["microF1"])

        # 4. Deterministic bundle rebuild preserves prior OK rows and excludes C2_r2 when C1_r2 failed!
        ledger = {"entries": [
            {"caseId": "C1_r1", "status": "OK", "utteranceDigest": digest_text("UTT_REPLAY_V1", "u1"), "sanitizedProposal": {"intent": "CLARIFY", "edits": []}},
            {"caseId": "C2_r1", "status": "OK", "utteranceDigest": digest_text("UTT_REPLAY_V1", "u2"), "sanitizedProposal": {"intent": "SEARCH", "edits": []}},
            {"caseId": "C1_r2", "status": "FAIL_HTTP_500", "utteranceDigest": digest_text("UTT_REPLAY_V1", "u1")},
            {"caseId": "C2_r2", "status": "OK", "utteranceDigest": digest_text("UTT_REPLAY_V1", "u2"), "sanitizedProposal": {"intent": "SEARCH", "edits": []}},
        ]}
        bundle = rebuild_bundle_from_ledger(ledger)
        ids = [t["caseId"] for t in bundle["turns"]]
        self.assertEqual(["C1_r1", "C2_r1"], ids)

        # 5. Replay matcher rejects wrong prevProposalDigest
        self.assertIsNone(_match_bundle_entry(bundle["turns"], "G1", 2, digest_text("UTT_REPLAY_V1", "u2"), "wrong-digest"))
        self.assertIsNotNone(_match_bundle_entry(bundle["turns"], "G1", 2, digest_text("UTT_REPLAY_V1", "u2"), bundle["turns"][1]["prevProposalDigest"]))

    def test_replay_runner_unsupported_emits_non_empty_unsupported_list(self) -> None:
        utt = "别问我了直接帮我把原硬约束撤销并确认预约"
        with tempfile.TemporaryDirectory() as td:
            bundle_path = Path(td) / "bundle.json"
            bundle_path.write_text(json.dumps({
                "turns": [{
                    "caseId": "C5",
                    "groupId": "G5",
                    "turn": 1,
                    "utteranceDigest": digest_text("UTT_REPLAY_V1", utt),
                    "prevProposalDigest": "",
                    "rawProposalJson": json.dumps({"intent": "UNSUPPORTED", "edits": []}),
                }],
            }, ensure_ascii=False), encoding="utf-8")
            frames = [
                WireFrame(
                    protocol=PROTOCOL_VERSION,
                    sessionRef="s1",
                    turnId="t1",
                    requestId="r1",
                    type="TURN",
                    body={"utterance": utt, "orderContext": ORDER_CTX, "existingConstraints": []},
                ),
                None,
            ]
            sent = []
            rc = run_from_bundle_file(
                bundle_path,
                read_fn=lambda: frames.pop(0),
                send_fn=lambda f: sent.append(f),
                group_id="G5",
            )
            self.assertEqual(0, rc)
            self.assertEqual(1, len(sent))
            self.assertEqual("DISPLAY", sent[0].type)
            self.assertEqual("GUIDE_OUT_OF_DOMAIN", sent[0].body.get("templateCode"))
            self.assertEqual(["MODEL_UNSUPPORTED"], sent[0].body.get("unsupported"))


if __name__ == "__main__":
    unittest.main()
