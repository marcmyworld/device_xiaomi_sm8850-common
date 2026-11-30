#!/bin/bash
#
# SPDX-FileCopyrightText: The LineageOS Project
# SPDX-License-Identifier: Apache-2.0
#
# Applies patches/<project path>/*.patch to the source tree (git am), once.
# Run by vendorsetup.sh at envsetup; --check only reports.

set -u

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
PATCHES_DIR="${SCRIPT_DIR}/patches"
TOP="${ANDROID_BUILD_TOP:-$(cd "${SCRIPT_DIR}/../../.." && pwd)}"
MODE="${1:-apply}"

patch_subject() {
    git mailinfo /dev/null /dev/null < "$1" | sed -n 's/^Subject: //p'
}

is_applied() {
    local repo="$1" patch="$2" subject
    subject="$(patch_subject "$patch")"
    git -C "$repo" log -n 100 --format=%s | grep -Fqx "$subject" && return 0
    git -C "$repo" apply --check -R "$patch" 2>/dev/null
}

failed=0
while IFS= read -r patch; do
    rel="${patch#"${PATCHES_DIR}"/}"
    repo="${TOP}/$(dirname "$rel")"
    name="$(basename "$patch")"
    if ! git -C "$repo" rev-parse --git-dir > /dev/null 2>&1; then
        echo "sm8850-common: $(dirname "$rel") is not a git project, skipping $name" >&2
        failed=1
        continue
    fi
    if is_applied "$repo" "$patch"; then
        continue
    fi
    if [ "$MODE" = "--check" ]; then
        echo "sm8850-common: $name is not applied" >&2
        failed=1
    elif git -C "$repo" am -3 -q "$patch"; then
        echo "sm8850-common: applied $name to $(dirname "$rel")"
    else
        git -C "$repo" am --abort > /dev/null 2>&1
        echo "sm8850-common: $name does not apply to $(dirname "$rel")" >&2
        failed=1
    fi
done < <(find "$PATCHES_DIR" -name '*.patch' | sort)

exit "$failed"
