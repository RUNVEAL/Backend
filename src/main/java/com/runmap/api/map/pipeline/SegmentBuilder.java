package com.runmap.api.map.pipeline;

import com.graphhopper.GraphHopper;
import com.graphhopper.routing.ev.Subnetwork;
import com.graphhopper.routing.util.AllEdgesIterator;
import com.graphhopper.routing.util.DefaultSnapFilter;
import com.graphhopper.routing.util.EdgeFilter;
import com.graphhopper.storage.BaseGraph;
import com.graphhopper.storage.NodeAccess;
import com.graphhopper.util.EdgeExplorer;
import com.graphhopper.util.EdgeIterator;
import com.graphhopper.util.EdgeIteratorState;
import com.graphhopper.util.FetchMode;
import com.graphhopper.util.PMap;
import com.graphhopper.util.PointList;
import com.runmap.api.map.domain.MapGraphFactory;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 그래프의 edge를 교차점 사이 체인으로 묶고, 나란한(보행 회랑) 체인을 병합해 결정론적 segment 번호를 만든다 (segments.bin 생성용, A 소유).
 *
 * <p>번호는 체인의 노드 좌표에서 나오므로 같은 OSM 스냅샷이면 edge 순회 순서·지역 확장과 무관하게 항상 같다.
 */
public final class SegmentBuilder {

  /** 좌표 양자화 (1e-7deg ~ 1cm). */
  private static final double COORD_SCALE = 1e7;

  /** 겹친 번호를 가를 때 섞는 중심점의 양자화 (1e-5deg ~ 1m). 더하는 순서에 따른 오차로 번호가 바뀌지 않게 성기게 잡는다. */
  private static final double CENTROID_SCALE = 1e5;

  /** 평행 병합: 대표와 이 거리(m) 이내면 같은 길(보행 회랑)로 본다. */
  private static final int MERGE_DIST_M = 15;

  private SegmentBuilder() {}

  private record Chain(List<Integer> edges, int endA, int endB) {}

  /** edgeId → segmentId 매핑. 경로 엔진이 갈 수 없는 길은 -1. */
  public static long[] build(GraphHopper gh) {
    long[] segmentIdByEdge = build(gh.getBaseGraph());
    // 추천·매칭의 스냅과 같은 기준: 통행 불가·험한 산길(무한 가중치)과 고립된 길은 달릴 수 없으니 정복 대상이 아니다
    EdgeFilter reachable =
        new DefaultSnapFilter(
            gh.createWeighting(gh.getProfile(MapGraphFactory.PROFILE), new PMap()),
            gh.getEncodingManager()
                .getBooleanEncodedValue(Subnetwork.key(MapGraphFactory.PROFILE)));
    excludeUnreachable(gh.getBaseGraph(), reachable, segmentIdByEdge);
    return segmentIdByEdge;
  }

  /** 번호를 다 매긴 뒤에 뺀다. 먼저 빼면 교차점 모양이 바뀌어 남은 길의 번호까지 달라진다. */
  static void excludeUnreachable(BaseGraph graph, EdgeFilter reachable, long[] segmentIdByEdge) {
    AllEdgesIterator edge = graph.getAllEdges();
    while (edge.next()) {
      if (!reachable.accept(edge)) {
        segmentIdByEdge[edge.getEdge()] = -1;
      }
    }
  }

  static long[] build(BaseGraph graph) {
    NodeAccess nodes = graph.getNodeAccess();
    int edges = graph.getEdges();

    // 1) 교차점 사이 체인 수집
    boolean[] visited = new boolean[edges];
    EdgeExplorer explorer = graph.createEdgeExplorer();
    List<Chain> chains = new ArrayList<>();
    for (int edge = 0; edge < edges; edge++) {
      if (visited[edge]) {
        continue;
      }
      Chain chain = chainOf(graph, explorer, edge);
      for (int chainEdge : chain.edges()) {
        visited[chainEdge] = true;
      }
      chains.add(chain);
    }

    // 2) 체인별 id · centroid · 교차점쌍
    long[] ids = new long[chains.size()];
    double[][] centroids = new double[chains.size()][];
    double[] lengths = new double[chains.size()];
    long[] pairKeys = new long[chains.size()];
    for (int i = 0; i < chains.size(); i++) {
      Chain chain = chains.get(i);
      ids[i] = chainId(graph, nodes, chain.edges());
      centroids[i] = new double[2];
      lengths[i] = shape(graph, chain.edges(), centroids[i]);
      pairKeys[i] = pairKey(chain.endA(), chain.endB());
    }

    // 3) 나란한 체인 병합 (보행 회랑)
    long[] mergedIds = mergeParallels(pairKeys, ids, centroids, lengths);

    // 4) edge → segmentId
    long[] segmentIdByEdge = new long[edges];
    Arrays.fill(segmentIdByEdge, -1L);
    for (int i = 0; i < chains.size(); i++) {
      for (int chainEdge : chains.get(i).edges()) {
        segmentIdByEdge[chainEdge] = mergedIds[i];
      }
    }
    return segmentIdByEdge;
  }

  /**
   * 같은 교차점 쌍을 잇는 체인 중 서로 가까운(평행·보행 회랑) 것만 한 번호로 합친다. 짧은 체인부터 보면서 {@value #MERGE_DIST_M}m 이내에 대표가
   * 있으면 그 번호를 받고, 없으면 스스로 대표가 된다. 체인 번호는 끝점 좌표로만 만들어서 돌아가는 길과 직선 길이 같을 수 있다. 그때 나중 대표는 중심점을 섞은 새
   * 번호를 받는다.
   */
  static long[] mergeParallels(
      long[] pairKeys, long[] ids, double[][] centroids, double[] lengths) {
    long[] merged = ids.clone();
    Map<Long, List<Integer>> byPair = new HashMap<>();
    for (int i = 0; i < pairKeys.length; i++) {
      byPair.computeIfAbsent(pairKeys[i], key -> new ArrayList<>()).add(i);
    }
    // 순회 순서와 무관하게 같은 결과가 나오도록 끝까지 순서를 정한다
    Comparator<Integer> shortestFirst =
        Comparator.<Integer>comparingDouble(i -> lengths[i])
            .thenComparingDouble(i -> centroids[i][0])
            .thenComparingDouble(i -> centroids[i][1])
            .thenComparingLong(i -> ids[i]);
    for (List<Integer> group : byPair.values()) {
      if (group.size() < 2) {
        continue;
      }
      group.sort(shortestFirst);
      List<Integer> reps = new ArrayList<>();
      Set<Long> used = new HashSet<>();
      for (int idx : group) {
        Integer near = null;
        for (int rep : reps) {
          if (distanceM(centroids[rep], centroids[idx]) <= MERGE_DIST_M) {
            near = rep;
            break;
          }
        }
        if (near != null) {
          merged[idx] = merged[near];
          continue;
        }
        reps.add(idx);
        if (!used.add(ids[idx])) {
          merged[idx] =
              fmix64(ids[idx] ^ coordHash(centroids[idx][0], centroids[idx][1], CENTROID_SCALE))
                  & Long.MAX_VALUE;
        }
      }
    }
    return merged;
  }

  /** 두 [lat, lng] 사이 평면 근사 거리(m). */
  private static double distanceM(double[] a, double[] b) {
    double dLat = (a[0] - b[0]) * 111_320;
    double dLng = (a[1] - b[1]) * 111_320 * Math.cos(Math.toRadians((a[0] + b[0]) / 2));
    return Math.hypot(dLat, dLng);
  }

  /** 체인 지오메트리에서 나오는 결정론적 id. 끝 노드·edge 순서와 무관(교환 합)하고 좌표 기반이라 지역 확장에도 불변이다. */
  private static long chainId(BaseGraph graph, NodeAccess nodes, List<Integer> chain) {
    long acc = 0;
    for (int edge : chain) {
      EdgeIteratorState state = graph.getEdgeIteratorState(edge, Integer.MIN_VALUE);
      acc += coordHash(nodes, state.getBaseNode());
      acc += coordHash(nodes, state.getAdjNode());
    }
    return fmix64(acc) & Long.MAX_VALUE; // 음수 금지 (-1 = 정복 대상 아님)
  }

  /** 체인의 실제 길 모양에서 길이(m)를 돌려주고, 길이로 가중한 중심점 [lat, lng]을 {@code centroid}에 채운다. */
  private static double shape(BaseGraph graph, List<Integer> chain, double[] centroid) {
    double total = 0;
    double lat = 0;
    double lng = 0;
    PointList points = null;
    for (int edge : chain) {
      points = graph.getEdgeIteratorState(edge, Integer.MIN_VALUE).fetchWayGeometry(FetchMode.ALL);
      for (int i = 1; i < points.size(); i++) {
        double[] a = {points.getLat(i - 1), points.getLon(i - 1)};
        double[] b = {points.getLat(i), points.getLon(i)};
        double len = distanceM(a, b);
        total += len;
        lat += len * (a[0] + b[0]) / 2;
        lng += len * (a[1] + b[1]) / 2;
      }
    }
    centroid[0] = total > 0 ? lat / total : points.getLat(0);
    centroid[1] = total > 0 ? lng / total : points.getLon(0);
    return total;
  }

  /** 끝 노드 쌍을 순서 무관 키로. */
  private static long pairKey(int a, int b) {
    return ((long) Math.min(a, b) << 32) | (Math.max(a, b) & 0xffffffffL);
  }

  private static long coordHash(NodeAccess nodes, int node) {
    return coordHash(nodes.getLat(node), nodes.getLon(node), COORD_SCALE);
  }

  private static long coordHash(double latDeg, double lngDeg, double scale) {
    long lat = Math.round(latDeg * scale);
    long lon = Math.round(lngDeg * scale);
    return fmix64(lat * 1_000_003L ^ fmix64(lon));
  }

  /** SplitMix64 finalizer. */
  private static long fmix64(long z) {
    z = (z ^ (z >>> 30)) * 0xbf58476d1ce4e5b9L;
    z = (z ^ (z >>> 27)) * 0x94d049bb133111ebL;
    return z ^ (z >>> 31);
  }

  /** edge가 속한, 교차점 사이 체인. 끝 노드(degree != 2)도 함께 돌려준다. */
  private static Chain chainOf(BaseGraph graph, EdgeExplorer explorer, int startEdge) {
    List<Integer> edges = new ArrayList<>();
    Set<Integer> seen = new HashSet<>();
    edges.add(startEdge);
    seen.add(startEdge);

    EdgeIteratorState start = graph.getEdgeIteratorState(startEdge, Integer.MIN_VALUE);
    int endA = extend(explorer, start.getBaseNode(), startEdge, edges, seen);
    int endB = extend(explorer, start.getAdjNode(), startEdge, edges, seen);
    return new Chain(edges, endA, endB);
  }

  /** 통과 노드(degree == 2)로만 이어지는 동안 체인을 늘리고, 멈춘 노드(끝)를 돌려준다. */
  private static int extend(
      EdgeExplorer explorer, int node, int fromEdge, List<Integer> edges, Set<Integer> seen) {
    int currentNode = node;
    int currentEdge = fromEdge;
    while (true) {
      EdgeIterator it = explorer.setBaseNode(currentNode);
      int degree = 0;
      int nextEdge = -1;
      int nextNode = -1;
      while (it.next()) {
        degree++;
        if (it.getEdge() != currentEdge) {
          nextEdge = it.getEdge();
          nextNode = it.getAdjNode();
        }
      }
      if (degree != 2 || nextEdge < 0 || seen.contains(nextEdge)) {
        break;
      }
      edges.add(nextEdge);
      seen.add(nextEdge);
      currentEdge = nextEdge;
      currentNode = nextNode;
    }
    return currentNode;
  }
}
