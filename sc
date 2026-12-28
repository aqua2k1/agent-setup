#!/usr/bin/env bash
# sc — lightweight skill updater.
#
# Reads config.toml and reconciles ~/.agents/skills with it.
# Commands:
#   check    validate config; print ALL errors at once; exit 1 if any
#   dry-run  print what sync would do; write nothing
#   sync     perform the reconciliation
#
# Exit codes: 0 success, 1 errors, 2 usage.
# Requires: bash (3.2+), yq (mikefarah, TOML-capable), git, tar, awk.

set -eo pipefail

HOME_DIR="${SKILLCTL_HOME:-$HOME/.agents}"
CONFIG="$HOME_DIR/config.toml"
SKILLS_DIR="$HOME_DIR/skills"
STATE_DIR="$HOME_DIR/.state"
MANAGED_FILE="$STATE_DIR/managed"

ERRORS=()

add_error() { ERRORS+=("$1"); }

print_errors() {
  local e
  for e in "${ERRORS[@]}"; do
    printf 'sc: %s\n' "$e" >&2
  done
}

# ---------- config ----------
# Populate NAMES/REPOS/PATHS/DMIS (parallel indexed arrays).
read_config() {
  NAMES=(); REPOS=(); PATHS=(); DMIS=()
  if [ ! -f "$CONFIG" ]; then
    add_error "config not found: $CONFIG"
    return 1
  fi
  local n i
  if ! n=$(yq eval '.skills | length' "$CONFIG" 2>/dev/null); then
    add_error "config is not valid TOML (or .skills is unreadable)"
    return 1
  fi
  for ((i = 0; i < n; i++)); do
    NAMES[$i]=$(yq eval ".skills[$i].name" "$CONFIG")
    REPOS[$i]=$(yq eval ".skills[$i].repo" "$CONFIG")
    PATHS[$i]=$(yq eval ".skills[$i].path" "$CONFIG")
    DMIS[$i]=$(yq eval ".skills[$i].disable-model-invocation" "$CONFIG")
    [ "${PATHS[$i]}" = "null" ] && PATHS[$i]="."
  done
  return 0
}

in_config() {
  local target="$1" i
  for ((i = 0; i < ${#NAMES[@]}; i++)); do
    [ "${NAMES[$i]}" = "$target" ] && return 0
  done
  return 1
}

# ---------- validation (collects every error, never aborts early) ----------
valid_name() {
  case "$1" in
    "" | null) return 1 ;;
  esac
  printf '%s' "$1" | grep -Eq '^[a-z0-9]+(-[a-z0-9]+)*$'
}

validate() {
  ERRORS=()
  read_config || return 1
  local i n=${#NAMES[@]} dups

  if [ "$n" -gt 0 ]; then
    dups=$(printf '%s\n' "${NAMES[@]}" | sort | uniq -d)
    if [ -n "$dups" ]; then
      while IFS= read -r d; do
        add_error "duplicate skill name: $d"
      done <<< "$dups"
    fi
  fi

  for ((i = 0; i < n; i++)); do
    local name="${NAMES[$i]}" repo="${REPOS[$i]}" path="${PATHS[$i]}" dmi="${DMIS[$i]}"

    valid_name "$name" || add_error "entry $i: invalid name: '$name'"

    if [ "$repo" = "null" ] || [ -z "$repo" ]; then
      add_error "entry $i ($name): missing repo"
    elif [ "${repo#-}" != "$repo" ]; then
      add_error "entry $i ($name): repo looks like an option: '$repo'"
    fi

    if [ "$path" != "." ]; then
      case "$path" in
        /*) add_error "entry $i ($name): path is absolute: '$path'" ;;
      esac
      case "/$path/" in
        */../*) add_error "entry $i ($name): path contains '..': '$path'" ;;
      esac
      case "$path" in
        *\\*) add_error "entry $i ($name): path contains backslash: '$path'" ;;
      esac
    fi

    case "$dmi" in
      null | true | false) ;;
      *) add_error "entry $i ($name): disable-model-invocation must be true/false, got '$dmi'" ;;
    esac

    if [ "$repo" = "local" ] && [ ! -d "$SKILLS_DIR/$name" ]; then
      add_error "entry $i ($name): repo=local but directory missing: $SKILLS_DIR/$name"
    fi
  done

  [ "${#ERRORS[@]}" -eq 0 ]
}

# ---------- actions ----------
# Set disable-model-invocation in a SKILL.md frontmatter block (idempotent).
apply_dmi() {
  local file="$1" val="$2"
  [ "$val" = "null" ] && return 0
  [ -f "$file" ] || { add_error "SKILL.md not found: $file"; return 1; }
  awk -v val="$val" '
    n == 0 && $0 == "---" { fm = 1; n = 1; print; next }
    fm && $0 == "---"     { if (!seen) { print "disable-model-invocation: " val } fm = 0; print; next }
    fm && index($0, "disable-model-invocation:") == 1 { print "disable-model-invocation: " val; seen = 1; next }
    { print }
  ' "$file" > "$file.tmp" && mv "$file.tmp" "$file"
}

apply_git() {
  local name="$1" repo="$2" path="$3"
  local tmp r
  tmp=$(mktemp -d)
  r="$tmp/r"
  if [ "$path" = "." ]; then
    git clone -q --filter=blob:none --depth=1 -- "$repo" "$r"
    rm -rf "$SKILLS_DIR/$name"
    mkdir -p "$SKILLS_DIR/$name"
    (cd "$r" && tar -cf - --exclude='./.git' .) | (cd "$SKILLS_DIR/$name" && tar -xf -)
  else
    git clone -q --filter=blob:none --no-checkout --depth=1 -- "$repo" "$r"
    git -C "$r" sparse-checkout init --cone
    git -C "$r" sparse-checkout set -- "$path"
    git -C "$r" checkout -q
    rm -rf "$SKILLS_DIR/$name"
    mkdir -p "$SKILLS_DIR/$name"
    cp -R "$r/$path/." "$SKILLS_DIR/$name/"
  fi
  rm -rf "$tmp"
}

# ---------- commands ----------
cmd_check() {
  validate || true
  if [ "${#ERRORS[@]}" -gt 0 ]; then
    print_errors
    exit 1
  fi
  printf 'sc: config OK (%d skills)\n' "${#NAMES[@]}"
}

cmd_dry_run() {
  validate || true
  if [ "${#ERRORS[@]}" -gt 0 ]; then
    print_errors
    exit 1
  fi
  local i n=${#NAMES[@]} m
  for ((i = 0; i < n; i++)); do
    local name="${NAMES[$i]}" repo="${REPOS[$i]}" path="${PATHS[$i]}" dmi="${DMIS[$i]}"
    case "$repo" in
      skip)  printf '%-18s skip\n' "$name" ;;
      local) printf '%-18s local  (disable-model-invocation=%s)\n' "$name" "${dmi:-keep}" ;;
      *)     printf '%-18s git    %s (path=%s, disable-model-invocation=%s)\n' "$name" "$repo" "$path" "${dmi:-keep}" ;;
    esac
  done
  if [ -f "$MANAGED_FILE" ]; then
    while IFS= read -r m; do
      in_config "$m" || printf '%-16s remove\n' "$m"
    done < "$MANAGED_FILE"
  fi
}

cmd_sync() {
  validate || true
  if [ "${#ERRORS[@]}" -gt 0 ]; then
    print_errors
    exit 1
  fi
  mkdir -p "$SKILLS_DIR" "$STATE_DIR"

  local i n=${#NAMES[@]} m
  local -a git_names=()
  local changed=0

  # Remove managed skills that left the config.
  if [ -f "$MANAGED_FILE" ]; then
    while IFS= read -r m; do
      if ! in_config "$m"; then
        rm -rf "$SKILLS_DIR/$m"
        printf 'Removed %s\n' "$m"
        changed=1
      fi
    done < "$MANAGED_FILE"
  fi

  for ((i = 0; i < n; i++)); do
    local name="${NAMES[$i]}" repo="${REPOS[$i]}" path="${PATHS[$i]}" dmi="${DMIS[$i]}"
    case "$repo" in
      skip)
        ;;
      local)
        apply_dmi "$SKILLS_DIR/$name/SKILL.md" "$dmi"
        printf 'Updated %s\n' "$name"
        changed=1
        ;;
      *)
        apply_git "$name" "$repo" "$path"
        apply_dmi "$SKILLS_DIR/$name/SKILL.md" "$dmi"
        git_names+=("$name")
        printf 'Updated %s\n' "$name"
        changed=1
        ;;
    esac
  done

  # Record managed (git) skill names for future removals.
  : > "$MANAGED_FILE"
  for m in "${git_names[@]}"; do
    printf '%s\n' "$m" >> "$MANAGED_FILE"
  done

  [ "$changed" -eq 1 ] && printf 'Run /reload in Pi to refresh skills.\n'
}

# ---------- entry ----------
case "${1:-}" in
  check)   cmd_check ;;
  dry-run) cmd_dry_run ;;
  sync)    cmd_sync ;;
  *)
    printf 'usage: sc {check|dry-run|sync}\n' >&2
    exit 2
    ;;
esac