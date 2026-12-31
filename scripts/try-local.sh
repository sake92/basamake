#!/bin/bash
# Builds the server and opens a VS Code window with it and the local extension.
# Run it again after a change: it rebuilds, and reloads the window of that project.
#
# Usage: scripts/try-local.sh [project-folder] [more arguments for code]
# The extension is ../basamake-vscode, or BASAMAKE_VSCODE if set.
set -euo pipefail

project="$(cd "${1:-$(dirname "$0")/../examples/hello}" && pwd)"
if [ $# -gt 0 ]; then shift; fi

cd "$(dirname "$0")/.."
# the main checkout, also when this is a git worktree
main_checkout="$(dirname "$(git rev-parse --path-format=absolute --git-common-dir)")"
extension="${BASAMAKE_VSCODE:-$main_checkout/../basamake-vscode}"
if [ ! -f "$extension/package.json" ]; then
  echo "No extension in $extension. Clone https://github.com/sake92/basamake-vscode there, or set BASAMAKE_VSCODE." >&2
  exit 1
fi
extension="$(cd "$extension" && pwd)"

./scripts/build-jar.sh

if [ ! -d "$extension/node_modules" ]; then (cd "$extension" && npm ci); fi

# Renamed into place, because a running server must keep its old file.
cp .deder/out/modules-lsp/assembly/out.jar "$extension/basamake.jar.tmp"
mv "$extension/basamake.jar.tmp" "$extension/basamake.jar"

# VS Code reloads an open window that has the same extension path, and ignores the folder it is given.
# So each project gets its own path. In the main checkout, to be the same from every worktree.
links="$main_checkout/tmp/try-local"
link="$links/$(basename "$project")-$(printf %s "$project" | cksum | cut -d' ' -f1)"
mkdir -p "$links"
ln -sfn "$extension" "$link"

echo "Opening $project"
code --extensionDevelopmentPath="$link" "$project" "$@"
