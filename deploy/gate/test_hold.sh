#!/usr/bin/env bash
# 문지기 Caddy 검증 (로컬 docker). 실행: bash deploy/gate/test_hold.sh
# - /api/v1/meta · /maps 는 즉시 200 (큰 서버 없이)
# - 큰 서버가 10초 뒤에 뜨면, 그 사이 POST /match 는 붙잡혔다가 200 + 본문 그대로 전달
# - 큰 서버가 끝내 안 뜨면 약 25초 뒤 503 SERVER_STARTING + Retry-After: 15
# - 모든 요청이 /touch 를 거친다, Caddy 로그에 좌표 없음
set -euo pipefail
cd "$(dirname "$0")"
N=gate-test-$$
W=$(mktemp -d)
PORT=${PORT:-18081}
cleanup() { docker rm -f $N-caddy $N-touch $N-api >/dev/null 2>&1 || true; docker network rm $N >/dev/null 2>&1 || true; rm -rf "$W"; }
trap 'rc=$?; [ $rc -ne 0 ] && docker logs $N-caddy 2>&1 | tail -5 | cut -c1-500; cleanup' EXIT
fail() { echo "FAIL: $*"; exit 1; }

mkdir -p "$W/maps" "$W/meta"
echo '{"x":1}' > "$W/maps/x.json"
echo '{"mapVersions":{"current":"test"}}' > "$W/meta/meta.json"

# /touch 대역: 호출 수를 센다
cat > "$W/touch.py" <<'PY'
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
n = 0
class H(BaseHTTPRequestHandler):
    def do_GET(self):
        global n
        if self.path == "/count":
            body = str(n).encode()
        else:
            n += 1; body = b""
        self.send_response(200); self.send_header("Content-Length", str(len(body))); self.end_headers(); self.wfile.write(body)
    def log_message(self, *a): pass
ThreadingHTTPServer(("0.0.0.0", 9180), H).serve_forever()
PY
# 큰 서버 대역: POST 는 본문을 그대로 돌려준다
cat > "$W/api.py" <<'PY'
import time; time.sleep(10)
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
class H(BaseHTTPRequestHandler):
    def do_POST(self):
        b = self.rfile.read(int(self.headers["Content-Length"]))
        self.send_response(200); self.send_header("Content-Length", str(len(b))); self.end_headers(); self.wfile.write(b)
    def do_GET(self):
        self.send_response(200); self.send_header("Content-Length", "2"); self.end_headers(); self.wfile.write(b"ok")
    def log_message(self, *a): pass
ThreadingHTTPServer(("0.0.0.0", 8080), H).serve_forever()
PY

[ -f Caddyfile ] || fail "Caddyfile 없음"
docker network create $N >/dev/null
docker run -d --name $N-touch --network $N -v "$W/touch.py:/t.py:ro" caddy:2.10 sh -c 'apk add -q python3 >/dev/null 2>&1; python3 /t.py' >/dev/null
docker run -d --name $N-caddy --network $N -p $PORT:80 \
  -e SITE_ADDRESS=:80 -e API_UPSTREAM=$N-api:8080 -e TOUCH_UPSTREAM=$N-touch:9180 \
  -v "$PWD/Caddyfile:/etc/caddy/Caddyfile:ro" -v "$W/maps:/srv/public-maps:ro" -v "$W/meta:/srv/meta:ro" \
  caddy:2.10 >/dev/null
for _ in $(seq 60); do docker exec $N-touch sh -c 'command -v python3' >/dev/null 2>&1 && curl -s -o /dev/null localhost:$PORT/maps/x.json && break; sleep 1; done
sleep 2

U=http://localhost:$PORT
code=$(curl -s -o "$W/meta.out" -w '%{http_code} %{time_total}' $U/api/v1/meta)
[[ $code == 200* ]] && grep -q '"current":"test"' "$W/meta.out" || fail "meta: $code"
echo "ok meta ($code)"
[[ $(curl -s -o /dev/null -w '%{http_code}' $U/maps/x.json) == 200 ]] || fail "maps"
echo "ok maps"
[[ $(curl -s -o /dev/null -w '%{http_code}' $U/readyz) == 404 ]] || fail "readyz must be 404"
echo "ok internal 404"
[[ $(curl -s -o /dev/null -w '%{http_code}' $U/maps/missing.json) == 404 ]] || fail "missing map must stay 404"
echo "ok missing map 404"

# 큰 서버를 띄운다 (10초 뒤 listen) — 그 사이 POST 는 붙잡혀야 한다
docker run -d --name $N-api --network $N -v "$W/api.py:/a.py:ro" caddy:2.10 sh -c 'apk add -q python3 >/dev/null 2>&1; python3 /a.py' >/dev/null
head -c 200000 /dev/urandom | base64 > "$W/body"
start=$(date +%s)
code=$(curl -s -o "$W/echo" -w '%{http_code}' -X POST --data-binary @"$W/body" -H 'Content-Type: application/json' $U/api/v1/match)
took=$(( $(date +%s) - start ))
[[ $code == 200 ]] || fail "held POST: $code after ${took}s"
cmp -s "$W/body" "$W/echo" || fail "POST body changed"
(( took >= 5 && took <= 25 )) || fail "held POST took ${took}s"
echo "ok held POST 200 after ${took}s, body intact"

# 큰 서버가 없으면 약 25초 뒤 503
docker rm -f $N-api >/dev/null
start=$(date +%s)
curl -s -D "$W/h" -o "$W/b" $U/api/v1/dong?lat=37.5563\&lng=126.9236 || true
took=$(( $(date +%s) - start ))
head -1 "$W/h" | grep -q " 503" || fail "expected 503, got $(head -1 "$W/h")"
grep -qi '^retry-after: 15' "$W/h" || fail "Retry-After"
grep -q '"code":"SERVER_STARTING"' "$W/b" || fail "body: $(cat "$W/b")"
(( took >= 20 && took <= 32 )) || fail "503 after ${took}s"
echo "ok 503 SERVER_STARTING after ${took}s"

touches=$(docker exec $N-touch wget -qO- 127.0.0.1:9180/count 2>/dev/null || echo 0)
(( touches >= 6 )) || fail "touch count $touches"
echo "ok touch called $touches times"
! docker logs $N-caddy 2>&1 | grep -q '37.5563' || fail "coordinates in caddy log"
echo "ok no coordinates in caddy log"
echo PASS
