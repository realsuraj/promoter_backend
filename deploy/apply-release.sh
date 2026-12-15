#!/usr/bin/env bash
set -euo pipefail
umask 077

root=$1
image=$2
sequence=$3
[[ "$root" == /opt/resolvepro/backend ]]
[[ "$image" =~ ^ghcr\.io/realsuraj/promoter_backend@sha256:[a-f0-9]{64}$ ]]
[[ "$sequence" =~ ^[0-9]+-[0-9]+$ ]]

cd "$root"
exec 9>.deploy.lock
flock -w 300 9

release="releases/$sequence"
if [[ -e "$release" ]]; then
  printf 'Release %s already exists. Rerun the workflow to create a new attempt.\n' "$sequence" >&2
  exit 1
fi
mkdir -p "$release"
bundle=".incoming-$sequence.tgz"
tar -xzf "$bundle" -C "$release"
rm -- "$bundle"
printf '%s\n' "$image" > "$release/image"
export KIOSK_IMAGE="$image"

compose=(docker compose --project-name resolvepro-kiosk-backend --env-file "$root/runtime.env" -f "$root/$release/compose.yaml")
"${compose[@]}" config --quiet
"${compose[@]}" pull
"${compose[@]}" run --rm --no-deps backup --once
"${compose[@]}" up -d --no-build --wait --wait-timeout 300

record=$(mktemp .current.XXXXXX)
trap 'rm -f "$record"' EXIT
printf '%s\n' "$release" > "$record"
mv "$record" current-release
