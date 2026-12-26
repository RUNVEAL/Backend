package com.runmap.api.route.service;

import static org.assertj.core.api.Assertions.assertThat;

import com.runmap.api.route.dto.RouteRecommendResponse;
import com.runmap.api.route.dto.RouteRecommendResponse.RouteDto;
import java.util.List;
import org.junit.jupiter.api.Test;

/** 추천 정렬: 새 길 긴 순 → 거리 오차 작은 순 → 상승 고도 낮은 순 (화면설계서 B1 #8). 원값 사전식 비교. */
class RoutePickTest {

  private static final int TARGET = 5000;

  @Test
  void newRoadWinsOverDistanceError() {
    // 새 길 1m 라도 많으면 거리 오차를 이긴다 (의도된 동작)
    assertThat(ids(dto("a", 5000, 100, 0), dto("b", 5600, 900, 0))).containsExactly("b", "a");
  }

  @Test
  void distanceErrorBreaksNewRoadTie() {
    // a 는 위로 300, b 는 아래로 100 → 절댓값 비교
    assertThat(ids(dto("a", 5300, 500, 0), dto("b", 4900, 500, 0))).containsExactly("b", "a");
  }

  @Test
  void elevationBreaksDistanceTie() {
    assertThat(ids(dto("a", 5200, 500, 30), dto("b", 4800, 500, 10))).containsExactly("b", "a");
  }

  @Test
  void nullNewRoadFallsBackToDistanceError() {
    assertThat(ids(dto("a", 5400, null, 0), dto("b", 5100, null, 0))).containsExactly("b", "a");
  }

  @Test
  void nullElevationGoesLast() {
    assertThat(ids(dto("a", 5000, 500, null), dto("b", 5000, 500, 50))).containsExactly("b", "a");
  }

  @Test
  void sortsBeforeLimitAndDedupes() {
    // 거리 오차가 가장 큰 e 가 새 길이 가장 길다 → 잘리지 않고 1등. 중복 "a" 는 첫 것만 남는다
    assertThat(
            ids(
                dto("a", 5000, 100, 0),
                dto("b", 5050, 200, 0),
                dto("c", 5100, 300, 0),
                dto("d", 5150, 50, 0),
                dto("e", 5700, 999, 0),
                dto("a", 5000, 9999, 0)))
        .containsExactly("e", "c", "b");
  }

  @Test
  void emptyGivesNoRouteFound() {
    RouteRecommendResponse res = RouteService.pick("v1", List.of(), TARGET, true);
    assertThat(res.routes()).isEmpty();
    assertThat(res.warnings()).containsExactly(RouteRecommendResponse.NO_ROUTE_FOUND);
  }

  @Test
  void emptyExploredSkipsNewRoad() {
    // 탐험 기록 없음([]) → 전부 새 길이라 newRoadM ≈ 거리. 새 길 순이면 긴 코스가 1등이 된다 → 거리 오차부터
    assertThat(idsOf(false, dto("long", 5700, 5650, 0), dto("near", 5010, 4990, 0)))
        .containsExactly("near", "long");
  }

  private static List<String> ids(RouteDto... routes) {
    return idsOf(true, routes);
  }

  private static List<String> idsOf(boolean hasExplored, RouteDto... routes) {
    return RouteService.pick("v1", List.of(routes), TARGET, hasExplored).routes().stream()
        .map(RouteDto::routeId)
        .toList();
  }

  private static RouteDto dto(String id, int distanceM, Integer newRoadM, Integer gainM) {
    return new RouteDto(
        id, "LOOP", distanceM, 0, gainM, null, newRoadM, null, List.of(), List.of(), List.of(),
        List.of(), List.of());
  }
}
