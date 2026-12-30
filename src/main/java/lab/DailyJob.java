package lab;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionTemplate;

@Component
public class DailyJob {

  private final JdbcTemplate jdbc;
  private final TransactionTemplate tx;

  public DailyJob(JdbcTemplate jdbc, TransactionTemplate tx) {
    this.jdbc = jdbc;
    this.tx = tx;
  }

  public int run(long day) {
    Integer written = tx.execute(st -> {
      jdbc.update("delete from usage_daily where day = ?", day);
      return jdbc.update("insert into usage_daily(pod, day, sample_count, usage_sum) "
          + "select pod, ?, sum(sample_count), sum(usage_sum) from usage_interval "
          + "where interval_start >= ? and interval_start < ? group by pod", day, day, day + 86400);
    });
    return written == null ? 0 : written;
  }
}
