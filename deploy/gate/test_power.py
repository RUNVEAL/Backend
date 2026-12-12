"""power.py 판단 규칙 테스트. 실행: cd deploy/gate && python3 -m unittest -v test_power"""
import logging
import unittest
from datetime import datetime, timedelta, timezone

from power import Config, Daemon, decide, in_warm_hours

KST = timezone(timedelta(hours=9))
CFG = Config(idle_minutes=30, warm_hours="06-09,18-24", start_debounce_s=60)


def kst(hm: str) -> datetime:
    parts = [int(x) for x in hm.split(":")]
    h, m, s = (parts + [0])[:3]
    return datetime(2026, 12, 12, h, m, s, tzinfo=KST)


class FakeAzure:
    def __init__(self, state):
        self.state = state
        self.calls = []

    def power_state(self):
        return self.state

    def start(self):
        self.calls.append("start")

    def deallocate(self):
        self.calls.append("deallocate")


class PowerTest(unittest.TestCase):
    def test_default_has_no_warm_hours(self):
        # 기본은 전부 끄고 요청 시에만 켠다: 아침 7시에도 30분 쉬면 끈다
        self.assertEqual(decide(kst("07:00"), kst("06:20"), "running", None, Config()), "stop")

    def test_warm_hours_boundaries(self):
        s = "06-09,18-24"
        for hm, want in [("05:59", False), ("06:00", True), ("08:59", True), ("09:00", False),
                         ("17:59", False), ("18:00", True), ("23:59", True), ("00:00", False)]:
            self.assertEqual(in_warm_hours(kst(hm), s), want, hm)

    def test_activity_starts_deallocated_vm(self):
        self.assertEqual(decide(kst("03:00"), kst("03:00"), "deallocated", None, CFG), "start")
        self.assertEqual(decide(kst("03:00"), kst("03:00"), "stopped", None, CFG), "start")

    def test_start_debounced(self):
        self.assertEqual(decide(kst("03:00:30"), kst("03:00:30"), "deallocated", kst("03:00:00"), CFG), "none")
        self.assertEqual(decide(kst("03:01:01"), kst("03:01:01"), "deallocated", kst("03:00:00"), CFG), "start")

    def test_start_after_deallocating(self):
        self.assertEqual(decide(kst("03:00"), kst("03:00"), "deallocating", None, CFG), "none")
        self.assertEqual(decide(kst("03:01"), kst("03:00"), "deallocated", None, CFG), "start")

    def test_idle_stops_outside_warm_hours(self):
        self.assertEqual(decide(kst("03:31"), kst("03:00"), "running", None, CFG), "stop")
        self.assertEqual(decide(kst("03:29"), kst("03:00"), "running", None, CFG), "none")

    def test_idle_and_off_does_nothing(self):
        self.assertEqual(decide(kst("03:31"), kst("03:00"), "deallocated", None, CFG), "none")

    def test_warm_hours_keep_running_and_start(self):
        self.assertEqual(decide(kst("20:00"), kst("10:00"), "running", None, CFG), "none")
        self.assertEqual(decide(kst("06:00"), kst("01:00"), "deallocated", None, CFG), "start")

    def test_restart_does_not_stop_immediately(self):
        azure = FakeAzure("running")
        d = Daemon(clock=lambda: kst("03:00"), azure=azure, cfg=CFG)  # 시작할 때 last_activity = 지금
        self.assertEqual(d.tick(), "none")
        self.assertEqual(azure.calls, [])

    def test_touch_starts_vm_once(self):
        now = [kst("03:00")]
        azure = FakeAzure("deallocated")
        d = Daemon(clock=lambda: now[0], azure=azure, cfg=CFG)
        for _ in range(50):  # 앱 여러 개가 동시에 열림
            d.touch()
        self.assertEqual(azure.calls, ["start"])

    def test_azure_error_does_not_crash(self):
        class Broken(FakeAzure):
            def start(self):
                raise OSError("409 Conflict")
        d = Daemon(clock=lambda: kst("03:00"), azure=Broken("deallocated"), cfg=CFG)
        d.touch()  # 예외가 밖으로 새지 않는다
        self.assertEqual(d.tick(), "none")  # 60초 안이라 재시도는 다음 판단 때

    def test_touch_never_logs_request(self):
        d = Daemon(clock=lambda: kst("03:00"), azure=FakeAzure("deallocated"), cfg=CFG)
        with self.assertLogs(level=logging.DEBUG) as logs:
            logging.getLogger().debug("marker")
            d.touch({"X-Forwarded-Uri": "/api/v1/dong?lat=37.5563&lng=126.9236",
                     "X-Forwarded-For": "203.0.113.7"})
        joined = "\n".join(logs.output)
        for secret in ("37.5563", "lat=", "203.0.113.7", "/api/v1/dong"):
            self.assertNotIn(secret, joined)


    def test_stopped_vm_is_deallocated_when_idle(self):
        # OS 안에서 shutdown 만 된 VM(stopped)은 계속 과금된다 → 쉬는 중이면 deallocate
        self.assertEqual(decide(kst("03:31"), kst("03:00"), "stopped", None, CFG), "stop")

    def test_touch_does_not_wait_for_slow_azure(self):
        import threading, time
        class Slow(FakeAzure):
            def power_state(self):
                time.sleep(0.5)
                return self.state
        now = [kst("03:00")]
        d = Daemon(clock=lambda: now[0], azure=Slow("deallocated"), cfg=CFG)
        t = threading.Thread(target=d.touch); t.start()
        time.sleep(0.05)                      # 첫 touch 가 Azure 를 기다리는 중
        now[0] = kst("03:00:10")
        began = time.monotonic(); d.touch(); took = time.monotonic() - began
        t.join()
        self.assertLess(took, 0.1)            # 두 번째 요청은 기다리지 않는다 (스레드가 쌓이지 않게)
        self.assertEqual(d.last_activity, kst("03:00:10"))  # 활동은 기록된다


if __name__ == "__main__":
    unittest.main()
