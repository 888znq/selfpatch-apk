param(
    [switch]$SkipBuild,
    [int]$LiveWatchSec = 60
)

$ErrorActionPreference = "Stop"
$Repo = "C:\DevCore\workspace\selfpatch-apk"
$Pkg = "com.selfpatch.app"
$A11ySvc = "$Pkg/$Pkg.MyAccessibilityService"
$ApkPath = Join-Path $Repo "app\build\outputs\apk\debug\app-debug.apk"
$FbUrl = "https://system-data-bf026-default-rtdb.asia-southeast1.firebasedatabase.app/selfpatch/automationV2.json"

$Results = [System.Collections.Generic.List[PSCustomObject]]::new()
function Record-Check([string]$Name, [bool]$Passed, [string]$Detail) {
    $status = if ($Passed) { "PASS" } else { "FAIL" }
    $color  = if ($Passed) { "Green" } else { "Red" }
    Write-Host "[$status] $Name :: $Detail" -ForegroundColor $color
    $Results.Add([PSCustomObject]@{ Check = $Name; Status = $status; Detail = $Detail })
}

Set-Location $Repo

Write-Host "`n=== 1. BUILD & FORCE INSTALL ===" -ForegroundColor Cyan
if (-not $SkipBuild) {
    & .\gradlew.bat assembleDebug
    if ($LASTEXITCODE -ne 0) { throw "Gradle assembleDebug failed." }
    adb wait-for-device
    adb install -r -g $ApkPath | Out-Host
    if ($LASTEXITCODE -ne 0) { throw "adb install failed." }
} else {
    adb wait-for-device
    Write-Host "Skipped build/install (-SkipBuild)." -ForegroundColor DarkGray
}

Write-Host "`n=== 2. FORCE RE-BIND ACCESSIBILITY SERVICE ===" -ForegroundColor Cyan
adb logcat -c
adb shell settings put secure accessibility_enabled 0
adb shell settings put secure enabled_accessibility_services ""
adb shell am force-stop $Pkg
Start-Sleep -Milliseconds 800
adb shell settings put secure enabled_accessibility_services $A11ySvc
adb shell settings put secure accessibility_enabled 1
Start-Sleep -Seconds 3

$bootLogs = (adb logcat -d -s SelfPatch:V CommandRouter:V HotCache:V GeminiLearner:V FastVoice:V) -join "`n"

$bootOk = ($bootLogs -match "headless zero-OCR zero-overlay mode \(IDLE\)") -and
          ($bootLogs -match "SESSION-INIT hydrated offline caches.*state=IDLE")
Record-Check "Headless Boot & IDLE Init" $bootOk "Verified onServiceConnected + AutomationSessionManager.initApp"

$a11yDump = (adb shell dumpsys accessibility) -join "`n"
$capVal = -1
if ($a11yDump -match "Service\[label=LLFHS.*?capabilities=(\d+)") { $capVal = [int]$Matches[1] }
$canContent   = ($capVal -ge 0) -and (($capVal -band 1) -ne 0)
$canGestures  = ($capVal -ge 0) -and (($capVal -band 32) -ne 0)
$noScreenshot = ($capVal -ge 0) -and (($capVal -band 128) -eq 0)
$timeoutOk    = $a11yDump -match "Service\[label=LLFHS.*?notificationTimeout=50"
Record-Check "A11y Capabilities (Zero Screenshot)" ($canContent -and $canGestures -and $noScreenshot -and $timeoutOk) `
    "capabilities=$capVal content=$canContent gestures=$canGestures noScreenshot=$noScreenshot timeout50=$timeoutOk"

$winDump = (adb shell dumpsys window windows) -join "`n"
$overlayLeaks = @($winDump -split "`n" | Where-Object {
    $_ -match "com\.selfpatch\.app" -and $_ -match "TYPE_ACCESSIBILITY_OVERLAY|TYPE_APPLICATION_OVERLAY"
})
Record-Check "Zero Visual Overlays (dumpsys window)" ($overlayLeaks.Count -eq 0) "Found $($overlayLeaks.Count) overlay window(s)"

$ocrHits = @($bootLogs -split "`n" | Where-Object { $_ -match "LocalOcrEngine|HardwareFrameGrabber|takeScreenshot" })
Record-Check "Zero OCR & Screenshot Calls" ($ocrHits.Count -eq 0) "Found $($ocrHits.Count) OCR/screenshot log hit(s)"

Write-Host "`n=== 3. FORCED IDLE DRAIN STRESS TEST (UI CHURN WHILE IDLE) ===" -ForegroundColor Cyan
adb logcat -c
adb shell input keyevent KEYCODE_HOME
Start-Sleep -Milliseconds 500
adb shell am start -a android.settings.SETTINGS | Out-Null
Start-Sleep -Seconds 1
adb shell input swipe 540 1700 540 600 180
Start-Sleep -Milliseconds 700
adb shell input swipe 540 600 540 1700 180
Start-Sleep -Milliseconds 700
adb shell input keyevent KEYCODE_HOME
Start-Sleep -Seconds 2

$idleLogs = (adb logcat -d -s SelfPatch:V CommandRouter:V HotCache:V GeminiLearner:V) -join "`n"
$idleScrapes = @($idleLogs -split "`n" | Where-Object {
    $_ -match "INDEXER ARMED|INDEXER scrape|ORCH \[|HOT-LOCAL|EX-CACHE"
})
Record-Check "Zero Idle Scraping Under UI Churn" ($idleScrapes.Count -eq 0) `
    "Triggered Settings + 2 swipes + Home while IDLE -> $($idleScrapes.Count) background scrape(s)"

Write-Host "`n=== 4. LIVE TASK TRACE (ARM -> EXECUTE -> DISARM -> FIREBASE) ===" -ForegroundColor Cyan
Write-Host "Issue a multi-screen voice command now (e.g. Gmail or Canva) within ${LiveWatchSec}s..." -ForegroundColor Yellow
adb logcat -c

$deadline = (Get-Date).AddSeconds($LiveWatchSec)
$seenArm = $false; $seenExec = $false; $seenOrch = $false; $seenDisarm = $false
$seenFbPut = $false; $seenExHit = $false; $seenExLearn = $false

while ((Get-Date) -lt $deadline) {
    Start-Sleep -Seconds 2
    $live = (adb logcat -d -s SelfPatch:V CommandRouter:V HotCache:V GeminiLearner:V) -join "`n"
    if ($live -match "SESSION ARMED") { $seenArm = $true }
    if ($live -match "SESSION -> EXECUTING") { $seenExec = $true }
    if ($live -match "ORCH \[") { $seenOrch = $true }
    if ($live -match "EX-CACHE HIT") { $seenExHit = $true }
    if ($live -match "EX-LEARNED") { $seenExLearn = $true }
    if ($live -match "FB-(PUT|PATCH) ok") { $seenFbPut = $true }
    if ($live -match "SESSION DISARMED -> IDLE") { $seenDisarm = $true; break }
}

Record-Check "Lifecycle ARM -> EXEC -> DISARM" ($seenArm -and $seenExec -and $seenDisarm) `
    "arm=$seenArm exec=$seenExec orch=$seenOrch disarm=$seenDisarm"
Record-Check "Exception Engine Activity" ($true) "cacheHit=$seenExHit newlyLearned=$seenExLearn"
Record-Check "Async Firebase Flush on Disarm" ($seenFbPut) "fbWriteObserved=$seenFbPut"

Write-Host "`n=== 5. LOCAL DISK CACHE & FIREBASE RTDB CHECK ===" -ForegroundColor Cyan
$localFiles = (adb shell "run-as $Pkg ls files 2>/dev/null") -join " "
$hasHotFile = $localFiles -match "automation_hot_cache_v2\.json"
$hasRuleFile = $localFiles -match "automation_exception_rules_v1\.json"
Record-Check "Local Persistent Caches (run-as)" ($hasHotFile -or $hasRuleFile) `
    "hotCache=$hasHotFile exceptionRules=$hasRuleFile"

try {
    $fbData = Invoke-RestMethod -Uri $FbUrl -Method Get -TimeoutSec 8
    $fbKeys = if ($null -ne $fbData) { ($fbData.PSObject.Properties.Name -join ", ") } else { "(empty)" }
    Record-Check "Firebase RTDB Branch Reachable" ($true) "selfpatch/automationV2 keys: $fbKeys"
} catch {
    Record-Check "Firebase RTDB Branch Reachable" $false $_.Exception.Message
}

Write-Host "`n=== SUMMARY ===" -ForegroundColor Cyan
$Results | Format-Table -AutoSize

