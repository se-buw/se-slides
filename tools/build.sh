#!/usr/bin/env bash
# Builds a course's slides (Linux/macOS/CI). Called by the course's build.sh from the course folder.
# Behaves like tools/build.ps1 (same browser, PDF retries, layout report); see the README.
#   build.sh [lecture ...] [--pdf] [--layout] [--strict] [--lenient] [--show-layout] [--clean] [--release]
#   --pdf:      also PDF (_site/pdf/) and the layout report
#   --layout:   layout report only (_build/layout/<deck>.txt); problems are warnings, never errors
#   --strict:   release: fail on ::: todo blocks, narration errors and missing JavaFX
#   --release:  only the lectures in release.txt (all if there is none); the index lists only them
set -euo pipefail
[ -f _quarto.yml ] || { echo "Run this from a course folder (no _quarto.yml in $PWD)"; exit 1; }

# lectures/NAME.qmd or lectures/NAME-*.qmd ("05" or "05-loops")
lecture_files() {
  for f in lectures/"$1".qmd lectures/"$1"-*.qmd; do [ -f "$f" ] && echo "$f"; done
  return 0
}

pdf=0
layout=0
release=0
targets=()
for a in "$@"; do
  case "$a" in
    --pdf) pdf=1 ;;
    --layout) layout=1 ;;
    --strict) export COURSE_STRICT=1; layout=1 ;;
    --lenient) export COURSE_LENIENT=1 ;;
    --show-layout) export COURSE_LAYOUT_MARKS=1 ;;
    --clean) export COURSE_CLEAN=1 ;;
    --release) release=1 ;;
    -*) echo "Unknown option $a (build.sh [lecture ...] [--pdf] [--layout] [--strict] [--lenient] [--show-layout] [--clean] [--release])"; exit 1 ;;
    *)
      found="$(lecture_files "$a")"
      [ -n "$found" ] || { echo "No lecture matches '$a'"; exit 1; }
      while read -r f; do targets+=("$f"); done <<< "$found" ;;
  esac
done
[ "$pdf" = 1 ] && layout=1

if [ "$release" = 1 ]; then
  released=()
  if [ -f release.txt ]; then
    while read -r line; do
      name="$(echo "${line%%#*}" | tr -d '[:space:]')"
      [ -n "$name" ] || continue
      found="$(lecture_files "$name")"
      [ -n "$found" ] || { echo "release.txt: no lecture matches '$name'"; exit 1; }
      while read -r f; do released+=("$f"); done <<< "$found"
    done < release.txt
  else
    released=(lectures/[0-9]*.qmd)
  fi
  # named lectures: only those that are released
  if [ ${#targets[@]} -gt 0 ]; then
    kept=()
    for t in "${targets[@]}"; do
      for r in "${released[@]}"; do [ "$t" = "$r" ] && kept+=("$t"); done
    done
    released=("${kept[@]}")
  fi
  [ ${#released[@]} -gt 0 ] || { echo "No released lecture to build"; exit 1; }
  targets=("${released[@]}")
  names=()
  for t in "${targets[@]}"; do names+=("$(basename "$t" .qmd)"); done
  export COURSE_RELEASE="${names[*]}"
  echo "Release: ${names[*]}"
fi

cache="${SE_SLIDES_HOME:-$HOME/.cache/se-slides}"
quarto=quarto
[ -x "$cache/quarto/bin/quarto" ] && quarto="$cache/quarto/bin/quarto"

# The browser for PDF, layout report and Quarto's own needs (Mermaid in PDF output): as Find-Browser in
# build.ps1. Preferred: the chrome-headless-shell of bootstrap.sh, made for scripted printing.
find_browser() {
  if [ -n "${COURSE_BROWSER:-}" ]; then echo "$COURSE_BROWSER"; return; fi
  if [ -x "$cache/chrome-headless-shell/chrome-headless-shell" ]; then echo "$cache/chrome-headless-shell/chrome-headless-shell"; return; fi
  command -v google-chrome || command -v chromium || command -v chromium-browser || true
}
browser="$(find_browser)"
if [ -z "${QUARTO_CHROMIUM:-}" ] && [ -n "$browser" ]; then export QUARTO_CHROMIUM="$browser"; fi
# a browser that hangs must not block a build (timeout: GNU coreutils, missing on plain macOS)
limited() { if command -v timeout >/dev/null; then timeout 120 "$@"; else "$@"; fi; }
browser_args() {
  case "$browser" in *chrome-headless-shell*) ;; *) echo "--headless=new" ;; esac
  # --no-sandbox: Ubuntu 24.04 (GitHub runners) forbids the user namespaces of Chrome's sandbox
  echo "--disable-gpu --no-sandbox --run-all-compositor-stages-before-draw --virtual-time-budget=30000"
}

# Quarto 1.10 fails on a second explicitly named file in a website project: render one by one
# The index page lists the lectures' titles: render it with them.
if [ ${#targets[@]} -eq 0 ]; then
  "$quarto" render
else
  for t in "${targets[@]}"; do "$quarto" render "$t"; done
  if [ -f index.qmd ]; then "$quarto" render index.qmd; fi
fi

# Narration of the generated lecture videos against the slides (README: "Generated lecture videos").
# Errors (renamed slides, wrong [click] counts, slides without narration) fail --strict.
decks=()
for t in "${targets[@]:-lectures/[0-9]*.qmd}"; do
  for f in $t; do
    d="$(basename "$f" .qmd)"
    compgen -G "lectures/$d.narration.*.md" >/dev/null && decks+=("$d")
  done
done
if [ ${#decks[@]} -gt 0 ]; then
  status=0
  python3 "$(dirname "$0")/lecture-video/lv.py" check "${decks[@]}" --quiet || status=$?
  if [ "$status" = 2 ] && [ -n "${COURSE_STRICT:-}" ]; then echo "Narration errors, see above"; exit 1; fi
  [ "$status" -le 2 ] || exit "$status"
fi

if [ ${#targets[@]} -eq 0 ]; then targets=(lectures/[0-9]*.qmd); fi
if [ "$pdf" = 1 ] || [ "$layout" = 1 ]; then
  [ -n "$browser" ] || { echo "No browser for PDF export and layout report: run tools/bootstrap.sh or set COURSE_BROWSER"; exit 1; }
  echo "Browser: $browser"
  profile="$(mktemp -d)"
fi

# Slides of a deck as printed: headings outside code fences, without hidden slides
expected_pages() {
  awk '/^[ \t]*(```|~~~)/ { fence = !fence; next }
       !fence && /^#{1,2} / && !/visibility="hidden"/ { n++ }
       END { print n + 0 }' "$1"
}
pdf_pages() {
  python3 -c 'import re, sys; print(len(re.findall(rb"/Type /Page[^s]", open(sys.argv[1], "rb").read())))' "$1"
}

if [ "$pdf" = 1 ]; then
  mkdir -p _site/pdf
  for t in "${targets[@]}"; do
    d="$(basename "$t" .qmd)"
    out="$PWD/_site/pdf/$d.pdf"
    expected="$(expected_pages "$t")"
    echo "PDF  $d"
    # The print race (a 1-page PDF) is fixed in se-slides.js. Still, a PDF must have a page per slide:
    # if not, or if the browser hangs or writes nothing, try again (up to 4 attempts, as build.ps1), then fail.
    pages=0
    for attempt in 1 2 3 4; do
      rm -f "$out"
      # shellcheck disable=SC2046
      if ! limited "$browser" $(browser_args) --user-data-dir="$profile" --no-pdf-header-footer \
          --print-to-pdf="$out" "file://$PWD/_site/lectures/$d.html?print-pdf" >/dev/null 2>&1; then
        echo "     browser failed or timed out, retrying"
      fi
      if [ ! -f "$out" ]; then echo "     no PDF written, retrying"; continue; fi
      pages="$(pdf_pages "$out")"
      [ "$pages" -ge "$expected" ] && break
      echo "     only $pages of $expected pages, retrying"
    done
    [ -f "$out" ] || { echo "PDF export failed for $d after 4 attempts ($browser)"; exit 1; }
    [ "$pages" -ge "$expected" ] || { echo "PDF of $d has only $pages pages, expected at least $expected"; exit 1; }
  done
fi

# Layout report: as Test-Layout in build.ps1 (se-slides.js writes #course-layout-report into the DOM).
# Only warnings, also with --strict: printed as GitHub annotations in CI.
if [ "$layout" = 1 ]; then
  mkdir -p _build/layout
  total=0
  for t in "${targets[@]}"; do
    d="$(basename "$t" .qmd)"
    html="$PWD/_site/lectures/$d.html"
    [ -f "$html" ] || continue
    dom="_build/layout/$d.dom.html"
    # shellcheck disable=SC2046
    if ! limited "$browser" $(browser_args) --user-data-dir="$profile" --window-size=1280,720 \
        --dump-dom "file://$html?print-pdf" > "$dom" 2>/dev/null; then
      echo "::warning::Layout check of $d failed or timed out"; rm -f "$dom"; continue
    fi
    n="$(python3 - "$dom" "_build/layout/$d.txt" <<'EOF'
import html, json, re, sys
m = re.search(r'<div id="course-layout-report" hidden="">(.*?)</div>', open(sys.argv[1], encoding="utf-8").read(), re.S)
if not m:
    print(-1)
    sys.exit()
lines = [f"slide {p['page']}: {p['problem']} :: {p['title']}" for p in json.loads(html.unescape(m.group(1)))]
open(sys.argv[2], "w", encoding="utf-8").write("".join(l + "\n" for l in lines))
print(len(lines))
EOF
)"
    rm -f "$dom"
    if [ "$n" = -1 ]; then echo "::warning::Layout check of $d produced no report"; continue; fi
    if [ "$n" -gt 0 ]; then
      echo "LAYOUT $d - $n problem(s):"
      while read -r line; do
        echo "  $line"
        if [ -n "${GITHUB_ACTIONS:-}" ]; then echo "::warning title=Layout $d::$line"; fi
      done < "_build/layout/$d.txt"
    else
      echo "LAYOUT $d - ok"
    fi
    total=$((total + n))
  done
  [ "$total" -eq 0 ] || echo "$total layout problem(s), see _build/layout/ (warnings)"
fi
exit 0
