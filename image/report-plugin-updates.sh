#!/usr/bin/env bash
# Opens an issue titled $TITLE when newer compatible plugin versions exist, or updates the open
# one. Used by the "Plugin updates" workflow. Needs gh; DRY_RUN=1 only prints the text.
set -euo pipefail
cd "$(dirname "$0")"
new=$(mktemp); body=$(mktemp); trap 'rm -f "$new" "$body"' EXIT
./lock.sh > "$new"
if cmp -s "$new" plugins.lock; then echo "All plugins are current."; exit 0; fi

{
  echo "| Plugin | Now | Compatible version |"
  echo "|---|---|---|"
  awk 'NR==FNR { old[$1":"$2] = $3" "$4; next }
       old[$1":"$2] != $3" "$4 { split(old[$1":"$2], o, " "); print "| `" $2 "` | " o[1] " | " $3 " |" }' plugins.lock "$new"
  echo
  echo "To update: create a branch, run the commands below, and open a pull request."
  echo
  echo '```bash'
  echo 'cd image && ./lock.sh > new.lock && mv new.lock plugins.lock'
  echo '```'
} > "$body"
cat "$body"
if [ "${DRY_RUN:-}" = 1 ]; then exit 0; fi

number=$(gh issue list --state open --limit 200 --json number,title --jq "[.[] | select(.title == env.TITLE)][0].number // empty")
if [ -n "$number" ]; then gh issue edit "$number" --body-file "$body"; else gh issue create --title "$TITLE" --body-file "$body"; fi
