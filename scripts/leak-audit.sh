#!/usr/bin/env bash
# Fails when tracked files or built APKs contain local machine details or credentials.
#
# Usage: scripts/leak-audit.sh [apk-directory ...]
#   With no argument, APKs under app/build/outputs/apk are scanned when present.
#   LEAK_AUDIT_EXTRA_PATTERNS may name a file, kept outside the repository, with one extended
#   regular expression per line (for example your own user or host names).
#
# Prints LEAK_AUDIT=CLEAN and exits 0, or the offending lines, LEAK_AUDIT=FOUND and exits 1.
# Accepted matches are listed in scripts/leak-audit.allow. Patterns are written so that this
# file does not match itself.
set -u -o pipefail

cd "$(git rev-parse --show-toplevel)" || exit 2
ALLOW_FILE=scripts/leak-audit.allow
WORK="$(mktemp -d)"
trap 'rm -rf "$WORK"' EXIT

cat > "$WORK/patterns" <<'PATTERNS'
/home/[A-Za-z0-9._-]+/
/Users/[A-Za-z0-9._-]+/
[A-Za-z]:[\\/]+Users[\\/]+
/mnt/[a-z]/Users
\b(W[S]L|w[s]l)[0-9]?\b
(127\.0\.0\.1|localhost):1?[5]037
ADB_SERVER_SOCKE[T]=
gh[pousr]_[A-Za-z0-9]{36}
github_pat_[A-Za-z0-9_]{22,}
AKIA[0-9A-Z]{16}
-----BEGIN [A-Z ]*PRIVATE KEY-----[A-Za-z0-9+/\\]{16}
-----BEGIN [A-Z ]*PRIVATE KEY-----$
PATTERNS
if [ -n "${LEAK_AUDIT_EXTRA_PATTERNS:-}" ]; then
  grep -v '^[[:space:]]*$' "$LEAK_AUDIT_EXTRA_PATTERNS" >> "$WORK/patterns" || exit 2
fi

found=0

# allowed <path> <line>: true when the line matches nothing once the accepted text is removed.
allowed() {
  local path="$1" line="$2" entry_path literal
  [ -f "$ALLOW_FILE" ] || return 1
  while IFS=$'\t' read -r entry_path literal; do
    case "$entry_path" in ''|'#'*) continue ;; esac
    [ "$entry_path" = "$path" ] && [ -n "$literal" ] && line="${line//"$literal"/}"
  done < "$ALLOW_FILE"
  ! grep -qE -f "$WORK/patterns" <<< "$line"
}

# Tracked files.
git ls-files -z | xargs -0 grep -nIHE -f "$WORK/patterns" -- > "$WORK/hits" 2> "$WORK/errors"
if [ -s "$WORK/errors" ]; then
  cat "$WORK/errors" >&2
  exit 2
fi
while IFS= read -r hit; do
  [ -n "$hit" ] || continue
  path="${hit%%:*}"
  rest="${hit#*:}"
  if ! allowed "$path" "${rest#*:}"; then
    printf '%s\n' "$hit"
    found=1
  fi
done < "$WORK/hits"

# APK contents (dex, native libraries, resources and assets).
if [ "$#" -gt 0 ]; then apk_dirs=("$@"); else apk_dirs=(app/build/outputs/apk); fi
count=0
while IFS= read -r -d '' apk; do
  count=$((count + 1))
  rm -rf "$WORK/apk"
  unzip -qq -o "$apk" -d "$WORK/apk" || exit 2
  while IFS= read -r hit; do
    [ -n "$hit" ] || continue
    entry="${hit%%:*}"
    entry="${entry#"$WORK"/apk/}"
    if ! allowed "apk:$entry" "${hit#*:}"; then
      printf '%s!%s: %s\n' "$apk" "$entry" "${hit#*:}"
      found=1
    fi
  done < <(LC_ALL=C grep -raoHE -f "$WORK/patterns" "$WORK/apk" | head -n 50)
done < <(find "${apk_dirs[@]}" -name '*.apk' -print0 2> /dev/null)
echo "Scanned $(git ls-files | wc -l | tr -d ' ') tracked files and $count APK(s)."

if [ "$found" -ne 0 ]; then
  echo "LEAK_AUDIT=FOUND"
  exit 1
fi
echo "LEAK_AUDIT=CLEAN"
