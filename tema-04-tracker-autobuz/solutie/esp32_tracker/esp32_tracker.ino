// Tracker personal de autobuz pe ESP32-C3 Super Mini.
//
// Aplicația Java urmărește linia aleasă și trimite plăcii, la 10 s, cât mai are
// autobuzul până în stație (BUS). Placa face numărătoarea inversă între mesaje,
// decide ce arată LED-ul (după cât timp mai are utilizatorul până trebuie să plece)
// și transmite confirmarea din butonul BOOT.
//
//   command_received --(g_command_queue)--> command_task (aperiodic, prio 3) --+
//                                                                              v
//   ISR buton BOOT ---(g_button_queue)----> button_task  (sporadic, prio 4) -> [ g_state ] <- mutex
//                                                |                             |
//                                                |              logic_task (T = 1 s, prio 5)
//                                                |                 |        |
//                                                |              g_led     status
//                                                v                 v        v
//                                    events --(g_outbox)--> publish_task (prio 2) --> MQTT
//                                                          led_task (T = 50 ms, prio 6) --> LED
//
// Placa: ESP32C3 Dev Module, USB CDC On Boot: Enabled. Serial Monitor: 115200 baud.

#include "config.h"
#include "connection.h"

// ---------------------------------------------------------------- tipuri

enum Mode { MODE_IDLE, MODE_TRACKING, MODE_BOARDED };
const char* const MODE_NAMES[] = {"IDLE", "TRACKING", "BOARDED"};

// Ce arată LED-ul (tabelul din README.md); numele apar în mesajul "status".
enum LedPattern { LED_OFF, LED_NO_INFO, LED_FAR, LED_READY, LED_LEAVE, LED_ARRIVING, LED_ACK };
const char* const LED_NAMES[] = {"OFF", "NO_INFO", "FAR", "READY", "LEAVE", "ARRIVING", "ACK"};

// Un tipar este un ciclu de len pași de LED_PERIOD_MS (50 ms); bitul i din bits
// spune dacă LED-ul e aprins la pasul i.
struct Pattern {
    uint8_t len;
    uint64_t bits;
};
const Pattern PATTERNS[] = {
    {1, 0x0},     // OFF       stins
    {40, 0x33},   // NO_INFO   două clipiri scurte la 2 s
    {60, 0x3},    // FAR       un puls de 100 ms la 3 s
    {20, 0x3FF},  // READY     1 Hz, jumătate aprins
    {4, 0x3},     // LEAVE     5 Hz
    {1, 0x1},     // ARRIVING  aprins continuu
    {20, 0x333},  // ACK       trei clipiri rapide pe secundă
};

// Starea urmăririi, partajată de taskuri, protejată de g_state_mutex.
struct TrackerState {
    Mode mode;
    char line[8];
    char stop[64];
    int32_t walk_s;      // cât face utilizatorul până la stație
    bool has_bus;        // ultimul mesaj de la aplicație a fost BUS (nu NOBUS)
    int32_t eta_s;       // ETA din ultimul BUS, la momentul bus_rx_ms
    uint32_t dist_m;
    int32_t stops;
    char label[12];      // numărul de parc al autobuzului
    uint32_t bus_rx_ms;  // millis() la primirea ultimului BUS
    uint32_t app_rx_ms;  // millis() la ultimul TRACK / BUS / NOBUS
    uint32_t boarded_ms; // millis() la confirmarea urcării
};

struct Command {
    char text[COMMAND_MAX_LEN];
    uint32_t rx_ms;  // momentul primirii (millis())
};

struct ButtonEdge {
    uint32_t t_ms;   // momentul întreruperii (millis())
    uint8_t level;   // LOW = apăsat, HIGH = eliberat
};

struct OutMsg {
    char kind[8];    // "status" sau "events"
    char text[120];
};

// ---------------------------------------------------------------- date partajate

static TrackerState g_state;
static SemaphoreHandle_t g_state_mutex;
static QueueHandle_t g_command_queue;
static QueueHandle_t g_button_queue;
static QueueHandle_t g_outbox;
// scris de logic_task (și de button_task, pentru reacție imediată), citit de led_task;
// un enum se scrie atomic, deci nu are nevoie de mutex
static volatile LedPattern g_led = LED_OFF;

static void lock(void) { xSemaphoreTake(g_state_mutex, portMAX_DELAY); }
static void unlock(void) { xSemaphoreGive(g_state_mutex); }

// Pune un mesaj în coada de publicare, fără să aștepte: taskurile periodice și
// cel sporadic nu se blochează niciodată în rețea.
static void post(const char* kind, const char* text) {
    OutMsg m;
    snprintf(m.kind, sizeof(m.kind), "%s", kind);
    snprintf(m.text, sizeof(m.text), "%s", text);
    if (xQueueSend(g_outbox, &m, 0) != pdTRUE) {
        Serial.printf("[publish] coada plină, mesaj pierdut: %s\n", text);
    }
}

// epoch_ms() al unui moment măsurat cu millis(), în trecutul apropiat
static long long epoch_at(uint32_t t_ms) { return (long long)(epoch_ms() - (int64_t)(millis() - t_ms)); }

static bool parse_long(const char* s, long* out) {
    if (s == NULL || *s == '\0') return false;
    char* end;
    *out = strtol(s, &end, 10);
    return *end == '\0';
}

// ---------------------------------------------------------------- publish_task

// Singurul care apelează mqtt_publish(): acesta se poate bloca secunde întregi cât
// clientul MQTT (re)conectează. Prioritate minimă, ca să nu întârzie pe nimeni.
static void publish_task(void* arg) {
    (void)arg;
    OutMsg m;
    for (;;) {
        xQueueReceive(g_outbox, &m, portMAX_DELAY);
        mqtt_publish(m.kind, m.text);
    }
}

// ---------------------------------------------------------------- led_task

// Periodic, T = 50 ms, prioritatea cea mai mare (perioada cea mai scurtă, Rate
// Monotonic): tiparul trebuie să fie regulat, indiferent ce fac celelalte taskuri.
static void led_task(void* arg) {
    (void)arg;
    LedPattern current = LED_OFF;
    uint8_t step = 0;
    TickType_t last = xTaskGetTickCount();
    for (;;) {
        LedPattern want = g_led;
        if (want != current) {  // tipar nou: începe cu începutul ciclului (aprins)
            current = want;
            step = 0;
        }
        const Pattern& p = PATTERNS[current];
        bool on = (p.bits >> step) & 1;
        digitalWrite(LED_PIN, on ? LOW : HIGH);  // aprins pe LOW
        step = (step + 1) % p.len;
        if (xTaskDelayUntil(&last, pdMS_TO_TICKS(LED_PERIOD_MS)) == pdFALSE) last = xTaskGetTickCount();
    }
}

// ---------------------------------------------------------------- logic_task

// Tiparul LED-ului din starea urmăririi. eta_now: ETA numărat invers de la ultimul
// BUS (-1 dacă nu se știe).
static LedPattern decide(const TrackerState& s, uint32_t now, int32_t* eta_now) {
    *eta_now = -1;
    if (s.mode == MODE_IDLE) return LED_OFF;
    if (s.mode == MODE_BOARDED) return LED_ACK;
    if (now - s.app_rx_ms > APP_TIMEOUT_MS || !s.has_bus) return LED_NO_INFO;

    int32_t eta = s.eta_s - (int32_t)((now - s.bus_rx_ms) / 1000);
    if (eta < 0) eta = 0;
    *eta_now = eta;
    if (eta <= ARRIVING_ETA_S || s.dist_m <= ARRIVING_DIST_M) return LED_ARRIVING;
    int32_t slack = eta - s.walk_s;  // cât mai poate aștepta utilizatorul înainte să plece
    if (slack <= LEAVE_SLACK_S) return LED_LEAVE;
    if (slack <= READY_SLACK_S) return LED_READY;
    return LED_FAR;
}

// Periodic, T = 1 s: numărătoarea inversă, expirarea datelor, tiparul LED-ului și
// mesajul "status" (la schimbare și la fiecare STATUS_EVERY joburi).
static void logic_task(void* arg) {
    (void)arg;
    uint32_t job = 0;
    LedPattern prev_led = LED_OFF;
    Mode prev_mode = MODE_IDLE;
    TickType_t last = xTaskGetTickCount();
    for (;;) {
        uint32_t now = millis();
        TrackerState s;
        lock();
        if (g_state.mode == MODE_BOARDED && now - g_state.boarded_ms >= BOARDED_ACK_MS) g_state.mode = MODE_IDLE;
        s = g_state;  // copia locală: restul jobului nu ține mutexul
        unlock();

        int32_t eta;
        LedPattern led = decide(s, now, &eta);
        g_led = led;

        bool changed = led != prev_led || s.mode != prev_mode;
        if (changed) {
            Serial.printf("[logic] %s, LED %s, eta %ld s, rezervă %ld s\n", MODE_NAMES[s.mode], LED_NAMES[led],
                          (long)eta, eta < 0 ? -1L : (long)(eta - s.walk_s));
        }
        if (changed || job % STATUS_EVERY == 0) {
            char text[96];
            snprintf(text, sizeof(text), "%s;%lld;%s;%s;%ld;%ld", DEVICE_ID, (long long)epoch_ms(), MODE_NAMES[s.mode],
                     LED_NAMES[led], (long)eta, s.has_bus ? (long)s.stops : -1L);
            post("status", text);
        }
        prev_led = led;
        prev_mode = s.mode;
        job++;
        if (xTaskDelayUntil(&last, pdMS_TO_TICKS(LOGIC_PERIOD_MS)) == pdFALSE) last = xTaskGetTickCount();
    }
}

// ---------------------------------------------------------------- command_task

static void execute_command(Command& c) {
    char* save;
    char* cmd = strtok_r(c.text, ";", &save);
    if (cmd == NULL) return;

    if (strcmp(cmd, "BUS") == 0) {  // BUS;eta_s;dist_m;statii;eticheta
        char* f[4];
        for (int i = 0; i < 4; i++) f[i] = strtok_r(NULL, ";", &save);
        long eta, dist, stops;
        if (!parse_long(f[0], &eta) || !parse_long(f[1], &dist) || !parse_long(f[2], &stops) || f[3] == NULL) {
            Serial.println("[cmd] BUS greșit, ignorat");
            return;
        }
        bool ok;
        lock();
        ok = g_state.mode == MODE_TRACKING;
        if (ok) {
            g_state.has_bus = true;
            g_state.eta_s = eta;
            g_state.dist_m = dist < 0 ? 0 : dist;
            g_state.stops = stops;
            snprintf(g_state.label, sizeof(g_state.label), "%s", f[3]);
            g_state.bus_rx_ms = c.rx_ms;
            g_state.app_rx_ms = c.rx_ms;
        }
        unlock();
        if (ok) Serial.printf("[cmd] BUS %s: %ld stații, %ld m, eta %ld s\n", f[3], stops, dist, eta);
        else Serial.println("[cmd] BUS ignorat: nu urmăresc nimic");

    } else if (strcmp(cmd, "NOBUS") == 0) {
        lock();
        if (g_state.mode == MODE_TRACKING) {
            g_state.has_bus = false;
            g_state.app_rx_ms = c.rx_ms;
        }
        unlock();
        Serial.println("[cmd] NOBUS: nu vine niciun autobuz");

    } else if (strcmp(cmd, "TRACK") == 0) {  // TRACK;linia;mers_s;statia
        char* line = strtok_r(NULL, ";", &save);
        char* walk_s = strtok_r(NULL, ";", &save);
        char* stop = strtok_r(NULL, "", &save);  // restul: numele stației
        long walk;
        if (line == NULL || !parse_long(walk_s, &walk) || walk < 0) {
            Serial.println("[cmd] TRACK greșit, ignorat");
            return;
        }
        lock();
        g_state.mode = MODE_TRACKING;
        snprintf(g_state.line, sizeof(g_state.line), "%s", line);
        snprintf(g_state.stop, sizeof(g_state.stop), "%s", stop ? stop : "?");
        g_state.walk_s = walk;
        g_state.has_bus = false;
        g_state.app_rx_ms = c.rx_ms;
        unlock();
        Serial.printf("[cmd] urmăresc linia %s, stația %s, %ld s pe jos\n", line, stop ? stop : "?", walk);

    } else if (strcmp(cmd, "STOP") == 0) {
        lock();
        if (g_state.mode == MODE_TRACKING) g_state.mode = MODE_IDLE;  // BOARDED își termină confirmarea
        unlock();
        Serial.println("[cmd] STOP: urmărire oprită de aplicație");

    } else {
        Serial.printf("[cmd] comandă necunoscută: %s\n", cmd);
    }
}

// Aperiodic: comenzile aplicației, fără termen; prioritate sub taskurile de timp.
static void command_task(void* arg) {
    (void)arg;
    Command c;
    for (;;) {
        xQueueReceive(g_command_queue, &c, portMAX_DELAY);
        execute_command(c);
    }
}

// Apelată de clientul MQTT (pe taskul lui): doar copiază comanda în coadă.
void command_received(const char* text) {
    Command c;
    snprintf(c.text, sizeof(c.text), "%s", text);
    c.rx_ms = millis();
    if (xQueueSend(g_command_queue, &c, 0) != pdTRUE) {
        Serial.println("[mqtt] coada de comenzi plină, comandă pierdută");
    }
}

// ---------------------------------------------------------------- butonul

// Pe ambele fronturi (CHANGE): așa se poate măsura durata apăsării. Doar notează
// momentul și nivelul și le pune în coadă.
void IRAM_ATTR button_isr(void) {
    ButtonEdge e;
    e.t_ms = millis();
    e.level = (uint8_t)digitalRead(BUTTON_PIN);
    BaseType_t woken = pdFALSE;
    xQueueSendFromISR(g_button_queue, &e, &woken);
    portYIELD_FROM_ISR(woken);
}

// Apăsare scurtă: „am urcat”.
static void on_short_press(uint32_t t_ms) {
    char label[12];
    char line[8];
    bool ok;
    lock();
    ok = g_state.mode == MODE_TRACKING;
    if (ok) {
        g_state.mode = MODE_BOARDED;
        g_state.boarded_ms = millis();
        snprintf(label, sizeof(label), "%s", g_state.has_bus ? g_state.label : "?");
        snprintf(line, sizeof(line), "%s", g_state.line);
    }
    unlock();
    if (!ok) {
        Serial.println("[buton] apăsare scurtă ignorată: nu urmăresc niciun autobuz");
        return;
    }
    g_led = LED_ACK;  // confirmarea se vede imediat, nu la următorul job al logic_task
    char text[96];
    snprintf(text, sizeof(text), "%s;%lld;BOARDED;%s", DEVICE_ID, epoch_at(t_ms), label);
    post("events", text);
    Serial.printf("[buton] am urcat în %s (vehiculul %s): confirmare trimisă\n", line, label);
}

// Apăsare lungă: „renunț”.
static void on_long_press(uint32_t t_ms) {
    bool ok;
    lock();
    ok = g_state.mode == MODE_TRACKING;
    if (ok) g_state.mode = MODE_IDLE;
    unlock();
    if (!ok) {
        Serial.println("[buton] apăsare lungă ignorată: nu urmăresc niciun autobuz");
        return;
    }
    g_led = LED_OFF;
    char text[96];
    snprintf(text, sizeof(text), "%s;%lld;CANCEL", DEVICE_ID, epoch_at(t_ms));
    post("events", text);
    Serial.println("[buton] urmărire anulată");
}

// Sporadic: fronturile butonului. Durata apăsării = eliberare - apăsare; sub
// DEBOUNCE_MS este bounce. Între două acțiuni trebuie să treacă MIN_INTERARRIVAL_MS.
static void button_task(void* arg) {
    (void)arg;
    ButtonEdge e;
    bool pressed = false;
    uint32_t press_ms = 0;
    bool any_action = false;
    uint32_t last_action_ms = 0;
    for (;;) {
        xQueueReceive(g_button_queue, &e, portMAX_DELAY);
        if (e.level == LOW) {  // apăsare
            if (!pressed) {
                pressed = true;
                press_ms = e.t_ms;
            }
            continue;
        }
        if (!pressed) continue;  // eliberare fără apăsare (front pierdut)
        pressed = false;
        uint32_t duration = e.t_ms - press_ms;
        if (duration < DEBOUNCE_MS) continue;  // contact imperfect
        if (any_action && e.t_ms - last_action_ms < MIN_INTERARRIVAL_MS) {
            Serial.printf("[buton] apăsare RESPINSĂ: doar %lu ms de la precedenta\n",
                          (unsigned long)(e.t_ms - last_action_ms));
            continue;
        }
        any_action = true;
        last_action_ms = e.t_ms;
        Serial.printf("[buton] apăsare de %lu ms\n", (unsigned long)duration);
        if (duration >= LONG_PRESS_MS) on_long_press(press_ms);
        else on_short_press(press_ms);
    }
}

// ---------------------------------------------------------------- setup

void setup() {
    Serial.begin(115200);
    Serial.setTxTimeoutMs(0);  // fără Serial Monitor deschis, scrierile nu blochează taskurile
    uint32_t t = millis();
    while (!Serial && millis() - t < 3000) delay(10);
    delay(200);
    Serial.println();
    Serial.printf("=== tema 04: STUDENT %s, DEVICE_ID %s ===\n", STUDENT, DEVICE_ID);

    pinMode(LED_PIN, OUTPUT);
    digitalWrite(LED_PIN, HIGH);  // stins
    pinMode(BUTTON_PIN, INPUT_PULLUP);

    wifi_connect();
    time_sync();

    // mutexul și cozile, înainte de mqtt_start(): de acolo pot sosi comenzi
    memset(&g_state, 0, sizeof(g_state));
    g_state.mode = MODE_IDLE;
    g_state_mutex = xSemaphoreCreateMutex();
    g_command_queue = xQueueCreate(8, sizeof(Command));
    g_button_queue = xQueueCreate(16, sizeof(ButtonEdge));
    g_outbox = xQueueCreate(16, sizeof(OutMsg));

    mqtt_start();

    // prioritățile: între 2 și 19; periodicele după Rate Monotonic (perioada mai
    // scurtă, prioritatea mai mare), apoi sporadicul, aperiodicul și publicarea
    xTaskCreate(led_task, "led", 4096, NULL, 6, NULL);
    xTaskCreate(logic_task, "logic", 4096, NULL, 5, NULL);
    xTaskCreate(button_task, "button", 4096, NULL, 4, NULL);
    xTaskCreate(command_task, "command", 4096, NULL, 3, NULL);
    xTaskCreate(publish_task, "publish", 4096, NULL, 2, NULL);

    attachInterrupt(digitalPinToInterrupt(BUTTON_PIN), button_isr, CHANGE);
}

void loop() {
    // totul se face în taskuri
    delay(1000);
}
