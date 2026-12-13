#!/usr/bin/env bash
# 문지기 VM(runveal-gate) 설치·전환. 각 단계는 다시 실행해도 같은 결과(멱등).
#   create   문지기 VM 만들기 (B1s, 같은 VNet, 공인 IP 없음, 시스템 관리 ID)
#   role     문지기 관리 ID → runveal-api VM 에 "RUNVEAL VM Power"(read·start·deallocate) 만
#   install  문지기에 Caddy(공식 저장소)·power 데몬 설치, 공개 지도·meta 스냅샷 복사
#   cutover  공인 IP(+DNS 이름)를 api → 문지기로 옮기고, api 의 caddy 를 내린다 (1~2분 끊김)
#   rollback cutover 되돌리기
#   check    상태 점검 (실패 항목 이름 출력, exit 1)
set -Eeuo pipefail
cd "$(dirname "$0")/../.."
source deploy/target.env
RG=${RG:-runveal-rg}
API_VM=${VM:-runveal-api}
GATE_VM=runveal-gate
SIZE=${SIZE:-Standard_B1s}
POWER_ROLE="RUNVEAL VM Power"
PIP=${API_VM}PublicIP
API_NIC=${API_VM}VMNic API_CFG=ipconfig${API_VM}
GATE_NIC=${GATE_VM}VMNic GATE_CFG=ipconfig${GATE_VM}
GATE_NSG=${GATE_VM}NSG

check() {
  local bad=()
  [ "$(az vm get-instance-view -g "$RG" -n "$GATE_VM" --query "instanceView.statuses[?starts_with(code,'PowerState/')].code|[0]" -o tsv 2>/dev/null)" = PowerState/running ] || bad+=(gate-running)
  [[ "$(az network nic show -g "$RG" -n "$GATE_NIC" --query "ipConfigurations[0].publicIPAddress.id" -o tsv 2>/dev/null)" == */$PIP ]] || bad+=(public-ip-on-gate)
  [ -z "$(az network nic show -g "$RG" -n "$API_NIC" --query "ipConfigurations[0].publicIPAddress.id" -o tsv 2>/dev/null)" ] || bad+=(api-has-no-public-ip)
  local pid api_id
  pid=$(az vm show -g "$RG" -n "$GATE_VM" --query identity.principalId -o tsv 2>/dev/null || true)
  api_id=$(az vm show -g "$RG" -n "$API_VM" --query id -o tsv)
  [ -n "$pid" ] && [ "$(az role assignment list --assignee "$pid" --all --query "length([?roleDefinitionName=='$POWER_ROLE' && scope=='$api_id'])" -o tsv)" = 1 ] &&
    [ "$(az role assignment list --assignee "$pid" --all --query "length(@)" -o tsv)" = 1 ] || bad+=(gate-role-exactly-one)
  [ "$(curl -s -o /dev/null -w '%{http_code}' "https://$HOST/api/v1/meta")" = 200 ] || bad+=(public-meta-200)
  if [ ${#bad[@]} -gt 0 ]; then printf 'FAIL: %s\n' "${bad[@]}"; exit 1; fi
  echo "check ok"
}

GATE_IP=${GATE_IP:-$(az network nic show -g "$RG" -n "$GATE_NIC" --query "ipConfigurations[0].privateIPAddress" -o tsv 2>/dev/null || true)}
API_PRIV=$(az network nic show -g "$RG" -n "$API_NIC" --query "ipConfigurations[0].privateIPAddress" -o tsv)
pip_on() { [[ "$(az network nic show -g "$RG" -n "$1" --query "ipConfigurations[0].publicIPAddress.id" -o tsv)" == */$PIP ]]; }
# 문지기 SSH: 공인 IP 가 문지기에 있으면 바로, 아니면 api(공인 IP 보유)를 거쳐 사설 IP 로
gate_x() {
  if pip_on "$GATE_NIC"; then ssh -i "$SSH_KEY" "$SSH_USER@$HOST" "$@"
  else ssh -i "$SSH_KEY" -o StrictHostKeyChecking=accept-new \
      -o ProxyCommand="ssh -i $SSH_KEY -W %h:%p $SSH_USER@$HOST" "$SSH_USER@$GATE_IP" "$@"; fi
}
# api SSH: 공인 IP 가 api 에 있으면 바로, 아니면 문지기를 거쳐
api_x() {
  if pip_on "$API_NIC"; then ssh -i "$SSH_KEY" "$SSH_USER@$HOST" "$@"
  else ssh -i "$SSH_KEY" -o StrictHostKeyChecking=accept-new \
      -o ProxyCommand="ssh -i $SSH_KEY -W %h:%p $SSH_USER@$HOST" "$SSH_USER@$API_PRIV" "$@"; fi
}
set_env() { # target.env 의 KEY=VAL 설정 (빈 VAL 이면 삭제)
  sed -i.bak "/^$1=/d" deploy/target.env && rm -f deploy/target.env.bak
  [ -z "$2" ] || echo "$1=$2" >> deploy/target.env
}

# api 의 공개 지도 중 문지기에 없는 버전만 복사
sync_maps() {
  local v
  for v in $(api_x "ls /srv/runveal/public-maps"); do
    gate_x "[ -d /srv/public-maps/$v ]" && continue
    echo "공개 지도 복사: $v"
    api_x "sudo tar -C /srv/runveal/public-maps/$v -cf - ." |
      gate_x "sudo mkdir -p /srv/public-maps/.in-$v && sudo tar --no-same-owner -C /srv/public-maps/.in-$v -xf - && sudo mv /srv/public-maps/.in-$v /srv/public-maps/$v"
  done
}
# 문지기 22 번은 내 IP 만 — 집 IP 가 바뀌면 cutover·rollback 의 SSH 가 막히므로 매번 갱신 (az 로, SSH 필요 없음)
allow_my_ssh() {
  az network nsg rule create -g "$RG" --nsg-name "$GATE_NSG" -n allow-ssh-me --priority 1000 --access Allow --protocol Tcp \
    --direction Inbound --destination-port-ranges 22 --source-address-prefixes "$(curl -fsS https://api.ipify.org)/32" -o none
}

create() {
  if ! az vm show -g "$RG" -n "$GATE_VM" -o none 2>/dev/null; then
    # 학생 무료: B1s 750시간 + P6(64GB Premium SSD). 할당량 없으면 SIZE=Standard_B2ats_v2
    az vm create -g "$RG" -n "$GATE_VM" --size "$SIZE" \
      --image Canonical:ubuntu-24_04-lts:server:latest \
      --admin-username "$SSH_USER" --ssh-key-values "$SSH_KEY.pub" \
      --vnet-name "${API_VM}VNET" --subnet "${API_VM}Subnet" --public-ip-address "" \
      --nsg "$GATE_NSG" --nsg-rule NONE \
      --os-disk-size-gb 64 --storage-sku Premium_LRS --assign-identity '[system]' -o none
  fi
  GATE_IP=$(az network nic show -g "$RG" -n "$GATE_NIC" --query "ipConfigurations[0].privateIPAddress" -o tsv)
  set_env GATE_IP "$GATE_IP"
  echo "gate $GATE_VM $GATE_IP"
}

role() {
  local pid api_id ci nsg_id
  pid=$(az vm show -g "$RG" -n "$GATE_VM" --query identity.principalId -o tsv)
  api_id=$(az vm show -g "$RG" -n "$API_VM" --query id -o tsv)
  az role assignment create --assignee-object-id "$pid" --assignee-principal-type ServicePrincipal \
    --role "$POWER_ROLE" --scope "$api_id" -o none
  # 배포 아이덴티티(runveal-gha)가 문지기 NSG 에 러너 IP 의 22 를 열고 닫는다 (deploy/gha-ssh.sh)
  ci=$(az identity show -g "$RG" -n runveal-gha --query principalId -o tsv)
  nsg_id=$(az network nsg show -g "$RG" -n "$GATE_NSG" --query id -o tsv)
  az role assignment create --assignee-object-id "$ci" --assignee-principal-type ServicePrincipal \
    --role "Network Contributor" --scope "$nsg_id" -o none
  echo "role ok"
}

install() {
  local pre=0
  pip_on "$API_NIC" && pre=1 # 1: 전환 전 (공인 IP 가 아직 api 에)
  # 키: api 와 같은 authorized_keys (로컬 키 + 배포 키). api 가 꺼져 있으면 건너뛴다 — 빈 값으로 덮으면 문지기에 못 들어간다
  local keys
  keys=$(api_x 'cat ~/.ssh/authorized_keys' 2>/dev/null || true)
  if [ -n "$keys" ]; then printf '%s\n' "$keys" | gate_x 'umask 077; cat > ~/.ssh/authorized_keys.new && mv ~/.ssh/authorized_keys.new ~/.ssh/authorized_keys'
  else echo "authorized_keys 건너뜀 (api 에 SSH 안 됨)"; fi
  gate_x "sudo bash -s" <<EOF
set -e
PRE=$pre
if ! command -v caddy >/dev/null; then
  apt-get update -qq && apt-get install -y -qq debian-keyring debian-archive-keyring apt-transport-https curl gpg >/dev/null
  curl -1sLf https://dl.cloudsmith.io/public/caddy/stable/gpg.key | gpg --dearmor --yes -o /usr/share/keyrings/caddy-stable-archive-keyring.gpg
  curl -1sLf https://dl.cloudsmith.io/public/caddy/stable/debian.deb.txt > /etc/apt/sources.list.d/caddy-stable.list
  apt-get update -qq && apt-get install -y -qq caddy >/dev/null
fi
# 전환 전엔 문지기 caddy 를 켜지 않는다 (cutover 가 켠다). 전환 후 재실행이면 그대로 둔다
[ "\$PRE" = 1 ] && { systemctl disable --now caddy >/dev/null 2>&1 || true; }
mkdir -p /srv/public-maps /srv/meta /opt/runveal /etc/runveal /etc/systemd/system/caddy.service.d
printf '[Service]\nEnvironment=SITE_ADDRESS=%s\nEnvironment=API_UPSTREAM=%s:8080\n' "$HOST" "$API_PRIV" > /etc/systemd/system/caddy.service.d/runveal.conf
printf 'SUBSCRIPTION_ID=%s\nRG=%s\nVM=%s\n' "$(az account show --query id -o tsv)" "$RG" "$API_VM" > /etc/runveal/power.env
EOF
  gate_x "cat > /tmp/Caddyfile" < deploy/gate/Caddyfile
  gate_x "cat > /tmp/power.py" < deploy/gate/power.py
  gate_x "cat > /tmp/runveal-power.service" < deploy/gate/runveal-power.service
  gate_x "sudo install -m 644 /tmp/Caddyfile /etc/caddy/Caddyfile && sudo install -m 644 /tmp/power.py /opt/runveal/power.py &&
    sudo install -m 644 /tmp/runveal-power.service /etc/systemd/system/ && rm /tmp/Caddyfile /tmp/power.py /tmp/runveal-power.service &&
    sudo SITE_ADDRESS=$HOST API_UPSTREAM=$API_PRIV:8080 caddy validate --config /etc/caddy/Caddyfile --adapter caddyfile >/dev/null 2>&1 ||
      { echo 'Caddyfile invalid'; exit 1; }
 sudo systemctl daemon-reload &&
    if [ $pre = 1 ]; then
      # power 데몬은 cutover 때 켠다 — 전환 전엔 문지기를 거치는 요청이 없어, 켜 두면 쉬는 중으로 보고 운영 api 를 꺼 버린다
      sudo systemctl disable --now runveal-power >/dev/null 2>&1 || true
    else
      sudo systemctl reload caddy && sudo systemctl restart runveal-power
    fi"
  sync_maps || echo "공개 지도 동기화 건너뜀 (api 에 SSH 안 됨)"
  if [ $pre = 1 ]; then
    # 인증서: api caddy 의 것을 옮겨 전환 직후 ACME 발급을 기다리지 않는다 (전환 후엔 문지기 것이 더 새것)
    api_x "sudo tar -C /var/lib/docker/volumes/runveal_caddy_data/_data -cf - caddy" |
      gate_x "sudo mkdir -p /var/lib/caddy/.local/share && sudo tar --no-same-owner -C /var/lib/caddy/.local/share -xf - && sudo chown -R caddy:caddy /var/lib/caddy"
    curl -fsS "https://$HOST/api/v1/meta" | gate_x "sudo tee /srv/meta/meta.json >/dev/null"
  else
    gate_x "curl -fsS http://$API_PRIV:8080/api/v1/meta -o /tmp/meta.json && sudo mv /tmp/meta.json /srv/meta/meta.json" ||
      echo "meta 스냅샷 건너뜀 (api 꺼짐) — 다음 배포가 갱신"
  fi
  echo "install ok"
}

cutover() {
  pip_on "$API_NIC" || { echo "이미 전환됨 (공인 IP 가 api 에 없음) — 문지기 갱신은 install"; exit 1; }
  gate_x "[ -f /etc/systemd/system/runveal-power.service ] && [ -s /srv/meta/meta.json ] && [ -n \"\$(ls /srv/public-maps)\" ]" ||
    { echo "문지기 준비 안 됨 — install 먼저"; exit 1; }
  local gate_key api_key my_ip
  gate_key=$(gate_x "cat /etc/ssh/ssh_host_ed25519_key.pub" | awk '{print $1" "$2}')
  api_key=$(api_x "cat /etc/ssh/ssh_host_ed25519_key.pub" | awk '{print $1" "$2}')
  my_ip=$(curl -fsS https://api.ipify.org)
  echo "[0/4] 끊기기 전에 공개 지도·meta 스냅샷 최신화"
  sync_maps
  curl -fsS "https://$HOST/api/v1/meta" | gate_x "sudo tee /srv/meta/meta.json >/dev/null"
  echo "[1/4] api: caddy 내리고 8080 을 VNet 에 연다 (여기서부터 끊김)"
  trap 'echo; echo "!! cutover 가 중간에 실패 — 운영이 끊겼을 수 있다. 복구: bash deploy/gate/setup.sh rollback"' ERR
  scp -q -i "$SSH_KEY" deploy/compose.yml "$SSH_USER@$HOST:/tmp/compose.yml"
  api_x "cd /srv/runveal && sudo cp compose.yml compose.yml.pre-gate && sudo install -m 644 /tmp/compose.yml compose.yml && rm /tmp/compose.yml &&
    sudo docker compose rm -sf caddy && sudo docker compose up -d --remove-orphans"
  echo "[2/4] 공인 IP $PIP: api → 문지기"
  az network nic ip-config update -g "$RG" --nic-name "$API_NIC" -n "$API_CFG" --remove publicIPAddress -o none
  az network nic ip-config update -g "$RG" --nic-name "$GATE_NIC" -n "$GATE_CFG" --public-ip-address "$PIP" -o none
  echo "[3/4] 문지기 방화벽: 80·443 전체, 22 는 내 IP($my_ip)만"
  az network nsg rule create -g "$RG" --nsg-name "$GATE_NSG" -n allow-web --priority 900 --access Allow --protocol Tcp \
    --direction Inbound --destination-port-ranges 80 443 -o none
  allow_my_ssh
  # 같은 이름(HOST)이 이제 문지기 → 호스트 키 갱신, api 는 사설 IP 로
  ssh-keygen -R "$HOST" >/dev/null 2>&1 || true
  ssh-keygen -R "$API_PRIV" >/dev/null 2>&1 || true
  printf '%s %s\n%s %s\n' "$HOST" "$gate_key" "$API_PRIV" "$api_key" >> ~/.ssh/known_hosts
  set_env API_IP "$API_PRIV"
  echo "[4/4] 문지기 caddy 켜기"
  local up=0
  for _ in $(seq 24); do ssh -i "$SSH_KEY" -o ConnectTimeout=5 "$SSH_USER@$HOST" true 2>/dev/null && { up=1; break; }; sleep 5; done
  [ $up = 1 ] || false # → ERR trap (복구 안내)
  gate_x "sudo systemctl enable --now caddy && sudo systemctl restart caddy && sudo systemctl enable --now runveal-power"
  trap - ERR
  echo "CI 변수 (gh 로 설정):"
  echo "  gh variable set VM_API_IP -R RUNVEAL/Backend -b $API_PRIV"
  printf '  gh variable set VM_KNOWN_HOSTS -R RUNVEAL/Backend -b "%s %s\n%s %s"\n' "$HOST" "$gate_key" "$API_PRIV" "$api_key"
}

rollback() {
  local api_key
  # 1) 데몬부터 확실히 끈다 — 남으면 api 가 직접 서비스하는 동안 쉬는 중으로 보고 끈다. 실패하면 여기서 멈춘다
  pip_on "$GATE_NIC" && allow_my_ssh
  gate_x "sudo systemctl disable --now caddy runveal-power; ! systemctl is-active --quiet runveal-power" ||
    { echo "문지기 power 데몬을 끄지 못함 — 중단 (IP 는 그대로)"; exit 1; }
  # 2) api 가 꺼져 있을 수 있다 (데몬이 deallocate 했으면)
  az vm start -g "$RG" -n "$API_VM" -o none
  api_key=$(api_x "cat /etc/ssh/ssh_host_ed25519_key.pub" | awk '{print $1" "$2}')
  az network nic ip-config update -g "$RG" --nic-name "$GATE_NIC" -n "$GATE_CFG" --remove publicIPAddress -o none
  az network nic ip-config update -g "$RG" --nic-name "$API_NIC" -n "$API_CFG" --public-ip-address "$PIP" -o none
  ssh-keygen -R "$HOST" >/dev/null 2>&1 || true
  printf '%s %s\n' "$HOST" "$api_key" >> ~/.ssh/known_hosts
  set_env API_IP ""
  for _ in $(seq 24); do ssh -i "$SSH_KEY" -o ConnectTimeout=5 "$SSH_USER@$HOST" true 2>/dev/null && break; sleep 5; done
  ssh -i "$SSH_KEY" "$SSH_USER@$HOST" "cd /srv/runveal && { [ -f compose.yml.pre-gate ] && sudo cp compose.yml.pre-gate compose.yml || true; } &&
    sudo COMPOSE_PROFILES=edge docker compose up -d"
  echo "rollback 완료 — CI 변수 VM_API_IP 를 지우고 VM_KNOWN_HOSTS 를 api 키로 되돌린다"
}

case ${1:-} in
  create|role|install|cutover|rollback|check) "$1" ;;
  *) sed -n '2,9p' "$0"; exit 1 ;;
esac
