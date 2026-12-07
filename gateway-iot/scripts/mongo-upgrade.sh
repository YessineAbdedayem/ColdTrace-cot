#!/usr/bin/env bash
# Upgrades the data of the "mongo" service to MongoDB 9.0, keeping everything (data, users, indexes).
#
# MongoDB cannot skip a major version: data written by 7.0 must be opened by 8.0 and raised to
# featureCompatibilityVersion 8.0, then opened by 9.0 and raised to 9.0. This script does those steps on the
# existing volume with throwaway containers (no published port, loopback only), after a full backup.
#
# Safe to run again: it does nothing when the mongo container already runs mongo:9.0, when the volume does not
# exist yet, or when the data is already at 9.0. update.sh runs it before every deploy.
#
# Usage (the compose command of the stack follows the script name):
#   server:  bash gateway-iot/scripts/mongo-upgrade.sh docker compose --project-directory gateway-iot \
#              -f gateway-iot/docker-compose.yml -f deploy/docker-compose.cloud.yml
#   PC:      bash gateway-iot/scripts/mongo-upgrade.sh docker compose --project-directory gateway-iot \
#              -f gateway-iot/docker-compose.yml
#
# Backup: backups/mongo-<date>.archive.gz at the repository root (ignored by git). To restore it into a running
# MongoDB: docker compose exec -T mongo mongorestore --archive --gzip --drop -u <root> -p <pwd> < that-file
set -euo pipefail
export MSYS_NO_PATHCONV=1        # Git Bash on Windows: keep "volume:/data/db" as written

[ $# -gt 0 ] || { sed -n '2,18p' "$0"; exit 2; }
COMPOSE=("$@")
ROOT="$(cd "$(dirname "$0")/../.." && pwd)"
TMP=coldtrace-mongo-upgrade

# The version to reach is the one the compose file asks for (image of the "mongo" service), never more: a file
# still on mongo:7 leaves the data untouched.
TARGET="$("${COMPOSE[@]}" config 2>/dev/null \
  | awk '/^  mongo:$/ {m=1; next} m && /^  [^ ]/ {m=0} m && /^    image:/ {sub(/.*mongo:/, ""); print; exit}')"
case "$TARGET" in
  9.0) ;;
  *) echo "MongoDB: compose file asks for mongo:${TARGET:-?}, no upgrade step for it"; exit 0 ;;
esac

# 1. Nothing to do when the stack already runs the target version and it is healthy (a mongo:9.0 container that
#    restarts in a loop on older data is not: then the upgrade below runs).
cid="$("${COMPOSE[@]}" ps -aq mongo 2>/dev/null || true)"
if [ -n "$cid" ] && [ "$(docker inspect -f '{{.Config.Image}} {{if .State.Health}}{{.State.Health.Status}}{{end}}' "$cid")" = "mongo:$TARGET healthy" ]; then
  echo "MongoDB: already on mongo:$TARGET"
  exit 0
fi

# 2. The data volume of the project (none yet: a fresh install starts directly on the target version).
project="$("${COMPOSE[@]}" config 2>/dev/null | sed -n 's/^name: *//p' | head -1)"
volume="$(docker volume ls -q --filter "label=com.docker.compose.project=$project" \
                             --filter "label=com.docker.compose.volume=mongo-data")"
if [ -z "$volume" ]; then
  echo "MongoDB: no data volume yet, nothing to upgrade"
  exit 0
fi
echo "MongoDB: upgrading volume $volume to $TARGET"

cleanup() { docker rm -f "$TMP" >/dev/null 2>&1 || true; }
trap cleanup EXIT

# Starts a throwaway mongod of the given version on the volume. Fails if that version cannot open the data.
start() {
  cleanup
  docker run -d --name "$TMP" -v "$volume:/data/db" "mongo:$1" mongod --bind_ip 127.0.0.1 >/dev/null
  for _ in $(seq 1 60); do
    if [ "$(docker inspect -f '{{.State.Running}}' "$TMP" 2>/dev/null)" != "true" ]; then
      echo "  mongo:$1 cannot open this data:"; docker logs --tail 5 "$TMP" 2>&1 | sed 's/^/    /'
      cleanup; return 1
    fi
    if docker exec "$TMP" mongosh --quiet --eval 'db.adminCommand({ping:1}).ok' 2>/dev/null | grep -q 1; then
      return 0
    fi
    sleep 2
  done
  echo "  mongo:$1 did not start in 2 minutes"; cleanup; return 1
}
fcv() {
  docker exec "$TMP" mongosh --quiet --eval \
    'db.adminCommand({getParameter:1,featureCompatibilityVersion:1}).featureCompatibilityVersion.version'
}
set_fcv() {
  echo "  featureCompatibilityVersion -> $1"
  docker exec "$TMP" mongosh --quiet --eval \
    "const r = db.adminCommand({setFeatureCompatibilityVersion:'$1', confirm:true}); if (!r.ok) { printjson(r); quit(1) }"
}
stop() { docker stop -t 60 "$TMP" >/dev/null; cleanup; }   # clean shutdown before the next version opens it

backed_up=false
backup() {
  $backed_up && return 0
  mkdir -p "$ROOT/backups"
  file="$ROOT/backups/mongo-$(date +%Y%m%d-%H%M%S).archive.gz"
  echo "  backup -> $file"
  docker exec "$TMP" mongodump --quiet --archive --gzip > "$file"
  [ -s "$file" ] || { echo "  the backup is empty: stopping before any change" >&2; exit 1; }
  backed_up=true
}

# 3. The stack's mongo must not use the volume meanwhile (the other services reconnect after the deploy).
"${COMPOSE[@]}" stop mongo >/dev/null 2>&1 || true

# 4. 7.0 -> 8.0. mongo:8.0 opens data at 7.0 or 8.0; it refuses data already raised to 9.0 (then skip this step).
if start 8.0; then
  v="$(fcv)"; echo "  data at $v"
  if [ "$v" = "7.0" ]; then backup; set_fcv 8.0; fi
  stop
fi

# 5. 8.0 -> 9.0.
start "$TARGET" || { echo "MongoDB: mongo:$TARGET cannot open the data, nothing was changed after the backup" >&2; exit 1; }
v="$(fcv)"; echo "  data at $v"
if [ "$v" != "$TARGET" ]; then backup; set_fcv "$TARGET"; fi
stop
echo "MongoDB: data ready for mongo:$TARGET (the stack's next 'up' starts it)"
