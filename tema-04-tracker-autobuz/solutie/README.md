# Tema 04 – Rezolvare: tracker personal de autobuz

Utilizatorul alege în aplicația Java **linia**, **sensul**, **stația** și **câte minute face pe jos până la stație**. Aplicația urmărește pe datele reale CTP Cluj autobuzul care urmează să ajungă în stație și îi trimite plăcii, la 10 s, cât mai are de mers. Placa numără invers între mesaje și arată pe LED **cât timp mai are utilizatorul până trebuie să plece de acasă**. Când urcă, utilizatorul apasă scurt pe **BOOT**; aplicația află vehiculul în care a urcat și încheie urmărirea.

```
solutie/
├── README.md
├── aplicatie-java/          # proiectul Maven (Java 17)
│   ├── tracker.properties.example
│   └── src/main/java/ssatr/tracker/
│       ├── TrackerApp.java      # meniul, firele, legătura dintre părți
│       ├── Tracker.java         # vehiculele liniei, alegerea autobuzului, ETA
│       ├── Route.java           # traseul: proiecția unui punct, distanța pe traseu
│       ├── VehicleFeed.java     # consumatorul RabbitMQ (coadă proprie pe cluj.vehicles)
│       ├── BoardLink.java       # MQTT: comenzi spre placă, status și evenimente de la placă
│       ├── CtpApi.java          # API-ul REST: linii, trasee și stații
│       ├── Model.java           # datele (linie, sens, stație, vehicul)
│       └── Config.java          # setări; cheia API și contul RabbitMQ din afara codului
└── esp32_tracker/           # schița Arduino
    ├── esp32_tracker.ino        # taskurile, ISR-ul butonului, logica LED-ului
    ├── config.h                 # Wi-Fi, broker, STUDENT, pini, perioade, praguri
    └── connection.h / .cpp      # Wi-Fi, SNTP, MQTT (din scheletul temei 03)
```

## 1. Arhitectura

```mermaid
flowchart LR
    subgraph server["Serverul cursului"]
        API["API REST<br/>/api/lines, /api/line, /api/live"]
        EX(("RabbitMQ<br/>exchange fanout<br/>cluj.vehicles"))
    end
    subgraph java["Aplicația Java"]
        UI["meniu consolă<br/>(main)"]
        VF["VehicleFeed<br/>coadă proprie, exclusivă"]
        TR["Tracker<br/>(firul tracker)"]
        BL["BoardLink<br/>(Paho)"]
    end
    MQ(("Broker MQTT<br/>:11188"))
    subgraph esp["ESP32-C3"]
        CT["command_task"]
        LG["logic_task"]
        LD["led_task"]
        BT["button_task"]
        PB["publish_task"]
    end

    API -- "linii, trasee, stații<br/>(o dată, la alegere)" --> UI
    EX -- "câte un JSON pe poziție" --> VF
    VF --> TR
    UI -- "linia, sensul, stația, mersul pe jos" --> TR
    TR -- "TRACK / BUS / NOBUS / STOP" --> BL
    BL -- ".../commands" --> MQ --> CT
    PB -- ".../status, .../events" --> MQ --> BL
    BL -- "BOARDED / CANCEL / status" --> TR
    CT --> LG --> LD
    BT --> PB
    LG --> PB
```

### Ce calculează aplicația și ce calculează placa

| Aplicația Java | Placa |
|----------------|-------|
| alegerea liniei, sensului și stației (din API) | numărătoarea inversă a ETA între două mesaje `BUS` (la 1 s) |
| ultima poziție a fiecărui vehicul de pe linie (din RabbitMQ) | detectarea datelor expirate: nimic de la aplicație de 60 s |
| proiecția vehiculelor și a stațiilor pe traseu → distanța **pe traseu** până la stație | **rezerva** = ETA − timpul de mers pe jos și, din ea, tiparul LED-ului |
| viteza medie observată a fiecărui vehicul → ETA | butonul: apăsare scurtă / lungă, filtrarea bounce-ului |
| alegerea autobuzului care urmează (cel mai apropiat care nu a trecut de stație) | confirmarea (`BOARDED`, `CANCEL`) și statusul (`status`) |
| la confirmare: vehiculul în care a urcat utilizatorul, jurnalul `data/calatorii.csv` | |

Geometria (traseul are sute de puncte) rămâne în Java; placa primește doar câteva numere și ia singură deciziile care țin de **timp**: când trebuie schimbat tiparul LED-ului, când datele nu mai sunt de încredere.

### Cum se calculează ETA (aplicația)

- Traseul sensului (`shape` din `/api/line`) se transformă într-o linie poligonală cu distanța cumulată de la capăt (`Route`). Fiecare stație și fiecare poziție de vehicul se **proiectează** pe cel mai apropiat segment: rezultă distanța de-a lungul traseului. Distanța rămasă = poziția stației − poziția vehiculului, pe traseu (nu în linie dreaptă).
- Stațiile se proiectează în ordine, fiecare după precedenta, iar un vehicul se proiectează preferând segmentul cel mai apropiat de poziția lui anterioară. Așa nu se încurcă porțiunile de traseu care trec de două ori pe aceeași stradă.
- **Sensul:** vehiculele cu alt `trip_id` sunt eliminate. Vehiculele **fără** `trip_id` (apar în datele reale) sunt acceptate abia după ce le-am văzut înaintând pe traseul nostru (un scor +1 / −1 la fiecare deplasare de peste 20 m).
- **Viteza:** medie exponențială (0,7 / 0,3) a vitezei de-a lungul traseului, între două poziții la cel puțin 5 s distanță, cu tot cu opririle. Media pornește de la 16 km/h (viteza comercială presupusă), ca o singură măsurătoare să nu schimbe brusc ETA; e limitată la 9–43 km/h. Câmpul `speed` din date nu se folosește: e o valoare instantanee (adesea 0 în stație) cu unitate nedocumentată.
- `ETA = distanța rămasă / viteza − vechimea poziției` (poziția e de la momentul raportării, de atunci autobuzul a mai mers).
- **Imperfecțiunile datelor:** poziții mai vechi de 3 min se ignoră; vehiculele mai departe de 120 m de traseu (depou, ocolire) nu se urmăresc; vehiculele de la care nu a mai venit nimic de 3 min sunt scoase; mesajele duplicate sau mai vechi decât cele știute se ignoră; salturile imposibile (peste 90 km/h, înapoi) nu intră în viteză.
- La pornirea urmăririi se citește o dată `/api/live`, ca să nu se aștepte un minut până se adună flota din exchange. Restul pozițiilor vin **doar din RabbitMQ**.

## 2. Mesajele MQTT

Toate topic-urile sunt sub `ssatr/constantin-alexandru/devices/<DEVICE_ID>/`, unde `DEVICE_ID` = `esp32-` + ultimii 3 octeți ai adresei MAC. Mesajele sunt text, câmpuri separate prin `;` (ca în temele 01 – 03), QoS 1.

### Aplicație → placă: `commands`

| Mesaj | Când | Exemplu |
|-------|------|---------|
| `TRACK;<linia>;<mers_s>;<stația>` | la începutul urmăririi; din nou dacă placa raportează `IDLE` (a repornit) | `TRACK;24B;300;Piața Mihai Viteazu` |
| `BUS;<eta_s>;<dist_m>;<stații>;<eticheta>` | la 10 s, când vine un autobuz | `BUS;420;2350;5;848` |
| `NOBUS` | la 10 s, când nu vine niciun autobuz pe sensul ales | `NOBUS` |
| `STOP` | utilizatorul oprește urmărirea din aplicație sau iese | `STOP` |

`<stații>` = câte stații mai are autobuzul până la stația utilizatorului, inclusiv aceasta (1 = următoarea e a ta). `<eticheta>` = numărul de parc scris pe vehicul.

### Placă → aplicație

| Topic | Mesaj | Când |
|-------|-------|------|
| `status` | `deviceId;timestamp;mod;led;eta_s;stații` | la fiecare schimbare de mod sau de tipar LED și la 10 s (heartbeat) |
| `events` | `deviceId;timestamp;BOARDED;<eticheta>` | apăsare scurtă pe BOOT în timpul urmăririi |
| `events` | `deviceId;timestamp;CANCEL` | apăsare lungă pe BOOT în timpul urmăririi |

Exemplu `status`: `esp32-bdcb7c;1796461200000;TRACKING;READY;410;5` (`eta_s` și `stații` sunt −1 când nu se știu). `timestamp` = ms de la epoch (UTC, prin SNTP), la `events` momentul apăsării. Aplicația găsește singură placa: folosește placa al cărei `status` a sosit cel mai recent (sau `device.id` din `tracker.properties`).

```mermaid
sequenceDiagram
    actor U as Utilizator
    participant J as Aplicația Java
    participant R as RabbitMQ
    participant B as Broker MQTT
    participant E as ESP32-C3

    E->>B: status IDLE/OFF (la 10 s)
    B->>J: status → placa descoperită
    U->>J: linia 24B, sensul, stația, 5 min
    J->>B: TRACK;24B;300;Piața Mihai Viteazu
    B->>E: TRACK → mod TRACKING
    loop la fiecare poziție nouă
        R->>J: JSON vehicul
    end
    loop la 10 s
        J->>B: BUS;420;2350;5;848
        B->>E: BUS → numărătoare inversă, LED
    end
    E->>B: status TRACKING/LEAVE (la schimbare)
    U->>E: apăsare scurtă BOOT (ISR)
    E->>B: events BOARDED;848
    B->>J: BOARDED → vehiculul 848, jurnal, sfârșit
```

## 3. Taskurile de pe placă

| Task | Tip | Perioadă / sosiri | Prioritate | Ce face |
|------|-----|-------------------|-----------:|---------|
| `led_task` | periodic | T = 50 ms | 6 | aplică un pas din tiparul curent al LED-ului |
| `logic_task` | periodic | T = 1 s | 5 | numără invers ETA, detectează datele expirate, alege tiparul LED-ului, încheie confirmarea după 3 s, pune `status` în coada de publicare |
| `button_task` | sporadic | cel mult o acțiune la 1 s | 4 | primește fronturile din ISR, măsoară durata apăsării, trimite `BOARDED` / `CANCEL` |
| `command_task` | aperiodic | când vine o comandă | 3 | interpretează `TRACK` / `BUS` / `NOBUS` / `STOP` și actualizează starea |
| `publish_task` | server de publicare | când e ceva în coadă | 2 | singurul care apelează `mqtt_publish()` |
| `button_isr` | ISR | fiecare front al lui GPIO9 | – | pune `{millis(), nivel}` în coadă cu `xQueueSendFromISR` |

De ce așa:

- **Prioritățile** taskurilor periodice urmează Rate Monotonic: perioada mai scurtă, prioritate mai mare. `led_task` are perioada cea mai scurtă și cel mai strict cerință de regularitate (un tipar „sacadat” se vede imediat), iar jobul lui durează microsecunde, deci nu întârzie practic pe nimeni. Taskul sporadic vine după periodice: răspunsul la buton contează la scara a sute de ms, nu la 50 ms. Aperiodicul (comenzile aplicației, fără termen) și publicarea sunt ultimele. Toate sunt între 2 și 19: peste `loopTask` (1), sub taskurile de sistem (Wi-Fi, evenimente).
- **Așteptare absolută** la ambele periodice: `xTaskDelayUntil`, deci grila de eliberare `r_k = r_0 + kT` nu derivă. Dacă un job depășește perioada, grila se reia de la momentul curent și eliberările ratate se sar (aceeași corecție ca la tema 02, unde recuperarea în rafală a fost observată la pornire).
- **`publish_task` separat:** `mqtt_publish()` se poate bloca secunde întregi cât clientul MQTT (re)conectează (observat la tema 02, ~7 s la pornire). Dacă l-ar apela `logic_task` sau `button_task`, s-ar bloca numărătoarea inversă sau butonul. Așa, ele doar pun mesajul în `g_outbox` (`xQueueSend`, timeout 0) și continuă.
- **Starea partajată** (`g_state`: modul, linia, ETA, distanța, eticheta, momentele primirii) e protejată de un **mutex**, ținut doar cât se citesc sau scriu câmpurile; `logic_task` își copiază starea și lucrează pe copie. Fără `Serial`, `mqtt_publish` sau așteptări cu mutexul luat.
- **Tiparul LED-ului** trece de la `logic_task` la `led_task` printr-o variabilă `volatile` de tip enum (scrisă atomic, un singur cuvânt), fără mutex: `led_task` are prioritatea cea mai mare și nu trebuie să aștepte un mutex ținut de un task mai puțin prioritar (inversiune de prioritate).
- **Momentele** (primirea unui `BUS`, apăsarea) se iau când evenimentul intră în coadă (în `command_received()`, respectiv în ISR), nu când îl preia taskul; numărătoarea inversă și durata apăsării nu depind de cât a stat elementul în coadă. Duratele se măsoară cu `millis()` (monoton), nu cu `epoch_ms()`, care sare la resincronizarea SNTP.
- **ISR-ul** face doar `millis()`, `digitalRead()` și `xQueueSendFromISR()` (`IRAM_ATTR`), pe ambele fronturi (`CHANGE`), ca să se poată măsura durata apăsării.

## 4. LED-ul și butonul

### LED-ul albastru (GPIO8)

În timpul urmăririi, LED-ul arată **rezerva** = ETA − timpul de mers pe jos până la stație, adică cât mai poate sta utilizatorul înainte să plece.

| Tipar | Nume (`status`) | Când | Ce înseamnă |
|-------|-----------------|------|-------------|
| stins | `OFF` | mod `IDLE` | nu urmărește nimic |
| un puls scurt la 3 s | `FAR` | rezervă > 5 min | autobuzul e departe; tracker-ul funcționează |
| clipire lentă, 1 Hz | `READY` | 2 min < rezervă ≤ 5 min | pregătește-te |
| clipire rapidă, 5 Hz | `LEAVE` | rezervă ≤ 2 min (și negativă) | pleacă acum / grăbește-te |
| aprins continuu | `ARRIVING` | ETA ≤ 1 min sau autobuzul la ≤ 150 m | autobuzul e (aproape) în stație |
| două clipiri scurte la 2 s | `NO_INFO` | `NOBUS` sau nimic de la aplicație de 60 s | nu vine niciun autobuz pe sens / date expirate (aplicație oprită, rețea căzută) |
| trei clipiri rapide pe secundă, 3 s | `ACK` | după apăsarea scurtă | confirmarea urcării a fost trimisă |

Pragurile sunt în `config.h` (`READY_SLACK_S`, `LEAVE_SLACK_S`, `ARRIVING_ETA_S`, `ARRIVING_DIST_M`, `APP_TIMEOUT_MS`).

### Butonul BOOT (GPIO9)

| Apăsare | În timpul urmăririi | Altfel |
|---------|---------------------|--------|
| scurtă (50 ms – 1,5 s) | **am urcat**: `BOARDED` cu eticheta autobuzului urmărit, LED `ACK` 3 s, apoi `IDLE`; aplicația afișează vehiculul, scrie în `data/calatorii.csv` și revine la meniu | ignorată (mesaj pe Serial) |
| lungă (≥ 1,5 s) | **renunț**: `CANCEL`, LED stins; aplicația revine la meniu | ignorată |

Apăsările sub 50 ms sunt contacte imperfecte (bounce) și se ignoră; o acțiune la mai puțin de 1 s după precedenta este respinsă (intervalul minim al taskului sporadic).

## 5. Cum se rulează

### Placa

Arduino IDE 2, core **esp32 by Espressif Systems 3.3.x**, placa **ESP32C3 Dev Module**, **USB CDC On Boot: Enabled**. În `config.h`: rețeaua Wi-Fi (implicit `iot-demo`) și `STUDENT`.

```bash
arduino-cli compile --fqbn esp32:esp32:esp32c3:CDCOnBoot=cdc esp32_tracker
arduino-cli upload  --fqbn esp32:esp32:esp32c3:CDCOnBoot=cdc -p COM7 esp32_tracker
arduino-cli monitor -p COM7 -c baudrate=115200
```

Pe Serial apare `=== tema 04: STUDENT constantin-alexandru, DEVICE_ID esp32-xxxxxx ===`, conectarea la Wi-Fi, ora și `[mqtt] conectat ...`, apoi `[logic] IDLE, LED OFF`.

### Aplicația Java

```bash
cd aplicatie-java
cp tracker.properties.example tracker.properties   # completați cheia API și contul RabbitMQ
mvn -q compile exec:java
```

`tracker.properties` este în `.gitignore`. În loc de fișier se pot folosi variabilele de mediu `CTP_API_KEY`, `RABBIT_USER`, `RABBIT_PASS` (și opțional `TRACKER_DEVICE`). Pe Windows, în `cmd`, diacriticele se văd corect după `chcp 65001`; în IntelliJ nu e nevoie.

Forma unei sesiuni (valorile sunt ilustrative):

```
=== Tracker personal de autobuz (constantin-alexandru) ===
API: <n> linii
MQTT: conectat la tcp://control.aut.utcluj.ro:11188
RabbitMQ: coada amq.gen-... legată de cluj.vehicles

Linia (de ex. 24B), 'l' = lista liniilor, 'q' = ieșire: 24B
  1) spre ... 
Sensul: 1
   1) ...
Stația ta: 7
Câte minute faci până la stație? [5]: 5
Placa: esp32-xxxxxx
Urmăresc linia 24B spre ..., stația ... (3.2 km de la capăt), 5 min de mers pe jos.
[10:42:13] 24B → ... | vehicul 848: 5 stații, 2.35 km, ~7 min (18 km/h) | pe sens: 6 vehicule | RabbitMQ: 812 mesaje | placa: TRACKING/READY eta 410 s
```

Comenzi în timpul urmăririi: `stop` (oprește urmărirea, trimite `STOP`), `q` (iese; trimite `STOP`, și la Ctrl+C).

### Fără placă

Placa se poate înlocui cu MQTTX, pe brokerul `control.aut.utcluj.ro:11188`:

1. publicați pe `ssatr/constantin-alexandru/devices/esp32-test/status` textul `esp32-test;0;IDLE;OFF;-1;-1` (aplicația descoperă „placa” `esp32-test`);
2. abonați-vă la `ssatr/constantin-alexandru/devices/esp32-test/commands`: apar `TRACK`, apoi `BUS` / `NOBUS` la 10 s;
3. publicați pe `.../esp32-test/events` textul `esp32-test;1796461200000;BOARDED;848`: aplicația confirmă urcarea și revine la meniu.

## 6. Rezultatele testelor

Testat pe 05.12.2026, seara, pe datele reale CTP Cluj. **Placa a fost înlocuită de un client MQTT** care respectă protocolul din secțiunea 2: publică `status` la 5 s, afișează comenzile primite și trimite `BOARDED` după 6 mesaje `BUS`. **Firmware-ul nu a rulat încă pe o placă reală** (vezi mai jos).

**API REST:** `/api/lines`: 168 de linii; `/api/line?route_id=13` (24B): două sensuri, ~440 de puncte de traseu și 18 stații fiecare.

**RabbitMQ** (coadă proprie pe `cluj.vehicles`, 65 s): 163 de poziții de la 86 de vehicule, toate parsate; 8 fără `trip_id`; vechimea poziției la primire între 5 și 47 s (mediana 18 s). Pozițiile sosesc în rafale, cam la 40 s.

**Scenariul 1: linia 24B spre VIVO, stația Spitalul de Copii, 5 min pe jos, confirmare din „placă”**

```
Urmăresc linia 24B spre VIVO Sosire, stația Spitalul de Copii (5.1 km de la capăt), 5 min de mers pe jos.
[22:19:38] 24B → Spitalul de Copii | vehicul 259: 7 stații, 3.49 km, ~12 min (16 km/h) | pe sens: 3 vehicule | ...
[22:19:48] 24B → Spitalul de Copii | vehicul 259: 6 stații, 3.26 km, ~8 min (25 km/h) | pe sens: 3 vehicule | ...
...
*** CONFIRMARE de pe placă: ai urcat în 24B spre VIVO Sosire, vehiculul 259, la 22:20:33 (stația Spitalul de Copii). ***
Drum bun! Urmărire încheiată.
```

Pe topic-ul `commands`: `TRACK;24B;300;Spitalul de Copii`, apoi `BUS;742;3491;7;259`, `BUS;469;3259;6;259`, `BUS;459;...`, `BUS;449;...` (numărătoarea inversă între poziții noi), iar după `BOARDED;259` urmărirea s-a încheiat și aplicația a revenit la meniu.

**Problemă găsită și corectată:** în prima variantă, prima măsurătoare de viteză înlocuia direct valoarea presupusă, iar ETA sărea între mesaje (742 → 469 → 602 s, pentru o porțiune parcursă cu 25 km/h urmată de una mai lentă). Acum media pornește de la 16 km/h, deci o singură măsurătoare o mută doar cu 30 %.

**Scenariul 2: linia 25, oprire din aplicație și repornirea plăcii**

```
22:22:18 <- TRACK;25;180;Regionala CFR
22:22:19 <- NOBUS                      (singurul troleibuz de pe sens trecuse de stație)
22:22:49 <- BUS;1661;5278;9;340        (a apărut un troleibuz la capăt)
           (placa raportează IDLE: repornire simulată)
22:23:10 <- TRACK;25;180;Regionala CFR (aplicația retrimite TRACK)
22:23:19 <- BUS;1631;5278;9;340
22:23:38 <- STOP                       (comanda "stop" din aplicație)
```

**Ce rămâne de testat pe placa reală:** ISR-ul și clasificarea apăsărilor (scurtă / lungă / bounce), tiparele LED-ului și trecerea dintre ele la numărătoarea inversă, expirarea datelor după 60 s fără mesaje (`NO_INFO`), regularitatea taskurilor periodice.

## 7. Limitări

- Sursa nu are orare: ETA e o estimare din distanța pe traseu și viteza medie observată; la semafoare sau în trafic variază. Numărătoarea inversă de pe placă se corectează la fiecare `BUS` (10 s).
- Un autobuz care stă la capăt înainte de cursă își scade viteza medie spre minimul de 9 km/h, deci ETA crește cât stă (în scenariul 2: 28 → 35 min); se corectează după ce pleacă.
- Pe liniile circulare sau cu bucle mari la capete, proiecția unui vehicul nou apărut poate cădea pe porțiunea greșită până la a doua poziție.
- După repornirea plăcii, aplicația retrimite `TRACK` la primul `status` cu mod `IDLE`; o urmărire începută cu aplicația oprită nu se reia (placa trece în `NO_INFO` după 60 s).
