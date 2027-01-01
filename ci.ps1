<#
.SYNOPSIS
    AiCompanion 发版前 CI 门禁（Windows PowerShell 原生版，无需 Git Bash）。

.DESCRIPTION
    执行与 .github/workflows/ci.yml 相同的 7 项检查（tools/ci_gate.py），
    任何一项失败都以非零码退出。tools/release.py 发版前也会跑同一门禁。

.PARAMETER Online
    允许联网拉依赖（CI 或首次运行用）。

.PARAMETER Help
    显示本脚本用法。

.EXAMPLE
    powershell -ExecutionPolicy Bypass -File ci.ps1
    powershell -ExecutionPolicy Bypass -File ci.ps1 -Online
#>
[CmdletBinding()]
param(
    [switch]$Online,
    [switch]$Help
)

$ErrorActionPreference = 'Stop'
$root = $PSScriptRoot
Set-Location -LiteralPath $root

# 保持 PowerShell 与 Python / Node / Cargo 子进程的 UTF-8 输出一致。
[Console]::OutputEncoding = [System.Text.Encoding]::UTF8
$OutputEncoding = [System.Text.Encoding]::UTF8
$env:PYTHONUTF8 = '1'
$env:PYTHONIOENCODING = 'utf-8'

if ($Help) {
    $inHelp = $false
    foreach ($line in (Get-Content -LiteralPath $PSCommandPath -Encoding UTF8)) {
        if ($line -match '^<#') { $inHelp = $true; continue }
        if ($inHelp -and $line -match '^#>') { break }
        if ($inHelp) { Write-Output $line }
    }
    exit 0
}

# PowerShell 5.1 在 ErrorActionPreference=Stop 下会把原生 stderr 当成终止错误。
function Invoke-Native([string]$Exe, [string[]]$CmdArgs, [switch]$Quiet) {
    $old = $ErrorActionPreference
    $ErrorActionPreference = 'Continue'
    try {
        if ($Quiet) { & $Exe @CmdArgs 2>$null | Out-Null }
        else { & $Exe @CmdArgs 2>&1 | Out-Host }
        return $LASTEXITCODE
    } finally {
        $ErrorActionPreference = $old
    }
}

# 启用仓库自带的提交钩子（.githooks/commit-msg）；未装 git 或非 git 目录时静默跳过。
if (Get-Command git -ErrorAction SilentlyContinue) {
    $null = Invoke-Native 'git' @('config', 'core.hooksPath', '.githooks') -Quiet
}

# JAVA_HOME 可能被误设成 ...\bin，自动纠正到 JDK 根目录。
if ($env:JAVA_HOME) {
    $javaHome = $env:JAVA_HOME
    if ((Split-Path -Leaf $javaHome) -ieq 'bin' -and
        (Test-Path -LiteralPath (Join-Path (Split-Path -Parent $javaHome) 'bin\java.exe'))) {
        $env:JAVA_HOME = Split-Path -Parent $javaHome
    }
}

# Windows 商店的 python3 可能只是占位存根，需实际执行一次。
$py = $null
foreach ($candidate in @('python3', 'python', 'py')) {
    $cmd = Get-Command $candidate -ErrorAction SilentlyContinue
    if ($cmd -and (Invoke-Native $cmd.Source @('-c', 'pass') -Quiet) -eq 0) {
        $py = $cmd.Source
        break
    }
}
if (-not $py) { throw '未找到可用 Python：装 Python 3 后重试' }

$gateArgs = @('tools/ci_gate.py')
if ($Online) { $gateArgs += '--online' }

$code = Invoke-Native $py $gateArgs
exit $code
