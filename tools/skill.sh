#!/usr/bin/env bash
# Installs or removes the `synckit` skill (skills/synckit) in a Claude Code profile.
#
#   tools/skill.sh install | uninstall
#
# Profile: PROFILE=<dir> if given (no questions). Otherwise candidates are $CLAUDE_CONFIG_DIR,
# ~/.claude, ~/.config/claude and ~/.claude-* (existing ones); the script names the one it found and
# asks to confirm (or to pick, when there are several). Answers are read from stdin: no answer means no.
#
# The skill is copied (self-contained), with a VERSION file marking it as installed from this repo.
# An existing `synckit` skill without that marker is never replaced or removed.
set -euo pipefail

ACTION="${1:-}"
REPO="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
SRC="$REPO/skills/synckit"
MARKER="installed-by=synckit make install-skill"

die() { echo "error: $*" >&2; exit 1; }
[[ "$ACTION" == install || "$ACTION" == uninstall ]] || die "usage: $0 install|uninstall"
[[ -f "$SRC/SKILL.md" ]] || die "skill sources not found at $SRC"

ask() { # ask <prompt> -> sets REPLY; empty on EOF
  local answer=""
  printf '%s' "$1"
  IFS= read -r answer || true
  REPLY="$answer"
}

# ---- choose the profile -------------------------------------------------------------
if [[ -n "${PROFILE:-}" ]]; then
  profile="$PROFILE"
  echo "Claude Code profile (from PROFILE): $profile"
else
  candidates=()
  add() { local d="$1"; [[ -z "$d" ]] && return; for c in "${candidates[@]:-}"; do [[ "$c" == "$d" ]] && return; done; candidates+=("$d"); }
  [[ -n "${CLAUDE_CONFIG_DIR:-}" ]] && add "${CLAUDE_CONFIG_DIR%/}"
  for d in "$HOME/.claude" "$HOME/.config/claude" "$HOME"/.claude-*; do [[ -d "$d" ]] && add "$d"; done
  [[ ${#candidates[@]} -eq 0 ]] && add "$HOME/.claude"

  if [[ ${#candidates[@]} -eq 1 ]]; then
    profile="${candidates[0]}"
    how="default location"; [[ -n "${CLAUDE_CONFIG_DIR:-}" ]] && how="CLAUDE_CONFIG_DIR"
    [[ -d "$profile" ]] || how="$how, does not exist yet"
    echo "Claude Code profile found: $profile ($how)"
  else
    echo "Several Claude Code profiles found:"
    for i in "${!candidates[@]}"; do echo "  $((i + 1))) ${candidates[$i]}"; done
    ask "Which one? [1-${#candidates[@]}, empty to cancel] "
    [[ "$REPLY" =~ ^[0-9]+$ ]] && (( REPLY >= 1 && REPLY <= ${#candidates[@]} )) || { echo "Cancelled."; exit 1; }
    profile="${candidates[$((REPLY - 1))]}"
  fi
fi

target="${profile%/}/skills/synckit"
ours() { [[ -f "$target/VERSION" ]] && grep -qxF "$MARKER" "$target/VERSION"; }

confirm() {
  [[ -n "${PROFILE:-}" ]] && return 0
  ask "$1 [y/N] "
  [[ "$REPLY" =~ ^[Yy]([Ee][Ss])?$ ]] || { echo "Cancelled."; exit 1; }
}

# ---- install --------------------------------------------------------------------------
if [[ "$ACTION" == install ]]; then
  if [[ -e "$target" || -L "$target" ]] && ! ours; then
    die "$target exists and was not installed by synckit's make install-skill; not touching it. Remove or rename it first."
  fi
  verb="Install"; ours && verb="Update"
  confirm "$verb the synckit skill at $target?"
  version="$(sed -n 's/^synckitVersion=//p' "$REPO/gradle.properties")"
  commit="$(git -C "$REPO" rev-parse --short HEAD 2>/dev/null || echo none)"
  [[ -n "$(git -C "$REPO" status --porcelain 2>/dev/null)" ]] && commit="$commit (+uncommitted changes)"
  mkdir -p "$(dirname "$target")"
  tmp="$(mktemp -d "$(dirname "$target")/.synckit-skill.XXXXXX")"
  cp -R "$SRC/." "$tmp/"
  rm -f "$tmp/VERSION"
  cat > "$tmp/VERSION" <<EOF
$MARKER
source=$REPO
version=$version
commit=$commit
date=$(date +%F)
EOF
  rm -rf "$target"
  mv "$tmp" "$target"
  echo "Installed: $target (synckit $version, commit $commit)."
  echo "Use it from an app repo in Claude Code: /synckit status (start a new session to pick it up)."
  exit 0
fi

# ---- uninstall ------------------------------------------------------------------------
if [[ ! -e "$target" && ! -L "$target" ]]; then
  echo "Nothing to remove: $target does not exist."
  exit 0
fi
ours || die "$target was not installed by synckit's make install-skill; not touching it."
confirm "Remove the synckit skill at $target?"
rm -rf "$target"
echo "Removed: $target"
