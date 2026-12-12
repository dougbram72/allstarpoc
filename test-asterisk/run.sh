#!/bin/sh
# Start the local test Asterisk on UDP 4569 (host network). Stop with: docker rm -f panelallstar-asterisk
cd "$(dirname "$0")"
docker rm -f panelallstar-asterisk >/dev/null 2>&1
exec docker run -d --name panelallstar-asterisk --network host \
  -v "$PWD/conf/iax.conf:/etc/asterisk/iax.conf:ro" \
  -v "$PWD/conf/extensions.conf:/etc/asterisk/extensions.conf:ro" \
  -v "$PWD/conf/logger.conf:/etc/asterisk/logger.conf:ro" \
  panelallstar-asterisk
