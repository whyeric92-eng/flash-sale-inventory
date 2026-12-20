#!/usr/bin/env bash
set -euo pipefail

# Run as the user logged into GHCR, from the production Compose directory.
compose=(docker compose -f docker-compose.prod.yml)
failed=.deploy-failed-image
exec 9>.deploy.lock
flock -n 9 || { echo "Deployment already running."; exit 1; }

ready() {
    local response
    response=$(curl -s --max-time 4 -w '%{http_code}' http://127.0.0.1:8080/v3/api-docs) &&
        [[ $response == *'Flash Sale Inventory API'*200 ]]
}

start_app() {
    local expected=$1 container deadline
    "${compose[@]}" up -d --no-deps --pull never --force-recreate app || return 1
    container=$("${compose[@]}" ps -q app) || return 1
    [[ -n $container ]] || return 1
    deadline=$((SECONDS + 90))
    while (( SECONDS < deadline )); do
        if ready && [[ $(docker inspect -f '{{.Image}} {{.State.Running}}' "$container") == "$expected true" ]]; then
            return 0
        fi
        sleep 3
    done
    return 1
}

current=$("${compose[@]}" ps -q app)
[[ -n $current ]] || { echo "No running app to roll back to." >&2; exit 1; }
old=$(docker inspect -f '{{.Image}}' "$current")
image=$(docker inspect -f '{{.Config.Image}}' "$current")
[[ $image == ghcr.io/whyeric92-eng/flash-sale-inventory:latest ]] ||
    { echo "Unexpected app image: $image" >&2; exit 1; }
configured=$("${compose[@]}" config --format json |
    python3 -c 'import json,sys; print(json.load(sys.stdin)["services"]["app"]["image"])')
[[ $configured == "$image" ]] ||
    { echo "Compose image differs from running app." >&2; exit 1; }

docker pull "$image"
new=$(docker image inspect -f '{{.Id}}' "$image")
if [[ $old == "$new" ]]; then
    echo "Already running $old"
    exit 0
fi
if [[ -f $failed && $(<"$failed") == "$new" ]]; then
    docker tag "$old" "$image"
    echo "Skipping failed image $new. Remove $failed to retry." >&2
    exit 1
fi
ready || { echo "Current app failed preflight. Deployment cancelled." >&2; exit 1; }

# Keep the old image available even after Compose removes its container.
docker tag "$old" "${image%:*}:rollback"
echo "Updating $old -> $new"
if start_app "$new"; then
    : > "$failed"
    echo "Deployed $new"
    exit 0
fi

# Only the app image is restored. Database migrations must be backward compatible.
echo "Deployment failed. Restoring $old" >&2
docker tag "$old" "$image"
if start_app "$old"; then
    echo "$new" > "$failed"
    echo "Rollback succeeded." >&2
else
    echo "Rollback failed. Check app logs immediately." >&2
fi
exit 1
