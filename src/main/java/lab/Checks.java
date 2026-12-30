package lab;

import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

@Component
public class Checks {

  static final int BOUNDARY_ALLOWANCE_PER_RUN = 2;

  public record Verdict(boolean normal, String detail) {
    String label() {
      return normal ? "정상" : "이상";
    }
  }

  public record Truth(long sourceRows, long dailyRows, long runningMin, long srcGapBoundary, long srcGapMid,
      long pipelineLoss, double usageSumDaily, double usageSumTruth, long maxTenantMinuteError,
      double maxTenantSumErrorPct) {
  }

  public record Result(Map<String, Verdict> verdicts, Truth truth) {
  }

  record Agg(long count, double sum) {
  }

  private static final Agg NONE = new Agg(0, 0);

  private final JdbcTemplate jdbc;
  private final Prom prom;
  private final IntervalJob interval;

  public Checks(JdbcTemplate jdbc, Prom prom, IntervalJob interval) {
    this.jdbc = jdbc;
    this.prom = prom;
    this.interval = interval;
  }

  public Result judge(String scenario, long now, long day, long lastDailyAt, int dailyRows) {
    long today = day + 86400;
    long lastMinute = today - 60;
    Map<String, Agg> daily = dailyByPod(day);
    Map<String, Agg> source = aggregate(prom.range(Queries.usage(scenario), day, lastMinute));
    Map<String, Set<Long>> running = minutes(prom.range(Queries.running(scenario), day, lastMinute));

    Map<String, Verdict> v = new LinkedHashMap<>();
    v.put("job_success", jobSuccess(lastDailyAt, now));
    v.put("row_count", new Verdict(dailyRows > 0, "daily_rows=" + dailyRows));
    v.put("last_sample_time", lastSamplePassedYesterday(today));
    v.put("watermark", watermarkPassedYesterday(today));
    v.put("source_reconciliation", sourceReconciliation(source, daily));
    v.put("expected_count", expectedCount(running, daily, 0));
    v.put("expected_count_tolerant", expectedCount(running, daily, BOUNDARY_ALLOWANCE_PER_RUN));
    v.put("source_uniqueness", sourceUniqueness(scenario, day, lastMinute));
    return new Result(v, truth(scenario, day, lastMinute, source, daily, running));
  }

  public static List<String> verdictKeys() {
    return List.of("job_success", "row_count", "last_sample_time", "watermark", "source_reconciliation",
        "expected_count", "expected_count_tolerant", "source_uniqueness");
  }

  private Verdict jobSuccess(long lastDailyAt, long now) {
    int failed = jdbc.queryForObject("select count(*) from job_run where at > ? and at <= ? and status <> 'OK'",
        Integer.class, lastDailyAt, now);
    return new Verdict(failed == 0, "failed=" + failed);
  }

  private Verdict lastSamplePassedYesterday(long today) {
    Long last = jdbc.queryForObject("select max(sampled_at) from raw_usage", Long.class);
    return new Verdict(last != null && last >= today, "last_sample=" + last);
  }

  private Verdict watermarkPassedYesterday(long today) {
    Long collectedEnd = jdbc.query("select collected_end from collect_status where name='usage'",
        rs -> rs.next() ? rs.getLong(1) : null);
    long aggregatedEnd = interval.lastEnd();
    return new Verdict(collectedEnd != null && collectedEnd >= today && aggregatedEnd >= today,
        "collected_end=" + collectedEnd + " aggregated_end=" + aggregatedEnd);
  }

  private Verdict sourceReconciliation(Map<String, Agg> source, Map<String, Agg> daily) {
    Set<String> pods = new TreeSet<>(source.keySet());
    pods.addAll(daily.keySet());
    StringBuilder diff = new StringBuilder();
    for (String p : pods) {
      Agg s = source.getOrDefault(p, NONE);
      Agg d = daily.getOrDefault(p, NONE);
      if (s.count() != d.count() || Math.abs(s.sum() - d.sum()) > 1e-6) {
        diff.append(p).append(":src=").append(s.count()).append("/daily=").append(d.count()).append(' ');
      }
    }
    return new Verdict(diff.isEmpty(), diff.isEmpty() ? "match" : diff.toString().trim());
  }

  private Verdict expectedCount(Map<String, Set<Long>> running, Map<String, Agg> daily, int allowancePerRun) {
    StringBuilder diff = new StringBuilder();
    for (Map.Entry<String, Set<Long>> e : new TreeMap<>(running).entrySet()) {
      long expected = e.getValue().size() - (long) allowancePerRun * runCount(e.getValue());
      long got = daily.getOrDefault(e.getKey(), NONE).count();
      if (got < expected) {
        diff.append(e.getKey()).append(":expected>=").append(expected).append("/daily=").append(got).append(' ');
      }
    }
    return new Verdict(diff.isEmpty(), diff.isEmpty() ? "match" : diff.toString().trim());
  }

  private Verdict sourceUniqueness(String scenario, long day, long lastMinute) {
    StringBuilder dup = new StringBuilder();
    for (Prom.Series s : prom.range(Queries.samplesPerUnit(scenario), day, lastMinute)) {
      long minutes = s.points().stream().filter(p -> p.v() > 1).count();
      if (minutes > 0) {
        dup.append(s.labels().get("pod")).append(":dup_minutes=").append(minutes).append(' ');
      }
    }
    return new Verdict(dup.isEmpty(), dup.isEmpty() ? "unique" : dup.toString().trim());
  }

  private Truth truth(String scenario, long day, long lastMinute, Map<String, Agg> source, Map<String, Agg> daily,
      Map<String, Set<Long>> running) {
    List<Prom.Series> singleSeries = prom.range(Queries.usageSingle(scenario), day, lastMinute);
    Map<String, Agg> single = aggregate(singleSeries);
    Map<String, Set<Long>> sourceMinutes = minutes(singleSeries);
    long boundary = 0;
    long mid = 0;
    for (Map.Entry<String, Set<Long>> e : running.entrySet()) {
      Set<Long> run = e.getValue();
      Set<Long> have = sourceMinutes.getOrDefault(e.getKey(), Set.of());
      for (long t : run) {
        if (have.contains(t)) {
          continue;
        }
        if (isRunBoundary(run, t)) {
          boundary++;
        } else {
          mid++;
        }
      }
    }
    Map<String, String> tenantOf = tenantByPod(singleSeries);
    Map<String, Agg> tenantTruth = byTenant(single, tenantOf);
    Map<String, Agg> tenantDaily = byTenant(daily, tenantOf);
    long maxMinuteError = 0;
    double maxSumErrorPct = 0;
    for (Map.Entry<String, Agg> e : tenantTruth.entrySet()) {
      Agg d = tenantDaily.getOrDefault(e.getKey(), NONE);
      maxMinuteError = Math.max(maxMinuteError, Math.abs(d.count() - e.getValue().count()));
      if (e.getValue().sum() > 0) {
        maxSumErrorPct = Math.max(maxSumErrorPct, Math.abs(d.sum() - e.getValue().sum()) / e.getValue().sum() * 100);
      }
    }
    long sourceRows = source.values().stream().mapToLong(Agg::count).sum();
    long dailyRows = daily.values().stream().mapToLong(Agg::count).sum();
    long runningMin = running.values().stream().mapToLong(Set::size).sum();
    return new Truth(sourceRows, dailyRows, runningMin, boundary, mid, sourceRows - dailyRows,
        daily.values().stream().mapToDouble(Agg::sum).sum(),
        single.values().stream().mapToDouble(Agg::sum).sum(), maxMinuteError, maxSumErrorPct);
  }

  private static long runCount(Set<Long> minutes) {
    return minutes.stream().filter(t -> !minutes.contains(t - 60)).count();
  }

  private static boolean isRunBoundary(Set<Long> run, long t) {
    return !run.contains(t - 60) || !run.contains(t + 60);
  }

  private static Map<String, String> tenantByPod(List<Prom.Series> series) {
    Map<String, String> out = new HashMap<>();
    series.forEach(s -> out.put(s.labels().get("pod"), s.labels().get("namespace")));
    return out;
  }

  private static Map<String, Agg> byTenant(Map<String, Agg> byPod, Map<String, String> tenantOf) {
    Map<String, Agg> out = new HashMap<>();
    byPod.forEach((pod, a) -> out.merge(tenantOf.getOrDefault(pod, "unknown"), a,
        (x, y) -> new Agg(x.count() + y.count(), x.sum() + y.sum())));
    return out;
  }

  private Map<String, Agg> dailyByPod(long day) {
    Map<String, Agg> daily = new HashMap<>();
    jdbc.query("select pod, sample_count, usage_sum from usage_daily where day = ?",
        rs -> {
          daily.put(rs.getString(1), new Agg(rs.getLong(2), rs.getDouble(3)));
        }, day);
    return daily;
  }

  private static Map<String, Agg> aggregate(Iterable<Prom.Series> series) {
    Map<String, Agg> out = new HashMap<>();
    for (Prom.Series s : series) {
      long c = s.points().size();
      double sum = s.points().stream().mapToDouble(Prom.Point::v).sum();
      out.merge(s.labels().get("pod"), new Agg(c, sum),
          (a, b) -> new Agg(a.count() + b.count(), a.sum() + b.sum()));
    }
    return out;
  }

  private static Map<String, Set<Long>> minutes(Iterable<Prom.Series> series) {
    Map<String, Set<Long>> out = new HashMap<>();
    for (Prom.Series s : series) {
      Set<Long> set = out.computeIfAbsent(s.labels().get("pod"), k -> new HashSet<>());
      s.points().forEach(p -> set.add(p.t()));
    }
    return out;
  }
}
