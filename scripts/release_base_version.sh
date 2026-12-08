#!/usr/bin/env bash
# Print the main VERSION that this checkout must increase, or nothing when no
# increase is required. Like the Quality workflow, commits already on main and
# Dependabot pull requests only need consistent release metadata.
set -euo pipefail

git fetch -q origin main 2>/dev/null || true
if git merge-base --is-ancestor HEAD origin/main 2>/dev/null; then
  exit 0
fi

author="$(gh pr view --json author -q .author.login 2>/dev/null || true)"
case "$author" in
  app/dependabot | "dependabot[bot]")
    echo "Dependabot pull request: no version increase required." >&2
    exit 0
    ;;
esac

git show origin/main:VERSION 2>/dev/null || true
