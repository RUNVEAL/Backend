package com.runmap.api.map.domain;

import static org.assertj.core.api.Assertions.assertThat;

import com.graphhopper.routing.util.CustomArea;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.locationtech.jts.geom.Coordinate;
import org.locationtech.jts.geom.GeometryFactory;
import org.locationtech.jts.geom.Polygon;

class AreaNamesTest {

  private static final GeometryFactory GF = new GeometryFactory();

  /** lat 37.55~37.56 · lng 126.92~126.93 사각형 공원. */
  private static CustomArea park(String name) {
    Polygon box =
        GF.createPolygon(
            new Coordinate[] {
              new Coordinate(126.92, 37.55),
              new Coordinate(126.93, 37.55),
              new Coordinate(126.93, 37.56),
              new Coordinate(126.92, 37.56),
              new Coordinate(126.92, 37.55)
            });
    return new CustomArea(Map.of("kind", "park", "name", name), List.of(box));
  }

  private static boolean eventually(java.util.function.BooleanSupplier ok)
      throws InterruptedException {
    for (int i = 0; i < 200; i++) {
      if (ok.getAsBoolean()) {
        return true;
      }
      Thread.sleep(10);
    }
    return false;
  }

  @Test
  void nameAtIsEmptyUntilLoadedThenReturnsName() throws Exception {
    CountDownLatch release = new CountDownLatch(1);
    AreaNames names =
        new AreaNames(
            () -> {
              try {
                release.await(5, TimeUnit.SECONDS);
              } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
              }
              return List.of(park("서교공원"));
            },
            Executors.newSingleThreadExecutor());

    // 로드 전: 막히지 않고 빈 값 (기동이 이 로드를 기다리지 않는다)
    assertThat(names.nameAt(37.555, 126.925, "park")).isEmpty();

    release.countDown();
    assertThat(eventually(() -> names.nameAt(37.555, 126.925, "park").isPresent())).isTrue();
    assertThat(names.nameAt(37.555, 126.925, "park")).contains("서교공원");
    assertThat(names.nameAt(37.555, 126.925, "river")).isEmpty();
  }

  @Test
  void loaderFailureKeepsReturningEmpty() throws Exception {
    CountDownLatch ran = new CountDownLatch(1);
    AreaNames names =
        new AreaNames(
            () -> {
              ran.countDown();
              throw new IllegalStateException("broken geojson");
            },
            Executors.newSingleThreadExecutor());

    assertThat(ran.await(2, TimeUnit.SECONDS)).isTrue();
    Thread.sleep(50);
    assertThat(names.nameAt(37.555, 126.925, "park")).isEmpty();
  }
}
