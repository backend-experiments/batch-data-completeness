package lab;

import java.util.ArrayList;
import java.util.List;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionTemplate;

@Component
public class CollectJob {

  static final long SAFETY = 120;
  static final long LOWER_BOUND = 3 * 86400L;

  record Row(String namespace, String pod, String unit, long t, double v) {
  }

  private final Prom prom;
  private final JdbcTemplate jdbc;
  private final TransactionTemplate tx;

  public CollectJob(Prom prom, JdbcTemplate jdbc, TransactionTemplate tx) {
    this.prom = prom;
    this.jdbc = jdbc;
    this.tx = tx;
  }

  long resumePoint(long now) {
    Long collectedEnd = jdbc.query("select collected_end from collect_status where name='usage'",
        rs -> rs.next() ? rs.getLong(1) : null);
    return Math.max(collectedEnd == null ? -1 : collectedEnd, now - LOWER_BOUND);
  }

  public int run(String scenario, long now) {
    long start = resumePoint(now);
    long end = (now - SAFETY) / 60 * 60;
    List<Row> rows = end >= start ? fetch(scenario, start, end) : List.of();
    save(rows, start, end);
    jdbc.update("insert into collect_status(name,collected_end) values ('usage',?) "
        + "on duplicate key update collected_end=greatest(collected_end, values(collected_end))", Math.max(end, start));
    return rows.size();
  }

  private List<Row> fetch(String scenario, long start, long end) {
    List<Row> rows = new ArrayList<>();
    for (Prom.Series s : prom.range(Queries.usage(scenario), start, end)) {
      for (Prom.Point p : s.points()) {
        rows.add(new Row(s.labels().get("namespace"), s.labels().get("pod"), s.labels().get("unit"), p.t(), p.v()));
      }
    }
    return rows;
  }

  private void save(List<Row> rows, long start, long end) {
    tx.executeWithoutResult(st -> {
      jdbc.update("delete from raw_usage where sampled_at between ? and ?", start, end);
      jdbc.batchUpdate("insert into raw_usage(namespace,pod,unit_id,sampled_at,amount) values (?,?,?,?,?)",
          rows, 1000, (ps, r) -> {
            ps.setString(1, r.namespace());
            ps.setString(2, r.pod());
            ps.setString(3, r.unit());
            ps.setLong(4, r.t());
            ps.setDouble(5, r.v());
          });
    });
  }
}
