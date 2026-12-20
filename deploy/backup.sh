#!/bin/sh
# Архивиране: пълен dump на базата + копие на файловете (неизменяеми, затова cp -u стига).
#   без аргументи – всяка нощ в BACKUP_AT (контейнерът backup в docker-compose.yml)
#   now           – еднократно, веднага:  docker compose run --rm backup now
# Главният ключ (secrets/tms_master_key) НЕ е в архива – пази се отделно (виж README, "Архивиране").
# WAL архив / pgBackRest – Етап 4.
set -eu

: "${PGPASSWORD:=$(cat /run/secrets/db_password)}"
export PGPASSWORD
AT="${BACKUP_AT:-02:30}"
KEEP="${BACKUP_KEEP_DAYS:-30}"
BACKUP_DIR="${BACKUP_DIR:-/backups}"
FILES_DIR="${FILES_DIR:-/data/files}"
mkdir -p "$BACKUP_DIR/db" "$BACKUP_DIR/files"

backup_once() {
    ts=$(date +%Y%m%d-%H%M%S)
    if pg_dump -Fc -f "$BACKUP_DIR/db/tms-$ts.dump.part"; then
        mv "$BACKUP_DIR/db/tms-$ts.dump.part" "$BACKUP_DIR/db/tms-$ts.dump"
        echo "DB backup ok: tms-$ts.dump"
    else
        echo "DB backup FAILED" >&2
        rm -f "$BACKUP_DIR/db/tms-$ts.dump.part"
        return 1
    fi
    if [ -d "$FILES_DIR" ]; then
        cp -a -u "$FILES_DIR/." "$BACKUP_DIR/files/" && echo "Files synced"
    fi
    find "$BACKUP_DIR/db" -type f -name 'tms-*.dump' -mtime +"$KEEP" -delete
}

if [ "${1:-}" = "now" ]; then
    backup_once
    exit $?
fi

while true; do
    now=$(date +%s)
    next=$(date -d "today $AT" +%s)
    [ "$next" -le "$now" ] && next=$(date -d "tomorrow $AT" +%s)
    echo "Next backup at $(date -d "@$next")"
    sleep $((next - now))
    backup_once || true
done
