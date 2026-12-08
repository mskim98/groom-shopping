#!/usr/bin/env bash
# L1 엔트리 크기 - 사용: jol.sh <jol-core.jar> <작업 폴더> <표본 수>
set -euo pipefail
JOL="$1" DIR="$2" N="$3"
mkdir -p "$DIR/app"
cp "$(dirname "$0")/JolEntry.java" "$JOL" "$DIR/"
docker cp r119-measure-backend1-1:/app/app.jar "$DIR/app/app.jar"
(cd "$DIR/app" && unzip -qo app.jar 'BOOT-INF/classes/*' 'BOOT-INF/lib/caffeine-*')
docker exec db psql -U dev -d shop_seed_m1 -X -At -F "$(printf '\t')" -c "SELECT id, name, coalesce(description,''), price, category, coalesce(image_url,''), flash_sale FROM product WHERE is_active ORDER BY md5(id::text) LIMIT $N" > "$DIR/rows.tsv"
docker run --rm --name r134-jol --cpuset-cpus 5-6 -v "$DIR:/w" -w /w eclipse-temurin:21-jdk bash -c '
  CP="app/BOOT-INF/classes:$(ls app/BOOT-INF/lib/caffeine-*.jar):$(basename '"$JOL"')"
  javac -d out -cp "$CP" JolEntry.java && java -Xmx1536m -Djol.magicFieldOffset=true -Djdk.attach.allowAttachSelf -XX:+EnableDynamicAgentLoading -cp "out:$CP" JolEntry rows.tsv 2>&1'
