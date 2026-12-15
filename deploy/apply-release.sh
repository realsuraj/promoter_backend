#!/usr/bin/env bash
set -euo pipefail
umask 077

read -r image
read -r sequence
read -r registry_user
read -r registry_token
[[ "$image" =~ ^ghcr\.io/realsuraj/promoter_backend@sha256:[a-f0-9]{64}$ ]]
[[ "$sequence" =~ ^[0-9]+-[0-9]+$ && "$registry_user" =~ ^[a-zA-Z0-9_-]+$ ]]
[[ -n "$registry_token" ]]

root=/opt/resolvepro/backend
cd "$root"
exec 9>.deploy.lock
flock -w 300 9

release="releases/$sequence"
mkdir -p releases
mkdir "$release"
install -m 0644 compose.yaml backup.sh "$release/"
printf '%s\n' "$image" > "$release/image"
export KIOSK_IMAGE="$image"

export DOCKER_CONFIG
DOCKER_CONFIG=$(mktemp -d)
record=''
trap 'rm -rf -- "$DOCKER_CONFIG"; if [[ -n "$record" ]]; then rm -f -- "$record"; fi' EXIT
printf '%s' "$registry_token" | docker login ghcr.io -u "$registry_user" --password-stdin
unset registry_token

compose=(docker compose --project-name resolvepro-kiosk-backend --env-file "$root/runtime.env" -f "$root/$release/compose.yaml")
"${compose[@]}" config --quiet
"${compose[@]}" pull
"${compose[@]}" run --rm --no-deps backup --once
"${compose[@]}" up -d --no-build --wait --wait-timeout 300

record=$(mktemp .current.XXXXXX)
printf '%s\n' "$release" > "$record"
mv "$record" current-release
