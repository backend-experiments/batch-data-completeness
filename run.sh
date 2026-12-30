#!/usr/bin/env bash
# 합성 원본 생성 → Prometheus 백필 → 빌드 → 결함 6가지 경우 × 회차 3 을 구간 집계 두 방식으로 실행
set -euo pipefail
cd "$(dirname "$0")"

mkdir -p build/backfill reports/original reports/bounded
python3 infra/prometheus/gen_openmetrics.py --out build/backfill/data.om --truth reports/truth.json

docker compose down -v
docker compose run --rm --no-deps -v "$PWD/build/backfill:/backfill:ro" --entrypoint promtool prometheus \
  tsdb create-blocks-from openmetrics /backfill/data.om /prometheus
docker compose up -d --wait
until curl -sf localhost:9091/-/ready >/dev/null; do sleep 1; done

./gradlew -q bootJar
rm -f reports/original/results.csv reports/bounded/results.csv
for defect in none empty collect-stopped interval-before-collect source-gap source-duplicate; do
  for run in 1 2 3; do
    java -jar build/libs/app.jar --scenario="$defect-$run" --out=reports/original
    java -jar build/libs/app.jar --scenario="$defect-$run" --out=reports/bounded --lab.interval-bounded-by-collect=true
  done
done
column -s, -t reports/original/results.csv
