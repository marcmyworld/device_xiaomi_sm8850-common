#!/bin/bash
#
# SPDX-FileCopyrightText: The LineageOS Project
# SPDX-License-Identifier: Apache-2.0
#
# Applies patches/<project path>/*.patch to the source tree (git am), once.
# Optional <name>.variants/*.patch alternatives are probed with git apply --check
# So ROM-specific variants are selected cleanly.
# Run by vendorsetup.sh at envsetup; --check only reports.

set -u

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
PATCHES_DIR="${SCRIPT_DIR}/patches"
TOP="${ANDROID_BUILD_TOP:-$(cd "${SCRIPT_DIR}/../../.." && pwd)}"
MODE="${1:-apply}"

case "$MODE" in
    --check|-c)
        MODE="check"
        ;;
    apply|--apply|-a)
        MODE="apply"
        ;;
    *)
        echo "[!] sm8850-common: Unknown option '$MODE' (expected apply or --check)" >&2
        exit 2
        ;;
esac

if [ ! -d "$PATCHES_DIR" ]; then
    echo "[!] WARNING: sm8850-common: Patches directory missing at $PATCHES_DIR" >&2
    exit 1
fi

patch_subject() {
    git mailinfo /dev/null /dev/null < "$1" 2>/dev/null | sed -n 's/^Subject: //p'
}

patch_candidates() {
    local patch="$1"
    local vdir="${patch%.patch}.variants"
    printf '%s\n' "$patch"
    if [ -d "$vdir" ]; then
        find "$vdir" -maxdepth 1 -type f -name '*.patch' | sort
    fi
}

find_applied_candidate() {
    local repo="$1" patch="$2" cand subject subjects=""
    while IFS= read -r cand; do
        [ -z "$cand" ] && continue
        if git -C "$repo" apply --check -R "$cand" 2>/dev/null; then
            printf '%s\n' "$cand"
            return 0
        fi
    done < <(patch_candidates "$patch")

    subjects="$(git -C "$repo" log -n 100 --format=%s 2>/dev/null || true)"
    [ -z "$subjects" ] && return 1
    while IFS= read -r cand; do
        [ -z "$cand" ] && continue
        subject="$(patch_subject "$cand")"
        if [ -n "$subject" ] && printf '%s\n' "$subjects" | grep -Fqx "$subject"; then
            printf '%s\n' "$cand"
            return 0
        fi
    done < <(patch_candidates "$patch")
    return 1
}

select_applicable_candidate() {
    local repo="$1" patch="$2" cand
    while IFS= read -r cand; do
        [ -z "$cand" ] && continue
        if git -C "$repo" apply --check "$cand" 2>/dev/null; then
            printf '%s\n' "$cand"
            return 0
        fi
    done < <(patch_candidates "$patch")
    return 1
}

format_patch_name() {
    local primary="$1" selected="${2:-$1}"
    local base
    base="$(basename "$primary")"
    if [ -n "$selected" ] && [ "$selected" != "$primary" ]; then
        printf '%s (%s)' "$base" "$(basename "$selected")"
    else
        printf '%s' "$base"
    fi
}

C_BOLD=""
C_GREEN=""
C_CYAN=""
C_RESET=""
if [ -t 1 ] && [ -z "${NO_COLOR:-}" ]; then
    C_BOLD=$'\033[1m'
    C_GREEN=$'\033[32m'
    C_CYAN=$'\033[36m'
    C_RESET=$'\033[0m'
fi

C_ERR_RED=""
C_ERR_BOLD_RED=""
C_ERR_RESET=""
if [ -t 2 ] && [ -z "${NO_COLOR:-}" ]; then
    C_ERR_RED=$'\033[31m'
    C_ERR_BOLD_RED=$'\033[1;31m'
    C_ERR_RESET=$'\033[0m'
fi

patches=()
max_repo_len=18
while IFS= read -r patch; do
    [ -z "$patch" ] && continue
    patches+=("$patch")
    rel="${patch#"${PATCHES_DIR}"/}"
    repo_rel="$(dirname "$rel")"
    if [ "${#repo_rel}" -gt "$max_repo_len" ]; then
        max_repo_len="${#repo_rel}"
    fi
done < <(find "$PATCHES_DIR" -type f -name '*.patch' ! -path '*.variants/*' | sort)

total_count="${#patches[@]}"
if [ "$total_count" -eq 0 ]; then
    printf '%s>> Warning: No .patch files found in %s%s\n' "$C_ERR_BOLD_RED" "$PATCHES_DIR" "$C_ERR_RESET" >&2
    exit 1
fi

log_patch() {
    local badge="$1"
    local color="$2"
    local reset="$3"
    local repo_rel="$4"
    local status="$5"
    local patch_name="$6"
    local pad=""
    [ "${#badge}" -eq 3 ] && pad=" "
    printf '  %s%s%s%s  %-*s  %-17s  %s\n' \
        "$color" "$badge" "$reset" "$pad" "$max_repo_len" "$repo_rel" "$status" "$patch_name"
}

printf '%s>> sm8850-common :: source patches (%s)%s\n' "$C_BOLD" "$MODE" "$C_RESET"

applied_count=0
unapplied_count=0
failed_count=0

for patch in "${patches[@]}"; do
    rel="${patch#"${PATCHES_DIR}"/}"
    repo_rel="$(dirname "$rel")"
    repo="${TOP}/${repo_rel}"
    name="$(basename "$patch")"

    if ! git -C "$repo" rev-parse --git-dir > /dev/null 2>&1; then
        log_patch "[!]" "$C_ERR_RED" "$C_ERR_RESET" "$repo_rel" "Not a git repo" "$name" >&2
        failed_count=$((failed_count + 1))
        continue
    fi

    if chosen="$(find_applied_candidate "$repo" "$patch")"; then
        log_patch "[OK]" "$C_GREEN" "$C_RESET" "$repo_rel" "Already applied" "$(format_patch_name "$patch" "$chosen")"
        applied_count=$((applied_count + 1))
        continue
    fi

    has_variants=0
    [ -d "${patch%.patch}.variants" ] && has_variants=1
    chosen="$(select_applicable_candidate "$repo" "$patch" || true)"

    if [ "$MODE" = "check" ]; then
        if [ -n "$chosen" ] || [ "$has_variants" -eq 0 ]; then
            log_patch "[!]" "$C_ERR_RED" "$C_ERR_RESET" "$repo_rel" "Patch NOT applied" "$(format_patch_name "$patch" "$chosen")" >&2
            unapplied_count=$((unapplied_count + 1))
        else
            log_patch "[!]" "$C_ERR_RED" "$C_ERR_RESET" "$repo_rel" "No variant match" "$name" >&2
            failed_count=$((failed_count + 1))
        fi
        continue
    fi

    if [ -z "$chosen" ]; then
        if [ "$has_variants" -eq 1 ]; then
            log_patch "[!]" "$C_ERR_RED" "$C_ERR_RESET" "$repo_rel" "No variant match" "$name" >&2
            failed_count=$((failed_count + 1))
            continue
        fi
        chosen="$patch"
    fi

    if git -C "$repo" am -3 -q "$chosen" > /dev/null 2>&1; then
        log_patch "[+]" "$C_CYAN" "$C_RESET" "$repo_rel" "Applied" "$(format_patch_name "$patch" "$chosen")"
        applied_count=$((applied_count + 1))
    else
        git -C "$repo" am --abort > /dev/null 2>&1 || true
        log_patch "[!]" "$C_ERR_RED" "$C_ERR_RESET" "$repo_rel" "Failed to apply" "$(format_patch_name "$patch" "$chosen")" >&2
        failed_count=$((failed_count + 1))
    fi
done

if [ "$MODE" = "check" ]; then
    if [ "$unapplied_count" -gt 0 ] || [ "$failed_count" -gt 0 ]; then
        printf '%s>> Warning: %s/%s applied, %s unapplied, %s failed%s\n' \
            "$C_ERR_BOLD_RED" "$applied_count" "$total_count" "$unapplied_count" "$failed_count" "$C_ERR_RESET" >&2
        exit 1
    fi
    printf '%s>> Done: %s/%s applied%s\n' \
        "${C_BOLD}${C_GREEN}" "$applied_count" "$total_count" "$C_RESET"
    exit 0
fi

if [ "$failed_count" -gt 0 ]; then
    printf '%s>> Warning: %s/%s applied, %s failed%s\n' \
        "$C_ERR_BOLD_RED" "$applied_count" "$total_count" "$failed_count" "$C_ERR_RESET" >&2
    exit 1
fi

printf '%s>> Done: %s/%s applied%s\n' \
    "${C_BOLD}${C_GREEN}" "$applied_count" "$total_count" "$C_RESET"
exit 0
