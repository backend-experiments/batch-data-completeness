#!/usr/bin/env python3
"""결함 6가지 경우 × 회차 1 ~ 3 의 합성 원본을 OpenMetrics 텍스트로 만든다.

시나리오 레이블 scenario="<결함>-<회차>" 로 한 Prometheus 에 모두 넣는다.
- lab_resource_usage: 실행 중 1분마다 표본 1개 (instance="exporter-a"). 값은 (파드, 분)으로 정해지는 정수
- lab_workload_running: 실행 중 1분마다 표본 1개 (instance="state-exporter"). 기대 건수 검사의 기준
파드 일정은 회차만 정한다. 같은 회차면 결함이 달라도 일정이 같다.
- empty (정상 0건): 시계열 없음. 워크로드를 실행하지 않는다
- 기준선: empty 를 제외한 모든 시나리오에서 실행의 시작 1분 · 종료 1분은 사용량 표본이 없다
- source-gap (원본 표본 누락): 기준선에 더해 파드 하나의 가장 긴 실행 중간 30분 표본 없음
- source-duplicate (원본 표본 중복): 결함 발생일 (8+회차)시부터 4시간, instance="exporter-b" 로 같은 표본을 한 번 더 기록

사용: gen_openmetrics.py --out <file> [--truth <json>]
"""
import argparse
import hashlib
import json
import random
from datetime import datetime, timezone

D0 = int(datetime(2026, 3, 1, tzinfo=timezone.utc).timestamp())  # 03-01 00:00 UTC
DAY = 86400
DAYS = 4  # 03-01 ~ 03-04
DEFECT_DAY = D0 + 2 * DAY  # 03-03
PODS = 8
ALWAYS_ON = 7  # 계속 실행되는 파드 (자정 뒤에도 표본이 있어 결함이 없으면 「마지막 표본 시각」 검사가 정상이다)
DEFECTS = ("none", "empty", "collect-stopped", "interval-before-collect", "source-gap", "source-duplicate")


def pod_meta(i):
    h = hashlib.md5(f"pod-{i}".encode()).hexdigest()
    return (f"tenant-{i % 4}", f"job-{i:02d}-{h[:5]}", f"unit-{h[0:12]}")


def schedule(run):
    """파드별 실행 목록 [(시작, 끝)) — 분 단위 epoch, 끝은 배타."""
    out = {}
    for i in range(PODS):
        if i == ALWAYS_ON:
            out[i] = [(D0, D0 + DAYS * DAY)]
            continue
        rng = random.Random(f"r{run}-p{i}")
        runs = []
        for d in range(DAYS):
            day = D0 + d * DAY
            n = rng.choice((2, 3))
            # 하루를 n 칸으로 나눠 칸마다 한 번 실행. 자정을 넘지 않는다.
            slot = (21 * 60) // n
            for k in range(n):
                start_min = 10 + k * slot + rng.randrange(0, slot - 160)
                dur = rng.randrange(45, 151)
                runs.append((day + start_min * 60, day + (start_min + dur) * 60))
        out[i] = runs
    return out


def usage_value(i, t):
    return (i * 7 + (t // 60) * 13) % 101


def build(defect, run):
    """(사용량 표본 {(instance, pod): [t...]}, 실행 표본 {pod: [t...]}, 진실 기록)"""
    usage, running, truth = {}, {}, {"mid_gap": None}
    if defect == "empty":
        return usage, running, truth
    sched = schedule(run)
    mid_pod = run - 1
    mid_gap = set()
    if defect == "source-gap":
        day_runs = [r for r in sched[mid_pod] if DEFECT_DAY <= r[0] < DEFECT_DAY + DAY]
        s, e = max(day_runs, key=lambda r: r[1] - r[0])
        g0 = s + 10 * 60
        mid_gap = set(range(g0, g0 + 30 * 60, 60))
        truth["mid_gap"] = {"pod": mid_pod, "start": g0, "end": g0 + 30 * 60}
    dup_from = DEFECT_DAY + (8 + run) * 3600
    dup_to = dup_from + 4 * 3600
    for i in range(PODS):
        ts_running, ts_usage, ts_dup = [], [], []
        for s, e in sched[i]:
            for t in range(s, e, 60):
                ts_running.append(t)
                if i != ALWAYS_ON and (t == s or t == e - 60):
                    continue
                if defect == "source-gap" and i == mid_pod and t in mid_gap:
                    continue
                ts_usage.append(t)
                if defect == "source-duplicate" and dup_from <= t < dup_to:
                    ts_dup.append(t)
        running[i] = ts_running
        usage[("exporter-a", i)] = ts_usage
        if ts_dup:
            usage[("exporter-b", i)] = ts_dup
    if defect == "source-duplicate":
        truth["dup"] = {"start": dup_from, "end": dup_to}
    return usage, running, truth


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--out", required=True)
    ap.add_argument("--truth")
    a = ap.parse_args()
    data = {(d, r): build(d, r) for d in DEFECTS for r in (1, 2, 3)}
    with open(a.out, "w", buffering=8 << 20) as f:
        f.write("# TYPE lab_resource_usage gauge\n")
        for (d, r), (usage, _, _) in data.items():
            for (inst, i), ts in usage.items():
                ns, pod, unit = pod_meta(i)
                p = f'lab_resource_usage{{scenario="{d}-{r}",namespace="{ns}",pod="{pod}",unit="{unit}",instance="{inst}"}} '
                f.write("".join(f"{p}{usage_value(i, t)} {t}\n" for t in ts))
        f.write("# TYPE lab_workload_running gauge\n")
        for (d, r), (_, running, _) in data.items():
            for i, ts in running.items():
                ns, pod, _ = pod_meta(i)
                p = f'lab_workload_running{{scenario="{d}-{r}",namespace="{ns}",pod="{pod}",instance="state-exporter"}} '
                f.write("".join(f"{p}1 {t}\n" for t in ts))
        f.write("# EOF\n")
    if a.truth:
        with open(a.truth, "w") as f:
            json.dump({f"{d}-{r}": v[2] for (d, r), v in data.items()}, f, indent=1)


if __name__ == "__main__":
    main()
