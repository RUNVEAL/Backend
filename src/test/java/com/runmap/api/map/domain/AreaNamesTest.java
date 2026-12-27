package com.runmap.api.map.domain;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.graphhopper.GraphHopper;
import com.graphhopper.routing.ev.IntEncodedValue;
import com.graphhopper.routing.util.AllEdgesIterator;
import com.graphhopper.routing.util.EncodingManager;
import com.runmap.api.map.config.MapProperties;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** 지도를 만들 때 도로마다 구운 이름 번호({@code area_name})와 이름 표({@code area-names.txt}). */
class AreaNamesTest {

  private static final String FIXTURE_AREAS = "src/test/resources/fixtures/areas";

  @TempDir Path graphDir;
  @TempDir Path areasDir;

  private GraphHopper baked(String areas) {
    GraphHopper gh =
        MapGraphFactory.create(
                new MapProperties(
                    "test",
                    "src/test/resources/fixtures/seogyo.osm.pbf",
                    graphDir.toString(),
                    "src/test/resources/fixtures/srtm",
                    areas,
                    "RAM_STORE"))
            .importOrLoad();
    AreaEncodedValues.bake(gh, areas);
    return gh;
  }

  /** fixture 전체를 덮는 사각형 하나. */
  private static String everywhere(String kind, String jsonName) {
    return "{\"type\":\"Feature\",\"properties\":{\"kind\":\""
        + kind
        + "\",\"name\":"
        + jsonName
        + "},\"geometry\":{\"type\":\"Polygon\",\"coordinates\":[[[126.0,37.0],[127.5,37.0],"
        + "[127.5,38.0],[126.0,38.0],[126.0,37.0]]]}}";
  }

  private String areas(String... features) throws IOException {
    Files.writeString(
        areasDir.resolve("areas.geojson"),
        "{\"type\":\"FeatureCollection\",\"features\":[" + String.join(",", features) + "]}");
    return areasDir.toString();
  }

  /** 도로에 붙은 이름들. 이름 없음은 "-". */
  private static Set<String> namesOnRoads(GraphHopper gh) {
    AreaNames names = new AreaNames(gh);
    IntEncodedValue ev = gh.getEncodingManager().getIntEncodedValue(AreaEncodedValues.AREA_NAME);
    Set<String> found = new TreeSet<>();
    AllEdgesIterator edge = gh.getBaseGraph().getAllEdges();
    while (edge.next()) {
      String name = names.nameOf(edge.get(ev));
      found.add(name == null ? "-" : name);
    }
    return found;
  }

  @Test
  void bakeStoresParkAndRiverNames() {
    GraphHopper gh = baked(FIXTURE_AREAS);

    assertThat(namesOnRoads(gh)).contains("홍익문화공원", "홍제천", "-");
    gh.close();
  }

  @Test
  void parkWinsOverRiver() throws IOException {
    GraphHopper gh = baked(areas(everywhere("river", "\"가천\""), everywhere("park", "\"나공원\"")));

    assertThat(namesOnRoads(gh)).containsExactly("나공원");
    gh.close();
  }

  @Test
  void unnamedParkDoesNotBorrowRiverName() throws IOException {
    GraphHopper gh = baked(areas(everywhere("river", "\"가천\""), everywhere("park", "null")));

    assertThat(namesOnRoads(gh)).containsExactly("-");
    gh.close();
  }

  @Test
  void newlineInNameDoesNotShiftNumbers() throws IOException {
    GraphHopper gh = baked(areas(everywhere("river", "\"가\\r\\n나\""), everywhere("park", "\"다\"")));

    assertThat(Files.readAllLines(graphDir.resolve(AreaNames.FILE))).isEqualTo(List.of("가 나", "다"));
    assertThat(namesOnRoads(gh)).containsExactly("다");
    gh.close();
  }

  @Test
  void missingNameTableFailsWithReason() throws IOException {
    GraphHopper gh = baked(FIXTURE_AREAS);
    Files.delete(graphDir.resolve(AreaNames.FILE));

    assertThatThrownBy(() -> new AreaNames(gh))
        .isInstanceOf(IllegalStateException.class)
        .hasMessageContaining(AreaNames.FILE);
    gh.close();
  }

  @Test
  void bakeWithoutAreasStillWritesAnEmptyTable() {
    GraphHopper gh = baked("");

    assertThat(namesOnRoads(gh)).containsExactly("-");
    gh.close();
  }

  @Test
  void mapWithoutAreaNameValueFailsWithReason() throws IOException {
    Files.writeString(graphDir.resolve(AreaNames.FILE), "홍제천\n");
    GraphHopper old = mock(GraphHopper.class);
    when(old.getGraphHopperLocation()).thenReturn(graphDir.toString());
    when(old.getEncodingManager()).thenReturn(EncodingManager.start().build());

    assertThatThrownBy(() -> new AreaNames(old))
        .isInstanceOf(IllegalStateException.class)
        .hasMessageContaining(AreaEncodedValues.AREA_NAME);
  }
}
