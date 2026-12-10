#!/usr/bin/env bash
# Fails if anything that looks like a real credential is committed. Example values in .env.example
# and test fixtures are allow-listed by pattern.
set -euo pipefail
cd "$(dirname "$0")/.."
patterns=(
  'ghp_[A-Za-z0-9]{36}'
  'github_pat_[A-Za-z0-9_]{50,}'
  'AKIA[0-9A-Z]{16}'
  'xox[baprs]-[A-Za-z0-9-]{10,}'
  '-----BEGIN (RSA |EC |OPENSSH )?PRIVATE KEY-----'
  '[MN][A-Za-z0-9_-]{23,25}\.[A-Za-z0-9_-]{6}\.[A-Za-z0-9_-]{27,38}'
  'eyJ[A-Za-z0-9_-]{20,}\.[A-Za-z0-9_-]{20,}\.[A-Za-z0-9_-]{20,}'
  '[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}.*(API[_-]?KEY|api[_-]?key)'
)
status=0
for p in "${patterns[@]}"; do
  if git ls-files -z | xargs -0 grep -nIE -- "$p" 2>/dev/null | grep -v '^scripts/check-secrets.sh'; then
    echo "::error::possible secret matching /$p/"
    status=1
  fi
done
if git ls-files | grep -E '(^|/)\.env$'; then
  echo "::error::.env must not be committed"
  status=1
fi
[ $status -eq 0 ] && echo "No secrets found."
exit $status
