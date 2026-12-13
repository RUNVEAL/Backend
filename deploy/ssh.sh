# deploy/*.sh 가 source 한다 (target.env 다음). 큰 서버(api)·문지기(gate) SSH.
# 전환 후: 공인 IP(HOST)는 문지기에 있고, api 는 문지기를 거쳐 사설 IP(API_IP)로 간다.
# 전환 전(API_IP 없음): api 가 HOST 그대로.
_jump() { echo "ssh -i $SSH_KEY -o BatchMode=yes -W %h:%p $SSH_USER@$HOST"; }
if [ -n "${API_IP:-}" ]; then
  API_TARGET="$SSH_USER@$API_IP"
  api_ssh() { ssh -i "$SSH_KEY" -o ProxyCommand="$(_jump)" "$API_TARGET" "$@"; }
  api_scp() { scp -q -i "$SSH_KEY" -o ProxyCommand="$(_jump)" "$@"; }
else
  API_TARGET="$SSH_USER@$HOST"
  api_ssh() { ssh -i "$SSH_KEY" "$API_TARGET" "$@"; }
  api_scp() { scp -q -i "$SSH_KEY" "$@"; }
fi
gate_ssh() { ssh -i "$SSH_KEY" "$SSH_USER@$HOST" "$@"; }

# 전환 전엔 api VM 의 caddy 가 앞에 선다 (compose profile "edge")
EDGE_PROFILE=$([ -z "${API_IP:-}" ] && echo edge || true)

# 문지기가 직접 주는 GET /api/v1/meta 스냅샷을 api 의 실제 값으로 갈아 끼운다 (배포·지도 교체 직후, smoke 전에)
gate_meta_snapshot() {
  [ -n "${API_IP:-}" ] || return 0
  gate_ssh "curl -fsS --retry 5 --retry-connrefused http://$API_IP:8080/api/v1/meta -o /tmp/meta.json &&
    sudo cp /tmp/meta.json /srv/meta/.meta.json && sudo mv /srv/meta/.meta.json /srv/meta/meta.json && rm /tmp/meta.json"
}

# 전환 후: 문지기 power 데몬에 활동을 남기고(배포 도중 쉬는 중으로 보고 끄지 않게, 꺼져 있으면 켠다),
# api 에 SSH 가 될 때까지 기다린다 (방금 켜진 VM 은 sshd 가 늦게 뜬다). 전환 전엔 아무것도 안 한다.
wake_api() {
  [ -n "${API_IP:-}" ] || return 0
  for _ in $(seq 60); do
    gate_ssh "curl -s -o /dev/null --max-time 3 http://127.0.0.1:9180/touch" || true
    ssh -i "$SSH_KEY" -o BatchMode=yes -o ConnectTimeout=5 -o ProxyCommand="$(_jump)" "$API_TARGET" true 2>/dev/null && return 0
    sleep 5
  done
  echo "api 에 SSH 안 됨 (5분)"
  return 1
}
