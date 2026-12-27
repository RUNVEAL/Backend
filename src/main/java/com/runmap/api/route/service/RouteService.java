package com.runmap.api.route.service;

import com.graphhopper.GHRequest;
import com.graphhopper.GHResponse;
import com.graphhopper.GraphHopper;
import com.graphhopper.ResponsePath;
import com.graphhopper.json.Statement;
import com.graphhopper.routing.ev.RoadClass;
import com.graphhopper.routing.ev.RoadEnvironment;
import com.graphhopper.routing.ev.Subnetwork;
import com.graphhopper.routing.util.DefaultSnapFilter;
import com.graphhopper.routing.util.EdgeFilter;
import com.graphhopper.routing.util.EncodingManager;
import com.graphhopper.routing.util.SnapPreventionEdgeFilter;
import com.graphhopper.storage.index.Snap;
import com.graphhopper.util.CustomModel;
import com.graphhopper.util.PMap;
import com.graphhopper.util.Parameters;
import com.graphhopper.util.exceptions.PointNotFoundException;
import com.graphhopper.util.shapes.GHPoint;
import com.runmap.api.global.error.BusinessException;
import com.runmap.api.global.error.ErrorCode;
import com.runmap.api.global.web.Deadline;
import com.runmap.api.map.domain.AdminAreas;
import com.runmap.api.map.domain.AreaEncodedValues;
import com.runmap.api.map.domain.MapGraphFactory;
import com.runmap.api.map.domain.SegmentIds;
import com.runmap.api.route.domain.LoopVias;
import com.runmap.api.route.domain.OneWayVias;
import com.runmap.api.route.domain.RouteFilter;
import com.runmap.api.route.dto.RouteRecommendRequest;
import com.runmap.api.route.dto.RouteRecommendResponse;
import com.runmap.api.route.dto.RouteRecommendResponse.RouteDto;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.function.Function;
import java.util.stream.IntStream;
import org.springframework.stereotype.Service;

/**
 * 코스 후보를 여러 개 만들어 목표 거리 허용 범위 안의 것을 최대 3개 고른다 (API 명세 §3.2). 상태 없음.
 *
 * <p>순서: 새 길 긴 순 → 목표 거리 오차 작은 순 → 상승 고도 낮은 순 (화면설계서 B1 #8).
 */
@Service
public class RouteService {

  static final int CANDIDATES = 5; // PoC best-of-k
  public static final int MAX_ROUTES = 3;
  public static final double LOOP_TOLERANCE = 0.15;
  public static final double ONE_WAY_TOLERANCE = 0.10;
  // ponytail: GH round_trip 은 짧게 나온다. fixture 실측 보정값(2·3km 10/10), 서울 그래프로 eval 후 조정
  static final double LOOP_DISTANCE_FACTOR = 1.1;
  // 경유지에서 이보다 멀리 걷는 길이 없으면 "근처에 길 없음" (설계 2026-12-24)
  static final double WAYPOINT_MAX_SNAP_M = 200;
  // 라우팅 스냅과 같은 제외 목록 (MapGraphFactory routing.snap_preventions_default)
  private static final List<String> SNAP_PREVENTIONS = List.of("tunnel", "bridge", "ferry");

  private final GraphHopper gh;
  private final RouteAssembler assembler;
  private final SegmentIds segmentIds;
  private final AdminAreas adminAreas;

  public RouteService(
      GraphHopper gh, RouteAssembler assembler, SegmentIds segmentIds, AdminAreas adminAreas) {
    this.gh = gh;
    this.assembler = assembler;
    this.segmentIds = segmentIds;
    this.adminAreas = adminAreas;
  }

  /** 시간이 다 되면 그때까지 찾은 후보로 답하고, 하나도 없으면 SERVER_BUSY (API 명세 §2.5). */
  public RouteRecommendResponse recommend(RouteRecommendRequest req, Deadline deadline) {
    RouteRecommendResponse res = search(req, deadline);
    if (res.warnings().contains(RouteRecommendResponse.NO_ROUTE_FOUND)) {
      deadline.check(); // "코스가 없음"이 아니라 "다 못 찾음"
    }
    return res;
  }

  private RouteRecommendResponse search(RouteRecommendRequest req, Deadline deadline) {
    GHPoint start = round4(req.start());
    List<GHPoint> waypoints = req.waypoints().stream().map(RouteService::round4).toList();
    checkWaypoints(waypoints);
    Set<Integer> penalized =
        req.preferUnexplored() && req.exploredSegmentIds() != null
            ? segmentIds.edgesOf(req.exploredSegmentIds())
            : Set.of();
    CustomModel model = filterModel(req.filters());
    Function<List<GHPoint>, GHRequest> newRequest = points -> request(points, penalized, model);
    if (req.end() == null) {
      // ponytail: 타원 루프는 경유지 1개 전용. MAX_WAYPOINTS 를 늘리면 순환은 구간별 우회를 새로 만든다
      return waypoints.isEmpty()
          ? loop(req, start, newRequest, deadline)
          : loopVia(req, start, waypoints.get(0), newRequest, deadline);
    }
    GHPoint end = round4(req.end());
    return waypoints.isEmpty()
        ? oneWay(req, start, end, newRequest, deadline)
        : oneWayVia(req, start, end, waypoints, newRequest, deadline);
  }

  // 지역 밖(행정동 폴리곤, /dong 과 같은 판정) → 걷는 길까지 200m 초과. 좌표는 에러에 싣지 않는다
  private void checkWaypoints(List<GHPoint> waypoints) {
    if (waypoints.isEmpty()) {
      return;
    }
    EdgeFilter walkable = walkableFilter(gh);
    for (int i = 0; i < waypoints.size(); i++) {
      GHPoint w = waypoints.get(i);
      if (adminAreas.codeAt(w.lat, w.lon).isEmpty()) {
        throw new BusinessException(ErrorCode.WAYPOINT_OUT_OF_SERVICE_AREA).with("index", i);
      }
      Snap snap = gh.getLocationIndex().findClosest(w.lat, w.lon, walkable);
      if (!snap.isValid() || snap.getQueryDistance() > WAYPOINT_MAX_SNAP_M) {
        throw new BusinessException(ErrorCode.WAYPOINT_NOT_NEAR_ROAD).with("index", i);
      }
    }
  }

  // 엔진 스냅과 같은 조건: 고립망·무한 가중치(통행 불가·험한 산길) 제외 + 다리·터널·페리 제외
  static EdgeFilter walkableFilter(GraphHopper gh) {
    EncodingManager em = gh.getEncodingManager();
    return new SnapPreventionEdgeFilter(
        new DefaultSnapFilter(
            gh.createWeighting(gh.getProfile(MapGraphFactory.PROFILE), new PMap()),
            em.getBooleanEncodedValue(Subnetwork.key(MapGraphFactory.PROFILE))),
        em.getEnumEncodedValue(RoadClass.KEY, RoadClass.class),
        em.getEnumEncodedValue(RoadEnvironment.KEY, RoadEnvironment.class),
        SNAP_PREVENTIONS);
  }

  // 필터 = 선호 가중치. LM 제약으로 곱은 1 이하만 → "공원 선호" = "공원 아닌 길 ×0.5"
  static CustomModel filterModel(List<RouteFilter> filters) {
    if (filters.isEmpty()) {
      return null;
    }
    CustomModel m = new CustomModel();
    if (filters.contains(RouteFilter.PARK)) {
      m.addToPriority(
          Statement.If("!" + AreaEncodedValues.NEAR_PARK, Statement.Op.MULTIPLY, "0.5"));
    }
    if (filters.contains(RouteFilter.RIVERSIDE)) {
      m.addToPriority(
          Statement.If("!" + AreaEncodedValues.NEAR_RIVER, Statement.Op.MULTIPLY, "0.5"));
    }
    if (filters.contains(RouteFilter.GENTLE_SLOPE)) {
      m.addToPriority(
          Statement.If("average_slope > 6 || average_slope < -6", Statement.Op.MULTIPLY, "0.3"));
    }
    return m;
  }

  private RouteRecommendResponse loop(
      RouteRecommendRequest req,
      GHPoint start,
      Function<List<GHPoint>, GHRequest> newRequest,
      Deadline deadline) {
    int target = req.distanceM();
    long seed0 = seedOf(req, start);
    List<RouteDto> candidates = new ArrayList<>();
    for (int i = 0; i < CANDIDATES; i++) {
      GHRequest r = newRequest.apply(List.of(start)).setAlgorithm(Parameters.Algorithms.ROUND_TRIP);
      r.putHint(Parameters.Algorithms.RoundTrip.DISTANCE, target * LOOP_DISTANCE_FACTOR);
      r.putHint(Parameters.Algorithms.RoundTrip.SEED, seed0 + i);
      route(r, deadline)
          .filter(p -> within(p, target, LOOP_TOLERANCE))
          .ifPresent(p -> candidates.add(assembler.toDto(p, "LOOP", req, List.of())));
    }
    return pick(req.mapVersion(), candidates, target, hasExplored(req));
  }

  // 최단이 목표보다 길면 B1-1 안내(D8). 아니면 최단 + 타원 경유지 8개 우회 중 ±10% 이내
  private RouteRecommendResponse oneWay(
      RouteRecommendRequest req,
      GHPoint start,
      GHPoint end,
      Function<List<GHPoint>, GHRequest> newRequest,
      Deadline deadline) {
    int target = req.distanceM();
    // 최단 = 선호 가중치(탐험 벌점·필터) 없는 진짜 최단 (명세 §3.2 규칙 3)
    Optional<ResponsePath> plain = route(request(List.of(start, end), Set.of(), null), deadline);
    if (plain.isEmpty()) {
      return none(req);
    }
    ResponsePath shortest = plain.get();
    if (shortest.getDistance() > target) {
      return farther(req, shortest, RouteRecommendResponse.DESTINATION_FARTHER);
    }
    List<ResponsePath> paths = new ArrayList<>();
    paths.add(shortest);
    for (GHPoint via : OneWayVias.of(start, end, target)) {
      GHRequest r = newRequest.apply(List.of(start, via, end));
      r.putHint(Parameters.Routing.PASS_THROUGH, true);
      route(r, deadline).ifPresent(paths::add);
    }
    List<RouteDto> candidates =
        paths.stream()
            .filter(p -> within(p, target, ONE_WAY_TOLERANCE))
            .map(p -> assembler.toDto(p, "ONE_WAY", req, List.of()))
            .toList();
    return pick(req.mapVersion(), candidates, target, hasExplored(req));
  }

  // 편도 + 경유지: 도착지가 멀면 그 경고가 먼저. 최단 [A, W…, B] 의 구간마다 타원 우회점(구간당 8/구간 수)을 끼운다
  private RouteRecommendResponse oneWayVia(
      RouteRecommendRequest req,
      GHPoint start,
      GHPoint end,
      List<GHPoint> waypoints,
      Function<List<GHPoint>, GHRequest> newRequest,
      Deadline deadline) {
    int target = req.distanceM();
    Optional<ResponsePath> direct = route(request(List.of(start, end), Set.of(), null), deadline);
    if (direct.isEmpty()) {
      return none(req);
    }
    if (direct.get().getDistance() > target) {
      return farther(req, direct.get(), RouteRecommendResponse.DESTINATION_FARTHER);
    }
    List<GHPoint> stops = new ArrayList<>();
    stops.add(start);
    stops.addAll(waypoints);
    stops.add(end);
    List<Integer> userIdx = IntStream.rangeClosed(1, waypoints.size()).boxed().toList();
    Optional<ResponsePath> plain = route(request(stops, Set.of(), null), deadline);
    if (plain.isEmpty()) {
      return none(req);
    }
    ResponsePath shortest = plain.get();
    if (shortest.getDistance() > target) {
      return farther(req, shortest, RouteRecommendResponse.WAYPOINT_FARTHER);
    }
    List<RouteDto> candidates = new ArrayList<>();
    if (within(shortest, target, ONE_WAY_TOLERANCE)) {
      candidates.add(assembler.toDto(shortest, "ONE_WAY", req, userIdx));
    }
    int legs = stops.size() - 1;
    for (int j = 0; j < legs; j++) {
      int leg = RouteAssembler.distanceTo(shortest, j + 1) - RouteAssembler.distanceTo(shortest, j);
      double legTarget = target - (shortest.getDistance() - leg);
      int insertAt = j + 1;
      List<Integer> idx = userIdx.stream().map(i -> i >= insertAt ? i + 1 : i).toList();
      for (GHPoint via :
          OneWayVias.of(stops.get(j), stops.get(j + 1), legTarget, OneWayVias.COUNT / legs, 0)) {
        List<GHPoint> points = new ArrayList<>(stops);
        points.add(insertAt, via);
        GHRequest r = newRequest.apply(points);
        r.putHint(Parameters.Routing.PASS_THROUGH, true);
        route(r, deadline)
            .filter(p -> within(p, target, ONE_WAY_TOLERANCE))
            .ifPresent(p -> candidates.add(assembler.toDto(p, "ONE_WAY", req, idx)));
      }
    }
    return pick(req.mapVersion(), candidates, target, hasExplored(req));
  }

  // 순환 + 경유지: [A, v1, W, v2, A] 타원 루프 5개. ±15% 가 하나도 없을 때만 가는 길 우회 [A, v, W, A] 4개.
  // 그냥 왕복 [A, W, A] 는 같은 길 반복이 커서(스파이크 33~43%) 후보에 넣지 않는다
  private RouteRecommendResponse loopVia(
      RouteRecommendRequest req,
      GHPoint start,
      GHPoint waypoint,
      Function<List<GHPoint>, GHRequest> newRequest,
      Deadline deadline) {
    int target = req.distanceM();
    Optional<ResponsePath> plain =
        route(request(List.of(start, waypoint, start), Set.of(), null), deadline);
    if (plain.isEmpty()) {
      return none(req);
    }
    double shortest = plain.get().getDistance();
    if (shortest > target) {
      return farther(req, plain.get(), RouteRecommendResponse.WAYPOINT_FARTHER);
    }
    List<List<GHPoint>> loops = new ArrayList<>();
    for (GHPoint[] v : LoopVias.of(start, waypoint, target)) {
      loops.add(List.of(start, v[0], waypoint, v[1], start));
    }
    List<RouteDto> candidates = loopCandidates(req, loops, newRequest, deadline);
    if (candidates.isEmpty()) {
      List<List<GHPoint>> detours = new ArrayList<>();
      for (GHPoint v : OneWayVias.of(start, waypoint, target - shortest / 2, 4, 0.5)) {
        detours.add(List.of(start, v, waypoint, start));
      }
      candidates = loopCandidates(req, detours, newRequest, deadline);
    }
    return pick(req.mapVersion(), candidates, target, hasExplored(req));
  }

  // 사용자 경유지는 점 목록의 2번째 자리 ([A, v1, W, …] · [A, v, W, A])
  private List<RouteDto> loopCandidates(
      RouteRecommendRequest req,
      List<List<GHPoint>> pointLists,
      Function<List<GHPoint>, GHRequest> newRequest,
      Deadline deadline) {
    List<RouteDto> out = new ArrayList<>();
    for (List<GHPoint> points : pointLists) {
      GHRequest r = newRequest.apply(points);
      r.putHint(Parameters.Routing.PASS_THROUGH, true);
      route(r, deadline)
          .filter(p -> within(p, req.distanceM(), LOOP_TOLERANCE))
          .ifPresent(p -> out.add(assembler.toDto(p, "LOOP", req, List.of(2))));
    }
    return out;
  }

  private static RouteRecommendResponse none(RouteRecommendRequest req) {
    return pick(req.mapVersion(), List.of(), req.distanceM(), hasExplored(req));
  }

  // B1-1: 가중치 없는 최단도 목표보다 길다 → 최단 거리를 안내
  private static RouteRecommendResponse farther(
      RouteRecommendRequest req, ResponsePath shortest, String warning) {
    return new RouteRecommendResponse(
        req.mapVersion(), List.of(), List.of(warning), (int) Math.round(shortest.getDistance()));
  }

  private static GHRequest request(
      List<GHPoint> points, Set<Integer> penalized, CustomModel model) {
    GHRequest r =
        new GHRequest(points)
            .setProfile(MapGraphFactory.PROFILE)
            .setPathDetails(RouteAssembler.PATH_DETAILS);
    if (!penalized.isEmpty()) {
      r.getHints().putObject(MapGraphFactory.EXPLORED_EDGES_HINT, penalized);
    }
    if (model != null) {
      r.setCustomModel(model);
    }
    return r;
  }

  private static boolean hasExplored(RouteRecommendRequest req) {
    return req.exploredSegmentIds() != null && !req.exploredSegmentIds().isEmpty();
  }

  private static boolean within(ResponsePath p, int target, double tolerance) {
    return Math.abs(p.getDistance() - target) <= target * tolerance;
  }

  // 출발·도착이 지역 밖이면 422. 생성한 경유지가 밖이거나 엔진이 실패하면 후보 하나만 버린다
  private Optional<ResponsePath> route(GHRequest r, Deadline deadline) {
    if (deadline.expired()) {
      return Optional.empty();
    }
    // 엔진은 점과 점 사이마다 제한 시간을 새로 센다 → 남은 시간을 나눠 준다 (round_trip 은 갈 때·올 때 2번)
    int legs = Math.max(2, r.getPoints().size() - 1);
    r.putHint(Parameters.Routing.TIMEOUT_MS, Math.max(1, deadline.remainingMillis() / legs));
    GHResponse res = gh.route(r);
    int last = r.getPoints().size() - 1;
    for (Throwable t : res.getErrors()) {
      if (t instanceof PointNotFoundException e
          && (e.getPointIndex() == 0 || e.getPointIndex() == last)) {
        throw new BusinessException(ErrorCode.OUT_OF_SERVICE_AREA);
      }
    }
    return res.hasErrors() ? Optional.empty() : Optional.of(res.getBest());
  }

  static RouteRecommendResponse pick(
      String mapVersion, List<RouteDto> all, int target, boolean hasExplored) {
    Map<String, RouteDto> distinct = new LinkedHashMap<>();
    all.forEach(r -> distinct.putIfAbsent(r.routeId(), r));
    List<RouteDto> best =
        distinct.values().stream()
            .sorted(
                // 탐험 기록이 없으면 전부 새 길(newRoadM ≈ 거리)이라 새 길 순 = 긴 순이 된다 → 건너뜀
                Comparator.<RouteDto>comparingInt(
                        r -> !hasExplored || r.newRoadM() == null ? 0 : r.newRoadM())
                    .reversed()
                    .thenComparingInt(r -> Math.abs(r.distanceM() - target))
                    .thenComparing(
                        RouteDto::elevationGainM, Comparator.nullsLast(Comparator.naturalOrder())))
            .limit(MAX_ROUTES)
            .toList();
    List<String> warnings =
        best.isEmpty() ? List.of(RouteRecommendResponse.NO_ROUTE_FOUND) : List.of();
    return new RouteRecommendResponse(mapVersion, best, warnings, null);
  }

  // 같은 입력 → 같은 시드 (API 명세 §2.6). enum hashCode 는 JVM마다 달라 이름을 쓴다
  private static long seedOf(RouteRecommendRequest req, GHPoint start) {
    return Objects.hash(
        start.lat,
        start.lon,
        req.end(),
        req.distanceM(),
        req.filters().stream().map(Enum::name).toList(),
        req.preferUnexplored());
  }

  static GHPoint round4(RouteRecommendRequest.Point p) {
    return new GHPoint(Math.round(p.lat() * 1e4) / 1e4, Math.round(p.lng() * 1e4) / 1e4);
  }
}
