package com.runmap.api.map.domain;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import org.junit.jupiter.api.Test;

class SegmentMapTest {

  @Test
  void loadedMapResolvesSegmentsBackToTheirEdges() {
    SegmentMap map = SegmentMap.of(new long[] {5L, 5L, 99L});

    assertThat(map.segmentOf(0)).isEqualTo(5L);
    assertThat(map.segmentOf(1)).isEqualTo(5L);
    assertThat(map.segmentOf(2)).isEqualTo(99L);
    assertThat(map.edgesOf(List.of(5L))).containsExactlyInAnyOrder(0, 1);
    assertThat(map.edgesOf(List.of(99L, 123_456L))).containsExactly(2); // 모르는 id 무시
  }

  @Test
  void identityMapMatchesEdgeIdsWithinRange() {
    SegmentMap map = SegmentMap.identity(3);

    assertThat(map.segmentOf(1)).isEqualTo(1L);
    assertThat(map.segmentOf(5)).isEqualTo(-1L); // 범위 밖
    assertThat(map.edgesOf(List.of(0L, 1L, 5L))).containsExactlyInAnyOrder(0, 1); // 5 범위 밖 무시
  }

  @Test
  void matchesHashMapOnRandomData() {
    Random random = new Random(42);
    long[] segmentIdByEdge = new long[20_000];
    Map<Long, List<Integer>> expected = new HashMap<>();
    for (int edge = 0; edge < segmentIdByEdge.length; edge++) {
      long id =
          switch (random.nextInt(10)) {
            case 0 -> -1L;
            case 1 -> random.nextLong(Long.MAX_VALUE);
            default -> random.nextInt(7_000);
          };
      segmentIdByEdge[edge] = id;
      if (id >= 0) {
        expected.computeIfAbsent(id, k -> new ArrayList<>()).add(edge);
      }
    }

    SegmentMap map = SegmentMap.of(segmentIdByEdge);

    expected.forEach((id, edges) -> assertThat(map.edgesOf(id)).isEqualTo(edges));
    for (long id = 0; id < 8_000; id++) {
      assertThat(map.edgesOf(id)).isEqualTo(expected.getOrDefault(id, List.of()));
    }
  }

  @Test
  void nullAndUnknownIdsAreIgnored() {
    SegmentMap map = SegmentMap.of(new long[] {5L, 5L, 99L});

    assertThat(map.edgesOf(Arrays.asList(5L, null, -1L, 123L))).containsExactlyInAnyOrder(0, 1);
  }

  @Test
  void emptyAndAllExcludedMaps() {
    for (long[] ids : new long[][] {{}, {-1L, -1L}}) {
      SegmentMap map = SegmentMap.of(ids);
      assertThat(map.edgesOf(5L)).isEmpty();
      assertThat(map.edgesOf(-1L)).isEmpty();
    }
  }
}
