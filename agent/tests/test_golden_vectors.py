import json
import pathlib
import unittest

from pydantic import ValidationError
from medslot_agent.models import ConstraintSetModel, WireFrame, canonical_ir_digest


class GoldenVectorAndStrictModelTest(unittest.TestCase):
    def test_java_python_golden_digest_exact_match(self) -> None:
        vec_path = pathlib.Path(__file__).resolve().parents[2] / "contracts" / "c5" / "golden_vectors.json"
        data = json.loads(vec_path.read_text(encoding="utf-8"))
        for v in data["vectors"]:
            model = ConstraintSetModel.model_validate(v["set"])
            actual = canonical_ir_digest(model)
            self.assertEqual(v["expectedDigest"], actual, f"Digest mismatch on vector {v['name']}")

    def test_strict_pydantic_rejects_extra_fields_and_coercion(self) -> None:
        with self.assertRaises(ValidationError):
            WireFrame.model_validate({
                "protocol": "MS_AGENT_RO_V1",
                "sessionRef": "s1",
                "turnId": "t1",
                "requestId": "r1",
                "type": "TURN",
                "body": {},
                "extraForbidden": 123,
            })
        with self.assertRaises(ValidationError):
            WireFrame.model_validate({
                "protocol": "MS_AGENT_RO_V1",
                "sessionRef": "s1",
                "turnId": "t1",
                "requestId": "r1",
                "type": "TURN",
                "body": {"bad": float("nan")},
            })


if __name__ == "__main__":
    unittest.main()
