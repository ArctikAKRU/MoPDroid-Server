#!/bin/bash
# Run inside a disposable, loopback-only namespace. No application data.
set -euo pipefail
umask 077
cd "$(dirname "$0")/.."
b=/work/build/mariadb-linux-x64
test "$(ls /sys/class/net 2>/dev/null || true)" = "" || test "$(ls /sys/class/net)" = lo
test "$(awk 'NR>2 {print $1}' /proc/net/dev)" = lo:
d=$(mktemp -d)
pid=
cleanup() {
  if [[ -n $pid ]]; then kill "$pid" 2>/dev/null || true; wait "$pid" || true; fi
  rm -rf -- "$d"
}
trap cleanup EXIT
mkdir "$d/db"
common=(--no-defaults --datadir="$d/db" --lc-messages-dir="$b/sql/share" --innodb-buffer-pool-size=32M --socket="$d/local.sock")
PYTHONPATH=tools python3 -c 'import android_runtime_stage as s,sys,pathlib;sys.stdout.write(s.build_bootstrap_sql(pathlib.Path(sys.argv[1]))[0])' "$b" > "$d/init.sql"
cd "$d"
for ca in good other; do
  openssl req -x509 -newkey rsa:2048 -nodes -keyout "$ca.key" -out "$ca.crt" -days 1 -subj "/CN=Test-$ca" -addext "basicConstraints=critical,CA:TRUE" 2>cert-log || { tail -2 cert-log; exit 1; }
done
openssl req -newkey rsa:2048 -nodes -keyout server.key -out server.req -subj '/CN=localhost' 2>/dev/null
echo 'subjectAltName=DNS:localhost' > leaf.cnf
openssl x509 -req -in server.req -CA good.crt -CAkey good.key -CAcreateserial -out server.crt -days 1 -extfile leaf.cnf
"$b/sql/mariadbd" "${common[@]}" --bootstrap --skip-networking < init.sql
"$b/sql/mariadbd" "${common[@]}" --pid-file="$d/db.pid" --port=33457 --bind-address=127.0.0.1 --skip-name-resolve --ssl-cert="$d/server.crt" --ssl-ca="$d/good.crt" --ssl-key="$d/server.key" >server.log 2>&1 &
pid=$!
root=(--no-defaults --socket="$d/local.sock" --protocol=SOCKET --user=root --ssl-ca="$d/good.crt")
for i in {1..75}; do
  if "$b/client/mariadb" "${root[@]}" -e 'SELECT 1' &>/dev/null; then break; fi
  kill -0 "$pid" || { tail -12 server.log; exit 1; }
  sleep .1
done
pw=$(openssl rand -hex 24)
printf "CREATE USER 'tlscheck'@'127.0.0.1' IDENTIFIED BY '%s' REQUIRE SSL;\n" "$pw" | "$b/client/mariadb" "${root[@]}"
printf '[client]\nuser=tlscheck\npassword=%s\n' "$pw" > client.cnf
server=$("$b/client/mariadb" "${root[@]}" -NBe "SELECT @@version_ssl_library")
echo "provider=$server"
[[ ${server,,} = *wolfssl* ]]
for cli in mariadb mariadb-admin; do
  testcmd=(status)
  if [[ $cli = mariadb ]]; then testcmd=(-NBe "SHOW SESSION STATUS LIKE 'Ssl_cipher'"); fi
  prog=("$b/client/$cli" --defaults-file="$d/client.cnf" --protocol=tcp --port=33457 --ssl --ssl-verify-server-cert --connect-timeout=5)
  result=$("${prog[@]}" --ssl-ca="$d/good.crt" --host=localhost "${testcmd[@]}")
  if [[ $cli = mariadb ]]; then [[ "$result" = Ssl_cipher$'\t'?* ]]; else [[ $result = *Uptime* ]]; fi
  for pair in 'good 127.0.0.1' 'other localhost'; do
    read -r ca host <<< "$pair"
    if "${prog[@]}" --ssl-ca="$d/$ca.crt" --host="$host" "${testcmd[@]}" >refusal 2>&1; then
      echo "TLS_UNEXPECTED_SUCCESS $cli $pair"; exit 1
    fi
    grep -Ei '2026|TLS|SSL|certificate' refusal || { cat refusal; exit 1; }
  done
  if MYSQL_PWD=wrong "$b/client/$cli" --no-defaults --protocol=tcp --port=33457 --user=tlscheck --host=localhost --ssl-ca="$d/good.crt" --ssl-verify-server-cert "${testcmd[@]}" >refusal 2>&1; then
    echo "BAD_AUTH_ACCEPTED $cli"; exit 1
  fi
  grep -qi 'Access denied' refusal
  echo "TLS_PASS $cli valid=accepted wrong_host=refused untrusted_chain=refused"
done
"$b/client/mariadb-admin" "${root[@]}" shutdown
wait "$pid"; pid=
# Exercise the actual offline defaults, including MariaDB's auto-generated
# certificate. An explicit CA must still be enforced on the private socket.
"$b/sql/mariadbd" "${common[@]}" --pid-file="$d/db.pid" --skip-networking >offline.log 2>&1 &
pid=$!
for i in {1..150}; do
  if grep -q "ready for connections" offline.log; then break; fi
  kill -0 "$pid" || { tail -10 offline.log; exit 1; }
  sleep .1
done
local_opts=(--no-defaults --socket="$d/local.sock" --user=root --protocol=SOCKET)
result=$("$b/client/mariadb" "${local_opts[@]}" -NBe "SHOW SESSION STATUS LIKE 'Ssl_cipher'")
[[ $result = Ssl_cipher$'\t'?* ]]
if "$b/client/mariadb" "${local_opts[@]}" --ssl-ca="$d/other.crt" --ssl-verify-server-cert -e 'SELECT 1' >refusal 2>&1; then
  echo "SOCKET_UNTRUSTED_CA_ACCEPTED"; exit 1
fi
grep -Ei 'TLS|SSL|certificate' refusal
"$b/client/mariadb-admin" "${local_opts[@]}" shutdown
wait "$pid"; pid=
echo DEFAULT_SOCKET_PASS
echo MARIADB_WOLFSSL_CHECK_PASS
