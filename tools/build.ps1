<#
.SYNOPSIS
  Builds a course's slides: checks all code, renders HTML, optionally PDF and a Moodle bundle.
  Called by the course's build.ps1 from the course folder.

.EXAMPLE
  ./build.ps1                 # all lectures, HTML only (_site/)
  ./build.ps1 05              # only lecture 05, HTML
  ./build.ps1 05 -Pdf         # lecture 05, HTML + PDF (_site/pdf/)
  ./build.ps1 -Pdf -Moodle    # released lectures, plus dist/moodle-<date>.zip (-Moodle implies -Release)
  ./build.ps1 -Release        # only the lectures in release.txt (all if there is none), as on the website
  ./build.ps1 05 -Preview     # live preview in the browser while editing
  ./build.ps1 -Lenient        # drafting: missing alt texts, credits, regions are warnings
  ./build.ps1 -Strict         # release: also fail on ::: todo blocks (layout problems stay warnings)
  ./build.ps1 05 -Layout      # HTML plus layout report (also part of -Pdf)
  ./build.ps1 05 -ShowLayout  # also mark overflowing slides in the browser and PDF
  ./build.ps1 -Clean          # delete the build output and take all code results and screenshots again
#>
param(
  [Parameter(Position = 0, ValueFromRemainingArguments = $true)][string[]]$Lecture = @(),
  [switch]$Pdf,
  [switch]$Moodle,
  [switch]$Preview,
  [switch]$Strict,
  [switch]$Lenient,
  [switch]$Layout,
  [switch]$ShowLayout,
  [switch]$Clean,
  [switch]$Release
)
$ErrorActionPreference = 'Stop'
$Root = (Get-Location).Path
if (-not (Test-Path (Join-Path $Root '_quarto.yml'))) { throw "Run this from a course folder (no _quarto.yml in $Root)." }
$ToolCache = if ($env:SE_SLIDES_HOME) { $env:SE_SLIDES_HOME } else { Join-Path $env:LOCALAPPDATA 'se-slides' }
# Quarto's own browser (Mermaid in PDF/Typst output): the pinned one, not the system Edge (bootstrap.ps1)
$headlessShell = Join-Path $ToolCache 'chrome-headless-shell/chrome-headless-shell.exe'
if (-not $env:QUARTO_CHROMIUM -and (Test-Path $headlessShell)) { $env:QUARTO_CHROMIUM = $headlessShell }

function Find-Quarto {
  $cached = Join-Path $ToolCache 'quarto/bin/quarto.exe'
  if (Test-Path $cached) { return $cached }
  $q = Get-Command quarto -ErrorAction SilentlyContinue
  if ($q) { return $q.Source }
  throw "Quarto not found. Run $PSScriptRoot/bootstrap.ps1 once."
}

# Same order as findJava() in prerender.ts
function Find-Java {
  if ($env:COURSE_JAVA) { return $env:COURSE_JAVA }
  $cached = Join-Path $ToolCache 'jdk/bin/java.exe'
  if (Test-Path $cached) { return $cached }
  if ($env:JAVA_HOME -and (Test-Path (Join-Path $env:JAVA_HOME 'bin/java.exe'))) { return Join-Path $env:JAVA_HOME 'bin/java.exe' }
  return 'java'
}

# The decks in release.txt (one per line, # comments), or all decks if the course has none
function Released-Decks {
  if (-not (Test-Path 'release.txt')) { return @(All-Decks) }
  $names = Get-Content 'release.txt' | ForEach-Object { ($_ -replace '#.*', '').Trim() } | Where-Object { $_ }
  return @(Resolve-Lectures @($names) | ForEach-Object { [IO.Path]::GetFileNameWithoutExtension($_) })
}

function Find-Browser {
  if ($env:COURSE_BROWSER) { return $env:COURSE_BROWSER }
  # Preferred: the pinned chrome-headless-shell from bootstrap.ps1. It is made for scripted
  # printing and independent of the browser you use (updates, profiles, policies).
  $shell = Join-Path $ToolCache 'chrome-headless-shell/chrome-headless-shell.exe'
  if (Test-Path $shell) { return $shell }
  foreach ($p in @(
      "$env:ProgramFiles/Google/Chrome/Application/chrome.exe",
      "${env:ProgramFiles(x86)}/Google/Chrome/Application/chrome.exe",
      "${env:ProgramFiles(x86)}/Microsoft/Edge/Application/msedge.exe",
      "$env:ProgramFiles/Microsoft/Edge/Application/msedge.exe")) {
    if (Test-Path $p) { return $p }
  }
  throw "No browser for PDF export. Run $PSScriptRoot/bootstrap.ps1 or set COURSE_BROWSER."
}

function Resolve-Lectures([string[]]$names) {
  if ($names.Count -eq 0) { return @() }
  $files = foreach ($n in $names) {
    $hit = Get-ChildItem lectures -Filter '*.qmd' | Where-Object { $_.BaseName -eq $n -or $_.BaseName -like "$n-*" }
    if (-not $hit) { throw "No lecture matches '$n'" }
    $hit | ForEach-Object { "lectures/$($_.Name)" }
  }
  return @($files)
}

function All-Decks {
  Get-ChildItem lectures -Filter '*.qmd' | Where-Object Name -match '^\d' | ForEach-Object BaseName
}

function Export-Pdf([string[]]$targets) {
  $browser = Find-Browser
  $profileDir = Join-Path ([IO.Path]::GetTempPath()) 'se-slides-pdf-profile'
  New-Item -ItemType Directory -Force '_site/pdf' | Out-Null
  $decks = if ($targets.Count) { $targets | ForEach-Object { [IO.Path]::GetFileNameWithoutExtension($_) } } else { All-Decks }
  foreach ($d in $decks) {
    $html = (Resolve-Path "_site/lectures/$d.html").Path -replace '\\', '/'
    $pdf = Join-Path $Root "_site/pdf/$d.pdf"
    Write-Host "PDF  $d"
    Remove-Item $pdf -ErrorAction SilentlyContinue
    $chromeArgs = @('--disable-gpu', "--user-data-dir=$profileDir", '--no-pdf-header-footer',
      '--run-all-compositor-stages-before-draw', '--virtual-time-budget=30000',
      "--print-to-pdf=$pdf", "file:///$html`?print-pdf")
    if ($browser -notmatch 'chrome-headless-shell') { $chromeArgs = @('--headless=new') + $chromeArgs }
    # Start-Process does not quote: quote arguments with spaces (course folders with spaces)
    $chromeArgs = $chromeArgs | ForEach-Object { if ($_ -match ' ') { '"' + $_ + '"' } else { $_ } }
    # The race that printed before the slides were laid out (a 1-page PDF) is fixed in se-slides.js
    # (animation frames on virtual time). Still, a PDF must have a page per slide: if not, or if the
    # browser hangs or writes nothing, try again (up to 4 attempts, as tools/build.sh) and then fail,
    # never publish it. Expected: headings outside code fences, without hidden slides (not printed).
    $expected = 0; $fence = $false
    foreach ($line in Get-Content "lectures/$d.qmd") {
      if ($line -match '^\s*(```|~~~)') { $fence = -not $fence; continue }
      if (-not $fence -and $line -match '^#{1,2} ' -and $line -notmatch 'visibility="hidden"') { $expected++ }
    }
    $pages = 0
    for ($attempt = 1; $attempt -le 4; $attempt++) {
      Remove-Item $pdf -ErrorAction SilentlyContinue
      $p = Start-Process -FilePath $browser -ArgumentList $chromeArgs -PassThru -NoNewWindow -RedirectStandardError "$profileDir.log"
      # a browser that hangs must not block a build
      if (-not $p.WaitForExit(120000)) {
        Stop-Process -Id $p.Id -Force
        Write-Host "     timed out, retrying"
        continue
      }
      if (-not (Test-Path $pdf)) { Write-Host "     no PDF written, retrying"; continue }
      $pages = ([regex]::Matches([IO.File]::ReadAllText($pdf, [Text.Encoding]::GetEncoding(28591)), '/Type /Page[^s]')).Count
      if ($pages -ge $expected) { break }
      Write-Host "     only $pages of $expected pages, retrying"
    }
    if (-not (Test-Path $pdf)) { throw "PDF export failed for $d after 4 attempts ($browser)" }
    if ($pages -lt $expected) { throw "PDF of $d has only $pages pages, expected at least $expected" }
  }
}

# Layout report: opens each deck's print view headless; se-slides.js lists the slides whose
# content runs into the footer or whose listings are clipped (#course-layout-report in the DOM).
# Written to _build/layout/<deck>.txt; returns the number of problems.
function Test-Layout([string[]]$targets) {
  $browser = Find-Browser
  $profileDir = Join-Path ([IO.Path]::GetTempPath()) 'se-slides-layout-profile'
  New-Item -ItemType Directory -Force '_build/layout' | Out-Null
  $decks = if ($targets.Count) { $targets | ForEach-Object { [IO.Path]::GetFileNameWithoutExtension($_) } } else { All-Decks }
  $total = 0
  foreach ($d in $decks) {
    $file = if ($d -eq 'index') { '_site/index.html' } else { "_site/lectures/$d.html" }
    $html = (Resolve-Path $file).Path -replace '\\', '/'
    $dom = Join-Path $Root "_build/layout/$d.dom.html"
    $chromeArgs = @('--disable-gpu', "--user-data-dir=$profileDir", '--window-size=1280,720',
      '--run-all-compositor-stages-before-draw', '--virtual-time-budget=30000', '--dump-dom', "file:///$html`?print-pdf")
    if ($browser -notmatch 'chrome-headless-shell') { $chromeArgs = @('--headless=new') + $chromeArgs }
    $chromeArgs = $chromeArgs | ForEach-Object { if ($_ -match ' ') { '"' + $_ + '"' } else { $_ } }
    $p = Start-Process -FilePath $browser -ArgumentList $chromeArgs -PassThru -NoNewWindow -RedirectStandardOutput $dom -RedirectStandardError "$profileDir.log"
    # only a report: a browser that hangs costs this deck's report, not the build
    if (-not $p.WaitForExit(120000)) { Stop-Process -Id $p.Id -Force; Write-Warning "Layout check of $d timed out ($browser)"; continue }
    $m = [regex]::Match([IO.File]::ReadAllText($dom), '<div id="course-layout-report" hidden="">(.*?)</div>')
    Remove-Item $dom -ErrorAction SilentlyContinue
    if (-not $m.Success) { Write-Warning "Layout check of $d produced no report"; continue }
    $problems = @([Net.WebUtility]::HtmlDecode($m.Groups[1].Value) | ConvertFrom-Json | ForEach-Object { $_ })
    $lines = $problems | ForEach-Object { "slide $($_.page): $($_.problem) :: $($_.title)" }
    Set-Content -Path "_build/layout/$d.txt" -Value $lines -Encoding utf8
    if ($problems.Count) {
      Write-Host "LAYOUT $d - $($problems.Count) problem(s):" -ForegroundColor Yellow
      $lines | ForEach-Object { Write-Host "  $_" -ForegroundColor Yellow }
    } else { Write-Host "LAYOUT $d - ok" }
    $total += $problems.Count
  }
  return $total
}

# Narration of the generated lecture videos against the slides (README: "Generated lecture videos").
# Needs only Python's standard library; returns the number of decks with errors.
function Test-Narration([string[]]$targets) {
  $decks = if ($targets.Count) { $targets | ForEach-Object { [IO.Path]::GetFileNameWithoutExtension($_) } } else { All-Decks }
  $decks = @($decks | Where-Object { Get-ChildItem lectures -Filter "$_.narration.*.md" -ErrorAction SilentlyContinue })
  if (-not $decks.Count) { return 0 }
  $python = Get-Command python, python3, py -ErrorAction SilentlyContinue | Select-Object -First 1
  if (-not $python) { Write-Warning 'Narration check skipped: no Python found'; return 0 }
  $env:PYTHONUTF8 = '1'
  & $python.Source "$PSScriptRoot/lecture-video/lv.py" check @decks --quiet | Out-Host
  if ($LASTEXITCODE -eq 2) { return 1 }
  if ($LASTEXITCODE) { throw "Narration check failed ($LASTEXITCODE)" }
  return 0
}

$quarto = Find-Quarto
$targets = @(Resolve-Lectures $Lecture)
# The Moodle bundle is for students: only released lectures, as on the website
if ($Moodle) { $Release = $true }
if ($Release) {
  $released = @(Released-Decks)
  if ($targets.Count) { $released = @($released | Where-Object { $targets -contains "lectures/$_.qmd" }) }
  if (-not $released.Count) { throw 'No released lecture to build (release.txt).' }
  $targets = @($released | ForEach-Object { "lectures/$_.qmd" })
  # The index lists only these (se-slides.lua)
  $env:COURSE_RELEASE = $released -join ' '
  Write-Host "Release: $env:COURSE_RELEASE"
} else { Remove-Item Env:COURSE_RELEASE -ErrorAction SilentlyContinue }
if ($Strict) { $env:COURSE_STRICT = '1' } else { Remove-Item Env:COURSE_STRICT -ErrorAction SilentlyContinue }
if ($Lenient) { $env:COURSE_LENIENT = '1' } else { Remove-Item Env:COURSE_LENIENT -ErrorAction SilentlyContinue }
# Code results and screenshots are made on demand; -Clean makes everything again.
if ($Clean) { $env:COURSE_CLEAN = '1' } else { Remove-Item Env:COURSE_CLEAN -ErrorAction SilentlyContinue }
# Visible layout marks (red outline and label) only on request; the layout report does not need them.
if ($ShowLayout) { $env:COURSE_LAYOUT_MARKS = '1' } else { Remove-Item Env:COURSE_LAYOUT_MARKS -ErrorAction SilentlyContinue }
# Your local HTML opens files in VS Code from this checkout by default.
$env:COURSE_VSCODE_ROOT = $Root -replace '\\', '/'

if ($Preview) {
  & $quarto preview @targets
  exit $LASTEXITCODE
}

# Quarto 1.10 fails on a second explicitly named file in a website project
# ("withBinaryFile: does not exist"), so named lectures are rendered one by one.
# The index page lists the lectures' titles: render it with them.
$renderTargets = if ($targets.Count -and (Test-Path 'index.qmd')) { @($targets) + 'index.qmd' } else { $targets }
if ($renderTargets.Count -le 1) {
  & $quarto render @renderTargets
  if ($LASTEXITCODE) { exit $LASTEXITCODE }
} else {
  foreach ($t in $renderTargets) {
    & $quarto render $t
    if ($LASTEXITCODE) { exit $LASTEXITCODE }
  }
}

if ((Test-Narration $targets) -and $Strict) { throw 'Narration errors, see above (lecture-video.ps1 <lecture> check)' }

if ($Pdf -or $Moodle) { Export-Pdf $targets }
# Layout problems are warnings, also in -Strict and CI (tools/build.sh): overflowing slides, small
# diagram text and wide code lines are for the author to judge, and must not stop a release.
if ($Pdf -or $Moodle -or $Layout -or $Strict) {
  $layoutProblems = Test-Layout $targets
  if ($layoutProblems) { Write-Warning "$layoutProblems layout problem(s), see _build/layout/" }
}

if ($Moodle) {
  # Self-contained HTML files without the local VS Code path and without layout marks
  $env:COURSE_VSCODE_ROOT = ''
  Remove-Item Env:COURSE_LAYOUT_MARKS -ErrorAction SilentlyContinue
  # -Moodle implies -Release, so the lectures are named; the index lists them (se-slides.lua)
  foreach ($t in @($targets) + 'index.qmd') {
    & $quarto render $t --output-dir _build/moodle -M embed-resources:true
    if ($LASTEXITCODE) { exit $LASTEXITCODE }
  }
  New-Item -ItemType Directory -Force dist | Out-Null
  $zip = "dist/moodle-$(Get-Date -Format yyyy-MM-dd).zip"
  $staging = '_build/moodle-bundle'
  Remove-Item -Recurse -Force $staging -ErrorAction SilentlyContinue
  New-Item -ItemType Directory -Force "$staging/lectures", "$staging/pdf" | Out-Null
  # Only this build's lectures: _build/moodle and _site may hold others from earlier builds
  foreach ($t in $targets) {
    $deck = [IO.Path]::GetFileNameWithoutExtension($t)
    Copy-Item "_build/moodle/lectures/$deck.html" "$staging/lectures/"
    Copy-Item "_site/pdf/$deck.pdf" "$staging/pdf/" -ErrorAction SilentlyContinue
  }
  # The git-tracked code of these lectures with a VS Code workspace (no build output)
  $decks = @($targets | ForEach-Object { [IO.Path]::GetFileNameWithoutExtension($_) })
  & (Find-Java) "$PSScriptRoot/BuildCode.java" --export-code $staging @decks
  if ($LASTEXITCODE) { exit $LASTEXITCODE }
  Copy-Item '_build/moodle/index.html' $staging
  Compress-Archive -Force -Path "$staging/*" -DestinationPath $zip
  Write-Host "Moodle bundle: $zip"
}
