package com.runmap.api.map.domain;

import com.graphhopper.GraphHopper;
import com.graphhopper.routing.util.AreaIndex;
import com.graphhopper.routing.util.CustomArea;
import com.runmap.api.map.config.MapProperties;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executor;
import java.util.function.Supplier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

/**
 * 좌표 → 공원·하천 이름 (경로 정보 milestones 용). 그래프와 같은 GeoJSON 을 읽는다.
 *
 * <p>GeoJSON(운영 약 466MB) 파싱이 기동 시간의 절반(약 16초)이라 백그라운드에서 읽는다. 기동(readiness)은 이걸 기다리지 않고, 다 읽기 전에는
 * {@link #nameAt}이 빈 값을 준다 — 서버가 막 켜진 몇 초 동안의 코스는 milestones 에 이름이 빠질 수 있다.
 */
@Component
public class AreaNames {

  private static final Logger LOG = LoggerFactory.getLogger(AreaNames.class);

  private volatile AreaIndex<CustomArea> index;

  @Autowired
  public AreaNames(MapProperties props) {
    this(
        () ->
            GraphHopper.resolveCustomAreas(props.areasDir()).getFeatures().stream()
                .map(CustomArea::fromJsonFeature)
                .toList(),
        r -> Thread.ofPlatform().name("area-names").daemon().start(r));
  }

  AreaNames(Supplier<List<CustomArea>> loader, Executor executor) {
    CompletableFuture.runAsync(() -> index = new AreaIndex<>(loader.get()), executor)
        .exceptionally(
            e -> {
              // 입력값(좌표)이 없는 경로지만 규칙대로 예외는 클래스 이름만 남긴다
              LOG.warn("area names not loaded: {}", e.getCause().getClass().getSimpleName());
              return null;
            });
  }

  /**
   * @param kind "park" 또는 "river"
   */
  public Optional<String> nameAt(double lat, double lng, String kind) {
    AreaIndex<CustomArea> loaded = index;
    if (loaded == null) {
      return Optional.empty();
    }
    return loaded.query(lat, lng).stream()
        .filter(a -> kind.equals(a.getProperties().get("kind")))
        .map(a -> a.getProperties().get("name"))
        .filter(String.class::isInstance)
        .map(String.class::cast)
        .findFirst();
  }
}
