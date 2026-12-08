#!/bin/bash
cd "$(dirname "$0")"
G7_HEALTH_POLL=1 python3 -u g67.py recover 2 || echo "FAILED recover poll"
echo ALLDONE
