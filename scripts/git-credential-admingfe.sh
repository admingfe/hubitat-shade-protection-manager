#!/bin/sh
# Git credential helper for this repo only: hands git the admingfe GitHub token from gh,
# so jonathan-c213 can stay the active gh account for every other repo.
# Wired up by scripts/bootstrap.ps1.
[ "$1" = "get" ] || exit 0
echo "username=admingfe"
echo "password=$(gh auth token -u admingfe)"
