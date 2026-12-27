#!/usr/bin/env bash
# Classify the database engine version reported by the managed MariaDB server.
# Supported target: MariaDB 11.8.x (matching the Linux baseline).
# Other MariaDB >= 10.4 is a substitute test engine (warn, continue).
# Non-MariaDB or older engines are unsupported (fail closed).
set -e -o pipefail

VERSION=""
CLIENT=""
SOCKET=""
HOST=""
PORT=""
EXPLICIT_VERSION=0

usage() {
  cat <<USAGE
Usage: db-engine-probe.sh --version STRING
       db-engine-probe.sh --client BIN --socket PATH
       db-engine-probe.sh --client BIN --host HOST --port PORT
  --version STRING   classify a supplied version string (no connection)
  --client BIN       mariadb/mysql client binary
  --socket PATH      connect over a Unix socket
  --host/--port      connect over TCP (loopback only)
USAGE
}

while [ $# -gt 0 ]; do
  case "$1" in
    --version) VERSION="$2"; EXPLICIT_VERSION=1; shift 2 ;;
    --client) CLIENT="$2"; shift 2 ;;
    --socket) SOCKET="$2"; shift 2 ;;
    --host) HOST="$2"; shift 2 ;;
    --port) PORT="$2"; shift 2 ;;
    -h|--help) usage; exit 0 ;;
    *) echo "unknown argument: $1" >&2; usage; exit 2 ;;
  esac
done

if [ "$EXPLICIT_VERSION" -eq 0 ]; then
  [ -n "$CLIENT" ] || { echo "DB_ENGINE_PROBE_FAILED: missing --client" >&2; exit 4; }
  if [ -n "$SOCKET" ]; then
    CONN=(--protocol=socket --socket="$SOCKET")
  elif [ -n "$HOST" ] && [ -n "$PORT" ]; then
    CONN=(-h "$HOST" -P "$PORT" --protocol=tcp)
  else
    echo "DB_ENGINE_PROBE_FAILED: missing --socket or --host/--port" >&2
    exit 4
  fi
  if ! VERSION=$("$CLIENT" --no-defaults "${CONN[@]}" -u root -N -B -e "SELECT VERSION()" 2>/dev/null); then
    echo "DB_ENGINE_PROBE_FAILED: version query failed" >&2
    exit 4
  fi
fi

VERSION=$(printf '%s' "$VERSION" | tr -d '\r\n' | sed 's/^[[:space:]]*//; s/[[:space:]]*$//')
if [ -z "$VERSION" ]; then
  echo "DB_ENGINE_UNSUPPORTED version=empty reason=empty-version"
  exit 3
fi

if ! [[ "$VERSION" =~ ^([0-9]+)\.([0-9]+)\.([0-9]+) ]]; then
  echo "DB_ENGINE_UNSUPPORTED version=$VERSION reason=unparsable-version"
  exit 3
fi
MAJOR=${BASH_REMATCH[1]}
MINOR=${BASH_REMATCH[2]}
PATCH=${BASH_REMATCH[3]}

case "$VERSION" in
  *MariaDB*|*mariadb*) PRODUCT=MariaDB ;;
  *)
    echo "DB_ENGINE_UNSUPPORTED product=unknown version=$VERSION target=11.8 reason=not-mariadb"
    exit 3
    ;;
esac

if [ "$MAJOR" -eq 11 ] && [ "$MINOR" -eq 8 ]; then
  echo "DB_ENGINE_SUPPORTED product=$PRODUCT version=$VERSION target=11.8"
  exit 0
fi
if [ "$MAJOR" -gt 10 ] || { [ "$MAJOR" -eq 10 ] && [ "$MINOR" -ge 4 ]; }; then
  echo "DB_ENGINE_SUBSTITUTE product=$PRODUCT version=$VERSION target=11.8"
  exit 0
fi
echo "DB_ENGINE_UNSUPPORTED product=$PRODUCT version=$VERSION target=11.8 reason=too-old"
exit 3
