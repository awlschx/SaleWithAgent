#!/usr/bin/env bash
# 深星空（SalesWithAgent）可复现空库初始化与按版本迁移脚本（Linux / macOS / CI）。
# 与 scripts/init-db.ps1 共用 docs/sql/init/manifest.txt 唯一执行顺序。
set -euo pipefail

DB_HOST="${DB_HOST:-127.0.0.1}"
DB_PORT="${DB_PORT:-3306}"
DB_USER="${DB_USERNAME:-root}"
DB_PASS="${DB_PASSWORD:-}"
DB_NAME="${DB_NAME:-saleswithagent}"
MYSQL_BIN="${MYSQL_BIN:-mysql}"

WITH_SEED=0
WITH_BULK=0
RESET=0
FORCE=0
DRY_RUN=0

while [[ $# -gt 0 ]]; do
  case "$1" in
    --host) DB_HOST="$2"; shift 2 ;;
    --port) DB_PORT="$2"; shift 2 ;;
    --user) DB_USER="$2"; shift 2 ;;
    --database) DB_NAME="$2"; shift 2 ;;
    --with-seed) WITH_SEED=1; shift ;;
    --with-bulk-products) WITH_BULK=1; shift ;;
    --reset) RESET=1; shift ;;
    --force) FORCE=1; shift ;;
    --dry-run) DRY_RUN=1; shift ;;
    -h|--help)
      echo "用法: $0 [--host H] [--port P] [--user U] [--database DB] [--with-seed] [--with-bulk-products] [--reset --force] [--dry-run]"
      exit 0
      ;;
    *) echo "未知参数: $1" >&2; exit 2 ;;
  esac
done

if [[ ! "$DB_NAME" =~ ^[A-Za-z0-9_]+$ ]]; then
  echo "数据库名不合法: $DB_NAME" >&2
  exit 2
fi
if [[ "$RESET" -eq 1 && "$FORCE" -ne 1 ]]; then
  echo "安全保护: --reset 会删除数据库 '$DB_NAME'，请同时传入 --force 确认。" >&2
  exit 2
fi

REPO_ROOT="${REPO_ROOT_OVERRIDE:-$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)}"
MANIFEST="$REPO_ROOT/docs/sql/init/manifest.txt"
[[ -f "$MANIFEST" ]] || { echo "未找到迁移清单: $MANIFEST" >&2; exit 1; }

strip_cr() {
  printf '%s' "${1%$'\r'}"
}

sha256_file() {
  if command -v sha256sum >/dev/null 2>&1; then
    sha256sum "$1" | awk '{print $1}'
  else
    shasum -a 256 "$1" | awk '{print $1}'
  fi
}

if [[ "$DRY_RUN" -eq 1 ]]; then
  echo "[DryRun] 目标库: ${DB_HOST}:${DB_PORT}/${DB_NAME} (user=${DB_USER})"
  while IFS='|' read -r version rel_path desc; do
    version="$(strip_cr "$version")"; rel_path="$(strip_cr "$rel_path")"; desc="$(strip_cr "$desc")"
    [[ -z "${version// }" || "$version" == \#* ]] && continue
    full="$REPO_ROOT/$rel_path"
    [[ -f "$full" ]] || { echo "迁移文件不存在: $full" >&2; exit 1; }
    echo "  - [$version] $rel_path ($desc) sha256=$(sha256_file "$full" | cut -c1-12)"
  done < "$MANIFEST"
  [[ "$WITH_SEED" -eq 1 ]] && echo "[DryRun] seed: docs/sql/init/02_seed_test_data.sql"
  [[ "$WITH_BULK" -eq 1 ]] && echo "[DryRun] bulk: docs/sql/seed_products.sql"
  exit 0
fi

TMP_DIR="$(mktemp -d)"
cleanup() { rm -rf "$TMP_DIR"; }
trap cleanup EXIT

if [[ -n "$DB_PASS" ]]; then
  export MYSQL_PWD="$DB_PASS"
fi

mysql_exec() {
  local db="$1"; shift
  if [[ -n "$db" ]]; then
    "$MYSQL_BIN" --host="$DB_HOST" --port="$DB_PORT" --user="$DB_USER" --default-character-set=utf8mb4 "$@" "$db"
  else
    "$MYSQL_BIN" --host="$DB_HOST" --port="$DB_PORT" --user="$DB_USER" --default-character-set=utf8mb4 "$@"
  fi
}

prepare_sql() {
  local src="$1" out="$2"
  sed -E 's/^[[:space:]]*[Uu][Ss][Ee][[:space:]]+`?saleswithagent`?[[:space:]]*;[[:space:]]*$/-- [init-db] stripped hardcoded USE saleswithagent;/' "$src" > "$out"
}

echo ">>> 准备数据库: ${DB_HOST}:${DB_PORT}/${DB_NAME}"
if [[ "$RESET" -eq 1 ]]; then
  echo "DROP DATABASE IF EXISTS \`${DB_NAME}\`;" | mysql_exec ""
fi
echo "CREATE DATABASE IF NOT EXISTS \`${DB_NAME}\` DEFAULT CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_ai_ci;" | mysql_exec ""

mysql_exec "$DB_NAME" <<'SQL'
CREATE TABLE IF NOT EXISTS schema_migration_history (
    version         VARCHAR(32)  NOT NULL COMMENT '迁移版本号',
    script_path     VARCHAR(255) NOT NULL COMMENT '相对仓库根目录路径',
    checksum_sha256 CHAR(64)     NOT NULL COMMENT '脚本 SHA-256 校验和',
    applied_at      DATETIME     NOT NULL DEFAULT CURRENT_TIMESTAMP,
    PRIMARY KEY (version)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci COMMENT='数据库版本迁移历史';
SQL

applied_count=0
skipped_count=0
while IFS='|' read -r version rel_path desc; do
  version="$(strip_cr "$version")"; rel_path="$(strip_cr "$rel_path")"; desc="$(strip_cr "$desc")"
  [[ -z "${version// }" || "$version" == \#* ]] && continue
  full="$REPO_ROOT/$rel_path"
  [[ -f "$full" ]] || { echo "迁移文件不存在: $full" >&2; exit 1; }
  sha="$(sha256_file "$full")"
  existing="$(echo "SELECT checksum_sha256 FROM schema_migration_history WHERE version='${version}';" | mysql_exec "$DB_NAME" -N -B)"
  if [[ -n "$existing" ]]; then
    if [[ "$existing" != "$sha" ]]; then
      echo "警告: 版本 $version ($rel_path) 校验和变化，已跳过（请新增迁移版本）" >&2
    else
      echo "  [跳过] $version $rel_path (已执行)"
    fi
    skipped_count=$((skipped_count + 1))
    continue
  fi
  echo "  [执行] $version $rel_path ..."
  patched="$TMP_DIR/${version}.sql"
  prepare_sql "$full" "$patched"
  mysql_exec "$DB_NAME" < "$patched"
  esc_path="${rel_path//\'/\'\'}"
  echo "INSERT INTO schema_migration_history (version, script_path, checksum_sha256) VALUES ('${version}', '${esc_path}', '${sha}');" | mysql_exec "$DB_NAME"
  applied_count=$((applied_count + 1))
done < "$MANIFEST"

if [[ "$WITH_SEED" -eq 1 ]]; then
  echo ">>> 执行测试种子数据: docs/sql/init/02_seed_test_data.sql"
  mysql_exec "$DB_NAME" < "$REPO_ROOT/docs/sql/init/02_seed_test_data.sql"
fi

if [[ "$WITH_BULK" -eq 1 ]]; then
  bulk_exists="$(echo "SELECT COUNT(*) FROM schema_migration_history WHERE version='seed-products-2000';" | mysql_exec "$DB_NAME" -N -B)"
  if [[ "$bulk_exists" -eq 0 ]]; then
    echo ">>> 执行 2000 条商品种子: docs/sql/seed_products.sql"
    bulk_sha="$(sha256_file "$REPO_ROOT/docs/sql/seed_products.sql")"
    prepare_sql "$REPO_ROOT/docs/sql/seed_products.sql" "$TMP_DIR/bulk.sql"
    mysql_exec "$DB_NAME" < "$TMP_DIR/bulk.sql"
    mysql_exec "$DB_NAME" <<'SQL'
UPDATE products
SET description = CONCAT(name, '｜', category, '｜规格：', spec)
WHERE description IS NULL OR TRIM(description) = '';
UPDATE products
SET detail = CONCAT('商品名称：', name, CHAR(10), '商品分类：', category, CHAR(10), '商品规格：', spec, CHAR(10), '商品说明：深星空在售商品，价格、库存与活动信息以页面展示为准。')
WHERE detail IS NULL OR TRIM(detail) = '';
INSERT INTO product_search_doc (product_id, name, category, spec, description, detail, price, sales, stock, updated_at)
SELECT id, name, category, spec, description, detail, price, sales, stock, NOW() FROM products
ON DUPLICATE KEY UPDATE name=VALUES(name), category=VALUES(category), spec=VALUES(spec), description=VALUES(description), detail=VALUES(detail), price=VALUES(price), sales=VALUES(sales), stock=VALUES(stock), updated_at=NOW();
SQL
    echo "INSERT INTO schema_migration_history (version, script_path, checksum_sha256) VALUES ('seed-products-2000', 'docs/sql/seed_products.sql', '${bulk_sha}');" | mysql_exec "$DB_NAME"
  else
    echo "  [跳过] seed-products-2000 (已执行)"
  fi
fi

table_count="$(echo "SELECT COUNT(*) FROM information_schema.tables WHERE table_schema = DATABASE() AND table_type = 'BASE TABLE';" | mysql_exec "$DB_NAME" -N -B)"
echo "初始化完成：库=${DB_NAME}，表数量=${table_count}，本次执行=${applied_count}，跳过=${skipped_count}"
