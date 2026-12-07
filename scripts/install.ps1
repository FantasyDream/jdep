#Requires -Version 5.1

$ErrorActionPreference = 'Stop'
$ProgressPreference = 'SilentlyContinue'

$repo = if ($env:JDEP_REPOSITORY) { $env:JDEP_REPOSITORY } else { 'FantasyDream/jdep' }
$installDir = if ($env:JDEP_INSTALL_DIR) {
    $env:JDEP_INSTALL_DIR
} else {
    Join-Path $env:LOCALAPPDATA 'JDep\bin'
}

if (-not [Environment]::Is64BitOperatingSystem) {
    throw 'JDep prebuilt binaries require 64-bit Windows.'
}

$architecture = if ($env:PROCESSOR_ARCHITEW6432) {
    $env:PROCESSOR_ARCHITEW6432
} else {
    $env:PROCESSOR_ARCHITECTURE
}
if ($architecture -ne 'AMD64') {
    throw 'The prebuilt Windows binary requires Windows x64.'
}

if ($env:JDEP_VERSION) {
    $tag = if ($env:JDEP_VERSION.StartsWith('v')) {
        $env:JDEP_VERSION
    } else {
        "v$($env:JDEP_VERSION)"
    }
} else {
    $headers = @{
        'Accept' = 'application/vnd.github+json'
        'User-Agent' = 'jdep-installer'
    }
    $release = Invoke-RestMethod `
        -Uri "https://api.github.com/repos/$repo/releases/latest" `
        -Headers $headers
    $tag = $release.tag_name
}

if (-not $tag) {
    throw 'Could not determine the JDep release version.'
}

$version = $tag.TrimStart('v')
$asset = "jdep-$version-windows-x64.exe"
$checksumAsset = 'SHA256SUMS-windows-x64'
$baseUrl = "https://github.com/$repo/releases/download/$tag"
$tmpDir = Join-Path ([System.IO.Path]::GetTempPath()) "jdep-install-$([guid]::NewGuid().ToString('N'))"
$binaryPath = Join-Path $tmpDir $asset
$checksumPath = Join-Path $tmpDir $checksumAsset

New-Item -ItemType Directory -Path $tmpDir | Out-Null
try {
    Write-Host "Downloading JDep $version..."
    Invoke-WebRequest `
        -Uri "$baseUrl/$asset" `
        -OutFile $binaryPath `
        -UseBasicParsing
    Invoke-WebRequest `
        -Uri "$baseUrl/$checksumAsset" `
        -OutFile $checksumPath `
        -UseBasicParsing

    $checksumLine = Get-Content -LiteralPath $checksumPath |
        Where-Object { $_ -match ('^[0-9a-fA-F]{64}\s+' + [regex]::Escape($asset) + '$') } |
        Select-Object -First 1
    if (-not $checksumLine) {
        throw "$checksumAsset does not contain $asset."
    }

    $expected = ($checksumLine -split '\s+', 2)[0].ToLowerInvariant()
    $actual = (Get-FileHash -LiteralPath $binaryPath -Algorithm SHA256).Hash.ToLowerInvariant()
    if ($actual -ne $expected) {
        throw "Checksum verification failed for $asset."
    }

    New-Item -ItemType Directory -Path $installDir -Force | Out-Null
    $targetPath = Join-Path $installDir 'jdep.exe'
    Copy-Item -LiteralPath $binaryPath -Destination $targetPath -Force

    $normalizedInstallDir = $installDir.TrimEnd('\')
    $processPath = [Environment]::GetEnvironmentVariable('Path', 'Process')
    $processEntries = @(
        $processPath -split ';' |
            Where-Object { -not [string]::IsNullOrWhiteSpace($_) }
    )
    $onProcessPath = @(
        $processEntries |
            Where-Object { $_.TrimEnd('\') -ieq $normalizedInstallDir }
    ).Count -gt 0
    if (-not $onProcessPath) {
        [Environment]::SetEnvironmentVariable(
            'Path',
            "$installDir;$processPath",
            'Process'
        )
    }

    $userPath = [Environment]::GetEnvironmentVariable('Path', 'User')
    $userEntries = @(
        $userPath -split ';' |
            Where-Object { -not [string]::IsNullOrWhiteSpace($_) }
    )
    $onUserPath = @(
        $userEntries |
            Where-Object { $_.TrimEnd('\') -ieq $normalizedInstallDir }
    ).Count -gt 0
    if (-not $onUserPath) {
        $newUserPath = if ([string]::IsNullOrWhiteSpace($userPath)) {
            $installDir
        } else {
            "$($userPath.TrimEnd(';'));$installDir"
        }
        [Environment]::SetEnvironmentVariable('Path', $newUserPath, 'User')
    }

    Write-Host "Installed JDep $version to $targetPath"
    & $targetPath --version
    Write-Host ''
    Write-Host 'Open a new terminal, then run: jdep setup'
} finally {
    Remove-Item -LiteralPath $tmpDir -Recurse -Force -ErrorAction SilentlyContinue
}
