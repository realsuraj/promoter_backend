#!/bin/sh
set -eu
umask 077

retention=${BACKUP_RETENTION_DAYS:-7}
backup_dir=${BACKUP_DIR:-/backups}
case "$retention" in
  ''|0*|*[!0-9]*) echo 'BACKUP_RETENTION_DAYS must be a positive integer.' >&2; exit 1 ;;
esac

backup() (
  archive="$backup_dir/kiosk-$(date -u +%Y%m%dT%H%M%SZ).dump"
  partial=$(mktemp "$backup_dir/.kiosk-XXXXXX") || exit 1
  trap 'rm -f -- "$partial"' EXIT
  pg_dump --schema=kiosk_management --strict-names --format=custom --no-password --lock-wait-timeout=30s --file="$partial" || exit 1
  pg_restore --exit-on-error --file=- "$partial" > /dev/null || exit 1
  mv -T -- "$partial" "$archive" || exit 1
  echo "PostgreSQL backup saved to $archive"
  find "$backup_dir" -maxdepth 1 -type f -name 'kiosk-????????T??????Z.dump' \
    -mmin "+$((retention * 1440))" -delete || echo 'Could not prune old backups.' >&2
  # Remove incomplete files left by a host crash.
  find "$backup_dir" -maxdepth 1 -type f -name '.kiosk-*' -mmin +1440 -delete || true
)

if [ "${1:-}" = '--once' ]; then
  backup
  exit
fi

trap 'exit 0' TERM INT
while true; do
  if backup; then
    now=$(date -u +%s)
    delay=$((3600 - now % 3600))
  else
    echo 'PostgreSQL backup failed. Retrying in 60 seconds.' >&2
    delay=60
  fi
  sleep "$delay" &
  wait "$!"
done
