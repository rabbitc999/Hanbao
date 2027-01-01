<#
.SYNOPSIS
    AiCompanion 一键构建与打包（Windows PowerShell 原生版，无需 Git Bash）。

.DESCRIPTION
    按阶段构建插件 Lua 5.4 字节码、Android release APK、CLI release 二进制，
    最后把本次产出的 APK、CLI、整包 zip 与 SHA256SUMS.txt 汇总到 dist/。

    默认三种 APK 全打：全插件包、全插件无本机大模型包、全插件无 onnx 包（精简包仅 -Partial）；
    语音识别优先本地 SenseVoice（模型按需下载），不在 APK 内打包本地权重。

.PARAMETER SkipAndroid
    跳过插件与 Gradle，只构建 CLI。

.PARAMETER SkipCli
    跳过 Rust CLI，只构建 Android APK。

.PARAMETER Gate
    构建前先跑 tools/ci_gate.py。

.PARAMETER Online
    cargo 不加 --offline。

.PARAMETER AllPlugin
    只打全插件包。

.PARAMETER Partial
    只打精简包。

.PARAMETER NoLlm
    只打全插件 · 无本机大模型包（不带 llama.cpp 原生库）。

.PARAMETER NoOnnx
    只打全插件 · 无 onnx 包（不含 onnx 语音与 llama.cpp 原生库）。

.EXAMPLE
    powershell -ExecutionPolicy Bypass -File build.ps1
    powershell -ExecutionPolicy Bypass -File build.ps1 -AllPlugin
    powershell -ExecutionPolicy Bypass -File build.ps1 -NoLlm
    powershell -ExecutionPolicy Bypass -File build.ps1 -NoOnnx
    powershell -ExecutionPolicy Bypass -File build.ps1 -Gate
    powershell -ExecutionPolicy Bypass -File build.ps1 -SkipAndroid
#>
[CmdletBinding()]
param(
    [switch] $SkipAndroid,
    [switch] $SkipCli,
    [switch] $Gate,
    [switch] $Online,
    [switch] $AllPlugin,
    [switch] $Partial,
    [switch] $NoLlm,
    [switch] $NoOnnx,
    [Parameter(ValueFromRemainingArguments = $true)]
    [string[]] $Extra = @()
)

$ErrorActionPreference = 'Stop'
[Console]::OutputEncoding = [System.Text.Encoding]::UTF8
$root = $PSScriptRoot
Set-Location -LiteralPath $root

# 启用仓库自带的提交钩子（.githooks/commit-msg）；未装 git 或非 git 目录时静默跳过。
try { & git config core.hooksPath .githooks 2>$null | Out-Null } catch { }

foreach ($arg in $Extra) {
    switch ($arg) {
        '--all-plugin'  { $AllPlugin = $true; continue }
        '--partial'     { $Partial = $true; continue }
        '--no-llm'      { $NoLlm = $true; continue }
        '--no-onnx'     { $NoOnnx = $true; continue }
        '--gate'        { $Gate = $true; continue }
        '--skip-android'{ $SkipAndroid = $true; continue }
        '--skip-cli'    { $SkipCli = $true; continue }
        '--online'      { $Online = $true; continue }
        '-h'            { Write-Host (Get-Help $PSCommandPath).Description; exit 0 }
        '--help'        { Write-Host (Get-Help $PSCommandPath).Description; exit 0 }
        default         { throw "未知参数：$arg（用 -Help 看用法）" }
    }
}

function Have([string] $name) {
    return $null -ne (Get-Command $name -ErrorAction SilentlyContinue)
}

function Find-Python {
    foreach ($candidate in @('python3', 'python', 'py')) {
        if (-not (Have $candidate)) { continue }
        try {
            & $candidate -c 'pass' 2>$null
            if ($LASTEXITCODE -eq 0) { return $candidate }
        } catch { continue }
    }
    throw '未找到可用 Python：装 Python 3 后重试'
}

function Resolve-JavaHome {
    $raw = $env:JAVA_HOME
    if ($raw) {
        if (Test-Path -LiteralPath (Join-Path $raw 'bin\java.exe')) { return $raw }
        $parent = Split-Path -Parent $raw
        if ((Split-Path -Leaf $raw) -ieq 'bin' -and (Test-Path -LiteralPath (Join-Path $parent 'bin\java.exe'))) {
            return $parent
        }
        throw "JAVA_HOME 无效：$raw（应指向 JDK 根目录，不是 bin）"
    }
    if (Have 'java') {
        $bin = (Get-Command java).Source
        return (Split-Path -Parent (Split-Path -Parent $bin))
    }
    foreach ($base in @('C:\Program Files\Java', 'C:\Program Files\Android\Android Studio\jbr', 'C:\Program Files\Eclipse Adoptium')) {
        if (Test-Path -LiteralPath (Join-Path $base 'bin\java.exe')) { return $base }
        if (Test-Path -LiteralPath $base) {
            $jdk = Get-ChildItem -LiteralPath $base -Directory -Filter 'jdk-*' -ErrorAction SilentlyContinue |
                Where-Object { Test-Path -LiteralPath (Join-Path $_.FullName 'bin\java.exe') } | Select-Object -First 1
            if ($jdk) { return $jdk.FullName }
        }
    }
    return $null
}

# ---- 环境检测 ----
$py = Find-Python
$versionText = Get-Content -LiteralPath (Join-Path $root 'app\build.gradle.kts') -Raw -Encoding UTF8
$versionMatch = [regex]::Match($versionText, 'versionName\s*=\s*"([^"]+)"')
if (-not $versionMatch.Success) { throw 'app/build.gradle.kts 缺少 versionName' }
$version = $versionMatch.Groups[1].Value
$os = 'win64'
$arch = if ($env:PROCESSOR_ARCHITECTURE -match 'ARM64') { 'arm64' } else { 'amd64' }

# 三种全插件口径：全插件、全插件无 LLM、全插件无 ONNX；点了哪个只打哪个，都不点三种全打
# （精简包只有显式 -Partial 才构建）
$buildPartial = $false
$buildAll = $true
$buildNoLlm = $true
$buildNoOnnx = $true
if ($AllPlugin -or $Partial -or $NoLlm -or $NoOnnx) {
    $buildPartial = [bool]$Partial
    $buildAll = [bool]$AllPlugin
    $buildNoLlm = [bool]$NoLlm
    $buildNoOnnx = [bool]$NoOnnx
}
$variantCount = @($buildPartial, $buildAll, $buildNoLlm, $buildNoOnnx | Where-Object { $_ }).Count
$bundleSuffix = ''
if ($variantCount -eq 1) {
    if ($buildAll) { $bundleSuffix = '-all-plugin' }
    if ($buildNoLlm) { $bundleSuffix = '-all-plugin-no-llm' }
    if ($buildNoOnnx) { $bundleSuffix = '-all-plugin-no-onnx' }
}

$dist = Join-Path $root 'dist'
New-Item -ItemType Directory -Path $dist -Force | Out-Null
# 只清理本脚本管理的旧产物，避免误删用户放在 dist/ 里的其它文件。
Get-ChildItem -LiteralPath $dist -File |
    Where-Object { $_.Name -like 'Hanbao-*.apk' -or $_.Name -like 'Hanbao-*-bundle-*.zip' -or $_.Name -like 'Companion-*.apk' -or $_.Name -like 'Companion-*-bundle-*.zip' -or $_.Name -like 'AiCompanion-*.apk' -or $_.Name -like 'AiCompanion-*-bundle-*.zip' -or $_.Name -like 'hanbao-cli-*' -or $_.Name -eq 'SHA256SUMS.txt' } |
    Remove-Item -Force

Write-Host "版本：$version  平台：$os-$arch  口径：partial=$buildPartial all-plugin=$buildAll no-llm=$buildNoLlm no-onnx=$buildNoOnnx"

$javaHome = Resolve-JavaHome
if ($javaHome) { $env:JAVA_HOME = $javaHome }
elseif (-not $SkipAndroid) { throw '未找到可用 JDK：设置 JAVA_HOME 为 JDK 根目录' }

# ---- 可选 CI 门禁 ----
if ($Gate) {
    Write-Host '== 0/4 CI 门禁 =='
    if ($Online) { & $py tools/ci_gate.py --online } else { & $py tools/ci_gate.py }
    if ($LASTEXITCODE -ne 0) { throw "CI 门禁失败（退出码 $LASTEXITCODE）" }
}

# ---- 提示词同步：仓库根 prompt/ -> Android 与 CLI 两端 ----
Write-Host '== 同步提示词 =='
& $py tools/sync_prompts.py
if ($LASTEXITCODE -ne 0) { throw "提示词同步失败（退出码 $LASTEXITCODE）" }

try {
    # ---- 1/4 插件字节码（随 APK 打包） ----
    if (-not $SkipAndroid) {
        Write-Host '== 1/4 构建插件 =='
        $luac = Join-Path $root 'android-lua\target\release\luac54.exe'
        if (-not (Test-Path -LiteralPath $luac)) {
            Write-Host '未找到 luac54，尝试从 android-lua 构建……'
            Push-Location (Join-Path $root 'android-lua')
            try { cargo build --release --bin luac54; if ($LASTEXITCODE -ne 0) { throw 'luac54 构建失败' } }
            finally { Pop-Location }
        }
    } else {
        Write-Host '== 1/4 跳过插件（-SkipAndroid）=='
    }

    # ---- 2/4 Android release APK（按口径分别打包） ----
    if (-not $SkipAndroid) {
        Write-Host '== 2/4 构建 Android release APK =='
        $gradlew = Join-Path $root 'gradlew.bat'
        $apkSrc = Join-Path $root 'app\build\outputs\apk\release\app-release.apk'

        function Copy-Apk([string] $label, [string] $name, [string] $scope, [string[]] $gradleArgs = @()) {
            Write-Host "-- 构建 $label --"
            & $gradlew :app:assembleRelease --console=plain @gradleArgs
            if ($LASTEXITCODE -ne 0) { throw "Gradle 构建失败（退出码 $LASTEXITCODE）" }
            if (-not (Test-Path -LiteralPath $apkSrc)) { throw "未找到 APK：$apkSrc" }
            $dest = Join-Path $dist $name
            Copy-Item -LiteralPath $apkSrc -Destination $dest -Force
            # 校验包内插件资产确为完整 release 形态，杜绝半截目录混进分发包
            & $py tools/check_apk_plugins.py $dest $scope
            if ($LASTEXITCODE -ne 0) { throw "APK 插件资产校验失败：$dest" }
            Write-Host "已产出：$dest"
        }

        if ($buildPartial) {
            & $py tools/build_plugins.py release
            if ($LASTEXITCODE -ne 0) { throw "插件构建失败（退出码 $LASTEXITCODE）" }
            Copy-Apk '精简包' "Hanbao-$version.apk" '--slim'
        }
        if ($buildAll) {
            & $py tools/build_plugins.py release --all-plugin
            if ($LASTEXITCODE -ne 0) { throw "插件构建失败（退出码 $LASTEXITCODE）" }
            Copy-Apk '全插件包' "Hanbao-$version-all-plugin.apk" '--all-plugin'
        }
        if ($buildNoLlm) {
            & $py tools/build_plugins.py release --all-plugin
            if ($LASTEXITCODE -ne 0) { throw "插件构建失败（退出码 $LASTEXITCODE）" }
            Copy-Apk '全插件包（无本机大模型）' "Hanbao-$version-all-plugin-no-llm.apk" '--all-plugin' @('-PexcludeLlm=true')
        }
        if ($buildNoOnnx) {
            & $py tools/build_plugins.py release --all-plugin
            if ($LASTEXITCODE -ne 0) { throw "插件构建失败（退出码 $LASTEXITCODE）" }
            Copy-Apk '全插件包（无 onnx 与 LLM）' "Hanbao-$version-all-plugin-no-onnx.apk" '--all-plugin' @('-PexcludeOnnx=true')
        }
    } else {
        Write-Host '== 2/4 跳过 Android APK（-SkipAndroid）=='
    }

    # ---- 3/4 CLI release 二进制 ----
    if (-not $SkipCli) {
        Write-Host '== 3/4 构建 CLI release =='
        if ($Online) { & $py tools/build_cli.py --release --online } else { & $py tools/build_cli.py --release }
        if ($LASTEXITCODE -ne 0) { throw "CLI 构建失败（退出码 $LASTEXITCODE）" }
        $cliSrc = Join-Path $root 'cli\target\release\hanbao-cli.exe'
        if (-not (Test-Path -LiteralPath $cliSrc)) { throw "未找到 CLI：$cliSrc" }
        $cliOut = Join-Path $dist "hanbao-cli-$os-$arch.exe"
        Copy-Item -LiteralPath $cliSrc -Destination $cliOut -Force
        Write-Host "已产出：$cliOut"
    } else {
        Write-Host '== 3/4 跳过 CLI（-SkipCli）=='
    }

    # ---- 4/4 打包与校验清单 ----
    Write-Host '== 4/4 打包 =='
    $loose = @(Get-ChildItem -LiteralPath $dist -File |
        Where-Object { $_.Name -ne 'SHA256SUMS.txt' } | Sort-Object Name)
    $sumsFile = Join-Path $dist 'SHA256SUMS.txt'
    $lines = foreach ($f in $loose) {
        '{0}  {1}' -f (Get-FileHash -LiteralPath $f.FullName -Algorithm SHA256).Hash.ToLowerInvariant(), $f.Name
    }
    [System.IO.File]::WriteAllText($sumsFile, (($lines -join "`n") + "`n"), (New-Object System.Text.UTF8Encoding($false)))

    Add-Type -AssemblyName System.IO.Compression
    Add-Type -AssemblyName System.IO.Compression.FileSystem
    $bundle = Join-Path $dist "Hanbao-$version$bundleSuffix-bundle-$os-$arch.zip"
    if (Test-Path -LiteralPath $bundle) { Remove-Item -LiteralPath $bundle -Force }
    $zip = [System.IO.Compression.ZipFile]::Open($bundle, [System.IO.Compression.ZipArchiveMode]::Create)
    try {
        foreach ($f in $loose) {
            [void][System.IO.Compression.ZipFileExtensions]::CreateEntryFromFile($zip, $f.FullName, $f.Name)
        }
        [void][System.IO.Compression.ZipFileExtensions]::CreateEntryFromFile($zip, $sumsFile, 'SHA256SUMS.txt')
        foreach ($rel in @('README.md', 'LEGAL.md', 'LICENSE', 'cli\config.example.toml')) {
            $src = Join-Path $root $rel
            if (Test-Path -LiteralPath $src) {
                [void][System.IO.Compression.ZipFileExtensions]::CreateEntryFromFile($zip, $src, ($rel -replace '\\', '/'))
            }
        }
    } finally {
        $zip.Dispose()
    }
    Write-Host "已产出：$bundle"
    Write-Host "已产出：$sumsFile"
    Write-Host ''
    Write-Host '== 产物清单 =='
    Get-ChildItem -LiteralPath $dist -File | Sort-Object Name | Format-Table Name, Length, LastWriteTime -AutoSize
} finally {
    # 临时切到精简包的字节码不留在工作区，避免污染平时的 Gradle 构建
    if (-not $SkipAndroid) {
        & $py tools/build_plugins.py release 2>$null | Out-Null
    }
}
