#!/usr/bin/env bash
set -euo pipefail
dest="$1"
revision=f46e514491172d15bd74b4abb1814cd2f05a763e
mkdir -p "$dest"
git -C "$dest" init -q
git -C "$dest" fetch -q --depth=1 https://github.com/FFmpeg/FFmpeg.git "$revision"
git -C "$dest" checkout -q --detach FETCH_HEAD
