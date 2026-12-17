#!/usr/bin/env bash
# Linux/macOS/CI counterpart of bootstrap.ps1, for the browser only: downloads chrome-headless-shell
# (Chrome for Testing, channel Stable, as bootstrap.ps1) into the shared tool cache
# ($SE_SLIDES_HOME, default ~/.cache/se-slides), where tools/build.sh finds it.
# Quarto and the JDK come from the system (or, in CI, from the workflow's setup actions).
#   bootstrap.sh            download it if missing
#   bootstrap.sh --update   download the current Stable again
set -euo pipefail
channel=Stable
cache="${SE_SLIDES_HOME:-$HOME/.cache/se-slides}"
target="$cache/chrome-headless-shell"

case "$(uname -s)-$(uname -m)" in
  Linux-x86_64) platform=linux64 ;;
  Darwin-arm64) platform=mac-arm64 ;;
  Darwin-x86_64) platform=mac-x64 ;;
  *) echo "No chrome-headless-shell for $(uname -s) $(uname -m): set COURSE_BROWSER to a Chrome or Chromium"; exit 1 ;;
esac

if [ -x "$target/chrome-headless-shell" ] && [ "${1:-}" != --update ]; then
  echo "chrome-headless-shell: $target"
  exit 0
fi

url="$(curl -fsSL https://googlechromelabs.github.io/chrome-for-testing/last-known-good-versions-with-downloads.json |
  python3 -c "import json, sys
d = json.load(sys.stdin)['channels']['$channel']['downloads']['chrome-headless-shell']
print(next(x['url'] for x in d if x['platform'] == '$platform'))")"
echo "Downloading $url"
tmp="$(mktemp -d)"
curl -fsSL "$url" -o "$tmp/shell.zip"
unzip -q "$tmp/shell.zip" -d "$tmp"
mkdir -p "$cache"
rm -rf "$target"
mv "$tmp/chrome-headless-shell-$platform" "$target"
rm -rf "$tmp"
"$target/chrome-headless-shell" --version || true
echo "chrome-headless-shell: $target"
