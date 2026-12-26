package com.runmap.api.global.web;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.runmap.api.global.error.ErrorCode;
import java.time.Duration;
import org.junit.jupiter.api.Test;

class DeadlineTest {

  @Test
  void passedDeadlineIsServerBusy() {
    Deadline deadline = Deadline.after(Duration.ZERO);

    assertThat(deadline.expired()).isTrue();
    assertThat(deadline.remainingMillis()).isZero();
    assertThatThrownBy(deadline::check).extracting("errorCode").isEqualTo(ErrorCode.SERVER_BUSY);
  }

  @Test
  void futureDeadlinePasses() {
    Deadline deadline = Deadline.after(Duration.ofMinutes(1));

    assertThat(deadline.expired()).isFalse();
    assertThat(deadline.remainingMillis()).isBetween(50_000L, 60_000L);
    assertThatCode(deadline::check).doesNotThrowAnyException();
  }
}
