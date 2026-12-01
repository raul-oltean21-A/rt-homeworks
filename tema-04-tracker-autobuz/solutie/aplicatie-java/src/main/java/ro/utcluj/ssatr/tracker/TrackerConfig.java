package ro.utcluj.ssatr.tracker;

public final class TrackerConfig {
    public static final String STUDENT_ID =
            System.getenv().getOrDefault("STUDENT_ID", "oltean-raul");

    public static final String LINES_URL =
            "https://control.aut.utcluj.ro/publictransport/api/lines";
    public static final String LINE_DETAIL_URL =
            "https://control.aut.utcluj.ro/publictransport/api/line?route_id=";
    public static final String CTP_API_KEY =
            System.getenv().getOrDefault("CTP_API_KEY", "");

    public static final String RABBIT_HOST = "control.aut.utcluj.ro";
    public static final int RABBIT_PORT = 11156;
    public static final String RABBIT_EXCHANGE = "cluj.vehicles";
    public static final String RABBIT_USER =
            System.getenv().getOrDefault("RABBIT_USER", "");
    public static final String RABBIT_PASS =
            System.getenv().getOrDefault("RABBIT_PASS", "");

    public static final String MQTT_BROKER =
            System.getenv().getOrDefault("MQTT_BROKER", "tcp://control.aut.utcluj.ro:11188");
    public static final String MQTT_TOPIC_STATUS =
            "ssatr/" + STUDENT_ID + "/bus/status";
    public static final String MQTT_TOPIC_BOARDED =
            "ssatr/" + STUDENT_ID + "/bus/boarded";

    private TrackerConfig() {
    }
}