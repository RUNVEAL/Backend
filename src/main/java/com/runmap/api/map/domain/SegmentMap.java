package com.runmap.api.map.domain;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * edgeId ↔ segmentId 양방향 조회. 파이프라인 segments.bin을 로드했으면 그 매핑을, 없으면 identity(segmentId = edgeId)를 쓴다.
 *
 * <p>segment → edge 방향은 HashMap 대신 배열 3개로 둔다 (CSR). 한 번 만들고 읽기만 하는 숫자 수백만 개라, 객체로 감싸면 힙을 몇 배로 쓴다.
 * i번째 segment {@code ids[i]}의 edge 는 {@code edges[offsets[i]]}부터 {@code edges[offsets[i + 1]]}
 * 앞까지다.
 */
public final class SegmentMap {

  private final long[] segmentIdByEdge;
  private final long[] ids; // 정렬, 중복 없음
  private final int[] offsets; // 길이 ids.length + 1
  private final int[] edges;

  private SegmentMap(long[] segmentIdByEdge) {
    this.segmentIdByEdge = segmentIdByEdge;
    this.ids = sortedDistinctIds(segmentIdByEdge);

    // 1) segment 마다 edge 수를 한 칸 뒤에 세고, 앞에서부터 더해 시작 위치로 바꾼다
    this.offsets = new int[ids.length + 1];
    for (long segmentId : segmentIdByEdge) {
      if (segmentId >= 0) {
        offsets[Arrays.binarySearch(ids, segmentId) + 1]++;
      }
    }
    for (int i = 0; i < ids.length; i++) {
      offsets[i + 1] += offsets[i];
    }

    // 2) edge 를 0번부터 자기 segment 의 다음 빈칸에 넣는다 (segment 안에서 edge 번호순)
    this.edges = new int[offsets[ids.length]];
    int[] next = offsets.clone();
    for (int edge = 0; edge < segmentIdByEdge.length; edge++) {
      long segmentId = segmentIdByEdge[edge];
      if (segmentId >= 0) {
        edges[next[Arrays.binarySearch(ids, segmentId)]++] = edge;
      }
    }
  }

  /** 정복 대상이 아닌 -1 을 빼고 정렬한 뒤 중복을 없앤다. */
  private static long[] sortedDistinctIds(long[] segmentIdByEdge) {
    long[] sorted = segmentIdByEdge.clone();
    Arrays.sort(sorted);
    int size = 0;
    for (long segmentId : sorted) {
      if (segmentId >= 0 && (size == 0 || sorted[size - 1] != segmentId)) {
        sorted[size++] = segmentId;
      }
    }
    return Arrays.copyOf(sorted, size);
  }

  /** segments.bin 없을 때: segmentId = edgeId (단, 0 <= edgeId < edgeCount). */
  public static SegmentMap identity(int edgeCount) {
    long[] identity = new long[edgeCount];
    for (int edge = 0; edge < edgeCount; edge++) {
      identity[edge] = edge;
    }
    return new SegmentMap(identity);
  }

  /** segments.bin 로드: 인덱스 = edgeId, 값 = segmentId. */
  public static SegmentMap of(long[] segmentIdByEdge) {
    return new SegmentMap(segmentIdByEdge.clone());
  }

  /** 정복 대상이 아니면 -1. */
  public long segmentOf(int edgeId) {
    return (edgeId >= 0 && edgeId < segmentIdByEdge.length) ? segmentIdByEdge[edgeId] : -1L;
  }

  /** 한 segment에 속한 edge들 (없으면 빈 목록). centroid 계산용. */
  public List<Integer> edgesOf(long segmentId) {
    int i = Arrays.binarySearch(ids, segmentId);
    if (i < 0) {
      return List.of();
    }
    List<Integer> found = new ArrayList<>(offsets[i + 1] - offsets[i]);
    for (int k = offsets[i]; k < offsets[i + 1]; k++) {
      found.add(edges[k]);
    }
    return found;
  }

  /** 모르는 segmentId와 null은 무시. */
  public Set<Integer> edgesOf(Collection<Long> segmentIds) {
    Set<Integer> found = new HashSet<>();
    for (Long segmentId : segmentIds) {
      if (segmentId != null) {
        found.addAll(edgesOf(segmentId.longValue()));
      }
    }
    return found;
  }
}
