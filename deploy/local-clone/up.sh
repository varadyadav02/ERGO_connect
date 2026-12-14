#!/usr/bin/env bash
# Builds the local production clone from an encrypted production dump. Wipes any earlier clone.
#   ./up.sh                        newest ~/ergo-t10/prod-*.dump.gpg (gpg asks for the backup key's passphrase)
#   ./up.sh path/to/dump.gpg
#   DUMP_PASSPHRASE_FILE=f ./up.sh dump.gpg     for a symmetrically encrypted dump
# The plaintext dump never touches the disk. The database as it was before the upgrade stays in "ergo_before".
set -euo pipefail
cd "$(dirname "$0")"
DUMP="${1:-$(ls -1 "$HOME"/ergo-t10/prod-*.dump.gpg | tail -n1)}"
[ -f "$DUMP" ] || { echo "no dump at $DUMP" >&2; exit 1; }
sql() { docker compose exec -T postgres psql -q -v ON_ERROR_STOP=1 -U postgres "$@"; }

docker compose build backend frontend
docker compose down -v
docker compose up -d --wait postgres
sql -c "CREATE ROLE ergo_owner LOGIN PASSWORD 'clone'" -c "CREATE ROLE ergo_app LOGIN PASSWORD 'clone'" \
  -c "CREATE DATABASE ergo_connect OWNER ergo_owner"

echo "restoring $DUMP"
gpg --quiet ${DUMP_PASSPHRASE_FILE:+--batch --pinentry-mode loopback --passphrase-file "$DUMP_PASSPHRASE_FILE"} \
    --decrypt "$DUMP" \
  | docker compose exec -T postgres pg_restore -U postgres -d ergo_connect --no-owner --no-acl --role=ergo_owner --exit-on-error
sql -d ergo_connect < ../db-init/grants.sql.txt
sql -d ergo_connect < reset-logins.sql
sql -c "CREATE DATABASE ergo_before TEMPLATE ergo_connect"

docker compose up -d
echo "waiting for the backend (it upgrades the database on start)"
for _ in $(seq 90); do
  if docker compose logs backend 2>/dev/null | grep -q "Started ErgoConnectApplication"; then
    echo "clone is up: https://ergo.localhost  (mail: http://127.0.0.1:8025)"
    exit 0
  fi
  sleep 2
done
echo "backend did not start: docker compose logs backend" >&2
exit 1
