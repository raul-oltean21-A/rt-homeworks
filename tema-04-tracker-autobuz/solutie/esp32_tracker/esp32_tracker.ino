#include <Arduino.h>
#include <WiFi.h>
#include <PubSubClient.h>
#include "config.h"

// ESP32-S3 Super Mini: LED pe GPIO 48, buton BOOT pe GPIO 0
static const int LED_PIN = 48;
static const int TRACKER_BOOT_PIN = 0;

// Broker MQTT al cursului
static const char* MQTT_HOST = "control.aut.utcluj.ro";
static const int   MQTT_PORT = 11188;

static String topicStatus;
static String topicBoarded;

enum BusState {
  STATE_NONE = 0,
  STATE_FAR,
  STATE_ON_THE_WAY,
  STATE_NEAR_STOP,
  STATE_AT_STOP,
  STATE_BOARDED_ACK
};

static volatile BusState currentBusState = STATE_NONE;
static volatile unsigned long boardedAckUntilMs = 0;

// Coada FreeRTOS pentru evenimentele venite din ISR-ul butonului BOOT
static QueueHandle_t bootEventQueue = nullptr;

// Debounce in ISR (250 ms)
static volatile unsigned long lastBootIrqMs = 0;
static const unsigned long DEBOUNCE_MS = 250;

static WiFiClient wifiClient;
static PubSubClient mqttClient(wifiClient);

void IRAM_ATTR onBootButtonIrq() {
  unsigned long now = millis();
  if (now - lastBootIrqMs >= DEBOUNCE_MS) {
    lastBootIrqMs = now;
    uint8_t ev = 1;
    BaseType_t xHigherPriorityTaskWoken = pdFALSE;
    if (bootEventQueue != nullptr) {
      xQueueSendFromISR(bootEventQueue, &ev, &xHigherPriorityTaskWoken);
      if (xHigherPriorityTaskWoken == pdTRUE) {
        portYIELD_FROM_ISR();
      }
    }
  }
}

static void parseStatusPayload(const char* payload) {
  String s(payload);
  if (s.indexOf("\"AT_STOP\"") >= 0) {
    currentBusState = STATE_AT_STOP;
    Serial.println("Stare LED -> STATE_AT_STOP (continuu)");
  } else if (s.indexOf("\"NEAR_STOP\"") >= 0) {
    currentBusState = STATE_NEAR_STOP;
    Serial.println("Stare LED -> STATE_NEAR_STOP");
  } else if (s.indexOf("\"ON_THE_WAY\"") >= 0) {
    currentBusState = STATE_ON_THE_WAY;
    Serial.println("Stare LED -> STATE_ON_THE_WAY");
  } else if (s.indexOf("\"FAR\"") >= 0) {
    currentBusState = STATE_FAR;
    Serial.println("Stare LED -> STATE_FAR");
  }
}

static void mqttCallback(char* topic, byte* payload, unsigned int length) {
  char buf[512];
  unsigned int n = (length < sizeof(buf) - 1) ? length : (sizeof(buf) - 1);
  memcpy(buf, payload, n);
  buf[n] = '\0';

  Serial.printf("MQTT [%s]:\n%s\n", topic, buf);
  if (String(topic) == topicStatus) {
    parseStatusPayload(buf);
  }
}

static void ensureWiFi() {
  if (WiFi.status() == WL_CONNECTED) return;
  WiFi.mode(WIFI_STA);
  WiFi.begin(WIFI_SSID, WIFI_PASSWORD);
  Serial.print("Conectare Wi-Fi");
  while (WiFi.status() != WL_CONNECTED) {
    delay(400);
    Serial.print(".");
  }
  Serial.printf("\nWi-Fi conectat! IP: %s\n", WiFi.localIP().toString().c_str());
}

static void ensureMqtt() {
  if (mqttClient.connected()) return;
  String clientId = String("esp32s3-supermini-") + STUDENT_ID + "-" + String((uint32_t)esp_random(), HEX);
  while (!mqttClient.connected()) {
    Serial.print("Conectare MQTT...");
    if (mqttClient.connect(clientId.c_str())) {
      Serial.println("OK");
      mqttClient.subscribe(topicStatus.c_str());
      Serial.printf("Abonat la: %s\n", topicStatus.c_str());
    } else {
      Serial.printf("esuat (rc=%d), reincerc...\n", mqttClient.state());
      vTaskDelay(pdMS_TO_TICKS(1500));
    }
  }
}

// Task 1: Gestioneaza Wi-Fi/MQTT, primeste starea si publica confirmarea urcarii la apasarea BOOT
void TaskNetMqtt(void* pvParameters) {
  (void)pvParameters;
  uint8_t ev = 0;

  for (;;) {
    ensureWiFi();
    ensureMqtt();
    mqttClient.loop();

    while (xQueueReceive(bootEventQueue, &ev, 0) == pdTRUE) {
      Serial.println("Buton BOOT apasat -> trimit confirmare urcare pe MQTT!");
      currentBusState = STATE_BOARDED_ACK;
      boardedAckUntilMs = millis() + 3000;

      String msg = String("{\n") +
                   "  \"summary\": \"Pasagerul " + STUDENT_ID + " a urcat in autobuz\",\n" +
                   "  \"student\": \"" + STUDENT_ID + "\",\n" +
                   "  \"event\": \"BOARDED\",\n" +
                   "  \"ts_ms\": " + String(millis()) + "\n" +
                   "}";
      mqttClient.publish(topicBoarded.c_str(), msg.c_str(), true);
    }

    vTaskDelay(pdMS_TO_TICKS(50));
  }
}

// Task 2: Semnalizare vizuala periodica pe LED (GPIO 48) folosind vTaskDelayUntil
void TaskLedIndicator(void* pvParameters) {
  (void)pvParameters;
  const TickType_t xPeriod = pdMS_TO_TICKS(50);
  TickType_t xLastWakeTime = xTaskGetTickCount();
  bool ledOn = false;
  unsigned int tickCounter = 0;

  for (;;) {
    vTaskDelayUntil(&xLastWakeTime, xPeriod);
    tickCounter++;

    BusState st = currentBusState;
    if (st == STATE_BOARDED_ACK && millis() > boardedAckUntilMs) {
      st = STATE_NONE;
      currentBusState = STATE_NONE;
    }

    switch (st) {
      case STATE_BOARDED_ACK:
        // Clipire foarte rapida (la fiecare 100 ms) pentru confirmare urcare
        if ((tickCounter % 2) == 0) ledOn = !ledOn;
        break;
      case STATE_AT_STOP:
        // <= 100 m: aprins continuu
        ledOn = true;
        break;
      case STATE_NEAR_STOP:
        // 100 m - 500 m: palpaie des (la fiecare 150 ms -> 3 tick-uri de 50 ms)
        if ((tickCounter % 3) == 0) ledOn = !ledOn;
        break;
      case STATE_ON_THE_WAY:
        // 500 m - 1000 m: palpaie moderat (la fiecare 500 ms -> 10 tick-uri de 50 ms)
        if ((tickCounter % 10) == 0) ledOn = !ledOn;
        break;
      case STATE_FAR:
      case STATE_NONE:
      default:
        // > 1000 m sau initial: palpaie rar (la fiecare 1200 ms -> 24 tick-uri de 50 ms)
        if ((tickCounter % 24) == 0) ledOn = !ledOn;
        break;
    }

    digitalWrite(LED_PIN, ledOn ? HIGH : LOW);
  }
}

void setup() {
  Serial.begin(115200);
  delay(300);

  pinMode(LED_PIN, OUTPUT);
  digitalWrite(LED_PIN, LOW);

  pinMode(TRACKER_BOOT_PIN, INPUT_PULLUP);

  topicStatus  = String("ssatr/") + STUDENT_ID + "/bus/status";
  topicBoarded = String("ssatr/") + STUDENT_ID + "/bus/boarded";

  bootEventQueue = xQueueCreate(8, sizeof(uint8_t));

  mqttClient.setServer(MQTT_HOST, MQTT_PORT);
  mqttClient.setCallback(mqttCallback);
  mqttClient.setBufferSize(1024);
  
  attachInterrupt(digitalPinToInterrupt(TRACKER_BOOT_PIN), onBootButtonIrq, FALLING);

  xTaskCreate(TaskNetMqtt, "TaskNetMqtt", 6144, nullptr, 2, nullptr);
  xTaskCreate(TaskLedIndicator, "TaskLedIndicator", 3072, nullptr, 1, nullptr);
}

void loop() {
  vTaskDelay(pdMS_TO_TICKS(1000));
}