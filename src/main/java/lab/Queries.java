package lab;

public final class Queries {

  private Queries() {
  }

  public static String usage(String scenario) {
    return "sum by (namespace,pod,unit) (lab_resource_usage{scenario=\"" + scenario + "\"})";
  }

  public static String usageSingle(String scenario) {
    return "sum by (namespace,pod,unit) (lab_resource_usage{scenario=\"" + scenario
        + "\",instance=\"exporter-a\"})";
  }

  public static String samplesPerUnit(String scenario) {
    return "count by (namespace,pod,unit) (lab_resource_usage{scenario=\"" + scenario + "\"})";
  }

  public static String running(String scenario) {
    return "sum by (namespace,pod) (lab_workload_running{scenario=\"" + scenario + "\"})";
  }
}
