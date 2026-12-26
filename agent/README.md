# MedSlot Read-Only Negotiation Python Agent (D-M08-01 §7)

Single-domain, short-lived stdio subprocess invoked exclusively by Java `IsolatedPythonAgentHost`.
- No network listener, no DB access, no raw UUIDs/tokens/PII, no external paid LLM calls.
- Strict Pydantic v2 validation (`extra="forbid"`, `strict=True`).

## Setup (Isolated venv)

```powershell
python -m venv agent\.venv
agent\.venv\Scripts\python.exe -m pip install -r agent\requirements.txt
```

## Golden Vector & Unit Self-Check

```powershell
agent\.venv\Scripts\python.exe -m unittest discover -s agent\tests -p "test_*.py" -v
```
