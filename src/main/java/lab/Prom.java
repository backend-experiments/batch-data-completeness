package lab;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;

import tools.jackson.databind.JsonNode;

@Component
public class Prom {

  public record Point(long t, double v) {
  }

  public record Series(Map<String, String> labels, List<Point> points) {
  }

  private final RestClient http;

  public Prom(@Value("${lab.prometheus-url}") String url) {
    this.http = RestClient.builder().baseUrl(url).build();
  }

  public List<Series> range(String promql, long start, long end) {
    JsonNode body = http.get()
        .uri(b -> b.path("/api/v1/query_range")
            .queryParam("query", "{q}").queryParam("start", start).queryParam("end", end)
            .queryParam("step", "60s").build(promql))
        .retrieve().body(JsonNode.class);
    if (body == null || !"success".equals(body.path("status").asString())) {
      throw new IllegalStateException("prometheus error: " + body);
    }
    List<Series> out = new ArrayList<>();
    for (JsonNode r : body.path("data").path("result")) {
      Map<String, String> labels = new HashMap<>();
      r.path("metric").properties().forEach(e -> labels.put(e.getKey(), e.getValue().asString()));
      List<Point> pts = new ArrayList<>();
      for (JsonNode p : r.path("values")) {
        pts.add(new Point(p.get(0).asLong(), Double.parseDouble(p.get(1).asString())));
      }
      out.add(new Series(labels, pts));
    }
    return out;
  }
}
