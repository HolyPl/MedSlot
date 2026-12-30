#!/usr/bin/env bash
set -euo pipefail
apt-get update -qq && apt-get install -y -qq python3 python3-venv >/dev/null 2>&1 || true
python3 -m venv /tmp/pyvenv && /tmp/pyvenv/bin/pip install -q pydantic
export MEDSLOT_PYTHON_EXE=/tmp/pyvenv/bin/python
mvn -q -pl medslot-domain,medslot-infrastructure,medslot-solver -am install -DskipTests
mvn -q -pl medslot-solver dependency:build-classpath -Dmdep.outputFile=/tmp/solver.cp
SOLVER_CP="/work/backend/medslot-solver/target/classes:/work/backend/medslot-domain/target/classes:$(cat /tmp/solver.cp)"
export MEDSLOT_SOLVER_CLASSPATH="$SOLVER_CP"
mvn -B -pl medslot-server verify -Ppostgres-it -Dmedslot.mq.it=true -Dtest=None -Dsurefire.failIfNoSpecifiedTests=false -Dfailsafe.failIfNoSpecifiedTests=false '-Dit.test=AgentPatientExecution06E2EIT#b4_linuxDockerCpSatFiveItemHttpRank2HoldAndConfirm'
