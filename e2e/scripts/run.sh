#!/usr/bin/env bash
# `npm test`: fresh E2E stack → all Playwright specs → tear down (PRD US-84).
# Extra arguments go to `playwright test` (e.g. `npm test -- tests/auth.spec.ts`).
# E2E_KEEP=1 keeps the stack afterwards; see e2e/README.md for the other variables.
set -uo pipefail
cd "$(dirname "${BASH_SOURCE[0]}")/.."

bash scripts/env.sh up
rc=$?
if ((rc != 0)); then
  # 2 / 3: the safety checks refused the project; nothing was started, nothing to tear down.
  if ((rc != 2 && rc != 3)); then
    bash scripts/env.sh down || true
  fi
  exit "$rc"
fi

npx playwright test "$@"
rc=$?

bash scripts/env.sh down || true
exit "$rc"
