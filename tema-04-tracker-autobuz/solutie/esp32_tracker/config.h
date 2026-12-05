// Setările tracker-ului și numele topic-urilor MQTT.
//
// Brokerul este partajat de toți studenții; STUDENT trebuie să fie identic cu
// Config.STUDENT din aplicația Java.

#pragma once

#include <Arduino.h>

// Rețeaua Wi-Fi (doar 2.4 GHz). "iot-demo" este rețeaua din laborator; acasă
// puneți aici rețeaua voastră, dar NU urcați parola ei pe GitHub.
const char* const WIFI_SSID = "iPhone (4)";
const char* const WIFI_PASSWORD = "12345678";

const char* const BROKER_URI = "mqtt://control.aut.utcluj.ro:11188";

// serverul de la care placa ia ora exactă (SNTP), pentru timestamp-uri
const char* const NTP_SERVER = "pool.ntp.org";

const char* const STUDENT = "constantin-alexandru";

// "esp32-" + ultimele 6 cifre hexa ale adresei MAC (citit în connection.cpp)
extern const char* const DEVICE_ID;

// Pinii plăcii ESP32-C3 Super Mini
const int BUTTON_PIN = 9;  // butonul BOOT: LOW cât timp este apăsat (INPUT_PULLUP)
const int LED_PIN = 8;     // LED-ul albastru de pe placă: aprins pe LOW

// ---- perioadele taskurilor periodice
const uint32_t LED_PERIOD_MS = 50;      // led_task: un pas din tiparul LED-ului
const uint32_t LOGIC_PERIOD_MS = 1000;  // logic_task: numărătoarea inversă și starea LED-ului
const uint32_t STATUS_EVERY = 10;       // logic_task publică "status" la fiecare al 10-lea job (10 s)

// ---- butonul
const uint32_t DEBOUNCE_MS = 50;           // apăsările mai scurte sunt contacte imperfecte (bounce)
const uint32_t LONG_PRESS_MS = 1500;       // de la această durată, apăsarea este „lungă” (renunț)
const uint32_t MIN_INTERARRIVAL_MS = 1000; // între două acțiuni ale butonului (task sporadic)

// ---- semnificația LED-ului (vezi README.md)
const uint32_t APP_TIMEOUT_MS = 60000;  // fără BUS/NOBUS de la aplicație atâta timp: date expirate
const uint32_t BOARDED_ACK_MS = 3000;   // cât confirmă LED-ul urcarea, apoi IDLE
const int32_t ARRIVING_ETA_S = 60;      // autobuzul e în stație sau ajunge în cel mult 1 min
const uint32_t ARRIVING_DIST_M = 150;   // ... sau e la cel mult 150 m de stație
const int32_t LEAVE_SLACK_S = 120;      // rezervă (ETA - drumul pe jos) sub 2 min: pleacă acum
const int32_t READY_SLACK_S = 300;      // rezervă sub 5 min: pregătește-te

// Scrie în buf topic-ul "ssatr/<STUDENT>/devices/<DEVICE_ID>/<kind>". kind este:
//   "commands"  de la aplicație: TRACK / BUS / NOBUS / STOP
//   "status"    starea plăcii, periodic: "deviceId;timestamp;mod;led;eta;statii"
//   "events"    butonul: "deviceId;timestamp;BOARDED;eticheta" sau "deviceId;timestamp;CANCEL"
inline void make_topic(char* buf, size_t size, const char* kind) {
    snprintf(buf, size, "ssatr/%s/devices/%s/%s", STUDENT, DEVICE_ID, kind);
}
