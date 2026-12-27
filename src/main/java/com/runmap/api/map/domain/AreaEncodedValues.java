package com.runmap.api.map.domain;

import com.graphhopper.GraphHopper;
import com.graphhopper.routing.ev.BooleanEncodedValue;
import com.graphhopper.routing.ev.DefaultImportRegistry;
import com.graphhopper.routing.ev.ImportRegistry;
import com.graphhopper.routing.ev.ImportUnit;
import com.graphhopper.routing.ev.IntEncodedValue;
import com.graphhopper.routing.ev.IntEncodedValueImpl;
import com.graphhopper.routing.ev.SimpleBooleanEncodedValue;
import com.graphhopper.routing.util.AllEdgesIterator;
import com.graphhopper.routing.util.AreaIndex;
import com.graphhopper.routing.util.CustomArea;
import com.graphhopper.routing.util.EncodingManager;
import com.graphhopper.storage.BaseGraph;
import com.graphhopper.storage.NodeAccess;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;

/**
 * 공원·하천·신호 근처 길 표시(boolean EV) {@code near_park}·{@code near_river}·{@code near_signal}.
 *
 * <p>{@code near_signal} 은 신호등(traffic_signals)·횡단보도(crossing)를 합친 "멈춰야 하는 지점" 근처 표시다. /routes 가 이
 * 값으로 신호 적은 코스를 고른다(판정 기준은 B 소유).
 *
 * <p>GraphHopper의 {@code custom_areas.directory}를 쓰지 않는다 — 그 설정은 폴리곤을 프로파일에 묶어, 런타임 routing 때 전국 수백
 * MB를 요청마다 직렬화해 OOM·지연을 일으킨다(A·B 공동 계약 C3). 대신 EV는 import 때 비워 두고(no-op), import 직후 {@link #bake}가
 * 공원/하천/신호 GeoJSON을 직접 읽어 각 edge에 값을 채운다. 값은 그래프에 저장되므로 이후 load는 areas 없이도 동작한다.
 *
 * <p>EV 이름은 "in_"으로 시작할 수 없다(GH가 area 조건식용으로 예약).
 */
public final class AreaEncodedValues {

  public static final String NEAR_PARK = "near_park";
  public static final String NEAR_RIVER = "near_river";
  public static final String NEAR_SIGNAL = "near_signal";

  /** 공원·하천 이름 번호. 0 = 이름 없음, 나머지는 {@link AreaNames} 표의 줄 번호. */
  public static final String AREA_NAME = "area_name";

  private static final int AREA_NAME_BITS = 16;
  private static final int MAX_AREA_NAMES = (1 << AREA_NAME_BITS) - 1;

  private static final Set<String> BAKED_EVS =
      Set.of(NEAR_PARK, NEAR_RIVER, NEAR_SIGNAL, AREA_NAME);

  private AreaEncodedValues() {}

  /**
   * 기본 레지스트리에 near_park · near_river · near_signal · area_name EV를 더한 것. 값은 import 때 채우지 않고 {@link
   * #bake}가 채운다.
   */
  public static ImportRegistry registry() {
    ImportRegistry defaults = new DefaultImportRegistry();
    return name -> {
      if (!BAKED_EVS.contains(name)) {
        return defaults.createImportUnit(name);
      }
      return ImportUnit.create(
          name,
          props ->
              AREA_NAME.equals(name)
                  ? new IntEncodedValueImpl(name, AREA_NAME_BITS, false)
                  : new SimpleBooleanEncodedValue(name, false),
          // import 단계에서는 값을 세팅하지 않는다(지오메트리 없음). bake()가 채운다.
          (lookup, props) -> (edgeId, edgeIntAccess, way, relationFlags) -> {});
    };
  }

  /**
   * import 직후 호출: 공원/하천 GeoJSON을 읽어 각 edge 중점이 공원/하천 안이면 near_park/near_river를 true로, area_name을 이름
   * 번호로 세팅하고 저장한다. load된(이미 구운) 그래프에는 호출하지 않는다. areasDir가 비었으면 값은 그대로 두고(전부 false) 빈 이름 표만 쓴다.
   */
  public static void bake(GraphHopper gh, String areasDir) {
    List<CustomArea> areas =
        areasDir == null || areasDir.isBlank()
            ? List.of()
            : GraphHopper.resolveCustomAreas(areasDir).getFeatures().stream()
                .map(CustomArea::fromJsonFeature)
                .toList();
    Map<String, Integer> nameIds = writeNames(Path.of(gh.getGraphHopperLocation()), areas);
    if (areas.isEmpty()) {
      return;
    }
    AreaIndex<CustomArea> index = new AreaIndex<>(areas);
    BaseGraph graph = gh.getBaseGraph();
    NodeAccess nodes = graph.getNodeAccess();
    EncodingManager em = gh.getEncodingManager();
    BooleanEncodedValue parkEv = em.getBooleanEncodedValue(NEAR_PARK);
    BooleanEncodedValue riverEv = em.getBooleanEncodedValue(NEAR_RIVER);
    BooleanEncodedValue signalEv = em.getBooleanEncodedValue(NEAR_SIGNAL);
    IntEncodedValue nameEv = em.getIntEncodedValue(AREA_NAME);

    AllEdgesIterator edge = graph.getAllEdges();
    while (edge.next()) {
      double lat = (nodes.getLat(edge.getBaseNode()) + nodes.getLat(edge.getAdjNode())) / 2;
      double lng = (nodes.getLon(edge.getBaseNode()) + nodes.getLon(edge.getAdjNode())) / 2;
      boolean inPark = false;
      int parkName = 0;
      int riverName = 0;
      for (CustomArea area : index.query(lat, lng)) {
        int nameId = nameIds.getOrDefault(nameOf(area), 0);
        Object kind = area.getProperties().get("kind");
        if ("park".equals(kind)) {
          edge.set(parkEv, true);
          inPark = true;
          parkName = smallerId(parkName, nameId);
        } else if ("river".equals(kind)) {
          edge.set(riverEv, true);
          riverName = smallerId(riverName, nameId);
        } else if ("signal".equals(kind)) {
          edge.set(signalEv, true);
        }
      }
      edge.set(nameEv, inPark ? parkName : riverName); // 공원 안이면 공원 이름만 쓴다 (없으면 0)
    }
    graph.flush(); // EV 변경을 그래프 파일에 저장 → 이후 load는 areas 불필요
  }

  /** 공원·하천 이름을 정렬해 1번부터 번호를 매기고 이름 표를 쓴다. 같은 원본이면 번호가 항상 같다. */
  private static Map<String, Integer> writeNames(Path graphDir, List<CustomArea> areas) {
    TreeSet<String> names = new TreeSet<>();
    for (CustomArea area : areas) {
      Object kind = area.getProperties().get("kind");
      if ("park".equals(kind) || "river".equals(kind)) {
        names.add(nameOf(area));
      }
    }
    names.remove("");
    if (names.size() > MAX_AREA_NAMES) {
      throw new IllegalStateException("area names over " + MAX_AREA_NAMES + ": " + names.size());
    }
    AreaNames.write(graphDir, names);
    Map<String, Integer> ids = new HashMap<>();
    for (String name : names) {
      ids.put(name, ids.size() + 1);
    }
    return ids;
  }

  /** 이름 표가 한 줄에 하나라 줄바꿈은 공백으로 바꾼다. 없으면 "". */
  private static String nameOf(CustomArea area) {
    return area.getProperties().get("name") instanceof String s
        ? s.replaceAll("[\\r\\n]+", " ").strip()
        : "";
  }

  private static int smallerId(int a, int b) {
    return a == 0 || b == 0 ? Math.max(a, b) : Math.min(a, b);
  }
}
