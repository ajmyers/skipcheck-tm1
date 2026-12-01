#!/bin/sh
# SPDX-License-Identifier: Apache-2.0

# Healthy once the REST API answers.
# - server role: GET /api/v1/$metadata on the REST API's fixed container port 8010
#   returns 200. TM1 serves $metadata without a login, so a 200 means the REST API is
#   really up (no credentials needed, and a 401 doesn't count as healthy). The scheme
#   comes from UseSSL in the tm1s.cfg TM1 runs from.
#   TM1 opens a session for every request that doesn't send one back in its TM1SessionId
#   cookie, $metadata and a 401 included, and an anonymous session can't be closed
#   (ActiveSession/tm1.Close answers 401). So the check keeps its cookie in a jar and
#   sends it back each time: one session for the container's life rather than one every
#   10 s, kept alive by the check itself (#447). After a restart, TM1 doesn't know the old
#   cookie and hands out a new one, which replaces it. A jar that can't be written only
#   costs a session per run: the check still answers.
# Both roles ask localhost with --noproxy '*': a container given http_proxy or HTTPS_PROXY
# would otherwise send the check to the proxy, and never turn healthy.
# - admin role: the Admin Server's REST API lists servers on port 5895.
if [ "$(cat /tmp/tm1-role 2>/dev/null)" = admin ]; then
  code=$(curl -s --noproxy '*' -o /dev/null -w '%{http_code}' "http://localhost:5895/api/v1/Servers")
  [ "$code" = 200 ] && exit 0 || exit 1
fi
cfg="$(cat /tmp/tm1-config-dir 2>/dev/null || echo /tm1/config)/tm1s.cfg"
ssl=$(grep -iE '^[[:space:]]*UseSSL[[:space:]]*=' "$cfg" 2>/dev/null | tail -1 | cut -d= -f2- | tr -d '\r ')
scheme=https; case "$ssl" in F|f|FALSE|false|False) scheme=http ;; esac
jar=/tmp/tm1-healthcheck-cookies
code=$(curl -sk --noproxy '*' -b "$jar" -c "$jar" -o /dev/null -w '%{http_code}' "$scheme://localhost:8010/api/v1/\$metadata")
[ "$code" = 200 ] && exit 0 || exit 1
