#!/usr/bin/env bash
# Throwaway E2E stack (docs/03-设计/架构.md §1.2 "E2E 环境隔离", PRD US-84).
#
#   e2e/scripts/env.sh up      check → down -v → up --build --wait (fresh metadb = initial state)
#   e2e/scripts/env.sh down    check → down -v --rmi local (skipped when E2E_KEEP=1)
#   e2e/scripts/env.sh check   only the checks below
#   e2e/scripts/env.sh compose <args>   checks, then `docker compose <args>` on the E2E project
#                                       (used by specs: restart backend, psql into metadb)
#
# Environment:
#   E2E_PROJECT    compose project, must match ^aibi-e2e-[a-z0-9-]{1,40}$ (default aibi-e2e-local)
#   E2E_HTTP_PORT  host port for Nginx (default 18080)
#   E2E_KEEP=1     `down` leaves the stack running for debugging
#   E2E_PULL       compose `up --pull` policy: missing (default) | never | always
#
# Exit codes: 2 = bad project name (no docker command was run);
#             3 = the project has a container or named volume without org.aibi.env=e2e (nothing removed);
#             4 = docker could not list the project's containers or volumes (nothing removed, no compose).
#
# Never add: `docker compose down -v` without -p, `docker volume rm <name>`, any prune, or
# TRUNCATE / DROP against a database (架构 §1.2).
set -euo pipefail

readonly NAME_RE='^aibi-e2e-[a-z0-9-]{1,40}$'
readonly E2E_LABEL='org.aibi.env'
readonly E2E_VALUE='e2e'

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)"
readonly ROOT

usage() {
  echo "usage: $0 up|down|check|compose <args...>" >&2
  exit 64
}

[[ $# -ge 1 ]] || usage
cmd="$1"
shift
case "$cmd" in
  up | down | check) [[ $# -eq 0 ]] || usage ;;
  compose) [[ $# -ge 1 ]] || usage ;;
  *) usage ;;
esac

project="${E2E_PROJECT:-aibi-e2e-local}"
# Step 1: the name decides everything else, so it is checked before any docker command.
if ! [[ "$project" =~ $NAME_RE ]]; then
  echo "env.sh: refusing E2E_PROJECT='$project': it must match $NAME_RE (E2E never touches dev/demo projects)" >&2
  exit 2
fi

port="${E2E_HTTP_PORT:-18080}"
if ! [[ "$port" =~ ^[0-9]{1,5}$ ]] || ((port < 1 || port > 65535)); then
  echo "env.sh: E2E_HTTP_PORT='$port' is not a port number" >&2
  exit 64
fi

pull="${E2E_PULL:-missing}"
case "$pull" in missing | never | always) ;; *)
  echo "env.sh: E2E_PULL='$pull' must be missing, never or always" >&2
  exit 64
  ;;
esac

compose() {
  # The shell variable wins over --env-file, so the E2E port overrides BI_HTTP_PORT in .env.e2e.
  BI_HTTP_PORT="$port" docker compose -p "$project" \
    -f "$ROOT/docker-compose.yml" -f "$ROOT/docker-compose.e2e.yml" \
    --env-file "$ROOT/e2e/.env.e2e" "$@"
}

# Step 2: everything compose created for this project must carry the E2E label.
# Only named volumes are checked (com.docker.compose.volume): anonymous volumes from the images'
# VOLUME lines cannot be labelled by the override file; they hang off the checked containers.
# "Could not list" is not "nothing to list": if either listing fails, refuse (exit 4) before any
# compose command. Outputs are captured in variables so the exit codes are actually seen.
check_labels() {
  local containers volumes bad=0 kind name value
  if ! containers="$(docker ps -a --filter "label=com.docker.compose.project=$project" \
    --format "container	{{.Names}}	{{.Label \"$E2E_LABEL\"}}")"; then
    echo "env.sh: could not list the containers of project '$project'; refusing to continue" >&2
    exit 4
  fi
  if ! volumes="$(docker volume ls --filter "label=com.docker.compose.project=$project" \
    --filter "label=com.docker.compose.volume" \
    --format "volume	{{.Name}}	{{.Label \"$E2E_LABEL\"}}")"; then
    echo "env.sh: could not list the named volumes of project '$project'; refusing to continue" >&2
    exit 4
  fi
  while IFS=$'\t' read -r kind name value; do
    [[ -n "$name" ]] || continue
    if [[ "$value" != "$E2E_VALUE" ]]; then
      echo "env.sh: $kind '$name' of project '$project' has no $E2E_LABEL=$E2E_VALUE label; refusing to reset" >&2
      bad=1
    fi
  done <<<"$containers
$volumes"
  if ((bad)); then
    exit 3
  fi
}

check_labels

case "$cmd" in
  check)
    echo "env.sh: project '$project' is safe to reset"
    ;;
  compose)
    compose "$@"
    ;;
  up)
    echo "env.sh: resetting '$project' (port $port)"
    compose down -v --remove-orphans
    compose up -d --build --wait --pull "$pull"
    echo "env.sh: '$project' is up at http://localhost:$port"
    ;;
  down)
    if [[ "${E2E_KEEP:-}" == "1" ]]; then
      echo "env.sh: E2E_KEEP=1, leaving '$project' running at http://localhost:$port"
      exit 0
    fi
    compose down -v --remove-orphans --rmi local
    echo "env.sh: '$project' removed"
    ;;
esac
