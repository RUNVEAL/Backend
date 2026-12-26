package com.runmap.api.global.web;

import com.runmap.api.global.error.BusinessException;
import com.runmap.api.global.error.ErrorCode;
import java.time.Duration;
import java.util.concurrent.ThreadLocalRandom;

/** 계산 마감 시각 (API 명세 §2.5). 지나면 503 SERVER_BUSY. */
public final class Deadline {

  private final long atNanos;

  private Deadline(long atNanos) {
    this.atNanos = atNanos;
  }

  public static Deadline after(Duration limit) {
    return new Deadline(System.nanoTime() + limit.toNanos());
  }

  /** 남은 시간. 올림이라 이만큼 기다린 뒤에는 반드시 {@link #expired()} 다. 지났으면 0. */
  public long remainingMillis() {
    return Math.max(0, Math.ceilDiv(atNanos - System.nanoTime(), 1_000_000L));
  }

  public boolean expired() {
    return atNanos - System.nanoTime() <= 0;
  }

  public void check() {
    if (expired()) {
      throw busy();
    }
  }

  public static BusinessException busy() {
    return new BusinessException(ErrorCode.SERVER_BUSY)
        .retryAfter(ThreadLocalRandom.current().nextInt(2, 6));
  }
}
