set -euo pipefail
awk '
    /^  gost-network:$/ { network = 1 }
    { print }
    network && /^    driver: bridge$/ { print "    enable_ipv6: true"; count++; network = 0 }
    END { if (count != 1) exit 1 }
' docker-compose-v4.yml
