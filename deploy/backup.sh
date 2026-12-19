#!/bin/sh
set -eu
umask 077

backup_dir=${BACKUP_DIR:-/backups}
interval_seconds=$((8 * 60 * 60))
retention_seconds=$((24 * 60 * 60))
max_backups=3

sql_backups() {
  find "$backup_dir" -maxdepth 1 -regextype posix-extended -type f \
    -regex '.*/(udi|kiosk)-[0-9]{8}T[0-9]{6}Z\.dump' "$@"
}

prune() {
  keep=$1
  sql_backups ! -newermt "@$((now - retention_seconds))" -delete || return 1
  files=$(sql_backups -printf '%T@ %p\n') || return 1
  sorted=$(printf '%s\n' "$files" | LC_ALL=C sort -k1,1nr -k2,2r) || return 1
  printf '%s\n' "$sorted" | tail -n "+$((keep + 1))" |
    while IFS= read -r entry; do
      rm -- "${entry#* }" || exit 1
    done
}

backup() (
  exec 9>"$backup_dir/.udi-backup.lock" || exit 1
  flock -w 120 9 || exit 1
  now=$(date -u +%s) || exit 1
  prune "$max_backups" || exit 1
  find "$backup_dir" -maxdepth 1 -type f -name '.udi-??????' -mmin +1440 -delete || true

  if [ "$1" != '--once' ]; then
    slot_start=$((now - now % interval_seconds))
    recent=$(sql_backups -name 'udi-*.dump' -newermt "@$((slot_start - 1))" -print -quit) || exit 1
    [ -z "$recent" ] || exit 0
  fi

  stamp=$(date -u +%Y%m%dT%H%M%SZ) || exit 1
  archive="$backup_dir/udi-$stamp.dump"
  partial=$(mktemp "$backup_dir/.udi-XXXXXX") || exit 1
  trap 'rm -f -- "$partial"' EXIT
  set -- --schema=udi_management
  finance_exists=$(psql -X --no-password -At -v ON_ERROR_STOP=1 -c "SELECT EXISTS (SELECT 1 FROM pg_namespace WHERE nspname = 'finance')") || exit 1
  if [ "$finance_exists" = t ]; then
    set -- "$@" --schema=finance
  fi
  field_exists=$(psql -X --no-password -At -v ON_ERROR_STOP=1 -c "SELECT EXISTS (SELECT 1 FROM pg_namespace WHERE nspname = 'field_ops')") || exit 1
  if [ "$field_exists" = t ]; then
    set -- "$@" --schema=field_ops
  fi
  operations_exists=$(psql -X --no-password -At -v ON_ERROR_STOP=1 -c "SELECT EXISTS (SELECT 1 FROM pg_namespace WHERE nspname = 'operations')") || exit 1
  if [ "$operations_exists" = t ]; then
    set -- "$@" --schema=operations
  fi
  pg_dump "$@" --strict-names --format=custom --no-password --lock-wait-timeout=30s --file="$partial" || exit 1
  pg_restore --exit-on-error --file=- "$partial" > /dev/null || exit 1
  # Reserve a slot only after the new dump has passed validation.
  if [ ! -e "$archive" ]; then
    prune "$((max_backups - 1))" || exit 1
  fi
  mv -T -- "$partial" "$archive" || exit 1
  echo "PostgreSQL backup saved to $archive"
)

if [ "${1:-}" = '--once' ]; then
  backup --once
  exit
fi

trap 'exit 0' TERM INT
while true; do
  if ! backup scheduled; then
    echo 'PostgreSQL backup or rotation failed. Retrying in 60 seconds.' >&2
  fi
  sleep 60 &
  wait "$!"
done
