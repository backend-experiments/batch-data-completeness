package lab;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionTemplate;

@Component
public class IntervalJob {

  static final long SAFETY = 120;
  static final long INTERVAL = 3600;

  private final JdbcTemplate jdbc;
  private final TransactionTemplate tx;
  private final boolean boundedByCollect;

  public IntervalJob(JdbcTemplate jdbc, TransactionTemplate tx,
      @Value("${lab.interval-bounded-by-collect:false}") boolean boundedByCollect) {
    this.jdbc = jdbc;
    this.tx = tx;
    this.boundedByCollect = boundedByCollect;
  }

  public long lastEnd() {
    return jdbc.queryForObject("select last_end from interval_status where name='usage'", Long.class);
  }

  public int run(long now) {
    long from = lastEnd();
    long to = Math.min(floorInterval(now - SAFETY), collectLimit(from));
    if (to <= from) {
      return 0;
    }
    Integer written = tx.execute(st -> {
      jdbc.update("delete from usage_interval where interval_start >= ? and interval_start < ?", from, to);
      int w = jdbc.update("insert into usage_interval(pod, interval_start, sample_count, usage_sum) "
          + "select pod, floor(sampled_at / 3600) * 3600, count(*), sum(amount) from raw_usage "
          + "where sampled_at >= ? and sampled_at < ? group by pod, floor(sampled_at / 3600) * 3600", from, to);
      // why: 표본이 없어도 끝까지 전진한다 (docs/method.md 「설정값」)
      jdbc.update("update interval_status set last_end = ? where name='usage'", to);
      return w;
    });
    return written == null ? 0 : written;
  }

  private long collectLimit(long from) {
    if (!boundedByCollect) {
      return Long.MAX_VALUE;
    }
    Long collectedEnd = jdbc.query("select collected_end from collect_status where name='usage'",
        rs -> rs.next() ? rs.getLong(1) : null);
    return collectedEnd == null ? from : floorInterval(collectedEnd + 60);
  }

  private static long floorInterval(long t) {
    return t / INTERVAL * INTERVAL;
  }
}
