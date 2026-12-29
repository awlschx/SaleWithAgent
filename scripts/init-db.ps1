<#
.SYNOPSIS
  深星空（SalesWithAgent）可复现空库初始化与按版本迁移脚本（Windows PowerShell）。

.DESCRIPTION
  从 docs/sql/init/manifest.txt 读取唯一迁移顺序：
  1. 自动创建目标数据库（utf8mb4_0900_ai_ci）；
  2. 维护 schema_migration_history 表（版本号 + SHA-256 校验和）；
  3. 执行时在临时文件中剥离旧脚本里的硬编码 `USE saleswithagent;`，不改动仓库原 SQL；
  4. 可选导入本地开发测试种子数据（-WithSeed）或 2000 条大商品目录（-WithBulkProducts）。

.EXAMPLE
  # 空库初始化 + 测试账号/商品/地址/券/轮播图种子
  $env:DB_PASSWORD = 'your-password'
  .\scripts\init-db.ps1 -Database saleswithagent -WithSeed

.EXAMPLE
  # 仅演练查看执行顺序（不连接 MySQL）
  .\scripts\init-db.ps1 -DryRun -WithSeed

.EXAMPLE
  # 在隔离测试库上完整重建验证（必须同时指定 -Reset 与 -Force）
  .\scripts\init-db.ps1 -Database saleswithagent_init_test -Reset -Force -WithSeed
#>
[CmdletBinding()]
param(
    [string]$DbHost = $(if ($env:DB_HOST) { $env:DB_HOST } else { '127.0.0.1' }),
    [int]$Port = $(if ($env:DB_PORT) { [int]$env:DB_PORT } else { 3306 }),
    [string]$User = $(if ($env:DB_USERNAME) { $env:DB_USERNAME } else { 'root' }),
    [string]$Password = $env:DB_PASSWORD,
    [string]$Database = $(if ($env:DB_NAME) { $env:DB_NAME } else { 'saleswithagent' }),
    [string]$MysqlExe = 'mysql',
    [switch]$WithSeed,
    [switch]$WithBulkProducts,
    [switch]$Reset,
    [switch]$Force,
    [switch]$DryRun
)

Set-StrictMode -Version Latest
$ErrorActionPreference = 'Stop'
[Console]::OutputEncoding = [System.Text.UTF8Encoding]::new($false)

if ($Database -notmatch '^[A-Za-z0-9_]+$') {
    throw "数据库名不合法（仅允许字母、数字、下划线）：$Database"
}
if ($Reset -and -not $Force) {
    throw "安全保护：-Reset 会删除整个数据库 '$Database'，请同时传入 -Force 确认。"
}

$RepoRoot = (Resolve-Path (Join-Path $PSScriptRoot '..')).Path
$ManifestPath = Join-Path $RepoRoot 'docs\sql\init\manifest.txt'
if (-not (Test-Path $ManifestPath)) {
    throw "未找到迁移清单：$ManifestPath"
}

$Utf8NoBom = [System.Text.UTF8Encoding]::new($false)
$Migrations = @()
foreach ($rawLine in [System.IO.File]::ReadAllLines($ManifestPath, $Utf8NoBom)) {
    $line = $rawLine.Trim()
    if (-not $line -or $line.StartsWith('#')) { continue }
    $parts = $line.Split('|', 3)
    if ($parts.Count -lt 2) {
        throw "manifest.txt 行格式错误：$rawLine"
    }
    $relPath = $parts[1].Trim()
    $fullPath = Join-Path $RepoRoot ($relPath -replace '/', '\')
    if (-not (Test-Path $fullPath)) {
        throw "迁移文件不存在：$fullPath"
    }
    $sha = (Get-FileHash -Path $fullPath -Algorithm SHA256).Hash.ToLowerInvariant()
    $Migrations += [PSCustomObject]@{
        Version     = $parts[0].Trim()
        RelPath     = $relPath
        FullPath    = $fullPath
        Description = if ($parts.Count -ge 3) { $parts[2].Trim() } else { '' }
        Sha256      = $sha
    }
}

$SeedFile = Join-Path $RepoRoot 'docs\sql\init\02_seed_test_data.sql'
$BulkSeedFile = Join-Path $RepoRoot 'docs\sql\seed_products.sql'

if ($DryRun) {
    Write-Host "[DryRun] 目标库: ${DbHost}:${Port}/${Database} (user=$User)"
    if ($Reset) { Write-Host "[DryRun] 1) DROP & CREATE DATABASE ``$Database``" }
    else { Write-Host "[DryRun] 1) CREATE DATABASE IF NOT EXISTS ``$Database``" }
    Write-Host "[DryRun] 2) 维护 schema_migration_history 表并按顺序执行 $($Migrations.Count) 个迁移："
    foreach ($m in $Migrations) {
        Write-Host ("  - [{0}] {1} ({2}) sha256={3}" -f $m.Version, $m.RelPath, $m.Description, $m.Sha256.Substring(0, 12))
    }
    if ($WithSeed) { Write-Host "[DryRun] 3) 执行测试种子数据: docs/sql/init/02_seed_test_data.sql" }
    if ($WithBulkProducts) { Write-Host "[DryRun] 4) 执行 2000 条商品种子: docs/sql/seed_products.sql" }
    exit 0
}

$ResolvedMysql = (Get-Command $MysqlExe -ErrorAction Stop).Source
$OldMysqlPwd = $env:MYSQL_PWD
if ($null -ne $Password -and $Password -ne '') {
    $env:MYSQL_PWD = $Password
}

function Invoke-MysqlFile {
    param(
        [string]$SqlFile,
        [string]$DbName = '',
        [switch]$BatchRaw
    )
    $argList = @(
        "--host=$DbHost",
        "--port=$Port",
        "--user=$User",
        "--default-character-set=utf8mb4"
    )
    if ($BatchRaw) { $argList += @('-N', '-B') }
    if ($DbName) { $argList += $DbName }
    $quotedArgs = ($argList | ForEach-Object { '"' + ($_ -replace '"', '\"') + '"' }) -join ' '
    $cmdLine = '"{0}" {1} < "{2}"' -f $ResolvedMysql, $quotedArgs, $SqlFile
    $output = & cmd.exe /d /s /c $cmdLine 2>&1
    if ($LASTEXITCODE -ne 0) {
        $text = ($output | Out-String).Trim()
        throw "MySQL 执行失败 (exit=$LASTEXITCODE):`n$text"
    }
    return ($output | Out-String).Trim()
}

function Invoke-MysqlText {
    param(
        [string]$SqlText,
        [string]$DbName = '',
        [switch]$BatchRaw
    )
    $tmp = Join-Path $TempDir ('stmt-' + [guid]::NewGuid().ToString('N') + '.sql')
    [System.IO.File]::WriteAllText($tmp, $SqlText + "`n", $Utf8NoBom)
    try {
        return Invoke-MysqlFile -SqlFile $tmp -DbName $DbName -BatchRaw:$BatchRaw
    } finally {
        Remove-Item $tmp -Force -ErrorAction SilentlyContinue
    }
}

function Prepare-MigrationSql {
    param([string]$SourcePath, [string]$Version)
    $content = [System.IO.File]::ReadAllText($SourcePath, $Utf8NoBom)
    # 仅在临时副本中移除硬编码的 USE saleswithagent;，避免污染原文件或切错目标库
    $patched = [regex]::Replace($content, '(?im)^\s*USE\s+`?saleswithagent`?\s*;\s*$', '-- [init-db] stripped hardcoded USE saleswithagent;')
    $tmp = Join-Path $TempDir ("mig-${Version}-" + [guid]::NewGuid().ToString('N') + '.sql')
    [System.IO.File]::WriteAllText($tmp, $patched + "`n", $Utf8NoBom)
    return $tmp
}

$TempDir = Join-Path ([System.IO.Path]::GetTempPath()) ('swa-init-db-' + [guid]::NewGuid().ToString('N'))
New-Item -ItemType Directory -Path $TempDir -Force | Out-Null

try {
    Write-Host ">>> 准备数据库: ${DbHost}:${Port}/${Database}"
    if ($Reset) {
        Invoke-MysqlText -SqlText "DROP DATABASE IF EXISTS ``$Database``;" | Out-Null
    }
    Invoke-MysqlText -SqlText "CREATE DATABASE IF NOT EXISTS ``$Database`` DEFAULT CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_ai_ci;" | Out-Null

    $historyDdl = @"
CREATE TABLE IF NOT EXISTS schema_migration_history (
    version         VARCHAR(32)  NOT NULL COMMENT '迁移版本号',
    script_path     VARCHAR(255) NOT NULL COMMENT '相对仓库根目录路径',
    checksum_sha256 CHAR(64)     NOT NULL COMMENT '脚本 SHA-256 校验和',
    applied_at      DATETIME     NOT NULL DEFAULT CURRENT_TIMESTAMP,
    PRIMARY KEY (version)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci COMMENT='数据库版本迁移历史';
"@
    Invoke-MysqlText -SqlText $historyDdl -DbName $Database | Out-Null

    $appliedMap = @{}
    $existingRows = Invoke-MysqlText -SqlText "SELECT version, checksum_sha256 FROM schema_migration_history ORDER BY version;" -DbName $Database -BatchRaw
    if ($existingRows) {
        foreach ($row in ($existingRows -split "`r?`n")) {
            $cols = $row -split "`t"
            if ($cols.Count -ge 2) {
                $appliedMap[$cols[0].Trim()] = $cols[1].Trim().ToLowerInvariant()
            }
        }
    }

    $appliedCount = 0
    $skippedCount = 0
    foreach ($m in $Migrations) {
        if ($appliedMap.ContainsKey($m.Version)) {
            $recorded = $appliedMap[$m.Version]
            if ($recorded -ne $m.Sha256) {
                Write-Warning "版本 $($m.Version) ($($m.RelPath)) 校验和与历史记录不一致（已执行=$recorded，当前=$($m.Sha256)），已跳过。请新增迁移版本而非修改历史脚本。"
            } else {
                Write-Host "  [跳过] $($m.Version) $($m.RelPath) (已执行)"
            }
            $skippedCount++
            continue
        }
        Write-Host "  [执行] $($m.Version) $($m.RelPath) ..."
        $tmpSql = Prepare-MigrationSql -SourcePath $m.FullPath -Version $m.Version
        try {
            Invoke-MysqlFile -SqlFile $tmpSql -DbName $Database | Out-Null
        } finally {
            Remove-Item $tmpSql -Force -ErrorAction SilentlyContinue
        }
        $escPath = $m.RelPath.Replace("'", "''")
        Invoke-MysqlText -SqlText "INSERT INTO schema_migration_history (version, script_path, checksum_sha256) VALUES ('$($m.Version)', '$escPath', '$($m.Sha256)');" -DbName $Database | Out-Null
        $appliedCount++
    }

    if ($WithSeed) {
        if (-not (Test-Path $SeedFile)) { throw "未找到种子文件：$SeedFile" }
        Write-Host ">>> 执行测试种子数据: docs/sql/init/02_seed_test_data.sql"
        Invoke-MysqlFile -SqlFile $SeedFile -DbName $Database | Out-Null
    }

    if ($WithBulkProducts) {
        if (-not (Test-Path $BulkSeedFile)) { throw "未找到大商品目录种子：$BulkSeedFile" }
        $bulkMarker = Invoke-MysqlText -SqlText "SELECT COUNT(*) FROM schema_migration_history WHERE version = 'seed-products-2000';" -DbName $Database -BatchRaw
        if ([int]$bulkMarker -eq 0) {
            Write-Host ">>> 执行 2000 条商品种子: docs/sql/seed_products.sql"
            $bulkSha = (Get-FileHash -Path $BulkSeedFile -Algorithm SHA256).Hash.ToLowerInvariant()
            $tmpBulk = Prepare-MigrationSql -SourcePath $BulkSeedFile -Version 'seed-products-2000'
            try {
                Invoke-MysqlFile -SqlFile $tmpBulk -DbName $Database | Out-Null
            } finally {
                Remove-Item $tmpBulk -Force -ErrorAction SilentlyContinue
            }
            # 补齐新插入 2000 条商品的 description/detail 与 product_search_doc 投影
            $syncSearchSql = @"
UPDATE products
SET description = CONCAT(name, '｜', category, '｜规格：', spec)
WHERE description IS NULL OR TRIM(description) = '';
UPDATE products
SET detail = CONCAT('商品名称：', name, CHAR(10), '商品分类：', category, CHAR(10), '商品规格：', spec, CHAR(10), '商品说明：深星空在售商品，价格、库存与活动信息以页面展示为准。')
WHERE detail IS NULL OR TRIM(detail) = '';
INSERT INTO product_search_doc (product_id, name, category, spec, description, detail, price, sales, stock, updated_at)
SELECT id, name, category, spec, description, detail, price, sales, stock, NOW() FROM products
ON DUPLICATE KEY UPDATE name=VALUES(name), category=VALUES(category), spec=VALUES(spec), description=VALUES(description), detail=VALUES(detail), price=VALUES(price), sales=VALUES(sales), stock=VALUES(stock), updated_at=NOW();
"@
            Invoke-MysqlText -SqlText $syncSearchSql -DbName $Database | Out-Null
            Invoke-MysqlText -SqlText "INSERT INTO schema_migration_history (version, script_path, checksum_sha256) VALUES ('seed-products-2000', 'docs/sql/seed_products.sql', '$bulkSha');" -DbName $Database | Out-Null
        } else {
            Write-Host "  [跳过] seed-products-2000 (已执行)"
        }
    }

    $tableCount = Invoke-MysqlText -SqlText "SELECT COUNT(*) FROM information_schema.tables WHERE table_schema = DATABASE() AND table_type = 'BASE TABLE';" -DbName $Database -BatchRaw
    Write-Host ""
    Write-Host "初始化完成：库=$Database，表数量=$tableCount，本次执行=$appliedCount，跳过=$skippedCount"
    if ($WithSeed) {
        Write-Host "开发测试顾客账号：13800138000 / test123456（仅限本地开发/测试）"
        Write-Host "开发管理员账号：admin / admin123456（仅限本地开发/测试）"
    }
} finally {
    if ($null -eq $OldMysqlPwd) {
        Remove-Item Env:MYSQL_PWD -ErrorAction SilentlyContinue
    } else {
        $env:MYSQL_PWD = $OldMysqlPwd
    }
    Remove-Item $TempDir -Recurse -Force -ErrorAction SilentlyContinue
}
