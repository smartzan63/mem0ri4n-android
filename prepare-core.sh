#!/usr/bin/env bash
set -euo pipefail
cd "$(dirname "$0")"
rev=222ede6e7ba7bf3a6bc238d7b594b8367df1cff5
mkdir core
git -c safe.directory="$PWD/core" -C core init -q
git -c safe.directory="$PWD/core" -C core fetch --depth 1 https://github.com/smartzan63/mem0ri4n.git "$rev"
git -c safe.directory="$PWD/core" -C core checkout -q --detach "$rev"
git -c safe.directory="$PWD/core" -C core apply --check ../folder-index.patch
git -c safe.directory="$PWD/core" -C core apply ../folder-index.patch
