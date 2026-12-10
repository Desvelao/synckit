#!/usr/bin/env bash
# Runs the app server installed under /opt/app. "admin ..." arguments go to the admin CLI.
set -euo pipefail
name="${APP_NAME:-$(ls /opt/app/bin | grep -v '\.bat$' | head -1)}"
exec "/opt/app/bin/${name}" "$@"
