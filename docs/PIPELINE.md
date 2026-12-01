# ColdTrace: the pipeline of the whole project

This document follows a temperature reading from the sensor to the operator's screen, then shows how the code
itself travels from a developer's commit to the cloud server. Each part has a diagram, then a short explanation.
The details live in other documents, linked at each step.

## Contents

1. [The whole system in one picture](#1-the-whole-system-in-one-picture)
2. [The data pipeline, step by step](#2-the-data-pipeline-step-by-step)
3. [What happens when something breaks](#3-what-happens-when-something-breaks)
4. [Alerts: from a bad reading to the operator](#4-alerts-from-a-bad-reading-to-the-operator)
5. [The machine-learning pipeline](#5-the-machine-learning-pipeline)
6. [Security along the pipeline](#6-security-along-the-pipeline)
7. [The CI/CD pipeline: from a commit to the server](#7-the-cicd-pipeline-from-a-commit-to-the-server)
8. [Where everything is](#8-where-everything-is)

---

## 1. The whole system in one picture

```mermaid
flowchart LR
    subgraph SITE["Site (cold room, freezer, truck)"]
        ESP["ESP32 sensors<br/>(or the Node-RED simulator)"]
        SB["Site broker<br/>Mosquitto, MQTT 1883"]
        GW["Gateway<br/>Node-RED"]
        ESP -->|telemetry| SB --> GW
    end

    subgraph CLOUD["Cloud server (Docker)"]
        CB["Cloud broker<br/>Mosquitto, MQTTS 8883"]
        subgraph WF["One WildFly, one virtual host per name"]
            API["api.: REST API,<br/>WebSocket, ingestion"]
            IAM["iam.: login server"]
            FO["www.: front-office PWA"]
            BO["admin.: back-office"]
        end
        DB[("MongoDB")]
        ML["Model API + MLflow<br/>(mlops/)"]
        CB --> API
        API <--> DB
        API <-->|forecasts| ML
        API -.->|checks tokens| IAM
    end

    GW -->|"MQTTS (TLS), login + ACL"| CB
    USER(["Operator / quality manager / admin"])
    USER -->|HTTPS| FO
    USER -->|HTTPS| BO
    FO -->|REST + WebSocket| API
    FO -->|login| IAM
```

Three zones:

- **The site.** Sensors measure temperature, humidity and the door. They publish to a small broker on the site's own
  network. A **gateway** (Node-RED) checks every message and forwards it to the cloud.
- **The cloud.** A **cloud broker** receives the readings over encrypted MQTT. **One WildFly** server runs everything
  the users see: the API, the login server, the front-office and the back-office, each on its own name
  (`api.`, `iam.`, `www.`, `admin.`). **MongoDB** stores readings and incidents. The **MLOps** part predicts the
  temperature 10 minutes ahead.
- **The users.** Operators and the quality manager use the front-office (an installable web app, a PWA). Admins
  manage sites, sensors and thresholds in the back-office.

---

## 2. The data pipeline, step by step

```mermaid
flowchart TB
    A["1. Sensor reading<br/>ESP32 or simulator"] -->|"MQTT topic<br/>coldtrace/site/sensor/telemetry"| B["2. Site broker"]
    B --> C["3. Gateway: Check and clean<br/>schema, ids, ranges, clock"]
    C -->|rejected| X["Counted and logged,<br/>never sent"]
    C -->|clean reading| D["4. Gateway: Forward or buffer"]
    D -->|cloud online| E["5. Cloud broker (MQTTS)"]
    D -->|cloud offline| F["Disk buffer<br/>replayed in order later"]
    F --> E
    E --> G["6. WildFly API: durable inbox<br/>written to disk (fsync) first"]
    G --> H["7. Validation"]
    H -->|bad| Q["Quarantine<br/>with a reason"]
    H -->|good| I["8. MongoDB<br/>one record per msgId"]
    I --> J["9. Live state + alert engine"]
    J --> K["10. REST, WebSocket, Web Push"]
    K --> L["11. Front-office PWA"]
```

1. **Reading.** Each sensor sends a JSON message about every second (simulator) or at its own pace (ESP32):
   temperature, humidity, door open or closed, the time, a message id (`msgId`) and a sequence number.
   The format is described in [MESSAGE-FORMAT.md](MESSAGE-FORMAT.md).
2. **Site broker.** Mosquitto on the site's network receives the message. In development, the **simulator** is a
   Node-RED flow ([gateway-iot/simulator/flows.json](../gateway-iot/simulator/flows.json)) that publishes for
   10 sensors on 3 sites and lets you inject faults (`door_open`, `temp_rise`, `silent`).
3. **Check and clean** (gateway). Node-RED rejects anything wrong: not JSON, unknown schema version, bad ids,
   values outside the sensor's physical range, a time in the future. It turns good messages into one standard
   shape, and uses the gateway's clock when a sensor's clock is clearly wrong (an ESP32 without time sync).
4. **Forward or buffer** (gateway). If the cloud is reachable, the reading goes straight up. If not, it is **kept on
   disk** and replayed in order when the cloud comes back. Every minute, the gateway also sends a **heartbeat**
   (online, buffered, forwarded, rejected counters).
5. **Cloud broker.** Accepts only encrypted connections (MQTTS), with a password, and each site may only write its
   own topics (ACL).
6. **Durable inbox** (WildFly API). The API subscribes to the cloud broker. Each message is **written to disk first**
   (`/ingestion`), so nothing is lost if MongoDB is down or the server restarts.
7. **Validation.** Unknown sensor, broken JSON, future time, unsupported version: the message goes to **quarantine**
   with its reason, visible to admins.
8. **Storage.** MongoDB keeps **one record per `msgId`**: a message received twice is stored once.
9. **Live state and alerts.** Each sensor's latest reading, its status (fresh, offline, disabled) and its incidents
   are updated (see [section 4](#4-alerts-from-a-bad-reading-to-the-operator)).
10. **Delivery.** The front-office reads data through the **REST API**, receives alerts instantly through a
    **WebSocket** (`/ws/alerts`), and phones can get **Web Push** notifications.
11. **Screen.** The operator sees 10 sensor tiles, 3 sites, curves and open incidents, and can acknowledge an
    incident with a comment.

---

## 3. What happens when something breaks

The pipeline is built so that a reading is **never lost and never counted twice**. Each case below is tested
automatically (the 14 Phase A scenarios in
[PhaseAIntegrationIT.java](../middleware/tests/src/test/java/tn/supcom/coldtrace/tests/PhaseAIntegrationIT.java)).

| Failure | What protects the data |
|---|---|
| Cloud broker or internet down | The gateway keeps readings on disk and replays them in order |
| Gateway restarts during an outage | The buffer is on disk, so it survives the restart |
| MongoDB down | The API keeps readings in its disk inbox, then writes them when MongoDB is back |
| WildFly restarts | Durable broker subscription + disk inbox: delivered exactly once |
| Same message sent twice | Stored once (unique `msgId`) |
| Old reading arrives late | Stored as history, but never replaces the live value or closes an incident |
| Replayed reading | Kept as history only |
| Malformed, future or unknown message | Quarantined with a reason |

---

## 4. Alerts: from a bad reading to the operator

```mermaid
sequenceDiagram
    participant S as Sensor
    participant API as WildFly API
    participant DB as MongoDB
    participant ML as Model API
    participant PWA as Front-office (PWA)
    participant OP as Operator

    S->>API: reading 4.6 °C (limit 4 °C)
    API->>DB: store reading
    API->>DB: open incident (temperature)
    API-->>PWA: WebSocket alert (instant)
    API-->>OP: Web Push notification (phone)
    OP->>PWA: acknowledge with a comment
    PWA->>API: POST /api/incidents/{id}/ack
    S->>API: 3 normal readings in a row
    API->>DB: close incident
    API-->>PWA: incident closed

    Note over API,ML: Early warning (before the real alert)
    API->>ML: forecast for the next 10 minutes
    ML-->>API: predicted max above the limit
    API-->>PWA: early warning
```

- An incident **opens** when a reading crosses its profile's limit (for example above 4 °C for a cold room), when a
  door stays open, or when a sensor goes silent.
- It **closes** after 3 normal readings in a row, or as soon as a silent sensor sends again.
- The operator **acknowledges** it with a comment. The acknowledgement is signed with the operator's name.
- Limits come from **profiles** (cold, freezer, …) that admins can change. A new limit applies to the next readings
  only; incidents already open keep the limit they were opened with.

---

## 5. The machine-learning pipeline

```mermaid
flowchart LR
    subgraph DATA["Data"]
        GEN["Generator<br/>30 days, known faults"]
        LIVE["Live readings<br/>(MongoDB coldtrace)"]
    end
    subgraph TRAIN["Training: run.py"]
        P["prepare<br/>1 row per sensor per minute,<br/>16 features"]
        T["train<br/>LightGBM"]
        E["evaluate<br/>vs today's rule"]
        R["track + register<br/>MLflow"]
        P --> T --> E --> R
    end
    subgraph SERVE["Serving"]
        REG["Registry<br/>@production"]
        MAPI["Model API<br/>api./ml"]
    end
    subgraph WATCH["Monitoring"]
        MON["Live error + drift"]
        RET["Automatic retraining"]
    end
    GEN --> P
    LIVE --> P
    R -->|only if better| REG --> MAPI
    MAPI -->|forecasts| WFAPI["WildFly API<br/>early warnings"]
    MAPI --> MON --> RET --> P
```

The model **predicts the highest temperature of the next 10 minutes**. When the prediction crosses the limit, the
API raises an **early warning**, before the real alert. On the test days it caught all 92 cooling failures, a median
of 4 minutes earlier than the current rule.

- **Data:** a generator writes realistic history with labelled faults; live readings are added as they arrive.
- **Training** (`run.py`): prepare, train, evaluate, then everything is recorded in **MLflow**.
- **Registry:** a new model becomes `@production` **only if it is better** than the current one.
- **Serving:** the model API always loads `@production`; WildFly asks it for forecasts every 30 seconds.
- **Monitoring:** each forecast is checked 10 minutes later. Lasting errors, drift in the inputs, or an old model
  trigger **automatic retraining**.

Full details: [MLOPS.md](MLOPS.md).

---

## 6. Security along the pipeline

```mermaid
flowchart LR
    ESP["Sensors"] -->|"plain MQTT<br/>(local site network only)"| SB["Site broker"]
    SB --> GW["Gateway"]
    GW -->|"MQTTS: TLS 1.3 (min 1.2)<br/>password + per-site ACL"| CB["Cloud broker"]
    CB -->|"TLS + backend login"| API["WildFly API"]
    U["Browser"] -->|"HTTPS: TLS 1.3 / 1.2<br/>HSTS, nosniff"| WF["WildFly"]
    WF -->|"JWT token<br/>roles: admin, operator, quality"| API
```

| Link | Protection |
|---|---|
| Sensor → site broker | Plain MQTT, on the site's private network only |
| Gateway → cloud broker | **TLS** (1.3 used, 1.2 minimum), password per site, ACL: a site writes only its own topics |
| Browser → WildFly | **HTTPS** (TLS 1.3 and 1.2), HSTS, no file listing, source files never served |
| Front-office → API | Login on `iam.`, then a signed **JWT** token on every request and on the WebSocket |
| Roles | **admin** configures; **operator** acknowledges and controls; **quality** reads only (403 on any change) |
| Cross-site requests | CORS: only the ColdTrace front-office may call the API and the login server |

---

## 7. The CI/CD pipeline: from a commit to the server

```mermaid
flowchart TB
    DEV["Developer: git push to main"] --> GH["GitHub Actions"]

    GH --> WP["WildFly platform workflow"]
    GH --> MLW["MLOps pipeline workflow<br/>(only when mlops/ changes)"]

    subgraph CI["WildFly platform: build and test"]
        C1["Throwaway certificates<br/>+ host names"]
        C2["Build the WARs and the WildFly image,<br/>start an isolated stack"]
        C3["Java tests, tag hosting:<br/>HTTPS, CORS, IAM, roles,<br/>gateway contract, WebSocket"]
        C4["Course script check<br/>(add-api.cli)"]
        C5["Java tests, tag browser:<br/>PWA in real Chromium"]
        C6["Package: WARs, front-office,<br/>back-office, WildFly config"]
        C7["Java tests, tag phasea:<br/>14 failure scenarios"]
        C1 --> C2 --> C3 --> C4 --> C5 --> C6 --> C7
    end
    WP --> C1

    C7 -->|all green| DEP["Deploy workflow"]
    C7 -->|a test fails| STOP["Nothing is deployed"]

    subgraph CD["Deploy"]
        D1["SSH to the cloud server"]
        D2["update.sh: git pull,<br/>rebuild, restart, health check"]
        D1 --> D2
    end
    DEP --> D1
    D2 --> PROD["Production:<br/>https://www.domain"]
```

**CI: every push is tested.** The **WildFly platform** workflow
([wildfly-platform.yml](../.github/workflows/wildfly-platform.yml)) builds everything and starts a complete,
isolated copy of the stack with throwaway certificates and passwords. The Java test suite
([middleware/tests](../middleware/tests), JUnit 5 + HttpClient + Paho + Playwright for Java) then checks it in
three rounds, selected by tag:

| Round | What it checks |
|---|---|
| `hosting` | Every virtual host over HTTPS, security headers, CORS, login, roles, live data from MQTT, the gateway's cleaning rules, the web manifest, a real WebSocket alert |
| `browser` | The PWA in a real Chromium: login, layouts on 5 screen sizes, offline mode, backend failure, recovery, app updates |
| `phasea` | The 14 failure scenarios of [section 3](#3-what-happens-when-something-breaks), plus the model API's tests |

The **MLOps pipeline** workflow ([mlops.yml](../.github/workflows/mlops.yml)) runs when `mlops/` changes: unit
tests, the full training pipeline from scratch, the model API check, and the Docker images.

**CD: a green build on `main` goes to the server.** The **Deploy** workflow
([deploy.yml](../.github/workflows/deploy.yml)) starts only after a **successful** WildFly platform run on `main`
(or by hand). It connects to the server over SSH and runs
[`deploy/ubuntu/update.sh`](../deploy/ubuntu/update.sh): `git pull`, rebuild, restart what changed, health check.
A failed test means nothing is deployed.

> **To turn deployment on**, set these in GitHub (Settings → Secrets and variables → Actions):
> variables `DEPLOY_HOST` (and optionally `DEPLOY_USER`, `DEPLOY_DOMAIN`), secrets `DEPLOY_SSH_KEY` and
> `DEPLOY_KNOWN_HOSTS`. Without `DEPLOY_HOST`, the Deploy workflow is skipped. The server is prepared once with
> [`deploy/ubuntu/setup.sh`](../deploy/ubuntu/setup.sh); see [deploy/README.md](../deploy/README.md).

---

## 8. Where everything is

| Part | Folder or file |
|---|---|
| ESP32 firmware | [gateway-iot/firmware](../gateway-iot/firmware) |
| Sensor simulator (Node-RED) | [gateway-iot/simulator](../gateway-iot/simulator) |
| Gateway (Node-RED) | [gateway-iot/node-red/flows.json](../gateway-iot/node-red/flows.json) |
| Brokers (Mosquitto) | [gateway-iot/mosquitto](../gateway-iot/mosquitto) |
| Message format | [MESSAGE-FORMAT.md](MESSAGE-FORMAT.md) |
| REST API, ingestion, alerts | [middleware/api](../middleware/api) |
| Login server (IAM) | [middleware/iam](../middleware/iam) |
| WildFly configuration (course scripts, TLS) | [middleware/wildfly](../middleware/wildfly) |
| Front-office (PWA) | [frontends/front-office](../frontends/front-office) |
| Back-office | [frontends/back-office](../frontends/back-office) |
| Machine learning | [mlops](../mlops), [MLOPS.md](MLOPS.md) |
| Integration tests (Java) | [middleware/tests](../middleware/tests) |
| CI/CD workflows | [.github/workflows](../.github/workflows) |
| Cloud deployment | [deploy](../deploy), [deploy/README.md](../deploy/README.md) |
| Running everything locally | [LANCEMENT-LOCAL.md](LANCEMENT-LOCAL.md) |
