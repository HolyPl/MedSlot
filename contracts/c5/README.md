# C5 Constraint IR v1 & Read-Only Agent Wire Protocol (D-M08-01)

- `constraint_ir_v1.schema.json`: Strict JSON Schema for Constraint IR v1 (`schemaVersion: "1.0"`, `additionalProperties: false`, max 1024 code points, 32 active constraints, 8 patch ops, 3 ordered alternatives, 10 items).
- `golden_vectors.json`: Cross-language golden vectors verified identically by both Java (`ConstraintIr.ConstraintSet.canonicalDigest()`) and Python (`medslot_agent.models.canonical_ir_digest()`), using domain-separated `IR_V1` UTF-8 NFC length-prefixed SHA-256 encoding.
- Wire protocol `MS_AGENT_RO_V1`: UTF-8 JSON line frames over stdio between Java `IsolatedPythonAgentHost` and local short-lived Python `medslot_agent.runner` (<= 256 KiB/frame, <= 24 frames/turn, tool whitelist strictly `evaluate_read_only`).
