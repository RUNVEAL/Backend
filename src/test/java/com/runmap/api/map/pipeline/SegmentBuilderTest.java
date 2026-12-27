package com.runmap.api.map.pipeline;

import static org.assertj.core.api.Assertions.assertThat;

import com.graphhopper.GraphHopper;
import com.graphhopper.routing.ev.BooleanEncodedValue;
import com.graphhopper.routing.util.AllEdgesIterator;
import com.graphhopper.storage.BaseGraph;
import com.graphhopper.util.PointList;
import java.util.Arrays;
import java.util.Set;
import java.util.stream.Collectors;
import java.util.stream.LongStream;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.ActiveProfiles;

@SpringBootTest
@ActiveProfiles("test")
class SegmentBuilderTest {

  @Autowired GraphHopper gh;

  @Test
  void chainsEdgesBetweenJunctionsSoSegmentsAreFewerThanEdges() {
    long[] segmentIdByEdge = SegmentBuilder.build(gh);

    assertThat(segmentIdByEdge).hasSize(gh.getBaseGraph().getEdges());
    long distinctSegments = Arrays.stream(segmentIdByEdge).distinct().count();
    assertThat(distinctSegments).isLessThan(segmentIdByEdge.length);
  }

  @Test
  void assignsContentDerivedIdsNotPositionalCounters() {
    long[] segmentIdByEdge = SegmentBuilder.build(gh);

    Set<Long> ids = Arrays.stream(segmentIdByEdge).boxed().collect(Collectors.toSet());
    Set<Long> positional = LongStream.range(0, ids.size()).boxed().collect(Collectors.toSet());
    assertThat(ids).isNotEqualTo(positional);
  }

  @Test
  void mergesParallelChainsSharingEndpointsAndClose() {
    long[] pairKeys = {100L, 100L, 200L}; // 체인 0·1 같은 교차점쌍, 체인 2 다른 쌍
    long[] ids = {50L, 70L, 90L};
    double[][] centroids = {{37.5, 126.9}, {37.50001, 126.9}, {37.6, 127.0}}; // 0·1 ~1m, 2 멀리

    long[] merged =
        SegmentBuilder.mergeParallels(pairKeys, ids, centroids, new double[] {10, 20, 30});

    assertThat(merged[0]).isEqualTo(merged[1]); // 병합
    assertThat(merged[2]).isEqualTo(90L); // 그대로
  }

  @Test
  void doesNotMergeSameEndpointsButFarApart() {
    long[] pairKeys = {100L, 100L};
    long[] ids = {50L, 70L};
    double[][] centroids = {{37.5, 126.9}, {37.52, 126.9}}; // ~2km

    long[] merged = SegmentBuilder.mergeParallels(pairKeys, ids, centroids, new double[] {10, 20});

    assertThat(merged[0]).isNotEqualTo(merged[1]); // 멀면 병합 안 함
  }

  // A(0) — B(1) 를 잇는 길들. via = 중간에 지나는 [lat, lng]
  private static final double[] STRAIGHT = {37.50, 126.9015};
  private static final double[] SIDEWALK = {37.50005, 126.9015}; // 직선에서 약 5m
  private static final double[] LAKE = {37.504, 126.9015}; // 북쪽으로 약 440m 돌아간다
  private static final double[] LAKE_SIDE = {37.50405, 126.9015}; // 둘레길에서 약 5m

  /** 도로 번호 = roads 순서. A·B 가 교차점이 되도록 막다른 길을 하나씩 붙인다. */
  private static long[] buildParallel(double[]... roads) {
    BaseGraph graph = new BaseGraph.Builder(1).create();
    double[][] nodes = {{37.50, 126.90}, {37.50, 126.903}, {37.499, 126.90}, {37.499, 126.903}};
    for (int i = 0; i < nodes.length; i++) {
      graph.getNodeAccess().setNode(i, nodes[i][0], nodes[i][1]);
    }
    for (double[] via : roads) {
      PointList geometry = new PointList(1, false);
      geometry.add(via[0], via[1]);
      graph.edge(0, 1).setDistance(1).setWayGeometry(geometry);
    }
    graph.edge(0, 2).setDistance(1);
    graph.edge(1, 3).setDistance(1);
    return SegmentBuilder.build(graph);
  }

  @Test
  void farParallelRoadsGetDifferentIds() {
    long[] ids = buildParallel(STRAIGHT, LAKE);

    assertThat(ids[1]).isNotEqualTo(ids[0]);
    assertThat(Arrays.stream(ids).min().getAsLong()).isNotNegative();
    // 짧은 길이 원래 번호를 지킨다
    assertThat(ids[0]).isEqualTo(buildParallel(STRAIGHT, SIDEWALK)[0]);
  }

  @Test
  void nearParallelRoadsStillShareId() {
    long[] ids = buildParallel(STRAIGHT, SIDEWALK);

    assertThat(ids[1]).isEqualTo(ids[0]);
  }

  @Test
  void farChainsCloseToEachOtherShareOneId() {
    long[] ids = buildParallel(STRAIGHT, LAKE, LAKE_SIDE);

    assertThat(ids[2]).isEqualTo(ids[1]).isNotEqualTo(ids[0]);
  }

  @Test
  void idsDoNotDependOnEdgeOrder() {
    long[] ids = buildParallel(STRAIGHT, LAKE, LAKE_SIDE);
    long[] reversed = buildParallel(LAKE_SIDE, LAKE, STRAIGHT);

    assertThat(reversed[2]).isEqualTo(ids[0]);
    assertThat(reversed[1]).isEqualTo(ids[1]);
    assertThat(reversed[0]).isEqualTo(ids[2]);
  }

  @Test
  void excludesOnlyEdgesTheFilterRejects() {
    BaseGraph graph = new BaseGraph.Builder(1).create();
    graph.edge(0, 1).setDistance(1);
    graph.edge(1, 2).setDistance(1);
    long[] ids = {10, 20};

    SegmentBuilder.excludeUnreachable(graph, edge -> edge.getEdge() != 1, ids);

    assertThat(ids).containsExactly(10, -1);
  }

  @Test
  void roadsClosedToWalkersAreNotSegments() {
    long[] ids = SegmentBuilder.build(gh);
    BooleanEncodedValue foot = gh.getEncodingManager().getBooleanEncodedValue("foot_access");

    AllEdgesIterator edge = gh.getBaseGraph().getAllEdges();
    int excluded = 0;
    while (edge.next()) {
      boolean closed = !edge.get(foot) && !edge.getReverse(foot);
      if (closed) {
        assertThat(ids[edge.getEdge()]).isEqualTo(-1);
      }
      excluded += ids[edge.getEdge()] < 0 ? 1 : 0;
    }
    assertThat(excluded).isPositive().isLessThan(ids.length / 2);
  }

  @Test
  void keepsOneWayWalkableEdge() {
    long[] before = SegmentBuilder.build(gh);
    BooleanEncodedValue foot = gh.getEncodingManager().getBooleanEncodedValue("foot_access");
    AllEdgesIterator edge = gh.getBaseGraph().getAllEdges();
    while (edge.next()) {
      if (before[edge.getEdge()] >= 0 && edge.get(foot) && edge.getReverse(foot)) {
        break;
      }
    }

    edge.setReverse(foot, false);
    try {
      assertThat(SegmentBuilder.build(gh)).isEqualTo(before);
    } finally {
      edge.setReverse(foot, true); // 그래프는 다른 테스트와 함께 쓴다
    }
  }
}
