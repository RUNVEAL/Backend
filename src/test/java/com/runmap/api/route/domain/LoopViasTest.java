package com.runmap.api.route.domain;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.within;

import com.graphhopper.util.DistanceCalc;
import com.graphhopper.util.DistanceCalcEarth;
import com.graphhopper.util.shapes.GHPoint;
import java.util.List;
import org.junit.jupiter.api.Test;

class LoopViasTest {

  private static final DistanceCalc DC = DistanceCalcEarth.DIST_EARTH;
  private static final GHPoint A = new GHPoint(37.5552, 126.9236);
  private static final GHPoint W = new GHPoint(37.5580, 126.9280);

  private static double d(GHPoint p, GHPoint q) {
    return DC.calcDist(p.lat, p.lon, q.lat, q.lon);
  }

  // 직선 AW 기준 p 가 어느 쪽인지 (위경도 평면 외적 부호)
  private static double side(GHPoint a, GHPoint w, GHPoint p) {
    return (w.lon - a.lon) * (p.lat - a.lat) - (w.lat - a.lat) * (p.lon - a.lon);
  }

  @Test
  void loopThroughWaypointHasTargetPerimeter() {
    List<GHPoint[]> pairs = LoopVias.of(A, W, 3000);
    assertThat(pairs).hasSize(5);
    GHPoint[] mid = pairs.get(2); // 배율 1.0
    double rhombus = d(A, mid[0]) + d(mid[0], W) + d(W, mid[1]) + d(mid[1], A);
    assertThat(rhombus).isBetween(0.85 * 3000 / 1.25, 1.0 * 3000 / 1.25);
  }

  @Test
  void sidesAreOppositeAcrossLine() {
    for (GHPoint[] pair : LoopVias.of(A, W, 3000)) {
      assertThat(Math.signum(side(A, W, pair[0])))
          .isEqualTo(-Math.signum(side(A, W, pair[1])))
          .isNotZero();
    }
  }

  @Test
  void loopPointsFiniteWhenWaypointEqualsStart() {
    for (GHPoint[] pair : LoopVias.of(A, A, 3000)) {
      for (GHPoint p : pair) {
        assertThat(Double.isFinite(p.lat) && Double.isFinite(p.lon)).isTrue();
      }
      assertThat(d(pair[0], pair[1])).isGreaterThan(1);
    }
  }

  @Test
  void loopPointsCollapseToMidpointWhenWaypointTooFar() {
    GHPoint far = new GHPoint(A.lat + 2000 / 111_320.0, A.lon); // 북쪽 2km
    GHPoint mid = new GHPoint((A.lat + far.lat) / 2, A.lon);
    for (GHPoint[] pair : LoopVias.of(A, far, 3000)) {
      for (GHPoint p : pair) {
        assertThat(Double.isFinite(p.lat) && Double.isFinite(p.lon)).isTrue();
        assertThat(d(p, mid)).isCloseTo(0, within(1.0));
      }
    }
  }
}
