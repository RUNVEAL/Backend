# 코스 추천 정렬 변경 Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** `POST /api/v1/routes` 가 후보를 **새 길 긴 순 → 선택 거리 오차 작은 순 → 상승 고도 낮은 순**으로 정렬한 뒤 앞 3개를 돌려준다.

**Architecture:** `RouteService.pick()` 의 정렬 기준(Comparator) 하나만 바꾼다. 정렬은 이미 `limit(3)` 앞에 있으므로 "고르기 전에 정렬"은 구조 변경 없이 성립한다. `pick` 을 package-private 으로 열어 GraphHopper 없이 단위 테스트한다.

**Tech Stack:** Java 21 · Spring Boot · JUnit 5 · AssertJ · Gradle (Spotless, Checkstyle)

**Spec:** `docs/superpowers/specs/2026-12-13-course-ranking-design.md`

## Global Constraints

- 정렬 순서: ① `newRoadM` 내림차순 ② `|distanceM - target|` 오름차순 ③ `elevationGainM` 오름차순 — 원값 그대로 사전식 비교 (구간 묶기 없음)
- `newRoadM == null` → 0 으로 본다. `elevationGainM == null` → 맨 뒤
- 중복 제거(`routeId` 첫 등장 유지) → 정렬 → 최대 `MAX_ROUTES`(3)개. 0개면 `warnings = [NO_ROUTE_FOUND]` (현행 유지)
- 후보 수(`CANDIDATES = 5`)·허용 범위(±15% / ±10%)·응답 필드 변경 없음, 앱 수정 없음
- 커밋: `type(scope): subject`, scope 필수, 이모지·마침표 없음. 커밋 전 `./gradlew spotlessApply`

## Review Focus

1. **`newRoadM` 1m 차이가 거리 오차를 이김** — 의도된 동작(사용자 결정). 리뷰어가 "버그"로 되돌리지 않도록 테스트 이름으로 못박는다 → Task 1 `newRoadWinsOverDistanceError`.
2. **같은 요청 → 같은 응답** — 정렬이 결정적이어야 한다. 기존 `RouteLoopTest.sameRequestSameResponse` 가 지킨다 → Task 1 Step 5 에서 route 통합 테스트 전체 실행.
3. **`exploredSegmentIds` 안 보낸 요청** — 전부 null → 기존(거리 순)과 같은 결과여야 한다 → Task 1 `nullNewRoadFallsBackToDistanceError`.
4. **`preferUnexplored=false` 인데 `exploredSegmentIds` 는 보낸 요청** — `newRoadM` 이 계산되므로 여전히 새 길 순으로 정렬된다. 화면설계서가 토글과 무관하게 정렬을 정하므로 그대로 둔다(테스트 없음, PR 본문에 명시).
5. **편도의 진짜 최단 경로** — 새 길이 적으면 3위 밖으로 밀릴 수 있다. 명세상 정상. `RouteOneWayTest` 가 깨지면 순서 가정 여부를 확인할 것(Step 5).

---

### Task 1: `pick()` 정렬 기준 교체 + 명세 갱신

**Files:**
- Modify: `src/main/java/com/runmap/api/route/service/RouteService.java` — `pick()` (현재 `private static`, L171–183), 클래스 Javadoc 한 줄
- Create: `src/test/java/com/runmap/api/route/service/RoutePickTest.java`
- Modify: `backend-spec.html` L592 (⑤), L597 (앱이 하는 것)

**Interfaces:**
- Produces: `static RouteRecommendResponse pick(String mapVersion, List<RouteDto> all, int target)` — 접근 제한자만 `private` → package-private. 시그니처 그대로.
- Consumes: `RouteRecommendResponse.RouteDto` (12개 필드 record, 기존)

- [ ] **Step 1: 실패하는 테스트 작성** — `RoutePickTest` (package `com.runmap.api.route.service`)

테스트 헬퍼: `RouteDto dto(String id, int distanceM, Integer newRoadM, Integer gainM)` — 나머지 필드는 `"LOOP"`, `0`, `null`, `List.of()` 로 채운다. 결과 비교는 `routeId` 목록. `target = 5000`.

```java
@Test void newRoadWinsOverDistanceError() {
  // a: 오차 0, 새 길 100 / b: 오차 600, 새 길 900
  assertThat(ids(pick(5000, dto("a", 5000, 100, 0), dto("b", 5600, 900, 0))))
      .containsExactly("b", "a");
}
@Test void distanceErrorBreaksNewRoadTie() {
  // 새 길 동률 500. a 오차 300(위로), b 오차 100(아래로) → 절댓값 비교
  assertThat(ids(pick(5000, dto("a", 5300, 500, 0), dto("b", 4900, 500, 0))))
      .containsExactly("b", "a");
}
@Test void elevationBreaksDistanceTie() {
  // 새 길 동률, 오차 동률 200 (5200 / 4800) → 고도 낮은 순
  assertThat(ids(pick(5000, dto("a", 5200, 500, 30), dto("b", 4800, 500, 10))))
      .containsExactly("b", "a");
}
@Test void nullNewRoadFallsBackToDistanceError() {
  assertThat(ids(pick(5000, dto("a", 5400, null, 0), dto("b", 5100, null, 0))))
      .containsExactly("b", "a");
}
@Test void nullElevationGoesLast() {
  assertThat(ids(pick(5000, dto("a", 5000, 500, null), dto("b", 5000, 500, 50))))
      .containsExactly("b", "a");
}
@Test void sortsBeforeLimitAndDedupes() {
  // 거리 오차가 가장 큰 e 가 새 길이 가장 길다 → 잘리지 않고 1등. "a" 중복은 첫 것만
  var res = RouteService.pick("v1", List.of(
      dto("a", 5000, 100, 0), dto("b", 5050, 200, 0), dto("c", 5100, 300, 0),
      dto("d", 5150, 50, 0), dto("e", 5700, 999, 0), dto("a", 5000, 9999, 0)), 5000);
  assertThat(ids(res)).containsExactly("e", "c", "b");
}
@Test void emptyGivesNoRouteFound() {
  var res = RouteService.pick("v1", List.of(), 5000);
  assertThat(res.routes()).isEmpty();
  assertThat(res.warnings()).containsExactly(RouteRecommendResponse.NO_ROUTE_FOUND);
}
```
(`pick(int target, RouteDto... r)` 는 `RouteService.pick("v1", List.of(r), target)` 를 부르는 테스트 내 헬퍼, `ids(res)` 는 `res.routes()` 의 `routeId` 목록.)

- [ ] **Step 2: 실패 확인**

Run: `./gradlew test --tests 'com.runmap.api.route.service.RoutePickTest'`
Expected: 컴파일 실패 — `pick(...) has private access in RouteService`

- [ ] **Step 3: 구현** — `RouteService.pick` 을 package-private 으로, 정렬 Comparator 교체

`.sorted(Comparator.comparingInt(r -> Math.abs(r.distanceM() - target)))` 를 Global Constraints 의 3단 비교로 바꾼다: `comparingInt(newRoadM or 0).reversed()` → `thenComparingInt(|distanceM - target|)` → `thenComparing(RouteDto::elevationGainM, nullsLast(naturalOrder()))`. `reversed()` 체인은 람다 타입 추론이 깨지므로 `Comparator.<RouteDto>comparingInt(...)` 로 타입을 명시할 것. 클래스 Javadoc 의 "목표 거리 허용 범위 안의 것을 최대 3개" 뒤에 정렬 기준(화면설계서 B1 #8)을 한 줄로 적는다.

- [ ] **Step 4: 단위 테스트 통과 확인**

Run: `./gradlew test --tests 'com.runmap.api.route.service.RoutePickTest'`
Expected: 7 tests PASS

- [ ] **Step 5: route 통합 테스트 회귀 확인**

Run: `./gradlew test --tests 'com.runmap.api.route.*'`
Expected: 전부 PASS (`RouteLoopTest.sameRequestSameResponse`, `RouteUnexploredTest`, `RouteDetailTest`, `RouteOneWayTest` 포함). 실패 시 그 테스트가 "첫 번째 = 거리 최근접"을 가정했는지 먼저 확인하고, 가정이었다면 새 정렬에 맞게 테스트를 고친다(구현을 되돌리지 않는다).

- [ ] **Step 6: 명세 갱신** — `backend-spec.html`

L592 `⑤ 목표 거리에 가까운 순 최대 3개` → `⑤ 새 길 긴 순 → 거리 오차 작은 순 → 상승 고도 낮은 순 최대 3개`. L597 "앱이 하는 것"에서 `B1 정렬(…)` 항목을 지우고 코스 이름·저장만 남긴다.

- [ ] **Step 7: 포맷·규칙 검사 후 커밋**

```bash
./gradlew spotlessApply checkstyleMain checkstyleTest
git add src/main/java/com/runmap/api/route/service/RouteService.java \
        src/test/java/com/runmap/api/route/service/RoutePickTest.java \
        backend-spec.html docs/superpowers
git commit -m "feat(route): 추천 코스를 새 길·거리 오차·고도 순으로 정렬"
```
Expected: pre-commit 훅(Spotless·Checkstyle) 통과, commit-msg 훅 통과.
