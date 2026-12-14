# SafeLedger 本地启动脚本
# 需要先完成: JDK 25 (D:\jdk), PostgreSQL 17, Maven, 数据库初始化
# 用法:  PowerShell -ExecutionPolicy Bypass -File run-all.ps1

$ErrorActionPreference = "Continue"

# ---- 环境 ----
$env:JAVA_HOME = "D:\jdk"
$env:PATH = "$env:JAVA_HOME\bin;E:\apache-maven-3.9.4\bin;$env:PATH"

# ---- 数据库 ----
$env:BANK_DB_URL = "jdbc:postgresql://127.0.0.1:5432/safeledger_bank"
$env:BANK_DB_USERNAME = "safeledger"
$env:BANK_DB_PASSWORD = "safeledger"
$env:MCP_DB_URL = "jdbc:postgresql://127.0.0.1:5432/safeledger_mcp"
$env:MCP_DB_USERNAME = "safeledger"
$env:MCP_DB_PASSWORD = "safeledger"

# ---- 内部服务 URL ----
$env:BANK_API_URL = "http://localhost:8081"
$env:MCP_SERVER_URL = "http://localhost:8082"

# ---- Identity ----
$env:IDENTITY_HMAC_SECRET = "REMOVED_HMAC_SECRET`$9"

# ---- 大模型 ----
$env:SAFELEDGER_CHAT_MODEL = "anthropic"
$env:ANTHROPIC_API_KEY = "sk-ant-put-your-key-here"  # 👈 替换成你的 API Key
$env:ANTHROPIC_MODEL = "claude-haiku-5-5"
$env:BEDROCK_GUARDRAIL_ENABLED = "false"

# ---- 其他 ----
$env:BANK_TIMEZONE = "Asia/Kolkata"
$env:MODEL_PRICE_INPUT = "0.10"
$env:MODEL_PRICE_OUTPUT = "0.50"

Write-Host "========================================" -ForegroundColor Cyan
Write-Host " SafeLedger 本地启动" -ForegroundColor Cyan
Write-Host " 1. mock-bank-api    :8081" -ForegroundColor Yellow
Write-Host " 2. bank-mcp-server  :8082" -ForegroundColor Yellow
Write-Host " 3. agent-service    :8080" -ForegroundColor Yellow
Write-Host "========================================" -ForegroundColor Cyan

# ---- 1. 启动 mock-bank-api ----
Write-Host "`n>>> Starting mock-bank-api..." -ForegroundColor Green
Push-Location "$PSScriptRoot\mock-bank-api"
$proc1 = Start-Process -FilePath "java" -ArgumentList `
    "-jar", "target\mock-bank-api-0.1.0-SNAPSHOT.jar" `
    -NoNewWindow -PassThru -RedirectStandardOutput "$env:TEMP\bank-api.log" -RedirectStandardError "$env:TEMP\bank-api.err.log"
Pop-Location
Write-Host "    PID: $($proc1.Id)" -ForegroundColor Gray

# 等它起来
Write-Host "    Waiting for :8081..." -ForegroundColor Gray
$ready = $false
for ($i = 0; $i -lt 60; $i++) {
    try {
        $r = Invoke-WebRequest -Uri "http://localhost:8081/actuator/health" -UseBasicParsing -TimeoutSec 3 -ErrorAction Stop
        if ($r.Content -match '"UP"') { $ready = $true; break }
    } catch { }
    Start-Sleep -Seconds 2
}
if ($ready) { Write-Host "    ✅ mock-bank-api UP" -ForegroundColor Green }
else { Write-Host "    ⚠️  mock-bank-api not ready (check $env:TEMP\bank-api.err.log)" -ForegroundColor Red }

# ---- 2. 启动 bank-mcp-server ----
Write-Host "`n>>> Starting bank-mcp-server..." -ForegroundColor Green
Push-Location "$PSScriptRoot\bank-mcp-server"
$proc2 = Start-Process -FilePath "java" -ArgumentList `
    "-jar", "target\bank-mcp-server-0.1.0-SNAPSHOT.jar" `
    -NoNewWindow -PassThru -RedirectStandardOutput "$env:TEMP\mcp.log" -RedirectStandardError "$env:TEMP\mcp.err.log"
Pop-Location
Write-Host "    PID: $($proc2.Id)" -ForegroundColor Gray

Write-Host "    Waiting for :8082..." -ForegroundColor Gray
$ready = $false
for ($i = 0; $i -lt 60; $i++) {
    try {
        $r = Invoke-WebRequest -Uri "http://localhost:8082/actuator/health" -UseBasicParsing -TimeoutSec 3 -ErrorAction Stop
        if ($r.Content -match '"UP"') { $ready = $true; break }
    } catch { }
    Start-Sleep -Seconds 2
}
if ($ready) { Write-Host "    ✅ bank-mcp-server UP" -ForegroundColor Green }
else { Write-Host "    ⚠️  bank-mcp-server not ready (check $env:TEMP\mcp.err.log)" -ForegroundColor Red }

# ---- 3. 启动 agent-service ----
Write-Host "`n>>> Starting agent-service..." -ForegroundColor Green
Push-Location "$PSScriptRoot\agent-service"
$proc3 = Start-Process -FilePath "java" -ArgumentList `
    "-jar", "target\agent-service-0.1.0-SNAPSHOT.jar" `
    -NoNewWindow -PassThru -RedirectStandardOutput "$env:TEMP\agent.log" -RedirectStandardError "$env:TEMP\agent.err.log"
Pop-Location
Write-Host "    PID: $($proc3.Id)" -ForegroundColor Gray

Write-Host "    Waiting for :8080..." -ForegroundColor Gray
$ready = $false
for ($i = 0; $i -lt 90; $i++) {
    try {
        $r = Invoke-WebRequest -Uri "http://localhost:8080/actuator/health" -UseBasicParsing -TimeoutSec 3 -ErrorAction Stop
        if ($r.Content -match '"UP"') { $ready = $true; break }
    } catch { }
    Start-Sleep -Seconds 2
}
if ($ready) { Write-Host "    ✅ agent-service UP" -ForegroundColor Green }
else { Write-Host "    ⚠️  agent-service not ready (check $env:TEMP\agent.err.log)" -ForegroundColor Red }

Write-Host "`n========================================" -ForegroundColor Cyan
Write-Host " Done! Open http://localhost:8080" -ForegroundColor Cyan
Write-Host "========================================" -ForegroundColor Cyan
Write-Host "Logs: $env:TEMP\bank-api.err.log, mcp.err.log, agent.err.log" -ForegroundColor Gray
