package com.runmap.api.global.web;

import static com.runmap.api.global.web.ExecutionSlots.Kind.MATCH;
import static com.runmap.api.global.web.ExecutionSlots.Kind.MATCH_BULK;
import static com.runmap.api.global.web.ExecutionSlots.Kind.ROUTES;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.runmap.api.global.error.BusinessException;
import com.runmap.api.global.error.ErrorCode;
import com.runmap.api.global.web.ExecutionSlots.Kind;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.time.Duration;
import java.util.concurrent.CountDownLatch;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

class ExecutionSlotsTest {

  private final CountDownLatch release = new CountDownLatch(1);

  @AfterEach
  void releaseHeldWork() {
    release.countDown();
  }

  private static ExecutionSlots slots(int cores) {
    return new ExecutionSlots(cores, Duration.ofMillis(100), new SimpleMeterRegistry());
  }

  /** release 가 열릴 때까지 자리를 잡는 요청을 띄우고, 계산이 시작된 뒤 돌아온다. */
  private Thread hold(ExecutionSlots slots, Kind kind) throws InterruptedException {
    CountDownLatch started = new CountDownLatch(1);
    Thread caller =
        Thread.ofVirtual()
            .start(
                () ->
                    slots.run(
                        kind,
                        deadline -> {
                          started.countDown();
                          try {
                            release.await();
                          } catch (InterruptedException e) {
                            Thread.currentThread().interrupt();
                          }
                          return null;
                        }));
    started.await();
    return caller;
  }

  private static void assertBusy(ExecutionSlots slots, Kind kind) {
    assertThatThrownBy(() -> slots.run(kind, deadline -> "x"))
        .extracting("errorCode")
        .isEqualTo(ErrorCode.SERVER_BUSY);
  }

  @Test
  void matchesLeaveOneCoreForRoutes() throws Exception {
    ExecutionSlots slots = slots(2);
    hold(slots, MATCH);

    assertBusy(slots, MATCH);
    assertThat(slots.<String>run(ROUTES, deadline -> "route")).isEqualTo("route");
  }

  @Test
  void singleCoreStillRunsBoth() {
    ExecutionSlots slots = slots(1);

    assertThat(slots.<String>run(MATCH, deadline -> "match")).isEqualTo("match");
    assertThat(slots.<String>run(ROUTES, deadline -> "route")).isEqualTo("route");
  }

  @Test
  void bulkRunsOneAtATime() throws Exception {
    ExecutionSlots slots = slots(4);
    hold(slots, MATCH_BULK);

    assertBusy(slots, MATCH_BULK);
    assertThat(slots.<String>run(MATCH, deadline -> "live")).isEqualTo("live");
  }

  @Test
  void workRunsOnPlatformThread() throws Exception {
    // 가상 스레드는 CPU 계산 중 양보하지 않아 계산이 캐리어를 다 잡으면 /readyz 까지 멈춘다
    boolean[] virtual = {true};
    Thread.ofVirtual()
        .start(
            () ->
                virtual[0] = slots(1).<Boolean>run(ROUTES, d -> Thread.currentThread().isVirtual()))
        .join();

    assertThat(virtual[0]).isFalse();
  }

  @Test
  void businessExceptionPassesThrough() {
    assertThatThrownBy(
            () ->
                slots(1)
                    .run(
                        MATCH,
                        deadline -> {
                          throw new BusinessException(ErrorCode.MATCH_FAILED);
                        }))
        .isInstanceOf(BusinessException.class)
        .extracting("errorCode")
        .isEqualTo(ErrorCode.MATCH_FAILED);
  }

  @Test
  void interruptedCallerKeepsSlotUntilWorkEnds() throws Exception {
    ExecutionSlots slots = slots(1);
    Thread caller = hold(slots, ROUTES);

    caller.interrupt();
    caller.join();
    assertBusy(slots, ROUTES);

    release.countDown();
    assertThat(slots.<String>run(ROUTES, deadline -> "next")).isEqualTo("next");
  }

  @Test
  void busyCarriesRetryAfterBetween2And5() throws Exception {
    ExecutionSlots slots = slots(1);
    hold(slots, ROUTES);

    assertThatThrownBy(() -> slots.run(ROUTES, deadline -> "x"))
        .isInstanceOf(BusinessException.class)
        .extracting("retryAfterSeconds")
        .satisfies(s -> assertThat((Integer) s).isBetween(2, 5));
  }

  @Test
  void recordsRunsAndBusyPerKind() throws Exception {
    SimpleMeterRegistry meters = new SimpleMeterRegistry();
    ExecutionSlots slots = new ExecutionSlots(2, Duration.ofMillis(100), meters);
    slots.run(ROUTES, deadline -> "x");
    hold(slots, MATCH);
    assertBusy(slots, MATCH); // 자리 없음
    assertThatThrownBy(
        () ->
            slots.run(
                ROUTES,
                deadline -> {
                  throw Deadline.busy(); // 시간 초과
                }));

    assertThat(meters.get("runveal.compute.run").tag("kind", "routes").timer().count())
        .isEqualTo(2);
    assertThat(meters.get("runveal.compute.wait").tag("kind", "match").timer().count())
        .isEqualTo(2);
    assertThat(meters.get("runveal.compute.busy").tag("kind", "match").counter().count())
        .isEqualTo(1);
    assertThat(meters.get("runveal.compute.busy").tag("kind", "routes").counter().count())
        .isEqualTo(1);
  }
}
