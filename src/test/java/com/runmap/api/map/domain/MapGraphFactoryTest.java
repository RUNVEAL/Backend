package com.runmap.api.map.domain;

import static org.assertj.core.api.Assertions.assertThat;

import com.graphhopper.GHRequest;
import com.graphhopper.GraphHopper;
import com.graphhopper.ResponsePath;
import com.graphhopper.storage.DAType;
import com.runmap.api.map.config.MapProperties;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class MapGraphFactoryTest {

  private static GraphHopper open(Path graphDir, String dataAccess) {
    return MapGraphFactory.create(
            new MapProperties(
                "test",
                "src/test/resources/fixtures/seogyo.osm.pbf",
                graphDir.toString(),
                "src/test/resources/fixtures/srtm",
                "src/test/resources/fixtures/areas",
                dataAccess))
        .importOrLoad();
  }

  private static ResponsePath route(GraphHopper gh) {
    return gh.route(
            new GHRequest(37.5552, 126.9236, 37.5552, 126.9326).setProfile(MapGraphFactory.PROFILE))
        .getBest();
  }

  /** 운영 지도 파일은 root 소유라 서버가 쓸 수 없다. MMAP(쓰기 모드)은 여기서 기동에 실패한다. */
  @Test
  void readOnlyMmapRoutesSameAsRam(@TempDir Path graphDir) throws IOException {
    GraphHopper ram = open(graphDir, "RAM_STORE");
    ResponsePath expected = route(ram);
    ram.close();
    try (Stream<Path> files = Files.list(graphDir)) {
      for (Path file : files.toList()) {
        assertThat(file.toFile().setReadOnly()).isTrue();
      }
    }

    GraphHopper mmap = open(graphDir, "MMAP_RO");
    try {
      assertThat(mmap.getBaseGraph().getDirectory().getDefaultType()).isEqualTo(DAType.MMAP_RO);
      ResponsePath actual = route(mmap);
      assertThat(List.of(actual.getDistance(), actual.getPoints()))
          .isEqualTo(List.of(expected.getDistance(), expected.getPoints()));
    } finally {
      mmap.close();
    }
  }
}
