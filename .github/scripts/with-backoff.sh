#!/usr/bin/env bash
# Runs a command, retrying it with exponential backoff when it fails, for
# idempotent dependency resolution that hits transient registry errors (e.g.
# Maven Central HTTP 429). Never wrap publishing or verification steps.
#
#   with-backoff.sh command [args...]
#
# BACKOFF_ATTEMPTS (default 4) bounds the attempts; BACKOFF_DELAY (default 15)
# is the first delay in seconds, doubled after each failure. Exits with the
# last attempt's status.
set -uo pipefail

if [ "$#" -eq 0 ]; then
  echo "usage: with-backoff.sh command [args...]" >&2
  exit 2
fi

attempts=${BACKOFF_ATTEMPTS:-4}
delay=${BACKOFF_DELAY:-15}

for ((attempt = 1; ; attempt++)); do
  "$@"
  status=$?
  [ "$status" -eq 0 ] && exit 0
  if [ "$attempt" -ge "$attempts" ]; then
    echo "::error::'$*' failed after $attempt attempts (exit $status)" >&2
    exit "$status"
  fi
  echo "::warning::'$*' failed (exit $status), attempt $attempt of $attempts; retrying in ${delay}s" >&2
  sleep "$delay"
  delay=$((delay * 2))
done
