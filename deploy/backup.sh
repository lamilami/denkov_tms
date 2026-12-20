#!/bin/sh
# Нощно архивиране: пълен dump на базата + копие на файловете (неизменяеми, затова cp -u стига).
# WAL архив / pgBackRest – Етап 4.
set -eu

export PGPASSWORD="$(cat /run/secrets/db_password)"
AT="${BACKUP_AT:-02:30}"
KEEP="${BACKUP_KEEP_DAYS:-30}"
mkdir -p /backups/db /backups/files

while true; do
    now=$(date +%s)
    next=$(date -d "today $AT" +%s)
    [ "$next" -le "$now" ] && next=$(date -d "tomorrow $AT" +%s)
    echo "Next backup at $(date -d "@$next")"
    sleep $((next - now))

    ts=$(date +%Y%m%d-%H%M%S)
    if pg_dump -Fc -f "/backups/db/tms-$ts.dump.part"; then
        mv "/backups/db/tms-$ts.dump.part" "/backups/db/tms-$ts.dump"
        echo "DB backup ok: tms-$ts.dump"
    else
        echo "DB backup FAILED" >&2
        rm -f "/backups/db/tms-$ts.dump.part"
    fi
    cp -a -u /data/files/. /backups/files/ && echo "Files synced"
    find /backups/db -type f -name 'tms-*.dump' -mtime +"$KEEP" -delete
done
