#!/bin/bash
# 存储文件（原图/切图/附件等）每日完整快照备份，保留 7 天
set -euo pipefail
SRC=/opt/exam-scan/deploy/linux/data/storage
ROOT=/opt/exam-scan/backups/storage
TS=$(date +%Y%m%d)
DEST="$ROOT/$TS"
mkdir -p "$ROOT"
if [ -f "$DEST/.complete" ]; then
  echo "$(date "+%F %T") today snapshot already exists: $DEST"
  exit 0
fi
TMP="$ROOT/.tmp-$TS-$$"
rm -rf "$TMP"
mkdir -p "$TMP"
cp -a "$SRC/." "$TMP/"
touch "$TMP/.complete"
rm -rf "$DEST"
mv "$TMP" "$DEST"
find "$ROOT" -maxdepth 1 -mindepth 1 -type d -name "20*" -mtime +7 -exec rm -rf {} +
echo "$(date "+%F %T") storage backup ok: $DEST $(du -sh "$DEST" | awk "{print \$1}")"
