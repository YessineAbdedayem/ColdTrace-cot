# ColdTrace API (Jakarta EE 11 / WildFly)

Back-end skeleton for ColdTrace:

- `GET /api/health` returns `{"status":"ok"}`
- an MQTT listener subscribes to `coldtrace/+/+/telemetry` and `coldtrace/+/gateway/status` (QoS 1) on Mosquitto
- every valid reading is stored in `coldtrace.measurements` (indexes: unique `msgId`; `siteId`, `sensorId`, `ts` desc)
- the latest status of each site's gateway is kept in `coldtrace.gateways`, with the site id as `_id`
- each new reading is checked against its sensor's limits, and incidents are opened and closed in `coldtrace.incidents`
- live alerts are pushed to WebSocket clients on `/ws/alerts`
- REST endpoints (sensors, incidents, gateways and acknowledgement), consumed by the independent
  [Front Office](../../frontends/front-office/README.md)

Stack: Java 21, Jakarta EE 11 (`jakarta.jakartaee-api` 11.0.0), WildFly 42 (`quay.io/wildfly/wildfly:42.0.0.Final-jdk21`),
MongoDB Java driver 5.14 (sync), Eclipse Paho MQTT v3 1.2.5.

```
src/main/java/tn/supcom/coldtrace/
├── RestApplication.java     # @ApplicationPath("/api")
├── HealthResource.java      # GET /api/health
├── model/                   # Site, Sensor, Measurement, GatewayStatus, Incident, Threshold
├── db/MongoProducer.java    # MongoClient + MongoDatabase producer (database from MONGO_URI), indexes, default thresholds
├── mqtt/MqttListener.java   # Paho subscriber -> measurements and gateways collections
├── alert/                   # AlertEngine (incidents), AlertRules (pure decisions), AlertSocket + AlertBroadcaster (WebSocket)
└── rest/                    # read-only endpoints + dev-only fault proxy for the monitor page
src/main/webapp/
└── index.html               # API landing page; the monitor is served by the independent Front Office
```

## REST endpoints

| Method and path | Roles | Returns |
|---|---|---|
| `GET /api/health` | **public** | `{"status":"ok"}` |
| `GET /api/sensors` | all | every sensor with its profile limits, latest reading and last 24 temperatures (oldest first) |
| `GET /api/incidents?status=open\|closed&limit=50` | all | incidents, newest first (`limit` up to 200; no `status` = both) |
| `POST /api/incidents/{id}/ack` | all | acknowledges an open incident in the caller's name: `{"comment":"Door checked"}` |
| `GET /api/gateways` | all | latest status and counters of each site's gateway |
| `GET /api/dev/faults` | `admin`, `operator` | **dev only**: the simulator's sensors and their active fault |
| `POST /api/dev/faults` | `admin`, `operator` | **dev only**: `{"sensorId":"S01","fault":"door_open"}` (or `siteId`); faults: `door_open`, `temp_rise`, `silent`, `none` |
| `POST /api/dev/faults/clear` | `admin`, `operator` | **dev only**: clears every fault |
| `GET /api/sensors/{id}`, `GET /api/sites[/{id}]`, `GET /api/thresholds[/{profile}]` | all | configuration (list: `offset`, `limit` up to 500) |
| `POST`, `PUT /api/sensors[/{id}]`, `DELETE /api/sensors/{id}` | `admin` | register, edit, deactivate a sensor (history kept) |
| `POST`, `PUT /api/sites[/{id}]`, `DELETE /api/sites/{id}` | `admin` | same for sites; `operators`: the usernames who receive the site's alerts on their phone |
| `PUT /api/thresholds/{profile}` | `admin` | limits of a profile (creates it if new): `{"temperatureMin":0,"temperatureMax":4}` |
| `GET /api/ingestion`, `GET /api/ingestion/quarantine` | `admin` | durable inbox state and rejected messages |
| `GET /api/reports/history?sensorId=&from=&to=&points=300` | all | readings averaged per time bucket (avg/min/max temperature, humidity, door), limits, incidents |
| `GET /api/reports/kpi?siteId=&from=&to=` | all | indicators per sensor and in total: compliance %, readings, incidents by type, time out of range, mean time to acknowledge |
| `GET /api/reports/compliance.csv` / `.pdf` `?siteId=&from=&to=` | all | the compliance report (indicators + incident list) as a download |
| `GET /api/reports/measurements.csv?sensorId=&siteId=&from=&to=` | all | raw readings for an audit (at most 200 000 rows) |
| `GET /api/push` | all | `{enabled, publicKey, devices}`: the VAPID key browsers subscribe with |
| `POST`, `DELETE /api/push/subscriptions` | all | this device starts/stops receiving alerts (the browser's `PushSubscription` JSON) |
| `POST /api/push/test` | all | a test notification to the caller's devices |
| `ws://…/ws/alerts?access_token=…` | all | live alert events (see "Alerts") |

"All" means the three roles: `admin`, `quality`, `operator`.

Reports take `from` / `to` as ISO-8601 instants (default: the last 24 hours, at most 366 days). Every stored reading
counts, replayed ones included; compliance is the share of readings within the profile's current limits.

**Alerts on phones (Web Push, EF-04).** Each new incident is also sent, encrypted (RFC 8291, VAPID RFC 8292, JDK
crypto only), to the devices that enabled alerts in the front office: quality managers and admins get every incident;
operators (drivers) get those of the sites they are assigned to in the back office, or all if a site has nobody
assigned. The VAPID keys are created in `KEYS_DIR` (`/keys`) on the first start. Settings: `PUSH_ENABLED` (default
`true`), `PUSH_SUBJECT` (contact, default `mailto:admin@coldtrace.test`), `PUSH_ALLOWED_HOSTS` (the push services the
server may call; default: Google, Mozilla, Apple, Microsoft).

## Login

Every endpoint except `/api/health` needs a token from the login server
([middleware/iam](../iam/README.md)): `Authorization: Bearer <token>`. For the WebSocket, it goes in
`?access_token=<token>`, because browsers can't send that header on a WebSocket.
- **How the token is checked:** `security/BearerTokenMechanism.java` is a Jakarta Security
  `HttpAuthenticationMechanism`. It checks the token's RS256 signature with the IAM's public key, fetched once from
  `{IAM_URL}/auth/public-key` and refreshed every 10 min, then its expiry, issuer and audience. Then it logs the caller
  in with the token's roles, and `@RolesAllowed` on the resources does the rest.
- **When it's refused:**
  - no token, or an invalid or expired one: **401**;
  - a valid token without the role: **403**;
  - IAM never reached since the API started: **503**.

  The API keeps its key while the IAM is down, so tokens it signed keep working.
- **The WebSocket:** an upgrade without a valid token is refused. A session that still arrives without a user is closed
  (code 1008).
- **The code:** the token check itself (`Jwt`) and the PEM key reader are shared with the IAM in
  [middleware/core](../core) (`tn.supcom.coldtrace.core.token`), not copied. `security/Access.java` holds the public
  paths and where the token is. All are unit tested.

```powershell
$pw = (Select-String -Path gateway-iot\.env -Pattern '^IAM_OPERATOR_PASSWORD=').Line.Split('=', 2)[1]
$t = (Invoke-RestMethod -Method Post http://127.0.0.1:8081/auth/login -ContentType application/json `
  -Body (@{ username = 'operateur'; password = $pw } | ConvertTo-Json)).accessToken
Invoke-RestMethod http://127.0.0.1:8080/api/sensors -Headers @{ Authorization = "Bearer $t" }
```

**Acknowledgement:**
- **Who signs:** the logged-in user. `acknowledgedBy` is the token's username, so nobody can acknowledge in someone
  else's name. An `operator` field in the body, from older clients, is accepted but ignored.
- **The comment** is optional (trimmed, at most 500 characters).
- **The answer:** the updated incident, with `acknowledgedAt`, `acknowledgedBy` and `comment`.
- **Errors:** invalid input or an invalid ObjectId gives `400`, an unknown incident `404`, and an incident already
  acknowledged or closed `409`.
- **What it doesn't do:** acknowledgement doesn't close an incident or change its automatic recovery rules.

The `/api/dev/faults` endpoints forward to the simulator's control API. The browser cannot call the simulator itself:
it is another origin and has no CORS. They are **off (404) unless `SIM_CONTROL_URL` is set**. The Compose stack sets it
to `http://simulator:4000`; never set it in production.

## Monitor page

Open the **Front Office at https://coldtrace.test**. Its sources are in `frontends/front-office/`, outside the WAR.
The ColdTrace WildFly ([middleware/wildfly](../wildfly/README.md)) serves it on its default host, and this API, as
`api-1.0.war`, on `https://api.coldtrace.test`. The monitor calls the API there directly: cross-origin, allowed by
WildFly's CORS filters. The API answers CORS preflights (`OPTIONS`) without a login (`Access.isPreflight`).

- **Sites and sensors:** each sensor tile shows its temperature, humidity, door, the time since its last reading
  and a sparkline of the last 2 minutes, with the allowed band. It refreshes every 5 s.
- **States:** a tile turns orange with hazard stripes when out of range, amber when the door is open, and grey with
  "no signal" when the sensor is silent.
- **Fault buttons:** Door / Thaw (cooling failure) / Mute / Reset on each tile, and "Clear all faults", drive the simulator.
- **Logbook:** the open incidents, and a live feed of incidents opening and closing, received over the WebSocket.
- **Header:** the API and WebSocket status, and each gateway's status. Hover a gateway chip for its counters.

Things the page cannot do (a cloud outage, for example) are listed under "Terminal-only tests" at the bottom of the
logbook.

The dedicated frontend WildFly/Undertow serves static files and proxies `/api/` and
`/ws/alerts` to `api:8080`, and `/auth/` to `iam:8080`, on the Compose network.
The API WAR remains unchanged; see [the local start guide](../../docs/LANCEMENT-LOCAL.md).
The browser uses its own frontend origin, so no backend CORS relaxation is required. The old API `/monitor/`
route is removed; the backend root is now an API landing page.

## Message format

The API reads the messages the gateway sends, defined in
[docs/MESSAGE-FORMAT.md](../../docs/MESSAGE-FORMAT.md). Topic `coldtrace/{siteId}/{sensorId}/telemetry`:

```json
{"v":1,"msgId":"site01-S01-1793632152000","siteId":"site01","sensorId":"S01","gatewayId":"gw-site01","ts":"2026-11-02T15:09:12.000Z","tsSource":"sensor","temperature":4.2,"humidity":61.5,"doorOpen":false,"receivedAt":"2026-11-02T15:09:12.185Z"}
```

- `v`, `msgId`, `ts` and at least one of `temperature`, `humidity`, `doorOpen` are required.
- `siteId` and `sensorId` are taken from the **topic**, which the broker ACL checks, not from the body.
- `ts` and `receivedAt` are ISO-8601 in the payload and stored as BSON dates.
- A message with a missing field, another format version, a bad date or invalid JSON is rejected and logged as a
  WARNING. It is not stored.
- A reading whose `msgId` is already stored is ignored, because a reading can arrive twice after a reconnect.

## Alerts

Each new reading is compared with the limits of its sensor's profile. A sensor must exist in `coldtrace.sensors` with a
`profile`, otherwise its readings are stored but raise no alert, and a WARNING is logged once:

- `Unknown sensor S01`: the sensor is not in `sensors`, so it raises no alert at all.
- `No thresholds for profile 'null' of sensor S01`: the sensor has no `profile`. Only `door` and `silence` incidents
  are raised, because they need no limits; temperature and humidity are not checked. The fix is in the root README,
  under "En cas de problème".

| Profile (`coldtrace.thresholds`) | Temperature | Humidity |
|---|---|---|
| `cold` | 0 to 4 °C | 50 to 70 % |
| `freezer` | -18 °C or below | 50 to 70 % |

The API adds these defaults at startup only for profiles that have none, so edited limits are kept.

Besides temperature and humidity, two more metrics need no profile limits:

| Metric | Incident when | Values |
|---|---|---|
| `door` | `doorOpen: true` | `value` 1 = open, `thresholdMax` 0 |
| `silence` | no reading from a known sensor for more than 60 s (checked every 15 s) | `value` = seconds without a reading, `peakValue` grows while it lasts |

- One reading outside the limits opens an incident in `coldtrace.incidents`, one per sensor and metric.
- Three consecutive in-range readings close it. A new breach during those readings keeps it open.
- A `silence` incident closes as soon as the sensor sends a reading again.
- Connected clients of `ws://<host>:8080/ws/alerts?access_token=<token>` receive JSON when an incident opens, is
  acknowledged (`incident.acknowledged`) or closes. The acknowledgement event contains the updated incident. A token
  is required (see "Login").

```json
{"event":"incident.opened","incident":{"id":"65f000000000000000000001","siteId":"site01","sensorId":"S02","metric":"temperature","status":"open","value":4.1,"peakValue":4.1,"thresholdMin":0.0,"thresholdMax":4.0,"openedAt":"2026-11-09T12:00:00Z"}}
```

### Early warnings from the model

The MLOps model ([docs/MLOPS.md](../../docs/MLOPS.md)) predicts the highest temperature of the next 10 minutes. When
`ML_FORECAST_URL` is set, the API asks its `GET /forecast/{sensorId}` for every known sensor every `ML_POLL_SECONDS`, and
raises an `early_warning` incident **before** the temperature limit is crossed:

| Metric | Incident when | Values |
|---|---|---|
| `early_warning` | the model answers `warning: true` (predicted maximum above the limit + margin, door closed) | `value` = temperature when it opened, `peakValue` = highest predicted maximum, `thresholdMax` = the limit, plus `modelVersion` and `horizonMin` (also in the REST and WebSocket JSON) |

It closes in one of three ways, saved as `closeReason` (also in the JSON):

| `closeReason` | When |
|---|---|
| `calm` | three forecasts in a row without a warning, like the other metrics |
| `replaced` | the real `temperature` incident opened: the real alert replaces it. It never opens while that incident is open |
| `no_forecast` | no forecast for 3 minutes (model API down, or the sensor is silent), so it can't stay open for ever |

**No early warning while a unit cools back after its alert.** For 10 minutes after a sensor's `temperature` incident
closes, the model's input window still holds that heat. While the unit cools back down, it predicts too warm. So no
early warning opens then, **unless the unit is warming again**: its latest reading is more than 0.3 °C above its lowest
reading since the alert closed, which means a new failure. The rule uses raw readings, not minute averages, because
averages lag. Both cases were found in the live test of 16 Nov 2026:
- a false warning at 2.9 °C while falling from a 6 °C peak;
- a real warning at 2.8 °C while rising, 9 min 53 s after a recovery, which a plain 10-minute hold blocked.

**Known limit with the simulator.** The simulator's Thaw button crosses 4 °C in about 40 seconds. The model works on
complete minutes, so the real alert always comes first, and no early warning opens. That is correct: the real alert
replaces it. Real cooling failures take 5 to 30 minutes. On a realistic slow rise (+0.2 °C/min, published by hand in
the live test), the early warning opened at 3.0 °C, about 5 minutes before the limit.

- It goes through the same WebSocket events and acknowledgement as the other incidents.
- **The model is optional.** If the model API is down, unreachable or has no production model, the rule-based alerts
  are unaffected. The log shows `Early warnings paused: ...` once, then `Early warnings working again`.
- A sensor with too little recent history (the model API answers 422) is skipped: the `silence` incident covers it.

## Tests

`mvn test` needs JDK 21 or later. The tests check the API against the example messages in the format document, and
they also run during `docker build`. To test the whole system by hand (readings, incidents, WebSocket, outage), see
[Tester le système pas à pas](../../README.md#tester-le-système-pas-à-pas) in the root README.

## How to build and run

The simplest way is `gateway-iot/scripts/run-all.sh`, which starts the API with the rest of the stack and tests it.
In the team stack, the API runs as `api-1.0.war` inside the ColdTrace WildFly ([middleware/wildfly](../wildfly/README.md)),
next to the login server and the front-office. The steps below run the API **on its own**, in its own WildFly
container (this folder's `Dockerfile`), for development only.

### 1. Build the image

```bash
cd middleware
docker build -f api/Dockerfile -t coldtrace-api .
```

The build context is `middleware/`, because the API is built with the parent POM and the shared `core` module.
The Dockerfile is multi-stage: Maven builds the WAR, then it is copied into WildFly as `ROOT.war`.
You don't need Java or Maven on your machine. To build just the WAR locally you need JDK 21:
`mvn -q -f middleware/pom.xml -pl api -am package` (output: `middleware/api/target/coldtrace-api.war`).

### 2. Environment variables

| Variable | Required | Default | Meaning |
|---|---|---|---|
| `MONGO_URI` | no | `mongodb://localhost:27017/coldtrace` | Use the app user: `mongodb://<MONGO_APP_USER>:<MONGO_APP_PASSWORD>@mongo:27017/coldtrace?authSource=coldtrace`. The database name is taken from the URI path. The log shows the host, database and user, never the password |
| `MQTT_URL` | no | `ssl://cloud-broker:8883` | Broker URL. `ssl://host.docker.internal:8883` from outside the gateway network |
| `MQTT_USER` | no | `backend` | Keep `backend`: the cloud broker's ACL names it literally |
| `MQTT_PASSWORD` | yes | (none) | `CLOUD_BACKEND_PASSWORD` from `gateway-iot/.env` |
| `MQTT_CA_PATH` | for MQTTS with a private CA | (none) | Path to the CA certificate (PEM) **inside the container** |
| `IAM_URL` | **yes** | (none) | The login server, e.g. `http://iam:8080` (set by the Compose stack). Without it, every endpoint except `/api/health` answers 503 |
| `ML_FORECAST_URL` | no | (none: early warnings off) | The model API, e.g. `http://model-api:8000`. The Compose stack sets it; put `ML_FORECAST_URL=` (empty) in `gateway-iot/.env` to turn early warnings off |
| `ML_POLL_SECONDS` | no | `30` | How often each sensor's forecast is requested (at least 5) |

Never put real values in committed files. Put them in an `.env` file (ignored by git) and use `--env-file .env`.

Notes:
- The MQTT client id is fixed (`coldtrace-api`) with `cleanSession=false`, so the broker keeps the subscription and
  queues QoS 1 messages while the API is down. Only **one** API instance can be connected at a time.
- With `ssl://` the broker certificate must match the host name in `MQTT_URL` (CN or SAN).
- If the broker is unreachable at startup, the API keeps retrying every 5 s. After that, Paho reconnects
  automatically and the listener subscribes again.

### 3. Run

**With the team stack (recommended).** `gateway-iot/docker-compose.yml` builds and starts the API together with the
brokers, the gateway, the simulator and MongoDB. See `gateway-iot/README.md`. In short, from `gateway-iot/`:

```bash
cp .env.example .env          # then change every change-me password
./scripts/gen-certs.sh        # dev CA + cloud-broker certificate
docker compose up -d --build  # the WildFly: API on https://api.coldtrace.test (see middleware/wildfly/README.md)
```

**On its own, next to the team stack.** This is useful to try a local change without rebuilding the whole stack.
**Stop the Compose `api` service first** (`docker compose stop api`): both would use the MQTT client id
`coldtrace-api` and would keep disconnecting each other.

1. Create `middleware/api/.env` (ignored by git), with the values from `gateway-iot/.env`:
   ```properties
   MQTT_URL=ssl://cloud-broker:8883
   MQTT_USER=backend
   MQTT_PASSWORD=<CLOUD_BACKEND_PASSWORD>
   MQTT_CA_PATH=/certs/ca.crt
   MONGO_URI=mongodb://<MONGO_APP_USER>:<MONGO_APP_PASSWORD>@mongo:27017/coldtrace?authSource=coldtrace
   ```
   Keep `mongo` as the host here: it is the container's name on the Docker network. Only a tool running on your
   machine, such as MongoDB Compass, uses `localhost:27017`.
2. Join the gateway's network and mount the CA read-only (from `middleware/api/`):
   ```bash
   docker run -d --name coldtrace-api --network coldtrace-gateway_default -p 18080:8080 \
     --env-file .env -v "$(pwd)/../../gateway-iot/certs/ca.crt:/certs/ca.crt:ro" coldtrace-api
   ```
   PowerShell: replace the `\` line endings with a backtick, and use `-v "${PWD}\..\..\gateway-iot\certs\ca.crt:/certs/ca.crt:ro"`.
   After a change to `.env`, re-create the container (`docker rm -f coldtrace-api`, then `docker run` again):
   `docker restart` keeps the old settings.

Check it is up:

```bash
curl https://api.coldtrace.test/api/health     # needs the hosts file and the trusted dev CA (.\start)
# {"status":"ok"}
```

The log should show `MongoDB client for hosts [mongo:27017], database 'coldtrace', user '...'`,
`Connected to MQTT broker ssl://cloud-broker:8883` and
`Subscribed to coldtrace/+/+/telemetry, coldtrace/+/gateway/status (QoS 1)`.

Trigger incidents with the simulator's fault API, then look at `coldtrace.incidents` (for example in MongoDB Compass):

```bash
curl -X POST http://localhost:4000/faults -H 'Content-Type: application/json' -d '{"sensorId":"S01","fault":"door_open"}'
curl -X POST http://localhost:4000/faults -H 'Content-Type: application/json' -d '{"sensorId":"S08","fault":"silent"}'
curl -X POST http://localhost:4000/faults/clear
```

### 4. Test with mosquitto_pub

Only the gateway accounts may publish telemetry, so the test runs inside the cloud broker container with the
gateway's login (from `gateway-iot/`):

```bash
docker compose exec cloud-broker sh -c 'mosquitto_pub -h localhost -p 8883 --cafile /mosquitto/certs/ca.crt \
  -u $GW_USER -P $GW_PASS -q 1 -t coldtrace/site01/S01/telemetry \
  -m "{\"v\":1,\"msgId\":\"test-1\",\"ts\":\"2026-11-02T20:15:00Z\",\"temperature\":2.4}"'

docker compose exec cloud-broker sh -c 'mosquitto_pub -h localhost -p 8883 --cafile /mosquitto/certs/ca.crt \
  -u $GW_USER -P $GW_PASS -q 1 -t coldtrace/site01/S01/telemetry -m not-json'
```

The first one is stored with `siteId: "site01"` and `sensorId: "S01"`, taken from the topic. Publishing it again is
ignored, because its `msgId` is already saved. The second one shows up as a WARNING in the API log.
