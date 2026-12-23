#!/usr/bin/env bash
# ./lock.sh > plugins.lock
# Prints the lock file for plugins.txt and the Kestra version in the Dockerfile: for each plugin the open-source version that Kestra lists as
# compatible, with the SHA-256 of the file on Maven Central. Needs curl, jq and shasum.
# Write to a new file first: "> plugins.lock" empties the old one even when this fails.
set -euo pipefail
cd "$(dirname "$0")"
kestra=$(sed -nE 's/^FROM kestra\/kestra:v([0-9.]+)-slim@.*/\1/p' Dockerfile)
[ -n "$kestra" ] || { echo "no Kestra version in the Dockerfile" >&2; exit 1; }
compatible=$(curl -fsS -m 30 "https://api.kestra.io/v1/plugins/artifacts/core-compatibility/$kestra/latest")
file=$(mktemp); trap 'rm -f "$file"' EXIT
while IFS=: read -r group artifact; do
  version=$(jq -r --arg g "$group" --arg a "$artifact" \
    '.[] | select(.groupId==$g and .artifactId==$a and .license=="OPEN_SOURCE").version' <<<"$compatible")
  [ -n "$version" ] || { echo "no open-source version of $group:$artifact for Kestra $kestra" >&2; exit 1; }
  url=https://repo1.maven.org/maven2/${group//.//}/$artifact/$version/$artifact-$version.jar
  curl -fsSL --retry 5 -m 120 -o "$file" "$url"
  published=$(curl -fsS --retry 5 -m 20 "$url.sha1" | cut -c1-40)
  [ "$published" = "$(shasum -a 1 "$file" | cut -d' ' -f1)" ] || { echo "$artifact: file differs from the SHA-1 on Maven Central" >&2; exit 1; }
  echo "$group $artifact $version $(shasum -a 256 "$file" | cut -d' ' -f1)"
done < <(grep -vE '^[[:space:]]*(#|$)' plugins.txt)
