#!/bin/sh
# Wearsic server container entrypoint.
#
# The engine must not run as root (it parses untrusted YouTube payloads and
# holds the account cookie), but first boots and bind-mounted volumes often
# arrive root-owned. So: start as root ONLY to fix ownership of the two
# writable trees, then drop to the unprivileged `wearsic` user via gosu for
# everything else. Re-chowning on every start also repairs files an operator
# created via `docker exec` (which defaults to root).
set -e
if [ "$(id -u)" = "0" ]; then
  chown -R wearsic:wearsic /data /opt/wearsic 2>/dev/null || true
  exec gosu wearsic "$@"
fi
exec "$@"
