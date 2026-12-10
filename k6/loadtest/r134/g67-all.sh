#!/bin/bash
cd "$(dirname "$0")"
python3 -u g67.py load 2 || echo "FAILED load"
python3 -u g67.py cap 2 || echo "FAILED cap"
python3 -u g67.py outage split 2 || echo "FAILED outage split"
python3 -u g67.py outage shared 2 || echo "FAILED outage shared"
python3 -u g67.py recover 2 || echo "FAILED recover"
echo ALLDONE
