#!/usr/bin/env bash
# `npm test`: fresh E2E stack → all Playwright specs → tear down (PRD US-84).
# Extra arguments go to `playwright test` (e.g. `npm test -- tests/auth.spec.ts`).
# E2E_KEEP=1 keeps the stack afterwards; see e2e/README.md for the other variables.
set -uo pipefail
cd "$(dirname "${BASH_SOURCE[0]}")/.."

bash scripts/env.sh up
rc=$?
if ((rc != 0)); then
  # 2 / 3 / 4: the safety checks refused; nothing was started, and nothing may be touched.
  if ((rc != 2 && rc != 3 && rc != 4)); then
    # Build failure or `--wait` timeout: print the state and logs before they are deleted.
    echo "run.sh: env.sh up failed (exit $rc); container state and logs follow" >&2
    bash scripts/env.sh compose ps -a || true
    bash scripts/env.sh compose logs --no-color --tail=200 || true
    bash scripts/env.sh down || true
  fi
  exit "$rc"
fi

npx playwright test "$@"
rc=$?

bash scripts/env.sh down || true
exit "$rc"
