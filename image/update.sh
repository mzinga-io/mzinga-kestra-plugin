#!/usr/bin/env bash
# update.sh: moves the Dockerfile to the newest patch release of our Kestra line and renews the
# lock file. Changes nothing when everything is current. Needs curl, jq and shasum.
set -euo pipefail
cd "$(dirname "$0")"
line=2.0   # Kestra's long-term support line; change it by hand
latest=$(curl -fsS -m 30 "https://hub.docker.com/v2/repositories/kestra/kestra/tags?page_size=100&name=v$line." \
  | jq -r --arg l "$line" '.results[] | select(.name | test("^v" + ($l | gsub("[.]"; "[.]")) + "[.][0-9]+-slim$")) | "\(.name) \(.digest)"' \
  | sort -V | tail -1)
read -r tag digest <<<"$latest"
[[ "$tag" == v$line.* && "$digest" == sha256:* ]] || { echo "no release found for Kestra $line" >&2; exit 1; }
new=$(mktemp); old=$(mktemp); trap 'rm -f "$new" "$old"' EXIT
sed -E "s#^FROM kestra/kestra:.*#FROM kestra/kestra:$tag@$digest#" Dockerfile > "$new"
cp Dockerfile "$old"; cat "$new" > Dockerfile
./lock.sh > "$new" || { cat "$old" > Dockerfile; echo "lock file not renewed, nothing changed" >&2; exit 1; }
cat "$new" > plugins.lock
echo "Kestra $tag"; cut -d' ' -f2,3 plugins.lock
