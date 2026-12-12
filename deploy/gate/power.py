"""큰 서버(runveal-api) 전원 관리 — 문지기 VM에서 돈다.

- 요청이 오면(Caddy forward_auth → GET 127.0.0.1:9180/touch) 활동을 기록하고, 꺼져 있으면 켠다.
- 60초마다: IDLE_MINUTES 동안 요청이 없으면 deallocate 한다 (WARM_HOURS 를 주면 그 시간대엔 미리 켜 둔다)
  (OS 종료만 하면 계속 과금되므로 반드시 deallocate).
- 프라이버시: 요청의 URI·헤더·IP를 읽지도 남기지도 않는다. 로그는 상태 변화와 액션뿐.

표준 라이브러리만 쓴다. Azure 는 이 VM 의 관리 ID(IMDS 토큰)로 ARM REST 를 직접 부른다.
환경변수: SUBSCRIPTION_ID, RG(runveal-rg), VM(runveal-api), IDLE_MINUTES(30), WARM_HOURS(기본 "" = 없음, 예 "06-09,18-24" KST)
"""
import json
import logging
import os
import threading
import time
import urllib.request
from dataclasses import dataclass
from datetime import datetime, timedelta, timezone
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer

KST = timezone(timedelta(hours=9))
LOG = logging.getLogger("power")
OFF = ("deallocated", "stopped")


@dataclass(frozen=True)
class Config:
    idle_minutes: int = 30
    warm_hours: str = ""  # 비우면 요청 시에만 켠다. 예: "06-09,18-24" (KST)
    start_debounce_s: int = 60
    state_cache_s: int = 15


def in_warm_hours(now: datetime, spec: str) -> bool:
    """spec "06-09,18-24": 시작 시각 포함, 끝 시각 제외 (KST)."""
    h = now.astimezone(KST).hour
    for part in filter(None, (p.strip() for p in spec.split(","))):
        a, b = (int(x) for x in part.split("-"))
        if a <= h < b:
            return True
    return False


def decide(now, last_activity, state, last_start, cfg: Config) -> str:
    """"start" | "stop" | "none". state 는 Azure PowerState/* 에서 접두사를 뗀 값."""
    warm = in_warm_hours(now, cfg.warm_hours)
    idle = now - last_activity >= timedelta(minutes=cfg.idle_minutes)
    if state in OFF and (warm or not idle):
        if last_start is None or now - last_start >= timedelta(seconds=cfg.start_debounce_s):
            return "start"
        return "none"
    if state in ("running", "stopped") and idle and not warm:  # stopped(OS 종료만)도 과금 → deallocate
        return "stop"
    return "none"


class Daemon:
    def __init__(self, clock, azure, cfg: Config):
        self.clock, self.azure, self.cfg = clock, azure, cfg
        self.lock = threading.Lock()
        self.last_activity = clock()  # 재시작 직후 쓰던 서버를 바로 끄지 않는다
        self.last_start = None
        self.state, self.state_at = "unknown", None

    def touch(self, headers=None) -> str:
        """요청 1건. headers 는 일부러 읽지 않는다 (좌표·IP 무로그).

        활동만 기록하고, 다른 스레드가 Azure 를 부르는 중이면 기다리지 않고 돌아간다 —
        ARM·IMDS 가 느릴 때 요청마다 스레드가 쌓여 문지기(1GB)가 멈추지 않게."""
        now = self.clock()
        self.last_activity = now
        if not self.lock.acquire(blocking=False):
            return "none"
        try:
            fresh = self.state_at is not None and now - self.state_at < timedelta(seconds=self.cfg.state_cache_s)
            if fresh and self.state == "running":
                return "none"  # 켜져 있으면 Azure 를 부르지 않는다 (요청마다 ARM 호출 방지)
            return self._act(now, refresh=not fresh)
        finally:
            self.lock.release()

    def tick(self) -> str:
        with self.lock:
            return self._act(self.clock(), refresh=True)

    def _act(self, now, refresh: bool) -> str:
        if refresh:
            try:
                state = self.azure.power_state()
            except Exception as e:  # noqa: BLE001 — 네트워크·ARM 오류는 다음 판단 때 다시
                LOG.warning("power_state failed: %s", type(e).__name__)
                return "none"
            if state != self.state:
                LOG.info("state %s -> %s", self.state, state)
            self.state, self.state_at = state, now
        action = decide(now, self.last_activity, self.state, self.last_start, self.cfg)
        try:
            if action == "start":
                self.last_start = now  # 실패해도 debounce — 409(deallocating 중) 등은 다음 판단 때 다시
                LOG.info("start")
                self.azure.start()
                self.state = "starting"
            elif action == "stop":
                LOG.info("deallocate (idle %s min)", self.cfg.idle_minutes)
                self.azure.deallocate()
                self.state = "deallocating"
        except Exception as e:  # noqa: BLE001
            LOG.warning("%s failed: %s", action, type(e).__name__)
        return action


class AzureVm:
    ARM = "https://management.azure.com"
    API = "api-version=2024-07-01"

    def __init__(self, subscription, rg, vm):
        self.base = f"{self.ARM}/subscriptions/{subscription}/resourceGroups/{rg}/providers/Microsoft.Compute/virtualMachines/{vm}"
        self.token, self.token_exp = None, 0.0

    def _token(self):
        if time.time() > self.token_exp - 300:
            req = urllib.request.Request(
                "http://169.254.169.254/metadata/identity/oauth2/token"
                "?api-version=2018-02-01&resource=https://management.azure.com/",
                headers={"Metadata": "true"})
            with urllib.request.urlopen(req, timeout=5) as r:
                body = json.load(r)
            self.token, self.token_exp = body["access_token"], float(body["expires_on"])
        return self.token

    def _call(self, method, path):
        req = urllib.request.Request(f"{self.base}{path}?{self.API}", method=method,
                                     headers={"Authorization": f"Bearer {self._token()}"},
                                     data=b"" if method == "POST" else None)
        with urllib.request.urlopen(req, timeout=10) as r:
            return json.load(r) if method == "GET" else None

    def power_state(self) -> str:
        for s in self._call("GET", "/instanceView").get("statuses", []):
            if s.get("code", "").startswith("PowerState/"):
                return s["code"].split("/", 1)[1]
        return "unknown"

    def start(self):
        self._call("POST", "/start")  # 202, 완료를 기다리지 않는다

    def deallocate(self):
        self._call("POST", "/deallocate")


def serve(daemon: Daemon, port=9180):
    class Touch(BaseHTTPRequestHandler):
        def do_GET(self):  # noqa: N802
            self.send_response(200 if self.path.split("?")[0] == "/touch" else 404)
            self.send_header("Content-Length", "0")
            self.end_headers()
            if self.path.split("?")[0] == "/touch":
                threading.Thread(target=daemon.touch, daemon=True).start()  # Caddy 를 기다리게 하지 않는다

        def log_message(self, *args):  # 접근 로그 없음 (URI 에 좌표가 있다)
            pass

    ThreadingHTTPServer(("127.0.0.1", port), Touch).serve_forever()


def main():
    logging.basicConfig(level=logging.INFO, format="%(levelname)s %(message)s")
    cfg = Config(idle_minutes=int(os.environ.get("IDLE_MINUTES", "30")),
                 warm_hours=os.environ.get("WARM_HOURS", ""))
    azure = AzureVm(os.environ["SUBSCRIPTION_ID"], os.environ.get("RG", "runveal-rg"),
                    os.environ.get("VM", "runveal-api"))
    daemon = Daemon(clock=lambda: datetime.now(KST), azure=azure, cfg=cfg)

    def loop():
        while True:
            daemon.tick()
            time.sleep(60)

    threading.Thread(target=loop, daemon=True).start()
    serve(daemon)


if __name__ == "__main__":
    main()
