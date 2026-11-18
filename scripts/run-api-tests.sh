#!/usr/bin/env bash
set -euo pipefail

TASK_ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
cd "$TASK_ROOT"
MVN="${MVN:-$TASK_ROOT/services/mvnw}"
API_RUNS="${API_RUNS:-3}"
API_MUTATIONS="${API_MUTATIONS:-1}"
if [[ ! "$API_RUNS" =~ ^[1-9][0-9]*$ ]]
then
    echo 'API_RUNS должен быть положительным целым числом' >&2
    exit 2
fi
RESULTS="$TASK_ROOT/services/api-tests/target/evidence"
COMPOSE=(docker compose -f services/api-tests/compose.yaml)
mkdir -p "$RESULTS"

cleanup() {
    result=$?
    trap - EXIT
    "${COMPOSE[@]}" logs --no-color > "$RESULTS/stack.log" 2>&1 || true
    "${COMPOSE[@]}" down -v --remove-orphans >> "$RESULTS/cleanup.log" 2>&1 || true
    exit "$result"
}
trap cleanup EXIT

"$MVN" -B -ntp -f services/pom.xml \
    -pl gateway,switch,authorization,card-management,terminal-simulator,merchant-acquirer,transaction-logger,bin-lookup,notification-service \
    -am package -DskipTests
"${COMPOSE[@]}" build

for ((run = 1; run <= API_RUNS; run++))
do
    "${COMPOSE[@]}" down -v --remove-orphans
    "${COMPOSE[@]}" up -d --no-build --wait --wait-timeout 240
    "$MVN" -B -ntp -f services/pom.xml -Papi-tests verify 2>&1 | tee "$RESULTS/run-$run.log"
    mkdir -p "$RESULTS/run-$run"
    cp services/api-tests/target/surefire-reports/TEST-*.xml "$RESULTS/run-$run/"
    "${COMPOSE[@]}" logs --no-color > "$RESULTS/run-$run/stack.log"
done

if [[ "$API_MUTATIONS" == 1 ]]
then
    MVN="$MVN" python3 scripts/check-api-mutations.py
fi
