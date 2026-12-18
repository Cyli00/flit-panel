#!/usr/bin/env bash
set -eu
exec 3<>/dev/tcp/127.0.0.1/6365
printf 'GET /flow/test HTTP/1.1\r\nHost: localhost\r\nConnection: close\r\n\r\n' >&3
read -r -t 5 version status _ <&3
[[ "$version" == HTTP/1.? && "$status" == 200 ]]
