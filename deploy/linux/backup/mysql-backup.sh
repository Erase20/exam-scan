#!/bin/bash
# MySQL 每日逻辑备份：读取 /etc/exam-scan/mysql.env 中的账号密码，保留 14 天
set -euo pipefail
set -a
. /etc/exam-scan/mysql.env
set +a
DIR=/opt/exam-scan/backups/mysql
mkdir -p "$DIR"
TS=$(date +%Y%m%d-%H%M%S)
OUT="$DIR/exam_scan-$TS.sql.gz"
mysqldump -h127.0.0.1 -u"$SPRING_DATASOURCE_USERNAME" -p"$SPRING_DATASOURCE_PASSWORD" \
  --single-transaction --quick --default-character-set=utf8mb4 --no-tablespaces --skip-comments \
  exam_scan 2>/dev/null | gzip > "$OUT"
gzip -t "$OUT"
find "$DIR" -name "exam_scan-*.sql.gz" -mtime +14 -delete
echo "$(date "+%F %T") backup ok: $(ls -lh "$OUT" | awk "{print \$5}")"
