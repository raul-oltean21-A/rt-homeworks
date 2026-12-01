# Tema 04 – Tracker personal de autobuz (ESP32-S3 Super Mini + Java + RabbitMQ + MQTT)

Sistem distribuit pentru urmărirea în timp real a autobuzelor CTP Cluj și semnalizarea proximității pe o placă **ESP32-S3 Super Mini**, folosind **Java 17**, **RabbitMQ** și **MQTT**.

## 1. Arhitectura sistemului

```mermaid
flowchart LR
    CTP["CTP Cluj live"] -->|"exchange cluj.vehicles"| RMQ[("RabbitMQ<br/>control.aut.utcluj.ro:11156")]
    CTP -->|"API REST: linii, stații"| JAVA["BusTrackerApp"]
    RMQ -->|"poziții vehicule"| JAVA
    JAVA <-->|"MQTT status / boarded"| MQTT(("Broker MQTT<br/>control.aut.utcluj.ro:11188"))
    MQTT <-->|"MQTT status / boarded"| ESP["ESP32-S3 Super Mini"]
```
CTP Cluj live & RabbitMQ : furnizează liniile și stațiile prin API-ul REST și difuzează pozițiile live ale vehiculelor prin exchange-ul fanout cluj.vehicles.

Aplicația Java BusTrackerApp: permite alegerea rutei și a stației, leagă o coadă temporară proprie la exchange-ul cluj.vehicle
s, calculează distanța prin formula Haversine, citește viteza  din mesajul primit, încadrează starea și publică statusul pe MQTT (ssatr/oltean-raul/bus/status), 
ascultând totodată confirmările de urcare (ssatr/oltean-raul/bus/boarded).

Broker MQTT: intermediază mesajele JSON între aplicația Java și placa ESP32-S3 Super Mini.

ESP32-S3 Super Mini: primește stările pe MQTT, pilotează LED-ul de pe GPIO 48 și trimite confirmarea urcării la apăsarea butonului BOOT (GPIO 0).

## 2. Stări, praguri de distanță și comportamentul LED-ului

| Stare (`status`) | Prag distanță | Semnalizare LED (`GPIO 48`) | Semnificație |
| :--- | :--- | :--- | :--- |
| `FAR` | `> 1000 m` | Pâlpâire rară (~1,2 s) | Autobuzul este departe de stație |
| `ON_THE_WAY` | `500 m < dist <= 1000 m` | Pâlpâire moderată (~500 ms) | Autobuzul este pe drum spre stație |
| `NEAR_STOP` | `100 m < dist <= 500 m` | Pâlpâire des (~150 ms) | Autobuzul este aproape de stație |
| `AT_STOP` | `<= 100 m` | Aprins continuu | Autobuzul este la cel mult 100 m de stație |
| `BOARDED` *(eveniment)* | La apăsarea `BOOT` | Clipire rapidă (~100 ms, timp de 3 s) | Confirmarea urcării pasagerului |


## 3. Mesaje MQTT 

Stare autobuz (ssatr/oltean-raul/bus/status)

{
"summary" : "Linia 24B spre Victoria | 17 m (0 km/h) | AT_STOP",
"route_id" : 13,
"line" : "24B",
"stop_name" : "Victoria",
"vehicle_id" : 680,
"vehicle_label" : "279",
"distance_m" : 17,
"speed_kmh" : 0.0,
"status" : "AT_STOP"
}

Confirmare urcare (ssatr/oltean-raul/bus/boarded)

{
"summary": "Pasagerul oltean-raul a urcat in autobuz",
"student": "oltean-raul",
"event": "BOARDED",
"ts_ms": 123456
}

## 4. Firmware FreeRTOS pe ESP32-S3 Super Mini

Butonul BOOT pe GPIO 0  este legat la o rutină de întrerupere numită onBootButtonIrq, marcată cu IRAM_ATTR ca să stea în memoria rapidă și să 
reacționeze pe frontul descrescător al semnalului, adică exact în clipa în care apeși butonul. În interior se aplică un debounce de 250 de milisecunde, 
care ignoră vibrațiile mecanice scurte ale contactului ca să nu trimită din greșeală mai multe confirmări pentru o singură apăsare. 
Apoi, evenimentul este pus în coada bootEventQueue prin xQueueSendFromISR, ceea ce este sigur în context de întrerupere și lasă partea de rețea să proceseze 
trimiterea mesajului în liniște.

Task-ul TaskNetMqtt, care are prioritate mai mare, se ocupă de rețea. El verifică în buclă conexiunea Wi-Fi și pe cea la brokerul MQTT, mărește buffer-ul de recepție la 1024
de octeți ca să încapă integral mesajele JSON formatate fără să fie tăiate, citește stările primite de la aplicația Java și trimite confirmarea BOARDED imediat ce scoate un
eveniment din coada butonului.

Task-ul TaskLedIndicator, cu prioritate mai mică și o perioadă fixă de 50 de milisecunde controlată prin vTaskDelayUntil, se ocupă exclusiv de semnalizarea vizuală pe LED-ul 
de pe GPIO 48. Folosirea vTaskDelayUntil păstrează ritmul constant în timp, fără să se adune întârzieri din execuția instrucțiunilor, iar LED-ul trece pe clipire rapidă timp 
de 3 secunde după ce ai apăsat butonul BOOT, după care revine la ritmul corespunzător distanței autobuzului.

## 5. Rularea Aplicatiei
 
Pentru protectia datelor s-au configurat in interfata Java Environment variables pentru CTP_API_KEY, RABBIT_USER si RABBIT_PASS.