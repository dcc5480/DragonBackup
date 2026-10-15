# Dragon Backup: a one-time test of this computer and game folder.
#
# Close Minecraft, put this script, dragonbackup-test.cmd and the Dragon Backup jar in the
# game folder (the one holding mods\ and saves\; the jar may instead be in mods\), and
# double-click dragonbackup-test.cmd. It:
#   1. notes Java, CPU, memory, the disk and its free space, antivirus, folder sizes;
#   2. backs up the most recently played world and the game folder into a test store
#      (dragonbackup-test\), twice, the second time with nothing changed;
#   3. checks the test store fully (verify --deep) and restores it into a test folder;
#   4. deletes the test store and test restore, and writes dragonbackup-test\report.txt.
# Your world is only read, never changed. Send back report.txt; it holds no world data, and
# your user name, computer name and folder paths are replaced by placeholders.
#
# Options: -GameFolder DIR, -World NAME (a folder in saves\), -Jar FILE, -Java FILE (java.exe),
#          -KeepStore (keep the test store and restore), -NoRestore (skip the restore step).
param(
    [string]$GameFolder,
    [string]$World,
    [string]$Jar,
    [string]$Java,
    [switch]$KeepStore,
    [switch]$NoRestore
)

$ErrorActionPreference = 'Continue'
$Sensitive = 'do_not_send|do_not_share'
$Lines = New-Object System.Collections.Generic.List[string]

function Say([string]$text) { Write-Host $text }

function Note([string]$text) {
    $Lines.Add((Hide $text))
    Write-Host $text
}

# Paths and names that identify the person are replaced before anything is written.
function Hide([string]$text) {
    if ($null -eq $text) { return '' }
    $pairs = @()
    if ($script:Game) { $pairs += ,@($script:Game, '<game folder>') }
    if ($env:USERPROFILE) { $pairs += ,@($env:USERPROFILE, '%USERPROFILE%') }
    if ($env:COMPUTERNAME) { $pairs += ,@($env:COMPUTERNAME, '<computer>') }
    if ($env:USERNAME -and $env:USERNAME.Length -ge 3) { $pairs += ,@($env:USERNAME, '<user>') }
    foreach ($p in $pairs) {
        $text = [regex]::Replace($text, [regex]::Escape($p[0]), $p[1], 'IgnoreCase')
    }
    return $text
}

function Size([double]$bytes) {
    if ($bytes -ge 1GB) { return '{0:N2} GB' -f ($bytes / 1GB) }
    if ($bytes -ge 1MB) { return '{0:N1} MB' -f ($bytes / 1MB) }
    return '{0:N0} KB' -f ($bytes / 1KB)
}

# Files and bytes under a folder, without entering links or folders marked do-not-send.
function FolderSize([string]$path, [string[]]$skip) {
    $files = 0L; $bytes = 0L
    $stack = New-Object System.Collections.Generic.Stack[System.IO.DirectoryInfo]
    $stack.Push((New-Object System.IO.DirectoryInfo $path))
    while ($stack.Count -gt 0) {
        $dir = $stack.Pop()
        try { $entries = $dir.GetFileSystemInfos() } catch { continue }
        foreach ($e in $entries) {
            if ($e -is [System.IO.DirectoryInfo]) {
                if ($e.Name -match $Sensitive) { continue }
                if ($e.Attributes -band [System.IO.FileAttributes]::ReparsePoint) { continue }
                if ($skip -and ($skip -contains $e.FullName)) { continue }
                $stack.Push($e)
            } else {
                $files++; $bytes += $e.Length
            }
        }
    }
    return @($files, $bytes)
}

function Quote([string]$arg) {
    if ($arg -notmatch '[\s"]' -and $arg.Length -gt 0) { return $arg }
    return '"' + ($arg -replace '(\\*)"', '$1$1\"' -replace '(\\+)$', '$1$1') + '"'
}

# Runs java with the arguments; returns exit code, seconds and the output (both streams).
# With -Ticking, shows the time it has been running on one line meanwhile.
function Run([string]$name, [string[]]$arguments, [switch]$Ticking) {
    $out = Join-Path $script:Work "$name.out.txt"
    $err = Join-Path $script:Work "$name.err.txt"
    $watch = [System.Diagnostics.Stopwatch]::StartNew()
    $proc = Start-Process -FilePath $script:JavaExe -ArgumentList (($arguments | ForEach-Object { Quote $_ }) -join ' ') `
        -NoNewWindow -PassThru -RedirectStandardOutput $out -RedirectStandardError $err
    $null = $proc.Handle  # PowerShell 5.1 reports no exit code unless the handle was taken before the exit
    while (-not $proc.HasExited) {
        if ($Ticking) { Write-Host -NoNewline ("`r  running for {0}   " -f $watch.Elapsed.ToString('hh\:mm\:ss')) }
        Start-Sleep -Milliseconds 200
    }
    $proc.WaitForExit()
    if ($Ticking) { Write-Host '' }
    $watch.Stop()
    $text = ''
    foreach ($f in @($out, $err)) {
        if (Test-Path $f) { $text += [System.IO.File]::ReadAllText($f); Remove-Item $f -Force }
    }
    return @{ Code = $proc.ExitCode; Seconds = $watch.Elapsed.TotalSeconds; Output = $text.TrimEnd() }
}

function FindJava {
    # The game's own Java: the mod runs its backups with it. Forge logs where it is installed.
    foreach ($log in @('logs/fml-client-latest.log', 'logs/fml-server-latest.log', 'logs/latest.log', 'logs/debug.log')) {
        $f = Join-Path $script:Game $log
        if (-not (Test-Path $f)) { continue }
        $m = Select-String -Path $f -Pattern 'installed at (.+)$' | Select-Object -First 1
        if ($m) {
            $exe = Join-Path $m.Matches[0].Groups[1].Value.Trim() 'bin/java.exe'
            if (Test-Path $exe) { return @($exe, 'the Java the game last ran with') }
        }
    }
    $cmd = Get-Command java.exe -ErrorAction SilentlyContinue
    if ($cmd) { return @($cmd.Path, 'the Java on PATH (not necessarily the game''s)') }
    $roots = @("$env:ProgramFiles\Java", "$env:ProgramFiles\Eclipse Adoptium", "$env:ProgramFiles\Microsoft",
               "$env:USERPROFILE\curseforge\minecraft\Install\runtime", "${env:ProgramFiles(x86)}\Minecraft Launcher\runtime",
               "$env:LOCALAPPDATA\Packages\Microsoft.4297127D64EC6_8wekyb3d8bbwe\LocalCache\Local\runtime",
               "$env:APPDATA\.minecraft\runtime", "$env:APPDATA\PrismLauncher\java")
    foreach ($r in $roots) {
        if (-not (Test-Path $r)) { continue }
        $exe = Get-ChildItem -Path $r -Filter java.exe -Recurse -ErrorAction SilentlyContinue | Select-Object -First 1
        if ($exe) { return @($exe.FullName, 'a Java found in a launcher or install folder') }
    }
    return $null
}

# --- The game folder, world, jar and Java ------------------------------------------------

$here = $PSScriptRoot
if (-not $GameFolder) {
    if ((Test-Path (Join-Path $here 'saves')) -or (Test-Path (Join-Path $here 'mods'))) { $GameFolder = $here }
    else { $GameFolder = Read-Host 'Game folder (the one holding mods and saves)' }
}
$GameFolder = $GameFolder.Trim('"').TrimEnd('\')
if (-not (Test-Path (Join-Path $GameFolder 'saves'))) {
    Say "No saves folder in $GameFolder. Run this from the game folder, or pass -GameFolder."
    exit 1
}
$script:Game = (Resolve-Path $GameFolder).Path.TrimEnd('\')

$running = Get-CimInstance Win32_Process -Filter "Name='javaw.exe' OR Name='java.exe'" -ErrorAction SilentlyContinue |
    Where-Object { $_.CommandLine -and $_.CommandLine.IndexOf($script:Game, [StringComparison]::OrdinalIgnoreCase) -ge 0 }
if ($running) {
    Say 'Minecraft seems to be running from this game folder. Close it first, then run this again.'
    exit 1
}

$worlds = Get-ChildItem -Path (Join-Path $script:Game 'saves') -Directory |
    Where-Object { Test-Path (Join-Path $_.FullName 'level.dat') }
if ($World) { $worlds = $worlds | Where-Object { $_.Name -eq $World } }
$worldDir = $worlds | Sort-Object { (Get-Item (Join-Path $_.FullName 'level.dat')).LastWriteTime } -Descending |
    Select-Object -First 1
if (-not $worldDir) {
    Say 'No world (a folder holding level.dat) found in saves.'
    exit 1
}

if (-not $Jar) {
    $candidates = @(Get-ChildItem -Path (Join-Path $script:Game 'mods') -Filter 'dragonbackup-*.jar' -ErrorAction SilentlyContinue) +
                  @(Get-ChildItem -Path $here -Filter 'dragonbackup-*.jar' -ErrorAction SilentlyContinue)
    $pick = $candidates | Where-Object { $_ -and $_.Name -notmatch '-dev\.jar$' } | Select-Object -First 1
    if ($pick) { $Jar = $pick.FullName }
}
if (-not $Jar -or -not (Test-Path $Jar)) {
    Say 'No Dragon Backup jar found in mods\ or next to this script. Pass -Jar.'
    exit 1
}

$javaWhy = 'given with -Java'
if (-not $Java) {
    $found = FindJava
    if ($found) { $Java = $found[0]; $javaWhy = $found[1] }
}
if (-not $Java -or -not (Test-Path $Java)) {
    Say 'No Java found. Pass -Java with the path of java.exe (the one your launcher uses).'
    exit 1
}
$script:JavaExe = $Java

$base = Join-Path $script:Game 'dragonbackup-test'
$script:Work = $base
New-Item -ItemType Directory -Force -Path $base | Out-Null
$stores = Join-Path $base 'stores'
$restored = Join-Path $base 'restored'
foreach ($d in @($stores, $restored)) { if (Test-Path $d) { Remove-Item -Recurse -Force $d } }

Say ''
Say 'Dragon Backup test. It runs 7 steps, one after another: two backups (the second one checks'
Say 'a backup where nothing changed), a full check, a test restore, and three short summaries.'
Say 'A large game folder can take an hour or more. Please leave this window open until it says Done.'
Say ''

# --- This computer -----------------------------------------------------------------------

Note "Dragon Backup test report, $(Get-Date -Format 'yyyy-MM-dd HH:mm')"
Note "Jar: $(Split-Path $Jar -Leaf)"
$v = Run 'java-version' @('-version')
Note "Java: $javaWhy"
foreach ($l in ($v.Output -split "`r?`n")) { if ($l.Trim()) { Note "  $l" } }

$os = Get-CimInstance Win32_OperatingSystem -ErrorAction SilentlyContinue
if ($os) {
    Note "Windows: $($os.Caption) $($os.Version) ($($os.OSArchitecture))"
    Note ("Memory: {0} total, {1} free now" -f (Size ($os.TotalVisibleMemorySize * 1KB)), (Size ($os.FreePhysicalMemory * 1KB)))
}
foreach ($cpu in @(Get-CimInstance Win32_Processor -ErrorAction SilentlyContinue)) {
    Note "CPU: $($cpu.Name.Trim()), $($cpu.NumberOfCores) cores, $($cpu.NumberOfLogicalProcessors) threads"
}
$threads = [Math]::Max(1, [Math]::Min(8, [Math]::Floor([Environment]::ProcessorCount / 2)))
Note "Backup threads (as the mod picks them): $threads"

$drive = [System.IO.Path]::GetPathRoot($script:Game)
try {
    $info = New-Object System.IO.DriveInfo $drive
    Note ("Disk {0} {1}: {2} free of {3}" -f $drive, $info.DriveFormat, (Size $info.AvailableFreeSpace), (Size $info.TotalSize))
    $free = $info.AvailableFreeSpace
} catch { $free = 0 }
try {
    $part = Get-Partition -DriveLetter $drive.Substring(0, 1) -ErrorAction Stop
    $disk = Get-Disk -Number $part.DiskNumber -ErrorAction Stop
    $phys = Get-PhysicalDisk -ErrorAction Stop | Where-Object { $_.DeviceId -eq [string]$part.DiskNumber } | Select-Object -First 1
    Note "Disk type: $($phys.MediaType), $($phys.BusType), $($disk.FriendlyName)"
} catch { Note 'Disk type: unknown' }

$sync = @($env:OneDrive, $env:OneDriveConsumer, $env:OneDriveCommercial) | Where-Object { $_ }
$inSync = ($sync | Where-Object { $script:Game.StartsWith($_, [StringComparison]::OrdinalIgnoreCase) }) -or
          ($script:Game -match '\\(OneDrive|Dropbox|Google Drive)')
Note "Game folder in a synced folder (OneDrive, Dropbox, Google Drive): $(if ($inSync) { 'yes' } else { 'no' })"

$av = @(Get-CimInstance -Namespace root/SecurityCenter2 -ClassName AntiVirusProduct -ErrorAction SilentlyContinue |
    ForEach-Object { $_.displayName })
Note "Antivirus: $(if ($av.Count) { $av -join ', ' } else { 'none reported' })"
try {
    $mp = Get-MpComputerStatus -ErrorAction Stop
    Note "Windows Defender: real-time protection $(if ($mp.RealTimeProtectionEnabled) { 'on' } else { 'off' }), mode $($mp.AMRunningMode)"
} catch { }

# --- Folder sizes ------------------------------------------------------------------------

Say ''
Say 'Measuring folder sizes...'
$w = FolderSize $worldDir.FullName
$regions = @(Get-ChildItem -Path $worldDir.FullName -Filter '*.mca' -Recurse -ErrorAction SilentlyContinue).Count
$dims = @(Get-ChildItem -Path $worldDir.FullName -Directory -Recurse -Filter 'region' -ErrorAction SilentlyContinue).Count
Note ''
Note ("World (most recently played): {0} in {1:N0} files, {2:N0} region files in {3} dimensions" -f (Size $w[1]), $w[0], $regions, $dims)
$g = FolderSize $script:Game @($base)
Note ("Game folder: {0} in {1:N0} files" -f (Size $g[1]), $g[0])
foreach ($top in (Get-ChildItem -Path $script:Game -Directory -Force | Where-Object { $_.Name -notmatch $Sensitive -and $_.FullName -ne $base })) {
    $s = FolderSize $top.FullName
    if ($s[1] -ge 10MB) { Note ("  {0}: {1} in {2:N0} files" -f $top.Name, (Size $s[1]), $s[0]) }
}

$need = [double]$w[1] * 2.2 + 1GB
if ($free -and $free -lt $need) {
    Note ("Free space is low for the test ({0} free, about {1} wanted); the restore step is skipped." -f (Size $free), (Size $need))
    $NoRestore = $true
}

# --- Backups, check and restore ----------------------------------------------------------

$store = Join-Path $stores 'world'
$common = @('-jar', $Jar, '--threads', [string]$threads, '--store', $store)
$backup = $common + @('backup', $worldDir.FullName, '--environment', $script:Game, '--environment-name', 'game',
                      '--environment-exclude', '/dragonbackup-test/')

$script:StepNumber = 0
function Step([string]$label, [string]$name, [string[]]$arguments) {
    $script:StepNumber++
    Say ''
    Say "Step $($script:StepNumber) of 7: $label..."
    $r = Run $name $arguments -Ticking
    Note ''
    Note ("{0}: {1} after {2:N1} s" -f $label, $(if ($r.Code -eq 0) { 'ok' } else { "FAILED (exit $($r.Code))" }), $r.Seconds)
    foreach ($l in ($r.Output -split "`r?`n")) { if ($l.Trim()) { Note "  $l" } }
    return $r
}

$first = Step 'First backup (everything)' 'backup-1' ($backup + @('-n', 'test 1'))
if ($first.Code -eq 0) {
    Step 'Second backup (nothing changed)' 'backup-2' ($backup + @('-n', 'test 2')) | Out-Null
    Step 'Full check (verify --deep)' 'verify' ($common + @('verify', 'all', '--deep')) | Out-Null
    if (-not $NoRestore) {
        Step 'Restore of the latest backup' 'restore' ($common + @('restore', 'latest', $restored)) | Out-Null
    }
    Step 'List' 'list' ($common + @('list')) | Out-Null
    Step 'World store sizes' 'stats' ($common + @('stats')) | Out-Null
    Step 'Game folder store sizes' 'stats-env' (@('-jar', $Jar, '--store', (Join-Path $stores '_environments/game'), 'stats')) | Out-Null
    $s = FolderSize $stores
    Note ''
    Note ("Test stores on disk: {0} in {1:N0} files" -f (Size $s[1]), $s[0])
}

$report = Join-Path $base 'report.txt'
[System.IO.File]::WriteAllLines($report, $Lines)

if (-not $KeepStore) {
    Say ''
    Say 'Deleting the test store and the test restore (this can take a few minutes)...'
    foreach ($d in @($stores, $restored)) { if (Test-Path $d) { Remove-Item -Recurse -Force $d } }
}

Say ''
Say "Done. Please send back this file: $report"
Say '(It holds no world data; your user name, computer name and folder paths are replaced.)'
Invoke-Item $base
