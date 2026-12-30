package lab;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.function.Supplier;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

@Component
public class Runner implements ApplicationRunner {

  private static final Logger log = LoggerFactory.getLogger(Runner.class);

  static final long D0 = Instant.parse("2026-03-01T00:00:00Z").getEpochSecond();
  static final long DAY = 86400;
  static final long DEFECT_DAY = D0 + 2 * DAY;
  static final long END = D0 + 3 * DAY + 14400;
  static final long TICK = 900;
  static final long DAILY_AT = 14400;

  private final SimClock clock;
  private final JdbcTemplate jdbc;
  private final CollectJob collect;
  private final IntervalJob interval;
  private final DailyJob daily;
  private final Checks checks;
  private final JobLog jobLog;

  public Runner(SimClock clock, JdbcTemplate jdbc, CollectJob collect, IntervalJob interval, DailyJob daily,
      Checks checks, JobLog jobLog) {
    this.clock = clock;
    this.jdbc = jdbc;
    this.collect = collect;
    this.interval = interval;
    this.daily = daily;
    this.checks = checks;
    this.jobLog = jobLog;
  }

  record Schedule(String defect, int run) {
    long collectPausedFrom() {
      return DEFECT_DAY + (9 + run) * 3600L;
    }

    long schedulerDownFrom() {
      return DEFECT_DAY + (11 + run) * 3600L;
    }

    long schedulerDownTo() {
      return schedulerDownFrom() + 3600;
    }

    boolean schedulerDown(long t) {
      return defect.equals("interval-before-collect") && t >= schedulerDownFrom() && t < schedulerDownTo();
    }

    boolean intervalBeforeCollect(long t) {
      return defect.equals("interval-before-collect") && t == schedulerDownTo();
    }

    boolean collectRuns(long t) {
      return !(defect.equals("collect-stopped") && t >= collectPausedFrom());
    }
  }

  @Override
  public void run(ApplicationArguments args) throws IOException {
    if (!args.containsOption("scenario")) {
      return;
    }
    String scenario = args.getOptionValues("scenario").get(0);
    Path out = Path.of(args.containsOption("out") ? args.getOptionValues("out").get(0) : "reports");
    Schedule schedule = new Schedule(scenario.substring(0, scenario.lastIndexOf('-')),
        Integer.parseInt(scenario.substring(scenario.lastIndexOf('-') + 1)));

    resetTables();
    Path runs = out.resolve("runs");
    Files.createDirectories(runs);
    Path detailFile = runs.resolve(scenario + ".txt");
    Files.deleteIfExists(detailFile);

    List<String> lines = new ArrayList<>();
    long lastDailyAt = D0;
    for (long t = D0; t <= END; t += TICK) {
      clock.set(t);
      if (schedule.schedulerDown(t)) {
        continue;
      }
      final long now = t;
      boolean intervalTick = t % 3600 == 0;
      boolean intervalFirst = schedule.intervalBeforeCollect(t);
      if (intervalTick && intervalFirst) {
        exec("interval", now, () -> interval.run(now));
      }
      if (schedule.collectRuns(t)) {
        exec("collect", now, () -> collect.run(scenario, now));
      }
      if (intervalTick && !intervalFirst) {
        exec("interval", now, () -> interval.run(now));
      }
      if ((t - D0) % DAY == DAILY_AT) {
        long day = t - DAILY_AT - DAY;
        int rows = exec("daily", now, () -> daily.run(day));
        Checks.Result r = checks.judge(scenario, now, day, lastDailyAt, rows);
        lastDailyAt = now;
        if (day < D0) {
          continue;
        }
        lines.add(csvLine(scenario, schedule, day, r));
        String detail = detail(day, r);
        log.info("{} {}", scenario, detail);
        Files.writeString(detailFile, detail, StandardOpenOption.CREATE, StandardOpenOption.APPEND);
      }
    }
    appendCsv(out.resolve("results.csv"), lines);
    String jobs = jdbc.queryForList("select job, status, count(*) n from job_run group by job, status order by job")
        .toString();
    Files.writeString(detailFile, "jobs " + jobs + "\n", StandardOpenOption.APPEND);
  }

  private int exec(String job, long now, Supplier<Integer> body) {
    try {
      int n = body.get();
      jobLog.record(job, now, "OK", "rows=" + n);
      return n;
    } catch (RuntimeException e) {
      String msg = e.toString();
      jobLog.record(job, now, "FAIL", msg.substring(0, Math.min(250, msg.length())));
      log.warn("{} failed at {}: {}", job, now, msg);
      return 0;
    }
  }

  private void resetTables() {
    for (String t : List.of("raw_usage", "collect_status", "interval_status", "usage_interval", "usage_daily",
        "job_run")) {
      jdbc.update("delete from " + t);
    }
    jdbc.update("insert into interval_status(name, last_end) values ('usage', ?)", D0);
  }

  private static String detail(long day, Checks.Result r) {
    StringBuilder d = new StringBuilder("judged_day=").append(Instant.ofEpochSecond(day)).append('\n');
    r.verdicts().forEach((k, v) -> d.append("  ").append(k).append(' ').append(v.label())
        .append("  ").append(v.detail()).append('\n'));
    return d.append("  truth ").append(r.truth()).append('\n').toString();
  }

  private static void appendCsv(Path csv, List<String> lines) throws IOException {
    if (!Files.exists(csv)) {
      Files.writeString(csv, "scenario,defect,run,judged_day," + String.join(",", Checks.verdictKeys())
          + ",source_rows,daily_rows,running_min,src_gap_boundary,src_gap_mid,pipeline_loss,"
          + "usage_sum_daily,usage_sum_truth,max_tenant_minute_error,max_tenant_sum_error_pct\n");
    }
    Files.write(csv, lines, StandardOpenOption.APPEND);
  }

  private static String csvLine(String scenario, Schedule s, long day, Checks.Result r) {
    StringBuilder b = new StringBuilder();
    b.append(scenario).append(',').append(s.defect()).append(',').append(s.run()).append(',')
        .append(Instant.ofEpochSecond(day).toString(), 0, 10);
    for (String k : Checks.verdictKeys()) {
      b.append(',').append(r.verdicts().get(k).label());
    }
    Checks.Truth t = r.truth();
    b.append(',').append(t.sourceRows()).append(',').append(t.dailyRows()).append(',').append(t.runningMin())
        .append(',').append(t.srcGapBoundary()).append(',').append(t.srcGapMid()).append(',')
        .append(t.pipelineLoss()).append(',').append((long) t.usageSumDaily()).append(',')
        .append((long) t.usageSumTruth()).append(',').append(t.maxTenantMinuteError()).append(',')
        .append(String.format("%.1f", t.maxTenantSumErrorPct()));
    return b.toString();
  }
}
