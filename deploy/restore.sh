#!/bin/sh
# Възстановяване на TMS от архив (база + файлове).
#
#   docker compose stop backend
#   docker compose --profile tools run --rm restore latest          # или име на dump: tms-20261220-023000.dump
#   docker compose start backend
#
# Какво прави:
#   1. проверява, че dump-ът се чете (pg_restore --list);
#   2. отказва, ако backend-ът е свързан към базата (спри го първо);
#   3. пита за потвърждение (или --yes);
#   4. прави предпазен dump на текущата база: $BACKUP_DIR/db/pre-restore-<час>.dump;
#   5. заменя базата в ЕДНА транзакция – при грешка старите данни остават непокътнати;
#   6. копира файловете от архива (без да трие – файловете са неизменяеми); --no-files го пропуска;
#   7. показва какво е възстановено.
#
# Главният ключ НЕ е в архива. Backend-ът трябва да тръгне със същия ключ, с който е направен архивът –
# иначе отказва да стартира (проверка при старт), за да не раздава грешни данни на терминалите.
set -eu

usage() {
    echo "Usage: restore.sh [--yes] [--no-files] [--force] <latest | tms-YYYYMMDD-HHMMSS.dump | /path/to/file.dump>" >&2
    exit 2
}

YES=0
FILES=1
FORCE=0
DUMP=""
for a in "$@"; do
    case "$a" in
        --yes) YES=1 ;;
        --no-files) FILES=0 ;;
        --force) FORCE=1 ;;
        -h|--help) usage ;;
        -*) echo "Unknown option $a" >&2; usage ;;
        *) DUMP="$a" ;;
    esac
done
[ -n "$DUMP" ] || usage

if [ -z "${PGPASSWORD:-}" ] && [ -r /run/secrets/db_password ]; then
    PGPASSWORD="$(cat /run/secrets/db_password)"
fi
export PGPASSWORD
: "${PGDATABASE:=tms}"
export PGDATABASE
BACKUP_DIR="${BACKUP_DIR:-/backups}"
FILES_DIR="${FILES_DIR:-/data/files}"

# ---- 1. кой dump ----
case "$DUMP" in
    latest)
        DUMP=$(ls -1 "$BACKUP_DIR"/db/tms-*.dump 2>/dev/null | sort | tail -n 1 || true)
        [ -n "$DUMP" ] || { echo "No tms-*.dump in $BACKUP_DIR/db" >&2; exit 1; }
        ;;
    */*) ;;
    *) DUMP="$BACKUP_DIR/db/$DUMP" ;;
esac
[ -r "$DUMP" ] || { echo "Cannot read $DUMP" >&2; exit 1; }

if ! pg_restore --list "$DUMP" > /dev/null 2>&1; then
    echo "ERROR: $DUMP is not a valid pg_dump archive (damaged or incomplete). Nothing changed." >&2
    exit 1
fi
TABLES=$(pg_restore --list "$DUMP" | grep -c ' TABLE DATA ' || true)
echo "Dump:     $DUMP ($TABLES tables with data)"
echo "Database: ${PGHOST:-local}/${PGDATABASE}"

# ---- 2. backend-ът трябва да е спрян ----
CONNS=$(psql -X -A -t -v ON_ERROR_STOP=1 -c \
    "SELECT count(*) FROM pg_stat_activity WHERE datname = current_database() AND pid <> pg_backend_pid() AND backend_type = 'client backend'")
if [ "$CONNS" -gt 0 ] && [ "$FORCE" -eq 0 ]; then
    echo "ERROR: $CONNS other connection(s) to the database – stop the backend first (docker compose stop backend)." >&2
    echo "       Use --force only if you are sure nothing writes to the database." >&2
    exit 1
fi

# ---- 3. потвърждение ----
if [ "$YES" -eq 0 ]; then
    printf "All current data in %s will be REPLACED by this backup. Type 'restore' to continue: " "$PGDATABASE"
    read -r answer
    [ "$answer" = "restore" ] || { echo "Cancelled."; exit 1; }
fi

# ---- 4. предпазен dump ----
mkdir -p "$BACKUP_DIR/db"
TS=$(date +%Y%m%d-%H%M%S)
SAFETY="$BACKUP_DIR/db/pre-restore-$TS.dump"
pg_dump -Fc -f "$SAFETY.part"
mv "$SAFETY.part" "$SAFETY"
echo "Safety copy of the current database: $SAFETY"

# ---- 5. замяна в една транзакция ----
# Старата схема се трие изцяло (и обекти, създадени след архива) и се създава наново в същата транзакция.
# pg_dump не записва CREATE SCHEMA public (тя е вградена), затова се създава тук.
{
    echo "SET client_min_messages = warning;"
    echo "DROP SCHEMA IF EXISTS public CASCADE;"
    echo "CREATE SCHEMA public;"
    pg_restore --no-owner --no-privileges -f - "$DUMP"
} | psql -X -q -v ON_ERROR_STOP=1 --single-transaction > /dev/null
echo "Database restored."

# ---- 6. файлове ----
if [ "$FILES" -eq 1 ]; then
    if [ -d "$BACKUP_DIR/files" ]; then
        mkdir -p "$FILES_DIR"
        cp -a -u "$BACKUP_DIR/files/." "$FILES_DIR/"
        echo "Files restored to $FILES_DIR."
    else
        echo "No $BACKUP_DIR/files – files not restored."
    fi
fi

# ---- 7. какво е възстановено ----
psql -X -q -v ON_ERROR_STOP=1 -P footer=off <<'SQL'
SELECT (SELECT max(version) FROM flyway_schema_history WHERE success) AS schema_version,
       (SELECT count(*) FROM organization) AS organizations,
       (SELECT count(*) FROM app_user)     AS users,
       (SELECT count(*) FROM merchant)     AS merchants,
       (SELECT count(*) FROM terminal)     AS terminals,
       (SELECT count(*) FROM package_file) AS files,
       (SELECT max(at) FROM audit_log)     AS last_audit;
SQL
echo "Done. Start the backend with the SAME master key: docker compose start backend"
