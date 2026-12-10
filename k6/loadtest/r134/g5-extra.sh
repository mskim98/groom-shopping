#!/bin/bash
cd "$(dirname "$0")"
python3 -u g5.py bulkhead400 on 3 || echo "FAILED b400 on"
python3 -u g5.py bulkhead400 off 3 || echo "FAILED b400 off"
echo ALLDONE
