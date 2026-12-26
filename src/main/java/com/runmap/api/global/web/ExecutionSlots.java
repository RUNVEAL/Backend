package com.runmap.api.global.web;

import java.time.Duration;
import java.util.List;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.function.Function;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

/**
 * 맵매칭·코스 추천 동시 실행 상한 (API 명세 §2.9). 자리가 2초 안에 안 나면 503 SERVER_BUSY.
 *
 * <p>매칭은 코어 하나를 남긴다 — 매칭이 밀려도 코스 추천은 바로 시작한다. bulk(IMPORT · REMATCH)는 서버 전체에서 1건만 — 러닝 직후 결과(LIVE)가
 * 대량 처리에 밀리지 않게.
 *
 * <p>계산은 일반 스레드에서 한다. CPU만 쓰는 일이 가상 스레드 캐리어를 다 잡으면 /meta·/readyz·대기 타이머가 멈춘다.
 */
@Component
public class ExecutionSlots {

  /** 요청 종류와 계산 제한 시간 (API 명세 §2.5). */
  public enum Kind {
    ROUTES(Duration.ofSeconds(7)),
    MATCH(Duration.ofSeconds(12)),
    MATCH_BULK(Duration.ofSeconds(12));

    private final Duration limit;

    Kind(Duration limit) {
      this.limit = limit;
    }
  }

  // 공정 모드: 먼저 온 요청이 먼저 자리를 얻는다
  private final Semaphore all;
  private final Semaphore matches;
  private final Semaphore bulk = new Semaphore(1, true);
  private final ExecutorService workers;
  private final Duration wait;

  @Autowired
  public ExecutionSlots() {
    this(Runtime.getRuntime().availableProcessors(), Duration.ofSeconds(2));
  }

  public ExecutionSlots(int cores, Duration wait) {
    this.all = new Semaphore(cores, true);
    this.matches = new Semaphore(Math.max(1, cores - 1), true);
    this.workers =
        Executors.newFixedThreadPool(
            cores, Thread.ofPlatform().daemon().name("compute-", 0).factory());
    this.wait = wait;
  }

  public <T> T run(Kind kind, Function<Deadline, T> work) {
    List<Semaphore> slots =
        switch (kind) {
          case ROUTES -> List.of(all);
          case MATCH -> List.of(matches, all);
          case MATCH_BULK -> List.of(bulk, matches, all);
        };
    acquire(slots);
    // 자리는 계산이 정말 끝났을 때 돌려준다. 부른 쪽이 먼저 떠나도 CPU는 계속 쓰고 있다
    Future<T> result =
        workers.submit(
            () -> {
              try {
                return work.apply(Deadline.after(kind.limit));
              } finally {
                slots.forEach(Semaphore::release);
              }
            });
    try {
      return result.get();
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      throw Deadline.busy();
    } catch (ExecutionException e) {
      if (e.getCause() instanceof Error error) {
        throw error;
      }
      throw (RuntimeException) e.getCause(); // Function 은 checked 예외를 못 던진다
    }
  }

  /** 전부 얻거나, 하나도 잡지 않고 SERVER_BUSY. 기다리는 시간은 합쳐서 {@code wait}. */
  private void acquire(List<Semaphore> slots) {
    Deadline giveUp = Deadline.after(wait);
    for (int i = 0; i < slots.size(); i++) {
      if (!tryAcquire(slots.get(i), giveUp)) {
        slots.subList(0, i).forEach(Semaphore::release);
        throw Deadline.busy();
      }
    }
  }

  private static boolean tryAcquire(Semaphore slot, Deadline giveUp) {
    try {
      return slot.tryAcquire(giveUp.remainingMillis(), TimeUnit.MILLISECONDS);
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      return false;
    }
  }
}
