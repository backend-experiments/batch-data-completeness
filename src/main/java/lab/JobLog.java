package lab;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

@Component
public class JobLog {

  private final JdbcTemplate jdbc;

  public JobLog(JdbcTemplate jdbc) {
    this.jdbc = jdbc;
  }

  public void record(String job, long at, String status, String note) {
    jdbc.update("insert into job_run(job, at, status, note) values (?,?,?,?)", job, at, status, note);
  }
}
