#!/usr/bin/env bash
# Acceptance of the E2E isolation (docs/03-设计/架构.md §1.2, PRD US-84; #36). Run by hand when
# env.sh, the compose files or the override change; paste the summary into the PR.
#
#   1. Two throwaway projects a / b: a marker user created in a survives a full E2E run on b.
#   2. E2E_PROJECT=aibi → exit 2, and env.sh runs no docker command at all (fake docker on PATH);
#      the real container / volume list is identical before and after.
#   3. A project started with docker-compose.yml only (no E2E labels) → exit 3; its volume survives.
#   4. docker fails to list containers or volumes → env.sh exits non-zero without any compose call.
#
# Uses ports 18081 / 18082. Cleans up after itself: a and b through env.sh, x with an explicit -p
# (x has no E2E label, so env.sh rightly refuses to remove it).
set -uo pipefail
ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)"
ENV_SH="$ROOT/e2e/scripts/env.sh"
WORK="$(mktemp -d)"
trap 'rm -rf "$WORK"' EXIT

pass=0
fail=0
result() { # name ok detail
  if [[ "$2" == 1 ]]; then
    pass=$((pass + 1))
    echo "PASS  $1"
  else
    fail=$((fail + 1))
    echo "FAIL  $1  $3"
  fi
}

# ---------- 2. E2E_PROJECT=aibi ----------
snapshot() { docker ps -a --format '{{.ID}} {{.Names}} {{.Status}}' | sort; docker volume ls -q | sort; }
snapshot >"$WORK/before"
mkdir "$WORK/bin"
cat >"$WORK/bin/docker" <<EOF
#!/bin/sh
echo "\$*" >> "$WORK/docker-calls"
exit 99
EOF
chmod +x "$WORK/bin/docker"
for cmd in up down check; do
  PATH="$WORK/bin:$PATH" E2E_PROJECT=aibi bash "$ENV_SH" "$cmd" >/dev/null 2>"$WORK/err"
  rc=$?
  result "2. E2E_PROJECT=aibi env.sh $cmd exits 2" "$([[ $rc == 2 ]] && echo 1)" "rc=$rc"
done
PATH="$WORK/bin:$PATH" E2E_PROJECT=aibi bash "$ENV_SH" compose down -v >/dev/null 2>&1
rc=$?
result "2. E2E_PROJECT=aibi env.sh compose down -v exits 2" "$([[ $rc == 2 ]] && echo 1)" "rc=$rc"
result "2. no docker command was run" "$([[ ! -s $WORK/docker-calls ]] && echo 1)" "$(cat "$WORK/docker-calls" 2>/dev/null)"
snapshot >"$WORK/after"
result "2. containers and volumes unchanged" "$(cmp -s "$WORK/before" "$WORK/after" && echo 1)" "$(diff "$WORK/before" "$WORK/after")"

# ---------- 4. docker cannot list containers / volumes ----------
# "Could not list" must not be taken for "project does not exist" (PR #81 review): a fake docker
# fails on `ps` or `volume` and succeeds on everything else; env.sh must stop before compose.
cat >"$WORK/bin/docker" <<EOF
#!/bin/sh
echo "\$*" >> "$WORK/docker-calls-4"
[ "\$1" = "\$FAKE_DOCKER_FAIL" ] && exit 1
exit 0
EOF
chmod +x "$WORK/bin/docker"
for failing in ps volume; do
  for cmd in up down; do
    rm -f "$WORK/docker-calls-4"
    FAKE_DOCKER_FAIL=$failing PATH="$WORK/bin:$PATH" E2E_PROJECT=aibi-e2e-ok bash "$ENV_SH" "$cmd" >/dev/null 2>&1
    rc=$?
    result "4. docker $failing fails: env.sh $cmd exits non-zero" "$([[ $rc != 0 ]] && echo 1)" "rc=$rc"
    result "4. docker $failing fails: env.sh $cmd runs no docker compose" \
      "$(! grep -q '^compose' "$WORK/docker-calls-4" 2>/dev/null && echo 1)" "$(cat "$WORK/docker-calls-4")"
  done
done

# ---------- 3. project without the override file ----------
X=aibi-e2e-x
docker compose -p "$X" -f "$ROOT/docker-compose.yml" --env-file "$ROOT/e2e/.env.e2e" up -d --wait --pull never metadb >/dev/null 2>&1
vol_x="$(docker volume ls -q --filter "label=com.docker.compose.project=$X" --filter label=com.docker.compose.volume)"
E2E_PROJECT=$X bash "$ENV_SH" up >"$WORK/x.out" 2>&1
rc=$?
result "3. unlabelled $X: env.sh up exits 3" "$([[ $rc == 3 ]] && echo 1)" "rc=$rc $(cat "$WORK/x.out")"
E2E_PROJECT=$X bash "$ENV_SH" down >/dev/null 2>&1
rc=$?
result "3. unlabelled $X: env.sh down exits 3" "$([[ $rc == 3 ]] && echo 1)" "rc=$rc"
result "3. volume $vol_x still there" "$([[ -n $vol_x ]] && docker volume inspect "$vol_x" >/dev/null 2>&1 && echo 1)" ""
docker compose -p "$X" -f "$ROOT/docker-compose.yml" --env-file "$ROOT/e2e/.env.e2e" down -v >/dev/null 2>&1

# ---------- 1. two projects ----------
A=aibi-e2e-a
B=aibi-e2e-b
E2E_PROJECT=$A E2E_HTTP_PORT=18081 E2E_PULL=never bash "$ENV_SH" up >"$WORK/a.out" 2>&1 || { cat "$WORK/a.out"; exit 1; }
marker="marker-$(date +%s)"
marker_pw="Marker-Passw0rd-1"
J="$WORK/cookies"
api() { # method path [json]
  local t
  t="$(awk '$6=="XSRF-TOKEN"{print $7}' "$J" 2>/dev/null)"
  curl -s -o /dev/null -w '%{http_code}' -c "$J" -b "$J" -X "$1" -H "X-XSRF-TOKEN: $t" \
    -H 'Content-Type: application/json' ${3:+-d "$3"} "http://localhost:18081$2"
}
login_a() { # user password → http code
  rm -f "$J"
  api GET /api/auth/csrf >/dev/null
  api POST /api/auth/login "{\"username\":\"$1\",\"password\":\"$2\"}"
}
admin_pw="$(sed -n 's/^BI_ADMIN_PASSWORD=//p' "$ROOT/e2e/.env.e2e")"
code="$(login_a admin "$admin_pw")"
api GET /api/auth/csrf >/dev/null
code2="$(api POST /api/users "{\"username\":\"$marker\",\"displayName\":\"marker\",\"role\":\"VIEWER\",\"password\":\"$marker_pw\"}")"
result "1. marker user created in $A" "$([[ $code == 200 && $code2 == 201 ]] && echo 1)" "login=$code create=$code2"

(cd "$ROOT/e2e" && E2E_PROJECT=$B E2E_HTTP_PORT=18082 E2E_PULL=never npm test >"$WORK/b.out" 2>&1)
rc=$?
result "1. full E2E run (npm test, with reset) on $B passed" "$([[ $rc == 0 ]] && echo 1)" "rc=$rc"
grep -E '^ +[0-9]+ (passed|failed|skipped|flaky)' "$WORK/b.out" | sed 's/^ */      /'
result "1. $B removed after the run" "$([[ -z $(docker ps -aq --filter label=com.docker.compose.project=$B) ]] && echo 1)" ""
for service in frontend backend; do
  result "1. $B $service image removed" "$(images=$(docker image ls -q "$B-$service:latest") && [[ -z "$images" ]] && echo 1)" ""
  result "1. $A $service image preserved" "$(docker image inspect "$A-$service:latest" >/dev/null && echo 1)" ""
done
code="$(login_a "$marker" "$marker_pw")"
result "1. marker user still logs in on $A" "$([[ $code == 200 ]] && echo 1)" "login=$code"
E2E_PROJECT=$A bash "$ENV_SH" down >/dev/null 2>&1

echo "isolation: $pass passed, $fail failed"
((fail == 0))
