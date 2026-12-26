package com.runmap.api.route.domain;

import com.graphhopper.util.shapes.GHPoint;
import java.util.ArrayList;
import java.util.List;

/**
 * 순환 + 경유지 W: A·W 를 장축 양 끝으로 하는 타원 둘레 ≈ 목표 거리 / 도로 우회계수. 단축 양 끝점 v1·v2 로 [A, v1, W, v2, A] 를 돈다. 단축
 * 배율 5가지 = 후보 5개.
 *
 * <p>스파이크 poc/spike_loop_waypoint.py: 반복률 p50 3~4% (그냥 왕복 33~43%).
 */
public final class LoopVias {

  static final double[] MINOR_SCALES = {0.7, 0.85, 1.0, 1.15, 1.3};

  private LoopVias() {}

  /** 배율 순서대로 {v1, v2} 5쌍. v1 은 A→W 진행 방향 왼쪽. */
  public static List<GHPoint[]> of(GHPoint a, GHPoint w, int distanceM) {
    double mPerDegLng = OneWayVias.M_PER_DEG_LAT * Math.cos(Math.toRadians(a.lat));
    double wx = (w.lon - a.lon) * mPerDegLng;
    double wy = (w.lat - a.lat) * OneWayVias.M_PER_DEG_LAT;
    double major = Math.hypot(wx, wy) / 2;
    double minor = minorFor(major, distanceM / OneWayVias.DETOUR_FACTOR);
    // AW 의 왼쪽 단위 법선. A == W 면 방향이 없어 북쪽으로 고정
    double nx = major == 0 ? 0 : -wy / (2 * major);
    double ny = major == 0 ? 1 : wx / (2 * major);
    List<GHPoint[]> pairs = new ArrayList<>(MINOR_SCALES.length);
    for (double scale : MINOR_SCALES) {
      double b = minor * scale;
      pairs.add(
          new GHPoint[] {
            toPoint(a, mPerDegLng, wx / 2 + b * nx, wy / 2 + b * ny),
            toPoint(a, mPerDegLng, wx / 2 - b * nx, wy / 2 - b * ny)
          });
    }
    return pairs;
  }

  // 둘레(Ramanujan II) = perimeter 인 단축 반지름. b = 0 일 때도 둘레가 더 길면 0 (경유지가 멀어 왕복뿐)
  static double minorFor(double major, double perimeter) {
    double lo = 0;
    double hi = perimeter;
    for (int i = 0; i < 60; i++) {
      double b = (lo + hi) / 2;
      if (perimeterOf(major, b) < perimeter) {
        lo = b;
      } else {
        hi = b;
      }
    }
    return lo;
  }

  private static double perimeterOf(double a, double b) {
    if (a + b == 0) {
      return 0;
    }
    double h = Math.pow((a - b) / (a + b), 2);
    return Math.PI * (a + b) * (1 + 3 * h / (10 + Math.sqrt(4 - 3 * h)));
  }

  private static GHPoint toPoint(GHPoint origin, double mPerDegLng, double x, double y) {
    return new GHPoint(origin.lat + y / OneWayVias.M_PER_DEG_LAT, origin.lon + x / mPerDegLng);
  }
}
