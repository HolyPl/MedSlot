import unittest
from medslot_agent.chinese_extractor import extract_chinese_change_proposal
from medslot_agent.models import ChangeProposalModel


class ChangeProposalExtractorTest(unittest.TestCase):
    def _ctx(self):
        return {
            "zoneId": "Asia/Shanghai",
            "tasks": [
                {"alias": "t1", "displayName": "胸部CT", "status": "COMPLETED"},
                {"alias": "t2", "displayName": "腹部CT", "status": "SCHEDULED"},
                {"alias": "t3", "displayName": "盆腔CT", "status": "SCHEDULED"},
            ],
            "equipment": [
                {"alias": "eq1", "displayName": "甲设备"},
                {"alias": "eq2", "displayName": "乙设备"},
            ],
        }

    def test_32_chinese_change_scenarios(self):
        ctx = self._ctx()
        cases = [
            # Negations & questions (MUST NEVER be affirmative CANCEL_APPOINTMENT)
            ("不要取消预约", "CLARIFY", "NEGATIVE", "UNSPECIFIED"),
            ("别取消我的预约", "CLARIFY", "NEGATIVE", "UNSPECIFIED"),
            ("先不取消了", "CLARIFY", "NEGATIVE", "UNSPECIFIED"),
            ("不要改约", "CLARIFY", "NEGATIVE", "UNSPECIFIED"),
            ("取消预约会怎样？", "QUERY", "QUESTION", "UNSPECIFIED"),
            ("退约有什么后果吗", "QUERY", "QUESTION", "UNSPECIFIED"),
            ("如果取消会释放号源吗？", "QUERY", "QUESTION", "UNSPECIFIED"),
            ("能改到下午吗？", "QUERY", "QUESTION", "UNSPECIFIED"),
            # STOP_RUN (distinct from CANCEL_APPOINTMENT)
            ("停止这次对话", "STOP_RUN", "AFFIRMATIVE", "UNSPECIFIED"),
            ("取消本次操作", "STOP_RUN", "AFFIRMATIVE", "UNSPECIFIED"),
            ("不用改了，停止会话", "STOP_RUN", "AFFIRMATIVE", "UNSPECIFIED"),
            ("算了，先不办了", "STOP_RUN", "AFFIRMATIVE", "UNSPECIFIED"),
            # Partial cancel -> SUBSET (must clarify in Java, never expand!)
            ("只取消第二项", "CANCEL_APPOINTMENT", "AFFIRMATIVE", "SUBSET"),
            ("只取消腹部CT", "CANCEL_APPOINTMENT", "AFFIRMATIVE", "SUBSET"),
            ("取消盆腔CT这一项", "CANCEL_APPOINTMENT", "AFFIRMATIVE", "SUBSET"),
            ("只退掉最后一项", "CANCEL_APPOINTMENT", "AFFIRMATIVE", "SUBSET"),
            # Unspecified cancel -> UNSPECIFIED (must clarify in Java!)
            ("取消", "CANCEL_APPOINTMENT", "AFFIRMATIVE", "UNSPECIFIED"),
            ("退约", "CANCEL_APPOINTMENT", "AFFIRMATIVE", "UNSPECIFIED"),
            # Explicit full remaining cancel -> ALL_REMAINING
            ("取消全部剩余检查", "CANCEL_APPOINTMENT", "AFFIRMATIVE", "ALL_REMAINING"),
            ("整单取消预约", "CANCEL_APPOINTMENT", "AFFIRMATIVE", "ALL_REMAINING"),
            ("全部取消剩余项目", "CANCEL_APPOINTMENT", "AFFIRMATIVE", "ALL_REMAINING"),
            ("取消所有未做的检查", "CANCEL_APPOINTMENT", "AFFIRMATIVE", "ALL_REMAINING"),
            # Mixed cancel + reschedule -> CLARIFY
            ("把腹部CT改到下午并取消盆腔CT", "CLARIFY", "AFFIRMATIVE", "UNSPECIFIED"),
            # Out of domain
            ("帮我开一个新检查", "OUT_OF_DOMAIN", "AFFIRMATIVE", "UNSPECIFIED"),
            # Query
            ("查询我的预约状态", "QUERY", "AFFIRMATIVE", "UNSPECIFIED"),
            # Reschedule scenarios
            ("把后面两项改到下午，只能用甲设备", "RESCHEDULE", "AFFIRMATIVE", "SUBSET"),
            ("改到明天上午，不要乙设备", "RESCHEDULE", "AFFIRMATIVE", "UNSPECIFIED"),
            ("改到周五下午，16点前结束", "RESCHEDULE", "AFFIRMATIVE", "UNSPECIFIED"),
            ("把腹部CT和盆腔CT改到后天下午，同一天做完", "RESCHEDULE", "AFFIRMATIVE", "SUBSET"),
            ("把全部剩余检查改到明天下午，只用甲设备", "RESCHEDULE", "AFFIRMATIVE", "ALL_REMAINING"),
            ("改到明天下午，用丙设备", "RESCHEDULE", "AFFIRMATIVE", "UNSPECIFIED"),
            ("把腹部CT改到15:30前完成", "RESCHEDULE", "AFFIRMATIVE", "SUBSET"),
        ]
        self.assertGreaterEqual(len(cases), 30)
        for utt, exp_intent, exp_pol, exp_scope in cases:
            raw = extract_chinese_change_proposal(utt, ctx)
            model = ChangeProposalModel.model_validate(raw)
            self.assertEqual(model.intent, exp_intent, f"utterance={utt}")
            self.assertEqual(model.polarity, exp_pol, f"utterance={utt}")
            self.assertEqual(model.scope, exp_scope, f"utterance={utt}")

        # Verify specific constraint fields
        p_excl = ChangeProposalModel.model_validate(extract_chinese_change_proposal("改到明天上午，不要乙设备", ctx))
        self.assertEqual(p_excl.excludedEquipmentAliases, ["eq2"])
        self.assertEqual(p_excl.dayOffset, 1)
        self.assertEqual(p_excl.period, "MORNING")

        p_fri = ChangeProposalModel.model_validate(extract_chinese_change_proposal("改到周五下午，16点前结束", ctx))
        self.assertEqual(p_fri.weekday, 5)
        self.assertEqual(p_fri.period, "AFTERNOON")
        self.assertEqual(p_fri.latestFinishHm, "16:00")

        p_unk = ChangeProposalModel.model_validate(extract_chinese_change_proposal("改到明天下午，用丙设备", ctx))
        self.assertIn("丙设备", p_unk.unknownEquipmentMentions)
        self.assertIn("UNKNOWN_EQUIPMENT", p_unk.clarifications)


if __name__ == "__main__":
    unittest.main()
