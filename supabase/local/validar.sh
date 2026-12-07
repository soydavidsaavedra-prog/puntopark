#!/usr/bin/env bash
# Valida las migraciones y las pruebas en un PostgreSQL vacío, sin Supabase ni
# Docker. Crea una base temporal, aplica la simulación mínima de Supabase
# (00_supabase_shim.sql), las migraciones, la semilla y las pruebas, y la borra.
#
#   PGHOST=... PGPORT=... PGUSER=postgres supabase/local/validar.sh
#
# Requiere psql y un servidor PostgreSQL 15 o superior al que conectarse como
# superusuario. Nunca apuntar a la base de Supabase: el shim crea roles y esquemas.
set -euo pipefail

here="$(cd "$(dirname "$0")" && pwd)"
root="$(cd "$here/.." && pwd)"
db="estacionamiento_validacion_$$"

psql -X -q -d postgres -c "create database $db"
trap 'psql -X -q -d postgres -c "drop database if exists $db" >/dev/null' EXIT

run() { psql -X -q -d "$db" -v ON_ERROR_STOP=1 "$@"; }

echo "== Simulación mínima de Supabase"
run -f "$here/00_supabase_shim.sql" 2>&1 | grep -v 'already been granted' || true
for f in "$root"/migrations/*.sql; do
    echo "== Migración $(basename "$f")"
    run -f "$f"
done
echo "== Semilla de prueba"
run -f "$root/seed.sql"
for f in "$root"/tests/*.sql; do
    echo "== Pruebas $(basename "$f")"
    run -o /dev/null -f "$f" 2>&1 | sed -E 's/^psql:[^ ]+ (NOTICE|ERROR): +//'
done
echo "== Todo en verde"
