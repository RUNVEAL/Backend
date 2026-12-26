package com.runmap.api.route.service;

import static org.assertj.core.api.Assertions.assertThat;

import com.graphhopper.GraphHopper;
import com.graphhopper.routing.ev.Subnetwork;
import com.graphhopper.routing.util.AllEdgesIterator;
import com.graphhopper.routing.util.DefaultSnapFilter;
import com.graphhopper.routing.util.EdgeFilter;
import com.graphhopper.util.PMap;
import com.runmap.api.map.domain.MapGraphFactory;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.ActiveProfiles;

@SpringBootTest
@ActiveProfiles("test")
class WaypointSnapFilterTest {

  @Autowired GraphHopper gh;

  // 점검을 통과한 경유지는 엔진도 같은 길에 붙어야 한다: 엔진 스냅 필터(고립망·무한 가중치 제외)가 거르는 길은 점검도 걸러야 한다
  @Test
  void waypointCheckNeverAcceptsEdgeTheEngineCannotSnapTo() {
    EdgeFilter check = RouteService.walkableFilter(gh);
    EdgeFilter engine =
        new DefaultSnapFilter(
            gh.createWeighting(gh.getProfile(MapGraphFactory.PROFILE), new PMap()),
            gh.getEncodingManager()
                .getBooleanEncodedValue(Subnetwork.key(MapGraphFactory.PROFILE)));
    int looser = 0;
    AllEdgesIterator it = gh.getBaseGraph().getAllEdges();
    while (it.next()) {
      if (check.accept(it) && !engine.accept(it)) {
        looser++;
      }
    }
    assertThat(looser).isZero();
  }
}
