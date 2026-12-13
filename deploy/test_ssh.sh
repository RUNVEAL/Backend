#!/usr/bin/env bash
# deploy/ssh.sh 검증 (ssh·scp 를 가짜로 바꿔 인자만 기록). 실행: bash deploy/test_ssh.sh
set -euo pipefail
cd "$(dirname "$0")/.."
T=$(mktemp -d); trap 'rm -rf "$T"' EXIT
fail() { echo "FAIL: $*"; exit 1; }
cat > "$T/ssh" <<'EOF'
#!/usr/bin/env bash
echo "ssh $*" >> "$LOG"
# api 가 아직 안 떴다: 처음 두 번의 api SSH 확인은 실패
if [[ "$*" == *"10.0.0.4 true"* ]]; then n=$(grep -c "10.0.0.4 true" "$LOG"); [ "$n" -gt 2 ]; fi
EOF
cp "$T/ssh" "$T/scp"; sed -i.bak 's/^echo "ssh/echo "scp/' "$T/scp"; chmod +x "$T/ssh" "$T/scp"
cat > "$T/sleep" <<'EOF'
#!/usr/bin/env bash
true
EOF
chmod +x "$T/sleep"
run() { # $1 = API_IP, 나머지 = 셸 코드
  local api=$1; shift
  LOG=$T/log; : > "$LOG"; export LOG
  PATH="$T:$PATH" HOST=gate.example SSH_USER=runveal SSH_KEY=/k API_IP=$api \
    bash -c "source deploy/ssh.sh; $*"
}

# 전환 전: 지금과 똑같다
run "" 'api_ssh hi; echo "EDGE=$EDGE_PROFILE"; wake_api' > "$T/out"
grep -q '^ssh -i /k runveal@gate.example hi$' "$T/log" || fail "pre: api_ssh direct ($(cat "$T/log"))"
grep -q '^EDGE=edge$' "$T/out" || fail "pre: EDGE_PROFILE"
[ "$(wc -l < "$T/log")" -eq 1 ] || fail "pre: wake_api must do nothing"
echo "ok pre-cutover"

# 전환 후: api 는 문지기를 거쳐, wake_api 는 touch 하고 api SSH 가 될 때까지 기다린다
run 10.0.0.4 'api_ssh hi; echo "EDGE=[$EDGE_PROFILE]"; wake_api' > "$T/out"
grep -q 'ProxyCommand=ssh -i /k -o BatchMode=yes -W %h:%p runveal@gate.example runveal@10.0.0.4 hi' "$T/log" || fail "post: api_ssh via gate"
grep -q '^EDGE=\[\]$' "$T/out" || fail "post: EDGE_PROFILE empty"
grep -q 'runveal@gate.example curl -s -o /dev/null --max-time 3 http://127.0.0.1:9180/touch' "$T/log" || fail "post: touch"
[ "$(grep -c '10.0.0.4 true' "$T/log")" -eq 3 ] || fail "post: waits for api sshd ($(grep -c '10.0.0.4 true' "$T/log"))"
echo "ok post-cutover"

# release.sh: 전환 전엔 caddy 도 재생성 (단일 파일 bind mount 라 Caddyfile 변경을 반영하려면 필요)
grep -q -- '--force-recreate api ${EDGE_PROFILE:+caddy}' deploy/release.sh || fail "release: recreate caddy before cutover"
grep -q '^wake_api$' deploy/release.sh || fail "release: wake_api"
grep -q '^wake_api$' deploy/push-map.sh || fail "push-map: wake_api"
echo PASS
