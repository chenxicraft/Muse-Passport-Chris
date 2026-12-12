#!/usr/bin/env bash
set -euo pipefail
repo=$(cd "$(dirname "$0")/.." && pwd)
source_skill="$repo/skills/muse-passport"
skills_dir="${CODEX_HOME:-$HOME/.codex}/skills"
target="$skills_dir/muse-passport"
mkdir -p "$skills_dir"
if [ -e "$target" ]; then
    if cmp -s "$source_skill/SKILL.md" "$target/SKILL.md"; then
        echo "Muse Passport skill already installed."
        exit 0
    fi
    echo "A different Muse Passport skill is already installed at $target." >&2
    exit 1
fi
mkdir "$target"
cp "$source_skill/SKILL.md" "$target/SKILL.md"
echo 'Muse Passport skill installed. Reopen Codex from this repository and invoke $muse-passport.'
