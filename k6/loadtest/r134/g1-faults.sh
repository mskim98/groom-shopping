#!/bin/bash
cd "$(dirname "$0")"
python3 -u g1-faults.py "${1:-3}" || echo FAILED
echo ALLDONE
