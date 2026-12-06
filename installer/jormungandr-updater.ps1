param(
    [int]$PidToWait = 0,
    [Parameter(Mandatory = $true)]
    [string]$TargetDir,
    [Parameter(Mandatory = $true)]
    [string]$StagingDir,
    [string]$RelaunchCmd
)

$ErrorActionPreference = "Stop"
$Utf8NoBom = New-Object System.Text.UTF8Encoding($false)

function Write-Utf8NoBom {
    param([string]$Path, [string]$Content)
    $parent = Split-Path $Path -Parent
    if ($parent -and -not (Test-Path $parent)) {
        New-Item -ItemType Directory -Path $parent -Force | Out-Null
    }
    [System.IO.File]::WriteAllText($Path, $Content, $Utf8NoBom)
}

function Resolve-ContainedPath {
    param(
        [string]$BaseDirCanonical,
        [string]$RelativePath
    )
    if ([string]::IsNullOrWhiteSpace($RelativePath)) {
        throw "Empty relative path in update manifest."
    }
    if ([System.IO.Path]::IsPathRooted($RelativePath)) {
        throw "Security violation: rooted path '$RelativePath' is not allowed in update manifest."
    }
    $normalized = $RelativePath.Replace('/', '\')
    $segments = $normalized.Split('\', [System.StringSplitOptions]::RemoveEmptyEntries)
    if ($segments -contains "..") {
        throw "Security violation: parent traversal '..' in '$RelativePath'."
    }
    $combined = [System.IO.Path]::GetFullPath((Join-Path $BaseDirCanonical $normalized))
    if (-not $combined.StartsWith($BaseDirCanonical, [System.StringComparison]::OrdinalIgnoreCase)) {
        throw "Security violation: resolved path '$combined' escapes target directory '$BaseDirCanonical'."
    }
    return $combined
}

Write-Host "============================================================" -ForegroundColor Cyan
Write-Host "  Jörmungandr Smart Delta Auto-Updater" -ForegroundColor Cyan
Write-Host "============================================================" -ForegroundColor Cyan

if (-not (Test-Path $TargetDir)) {
    throw "Target directory does not exist: $TargetDir"
}
if (-not (Test-Path $StagingDir)) {
    throw "Staging directory does not exist: $StagingDir"
}

$CanonicalTarget = ([System.IO.Path]::GetFullPath((Resolve-Path $TargetDir).Path)).TrimEnd('\') + '\'
$CanonicalStaging = ([System.IO.Path]::GetFullPath((Resolve-Path $StagingDir).Path)).TrimEnd('\') + '\'

# 1. Wait for parent IDE process to terminate
if ($PidToWait -gt 0) {
    Write-Host "Waiting for Jörmungandr (PID: $PidToWait) to release files..." -ForegroundColor Yellow
    $maxWaitSec = 45
    $waited = 0.0
    while ($waited -lt $maxWaitSec) {
        $proc = Get-Process -Id $PidToWait -ErrorAction SilentlyContinue
        if (-not $proc) {
            break
        }
        Start-Sleep -Milliseconds 500
        $waited += 0.5
    }
    Start-Sleep -Seconds 1
}

$backupDir = Join-Path $CanonicalStaging "backup"
New-Item -ItemType Directory -Path $backupDir -Force | Out-Null
$createdTargets = New-Object System.Collections.Generic.List[string]

$updateSucceeded = $true
$newVersion = $null

try {
    # 1.5 Verify SHA-256 sidecar checksums if present
    $shaFiles = Get-ChildItem -Path $CanonicalStaging -Filter "*.sha256" -Recurse -ErrorAction SilentlyContinue
    foreach ($sf in $shaFiles) {
        $content = (Get-Content $sf.FullName -Raw).Trim()
        $expectedHash = ($content -split '\s+')[0].Trim().ToLowerInvariant()
        $targetFile = $sf.FullName.Substring(0, $sf.FullName.Length - 7)
        if (Test-Path $targetFile) {
            Write-Host "Verifying SHA-256 integrity: $(Split-Path $targetFile -Leaf)..." -ForegroundColor Yellow
            $actualHash = (Get-FileHash -Path $targetFile -Algorithm SHA256).Hash.ToLowerInvariant()
            if ($actualHash -ne $expectedHash) {
                throw "CRITICAL: SHA-256 mismatch for $targetFile! Expected: $expectedHash, Actual: $actualHash"
            }
            Write-Host "[OK] SHA-256 verified successfully: $expectedHash" -ForegroundColor Green
        }
    }

    # 2. Inspect patch-plan.json (Delta Patch workflow)
    $patchPlanFile = Join-Path $CanonicalStaging "patch-plan.json"
    if (Test-Path $patchPlanFile) {
        Write-Host "Loading patch plan: $patchPlanFile" -ForegroundColor Green
        $plan = Get-Content $patchPlanFile -Raw -Encoding UTF8 | ConvertFrom-Json
        $newVersion = $plan.toVersion

        $filesDir = Join-Path $CanonicalStaging "files"
        $canonicalFilesDir = if (Test-Path $filesDir) {
            ([System.IO.Path]::GetFullPath($filesDir)).TrimEnd('\') + '\'
        } else {
            $null
        }

        # Validate paths & SHA-256 hashes BEFORE mutating TargetDir
        Write-Host "Validating update manifest paths and SHA-256 digests..." -ForegroundColor Yellow
        $plannedUpdates = @()
        if ($plan.files) {
            foreach ($f in $plan.files) {
                $rel = [string]$f.path
                $destPath = Resolve-ContainedPath -BaseDirCanonical $CanonicalTarget -RelativePath $rel
                if (-not $canonicalFilesDir) {
                    throw "Missing staging files directory for planned file '$rel'."
                }
                $srcPath = Resolve-ContainedPath -BaseDirCanonical $canonicalFilesDir -RelativePath $rel
                if (-not (Test-Path $srcPath)) {
                    throw "Staged update file missing: $rel"
                }
                $expectedFileHash = ([string]$f.sha256).Trim().ToLowerInvariant()
                if (-not $expectedFileHash) {
                    throw "Missing SHA-256 digest in patch-plan.json for '$rel'."
                }
                $actualFileHash = (Get-FileHash -Path $srcPath -Algorithm SHA256).Hash.ToLowerInvariant()
                if ($actualFileHash -ne $expectedFileHash) {
                    throw "CRITICAL: SHA-256 mismatch for staged file '$rel'! Expected: $expectedFileHash, Actual: $actualFileHash"
                }
                $plannedUpdates += [PSCustomObject]@{
                    RelativePath = $rel
                    SourcePath   = $srcPath
                    TargetPath   = $destPath
                }
            }
        }

        $plannedDeletions = @()
        if ($plan.deletions) {
            foreach ($relDel in $plan.deletions) {
                $delStr = [string]$relDel
                $delPath = Resolve-ContainedPath -BaseDirCanonical $CanonicalTarget -RelativePath $delStr
                $plannedDeletions += [PSCustomObject]@{
                    RelativePath = $delStr
                    TargetPath   = $delPath
                }
            }
        }

        # Snapshot files scheduled for modification or deletion
        Write-Host "Creating pre-update backup snapshot..." -ForegroundColor DarkGray
        foreach ($u in $plannedUpdates) {
            if (Test-Path $u.TargetPath) {
                $bakDest = Resolve-ContainedPath -BaseDirCanonical $backupDir -RelativePath $u.RelativePath
                New-Item -ItemType Directory -Path (Split-Path $bakDest -Parent) -Force | Out-Null
                Copy-Item -Path $u.TargetPath -Destination $bakDest -Force
            }
        }
        foreach ($d in $plannedDeletions) {
            if (Test-Path $d.TargetPath) {
                $bakDest = Resolve-ContainedPath -BaseDirCanonical $backupDir -RelativePath $d.RelativePath
                New-Item -ItemType Directory -Path (Split-Path $bakDest -Parent) -Force | Out-Null
                Copy-Item -Path $d.TargetPath -Destination $bakDest -Recurse -Force
                Write-Host "[-] Deleting obsolete file: $($d.RelativePath)" -ForegroundColor DarkGray
                Remove-Item -Path $d.TargetPath -Force -Recurse
            }
        }

        # Apply validated delta file updates
        Write-Host "Applying verified delta file updates to $TargetDir..." -ForegroundColor Yellow
        foreach ($u in $plannedUpdates) {
            $isNewFile = -not (Test-Path $u.TargetPath)
            $parentDir = Split-Path $u.TargetPath -Parent
            if ($parentDir -and -not (Test-Path $parentDir)) {
                New-Item -ItemType Directory -Path $parentDir -Force | Out-Null
            }
            Copy-Item -Path $u.SourcePath -Destination $u.TargetPath -Force
            if ($isNewFile) {
                $createdTargets.Add($u.TargetPath)
            }
        }
        Write-Host "[+] Patch files successfully verified and applied!" -ForegroundColor Green
    } else {
        # Full Portable Distribution extraction workflow
        Write-Host "Detecting full distribution package structure in staging..." -ForegroundColor Yellow
        $innerDir = Get-ChildItem -Path $CanonicalStaging -Directory | Where-Object {
            ($_.Name -ne "backup") -and (($_.Name -like "Jormungandr-v*") -or (Test-Path (Join-Path $_.FullName "bin")))
        } | Select-Object -First 1

        $sourceDir = if ($innerDir) { $innerDir.FullName } else { $CanonicalStaging }
        $canonicalSource = ([System.IO.Path]::GetFullPath($sourceDir)).TrimEnd('\') + '\'

        $versionMarker = Join-Path $sourceDir "jormungandr-version.txt"
        if (Test-Path $versionMarker) {
            $newVersion = (Get-Content $versionMarker -Raw).Trim()
        } elseif ($innerDir -and ($innerDir.Name -match "Jormungandr-v([0-9.]+)")) {
            $newVersion = $Matches[1]
        }

        Write-Host "Backing up existing target files prior to full distribution update..." -ForegroundColor Yellow
        $sourceFiles = Get-ChildItem -Path $sourceDir -Recurse -File | Where-Object {
            -not $_.FullName.StartsWith($backupDir, [StringComparison]::OrdinalIgnoreCase) -and
            $_.Name -ne "patch-plan.json"
        }

        foreach ($sf in $sourceFiles) {
            $rel = $sf.FullName.Substring($canonicalSource.Length).TrimStart('\', '/')
            $destPath = Resolve-ContainedPath -BaseDirCanonical $CanonicalTarget -RelativePath $rel
            if (Test-Path $destPath) {
                $bakDest = Resolve-ContainedPath -BaseDirCanonical $backupDir -RelativePath $rel
                New-Item -ItemType Directory -Path (Split-Path $bakDest -Parent) -Force | Out-Null
                Copy-Item -Path $destPath -Destination $bakDest -Force
            }
        }

        Write-Host "Applying full distribution updates from $sourceDir to $TargetDir..." -ForegroundColor Yellow
        foreach ($sf in $sourceFiles) {
            $rel = $sf.FullName.Substring($canonicalSource.Length).TrimStart('\', '/')
            $destPath = Resolve-ContainedPath -BaseDirCanonical $CanonicalTarget -RelativePath $rel
            $isNewFile = -not (Test-Path $destPath)
            $parentDir = Split-Path $destPath -Parent
            if ($parentDir -and -not (Test-Path $parentDir)) {
                New-Item -ItemType Directory -Path $parentDir -Force | Out-Null
            }
            Copy-Item -Path $sf.FullName -Destination $destPath -Force
            if ($isNewFile) {
                $createdTargets.Add($destPath)
            }
        }
        Write-Host "[+] Full distribution files successfully applied!" -ForegroundColor Green
    }

    # 3. Synchronize version string metadata files (UTF-8 without BOM)
    if ($newVersion) {
        $cleanVer = $newVersion.TrimStart('v').TrimStart('V')
        Write-Host "Updating version tracking metadata to v$cleanVer..." -ForegroundColor Green

        Write-Utf8NoBom -Path (Join-Path $CanonicalTarget "jormungandr-version.txt") -Content $cleanVer
        $binDir = Join-Path $CanonicalTarget "bin"
        if (Test-Path $binDir) {
            Write-Utf8NoBom -Path (Join-Path $binDir "jormungandr-version.txt") -Content $cleanVer
        }

        $productInfo = Join-Path $CanonicalTarget "product-info.json"
        if (Test-Path $productInfo) {
            try {
                $piContent = Get-Content $productInfo -Raw -Encoding UTF8
                $piJson = $piContent | ConvertFrom-Json
                $piJson | Add-Member -MemberType NoteProperty -Name "jormungandrVersion" -Value $cleanVer -Force
                $piUpdated = $piJson | ConvertTo-Json -Depth 10
                Write-Utf8NoBom -Path $productInfo -Content $piUpdated
            } catch {
                Write-Warning "Could not update product-info.json version metadata: $_"
            }
        }
    }
} catch {
    $updateSucceeded = $false
    Write-Host "[FAIL] Update error encountered: $_" -ForegroundColor Red
    Write-Host "Initiating automatic rollback to preserve system integrity..." -ForegroundColor Yellow

    foreach ($created in $createdTargets) {
        if (Test-Path $created) {
            Remove-Item -Path $created -Force -ErrorAction SilentlyContinue
        }
    }

    if (Test-Path $backupDir) {
        Get-ChildItem -Path $backupDir -Recurse -File -ErrorAction SilentlyContinue | ForEach-Object {
            $rel = $_.FullName.Substring($backupDir.TrimEnd('\').Length + 1)
            $restorePath = Join-Path $CanonicalTarget $rel
            $restoreParent = Split-Path $restorePath -Parent
            if ($restoreParent -and -not (Test-Path $restoreParent)) {
                New-Item -ItemType Directory -Path $restoreParent -Force | Out-Null
            }
            Copy-Item -Path $_.FullName -Destination $restorePath -Force -ErrorAction SilentlyContinue
        }
        Write-Host "[OK] Rollback complete. Original version restored." -ForegroundColor Green
    }
}

# 4. Clean up staging directory
Write-Host "Cleaning up update staging..." -ForegroundColor DarkGray
Remove-Item -Path $CanonicalStaging -Recurse -Force -ErrorAction SilentlyContinue

# 5. Relaunch IDE (strictly validated inside TargetDir)
if ($RelaunchCmd) {
    try {
        $resolvedRelaunch = [System.IO.Path]::GetFullPath($RelaunchCmd)
        $allowedNames = @("jormungandr64.exe", "jormungandr.exe", "idea64.exe", "idea.exe", "jormungandr.bat", "Jormungandr.bat")
        $leafName = [System.IO.Path]::GetFileName($resolvedRelaunch)
        if ($resolvedRelaunch.StartsWith($CanonicalTarget, [StringComparison]::OrdinalIgnoreCase) -and
            ($allowedNames -contains $leafName) -and
            (Test-Path $resolvedRelaunch)) {
            Write-Host "Relaunching Jörmungandr: $resolvedRelaunch" -ForegroundColor Cyan
            Start-Process -FilePath $resolvedRelaunch
        } else {
            Write-Warning "Refusing to relaunch untrusted command path: $RelaunchCmd"
        }
    } catch {
        Write-Warning "Failed to validate relaunch command: $_"
    }
}

if ($updateSucceeded) {
    Write-Host "Update completed successfully! Jörmungandr is now at v$newVersion" -ForegroundColor Green
    exit 0
} else {
    Write-Host "Update failed and system was rolled back." -ForegroundColor Yellow
    exit 1
}
