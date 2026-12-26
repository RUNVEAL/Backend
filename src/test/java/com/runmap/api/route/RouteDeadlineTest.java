package com.runmap.api.route;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.graphhopper.GraphHopper;
import com.runmap.api.global.error.ErrorCode;
import com.runmap.api.global.web.Deadline;
import com.runmap.api.map.config.MapProperties;
import com.runmap.api.map.domain.AdminAreas;
import com.runmap.api.map.domain.SegmentIds;
import com.runmap.api.route.dto.RouteRecommendRequest;
import com.runmap.api.route.service.RouteAssembler;
import com.runmap.api.route.service.RouteService;
import java.time.Duration;
import java.util.AbstractSet;
import java.util.Collection;
import java.util.Collections;
import java.util.Iterator;
import java.util.List;
import java.util.Set;
import java.util.concurrent.locks.LockSupport;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.core.env.Environment;
import org.springframework.test.context.ActiveProfiles;

@SpringBootTest
@ActiveProfiles("test")
class RouteDeadlineTest {

  @Autowired RouteService routeService;
  @Autowired GraphHopper gh;
  @Autowired MapProperties props;
  @Autowired Environment env;
  @Autowired RouteAssembler assembler;
  @Autowired AdminAreas adminAreas;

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

  /** 엔진은 구간(경유지 사이)마다 제한 시간을 새로 센다. 요청 전체가 마감 안에 끝나야 한다. */
  @Test
  void limitCoversAllLegsTogether() {
    Set<Integer> slowSet =
        new AbstractSet<>() {
          @Override
          public boolean contains(Object edge) {
            // 길찾기가 도로를 볼 때마다 1ms → 아주 느린 계산. 스냅 등 준비 단계는 그대로 둔다
            if (StackWalker.getInstance()
                .walk(f -> f.anyMatch(x -> x.getClassName().endsWith("AbstractBidirAlgo")))) {
              LockSupport.parkNanos(1_000_000);
            }
            return false;
          }

          @Override
          public Iterator<Integer> iterator() {
            return Collections.emptyIterator();
          }

          @Override
          public int size() {
            return 1;
          }
        };
    SegmentIds slowIds =
        new SegmentIds(gh, props, env) {
          @Override
          public Set<Integer> edgesOf(Collection<Long> segmentIds) {
            return slowSet;
          }
        };
    RouteService slow = new RouteService(gh, assembler, slowIds, adminAreas);
    RouteRecommendRequest viaWaypoint =
        new RouteRecommendRequest(
            "2026-10-27",
            new RouteRecommendRequest.Point(37.5552, 126.9236),
            null,
            3000,
            true,
            List.of(1L),
            null,
            null,
            List.of(new RouteRecommendRequest.Point(37.5552, 126.9286)));
    long startedAt = System.nanoTime();

    assertThatThrownBy(() -> slow.recommend(viaWaypoint, Deadline.after(Duration.ofMillis(300))))
        .extracting("errorCode")
        .isEqualTo(ErrorCode.SERVER_BUSY);

    assertThat(Duration.ofNanos(System.nanoTime() - startedAt)).isLessThan(Duration.ofMillis(600));
  }
}
