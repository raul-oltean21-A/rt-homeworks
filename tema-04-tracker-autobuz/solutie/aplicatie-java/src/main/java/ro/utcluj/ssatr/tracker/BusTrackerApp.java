package ro.utcluj.ssatr.tracker;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.rabbitmq.client.Channel;
import com.rabbitmq.client.Connection;
import com.rabbitmq.client.ConnectionFactory;
import org.eclipse.paho.client.mqttv3.MqttClient;
import org.eclipse.paho.client.mqttv3.MqttConnectOptions;
import org.eclipse.paho.client.mqttv3.MqttMessage;
import org.eclipse.paho.client.mqttv3.persist.MemoryPersistence;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Scanner;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

public class BusTrackerApp {

    public record LineInfo(int routeId, String line, String name, String type) {}
    public record StopInfo(int id, String name, String directionHeadsign, double lat, double lon) {}
    public record VehiclePos(
            long id, String label, int routeId, String line, String headsign,
            double lat, double lon, double speed, int ageSec, String timestamp
    ) {}

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final HttpClient HTTP = HttpClient.newHttpClient();
    private static final Map<Long, VehiclePos> LATEST_BY_VEHICLE = new ConcurrentHashMap<>();

    public static void main(String[] args) throws Exception {
        if (TrackerConfig.CTP_API_KEY.isBlank()) {
            System.err.println("Lipseste CTP_API_KEY din variabilele de mediu!");
            return;
        }

        List<LineInfo> lines = fetchLines();
        System.out.println("Linii disponibile: " + lines.size());
        for (int i = 0; i < Math.min(lines.size(), 25); i++) {
            LineInfo l = lines.get(i);
            System.out.printf("  [%d] route_id=%d | linia=%s (%s) - %s%n",
                    i, l.routeId(), l.line(), l.type(), l.name());
        }

        Scanner scanner = new Scanner(System.in);
        System.out.print("Introdu route_id dorit: ");
        int chosenRouteId = Integer.parseInt(scanner.nextLine().trim());

        List<StopInfo> stops = fetchStops(chosenRouteId);
        if (stops.isEmpty()) {
            System.out.println("Nu s-au gasit statii pentru route_id=" + chosenRouteId);
            return;
        }
        System.out.println("Statii gasite:");
        for (int i = 0; i < stops.size(); i++) {
            StopInfo s = stops.get(i);
            System.out.printf("  %d) [%s] %s (%.6f, %.6f)%n",
                    i, s.directionHeadsign(), s.name(), s.lat(), s.lon());
        }
        System.out.print("Alege indexul statiei: ");
        StopInfo targetStop = stops.get(Integer.parseInt(scanner.nextLine().trim()));

        MqttClient mqttClient = startMqttClient();
        startRabbitConsumer(chosenRouteId, targetStop, mqttClient);

        System.out.println("Ruleaza (RabbitMQ + MQTT activ)... apasa Enter pentru a inchide.");
        scanner.nextLine();

        if (mqttClient.isConnected()) {
            mqttClient.disconnect();
        }
        mqttClient.close();
    }

    private static MqttClient startMqttClient() throws Exception {
        String clientId = "java-bus-tracker-" + UUID.randomUUID().toString().substring(0, 8);
        MqttClient client = new MqttClient(TrackerConfig.MQTT_BROKER, clientId, new MemoryPersistence());

        MqttConnectOptions opts = new MqttConnectOptions();
        opts.setAutomaticReconnect(true);
        opts.setCleanSession(true);
        client.connect(opts);

        client.subscribe(TrackerConfig.MQTT_TOPIC_BOARDED, (topic, msg) -> {
            String payload = new String(msg.getPayload(), StandardCharsets.UTF_8);
            System.out.printf("%n>>> CONFIRMARE URCARE PE MQTT [%s]:%n%s%n", topic, payload);
        });

        System.out.println("Conectat la MQTT: " + TrackerConfig.MQTT_BROKER +
                " | status=" + TrackerConfig.MQTT_TOPIC_STATUS +
                " | boarded=" + TrackerConfig.MQTT_TOPIC_BOARDED);
        return client;
    }

    private static List<LineInfo> fetchLines() throws Exception {
        HttpRequest req = HttpRequest.newBuilder(URI.create(TrackerConfig.LINES_URL))
                .header("X-API-Key", TrackerConfig.CTP_API_KEY)
                .GET()
                .build();
        HttpResponse<String> resp = HTTP.send(req, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        if (resp.statusCode() != 200) {
            throw new RuntimeException("Eroare /api/lines: " + resp.statusCode() + " -> " + resp.body());
        }
        JsonNode root = MAPPER.readTree(resp.body());
        List<LineInfo> result = new ArrayList<>();
        for (JsonNode node : root.path("lines")) {
            result.add(new LineInfo(
                    node.path("route_id").asInt(-1),
                    node.path("line").asText("?"),
                    node.path("name").asText(""),
                    node.path("type").asText("")
            ));
        }
        return result;
    }

    private static List<StopInfo> fetchStops(int routeId) throws Exception {
        HttpRequest req = HttpRequest.newBuilder(URI.create(TrackerConfig.LINE_DETAIL_URL + routeId))
                .header("X-API-Key", TrackerConfig.CTP_API_KEY)
                .GET()
                .build();
        HttpResponse<String> resp = HTTP.send(req, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        if (resp.statusCode() != 200) {
            throw new RuntimeException("Eroare /api/line: " + resp.statusCode() + " -> " + resp.body());
        }
        JsonNode root = MAPPER.readTree(resp.body());
        List<StopInfo> result = new ArrayList<>();
        for (JsonNode dir : root.path("directions")) {
            String headsign = dir.path("headsign").asText("");
            for (JsonNode st : dir.path("stops")) {
                if (st.hasNonNull("lat") && st.hasNonNull("lon")) {
                    result.add(new StopInfo(
                            st.path("id").asInt(-1),
                            st.path("name").asText("Statie"),
                            headsign,
                            st.path("lat").asDouble(),
                            st.path("lon").asDouble()
                    ));
                }
            }
        }
        return result;
    }

    private static void startRabbitConsumer(int targetRouteId, StopInfo targetStop, MqttClient mqttClient) throws Exception {
        ConnectionFactory factory = new ConnectionFactory();
        factory.setHost(TrackerConfig.RABBIT_HOST);
        factory.setPort(TrackerConfig.RABBIT_PORT);
        factory.setUsername(TrackerConfig.RABBIT_USER);
        factory.setPassword(TrackerConfig.RABBIT_PASS);

        Connection connection = factory.newConnection();
        Channel channel = connection.createChannel();

        channel.exchangeDeclare(TrackerConfig.RABBIT_EXCHANGE, "fanout");
        String ownQueue = channel.queueDeclare().getQueue();
        channel.queueBind(ownQueue, TrackerConfig.RABBIT_EXCHANGE, "");

        channel.basicConsume(ownQueue, true, (consumerTag, delivery) -> {
            String json = new String(delivery.getBody(), StandardCharsets.UTF_8);
            try {
                JsonNode n = MAPPER.readTree(json);
                if (!n.hasNonNull("id") || !n.hasNonNull("route_id")
                        || !n.hasNonNull("lat") || !n.hasNonNull("lon")) {
                    return;
                }
                int routeId = n.path("route_id").asInt(-1);
                if (routeId != targetRouteId) {
                    return;
                }
                int ageSec = n.path("age").asInt(0);
                if (ageSec > 90) {
                    return;
                }

                VehiclePos pos = new VehiclePos(
                        n.path("id").asLong(),
                        n.path("label").asText(""),
                        routeId,
                        n.path("line").asText("?"),
                        n.path("headsign").asText(""),
                        n.path("lat").asDouble(),
                        n.path("lon").asDouble(),
                        n.path("speed").asDouble(0.0),
                        ageSec,
                        n.path("timestamp").asText("")
                );
                LATEST_BY_VEHICLE.put(pos.id(), pos);

                VehiclePos closest = null;
                double minDist = Double.MAX_VALUE;
                for (VehiclePos v : LATEST_BY_VEHICLE.values()) {
                    double d = distanceMeters(v.lat(), v.lon(), targetStop.lat(), targetStop.lon());
                    if (d < minDist) {
                        minDist = d;
                        closest = v;
                    }
                }

                if (closest != null) {
                    String status = classifyStatus(minDist, closest.speed());
                    System.out.printf("[Cel mai apropiat: #%d / %s] dist=%.0f m | viteza=%.1f km/h | stare=%s | statia=%s%n",
                            closest.id(), closest.label(), minDist, closest.speed(), status, targetStop.name());

                    publishStatusMqtt(mqttClient, targetRouteId, targetStop, closest, minDist, status);
                }
            } catch (Exception ex) {
                System.err.println("Eroare procesare: " + ex.getMessage());
            }
        }, consumerTag -> {});
    }

    private static void publishStatusMqtt(
            MqttClient mqttClient,
            int routeId,
            StopInfo stop,
            VehiclePos closest,
            double distMeters,
            String status
    ) {
        if (!mqttClient.isConnected()) {
            return;
        }
        try {
            ObjectNode payload = MAPPER.createObjectNode();
            payload.put("summary", String.format("Linia %s spre %s | %.0f m (%.0f km/h) | %s",
                    closest.line(), stop.name(), distMeters, closest.speed(), status));
            payload.put("route_id", routeId);
            payload.put("line", closest.line());
            payload.put("stop_name", stop.name());
            payload.put("vehicle_id", closest.id());
            payload.put("vehicle_label", closest.label());
            payload.put("distance_m", Math.round(distMeters));
            payload.put("speed_kmh", closest.speed());
            payload.put("status", status);

            String jsonOut = MAPPER.writerWithDefaultPrettyPrinter().writeValueAsString(payload);
            MqttMessage msg = new MqttMessage(jsonOut.getBytes(StandardCharsets.UTF_8));
            msg.setQos(1);
            mqttClient.publish(TrackerConfig.MQTT_TOPIC_STATUS, msg);
        } catch (Exception e) {
            System.err.println("Eroare publicare MQTT: " + e.getMessage());
        }
    }

    public static double distanceMeters(double lat1, double lon1, double lat2, double lon2) {
        final double R = 6371000.0;
        double dLat = Math.toRadians(lat2 - lat1);
        double dLon = Math.toRadians(lon2 - lon1);
        double a = Math.sin(dLat / 2) * Math.sin(dLat / 2)
                + Math.cos(Math.toRadians(lat1)) * Math.cos(Math.toRadians(lat2))
                * Math.sin(dLon / 2) * Math.sin(dLon / 2);
        return 2 * R * Math.atan2(Math.sqrt(a), Math.sqrt(1 - a));
    }

    public static String classifyStatus(double distMeters, double speedKmh) {
        if (distMeters <= 100) {
            return "AT_STOP";
        } else if (distMeters <= 500) {
            return "NEAR_STOP";
        } else if (distMeters <= 1000) {
            return "ON_THE_WAY";
        } else {
            return "FAR";
        }
    }
}