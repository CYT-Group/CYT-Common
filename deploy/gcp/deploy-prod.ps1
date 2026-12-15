# CYT-Common 生产发布（Windows 手动执行，不依赖 Jenkins）
# 预演： powershell -ExecutionPolicy Bypass -File deploy/gcp/deploy-prod.ps1
# 发布： powershell -ExecutionPolicy Bypass -File deploy/gcp/deploy-prod.ps1 -Release
param([switch]$Release)

$ErrorActionPreference = 'Stop'
Set-Location (Join-Path $PSScriptRoot '..\..')

$sha = (git rev-parse HEAD).Trim()
git diff --quiet HEAD --
if ($Release -and $LASTEXITCODE -ne 0) {
  throw "正式发布需要干净的检出（git diff HEAD 为空），当前 SHA: $sha"
}

# 线上 REDIS_URL 与 maxScale=20 必须显式带上，否则 cloudbuild 默认值会把并发砍到 1。
$deployArgs = @(
  'deploy/gcp/deploy.py',
  '--project', 'cyt-digital',
  '--region', 'us-central1',
  '--service', 'cyt-common',
  '--preserve-access',
  '--secret-bindings-file', 'deploy/gcp/docusign-prod-secrets.json',
  '--env', 'DOCUSIGN_PUBSUB_TOPIC=projects/cyt-digital/topics/cyt-docusign-events',
  '--service-account', '634741927064-compute@developer.gserviceaccount.com',
  '--db-url-secret', 'PORTAL_OA_JDBC_URL:1',
  '--db-user-secret', 'PORTAL_OA_DB_USERNAME:1',
  '--db-password-secret', 'PORTAL_OA_DB_PASSWORD:1',
  '--admin-password-secret', 'COMMON_API-ADMIN_PASSWORD:1',
  '--admin-jwt-secret', 'CYT_COMMON_ADMIN_JWT_SECRET:1',
  '--credential-master-key-secret', 'CYT_COMMON_CREDENTIAL_MASTER_KEY:1',
  '--redis-secret', 'REDIS_URL:1',
  '--max-instances', '20'
)
if (-not $Release) { $deployArgs += '--dry-run' }

Write-Host "Production release checkout: $sha" -ForegroundColor Cyan
Write-Host ("python " + ($deployArgs -join ' ')) -ForegroundColor DarkGray
& python @deployArgs
exit $LASTEXITCODE
