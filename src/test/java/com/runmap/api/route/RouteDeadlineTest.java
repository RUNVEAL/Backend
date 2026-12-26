package com.runmap.api.route;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.runmap.api.global.error.ErrorCode;
import com.runmap.api.global.web.Deadline;
import com.runmap.api.route.dto.RouteRecommendRequest;
import com.runmap.api.route.service.RouteService;
import java.time.Duration;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.ActiveProfiles;

@SpringBootTest
@ActiveProfiles("test")
class RouteDeadlineTest {

  @Autowired RouteService routeService;

  private static RouteRecommendRequest loop() {
    return new RouteRecommendRequest(
        "2026-10-27",
        new RouteRecommendRequest.Point(37.5552, 126.9236),
        null,
        2000,
        null,
        null,
        null,
        null,
        null);
  }

  /** 시간이 없어 못 찾은 것을 "코스 없음"(200)으로 답하면 앱이 재시도하지 않는다. */
  @Test
  void expiredDeadlineIsBusyNotNoRoute() {
    assertThatThrownBy(() -> routeService.recommend(loop(), Deadline.after(Duration.ZERO)))
        .extracting("errorCode")
        .isEqualTo(ErrorCode.SERVER_BUSY);
  }

  @Test
  void generousDeadlineKeepsResult() {
    assertThat(routeService.recommend(loop(), Deadline.after(Duration.ofMinutes(1))).routes())
        .isNotEmpty();
  }
}
