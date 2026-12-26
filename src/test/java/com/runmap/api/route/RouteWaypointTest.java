package com.runmap.api.route;

import static com.runmap.api.TestBodies.LOOP_3K;
import static com.runmap.api.TestBodies.with;
import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.both;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.everyItem;
import static org.hamcrest.Matchers.greaterThan;
import static org.hamcrest.Matchers.greaterThanOrEqualTo;
import static org.hamcrest.Matchers.is;
import static org.hamcrest.Matchers.lessThanOrEqualTo;
import static org.hamcrest.Matchers.not;
import static org.springframework.http.MediaType.APPLICATION_JSON;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.jayway.jsonpath.JsonPath;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;

@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("test")
class RouteWaypointTest {

  @Autowired MockMvc mvc;

  private static final String W = "{\"lat\":37.5580,\"lng\":126.9280}";

  private ResultActions oneWay(String end, String waypoint, int distanceM) throws Exception {
    return routes(
        """
        {"mapVersion":"2026-10-27","start":{"lat":37.5552,"lng":126.9236},\
        "end":%s,"distanceM":%d,"waypoints":[%s]}"""
            .formatted(end, distanceM, waypoint));
  }

  // 코스마다 waypointAtM 이 하나이고 0 < 값 < distanceM
  private static void assertWaypointInside(String json) {
    List<Map<String, Object>> rs = JsonPath.read(json, "$.routes");
    assertThat(rs).isNotEmpty();
    for (Map<String, Object> r : rs) {
      List<Integer> at = JsonPath.read(r, "$.waypointAtM");
      assertThat(at).hasSize(1);
      assertThat(at.get(0)).isPositive().isLessThan((Integer) r.get("distanceM"));
    }
  }

  private ResultActions routes(String body) throws Exception {
    return mvc.perform(post("/api/v1/routes").contentType(APPLICATION_JSON).content(body));
  }

  @ParameterizedTest
  @CsvSource(
      delimiter = '|',
      value = {
        "[{\"lat\":37.558,\"lng\":126.928},{\"lat\":37.556,\"lng\":126.925}] | waypoints        | TOO_MANY",
        "[null]                                                             | waypoints[0]     | REQUIRED",
        "[{\"lat\":91,\"lng\":126.928}]                                     | waypoints[0].lat | OUT_OF_RANGE",
        "[{\"lat\":37.558}]                                                 | waypoints[0].lng | REQUIRED",
      })
  void invalidWaypoints(String waypoints, String field, String reason) throws Exception {
    routes(with(LOOP_3K, "\"waypoints\":" + waypoints))
        .andExpect(status().isBadRequest())
        .andExpect(jsonPath("$.code").value("INVALID_REQUEST"))
        .andExpect(jsonPath("$.field").value(field))
        .andExpect(jsonPath("$.reason").value(reason));
  }

  @Test
  void nullWaypointsSameAsOmitted() throws Exception {
    String omitted = routes(LOOP_3K).andReturn().getResponse().getContentAsString();
    String nulled =
        routes(with(LOOP_3K, "\"waypoints\":null")).andReturn().getResponse().getContentAsString();
    assertThat(nulled).isEqualTo(omitted);
  }

  @Test
  void waypointOutsideAdminAreaIs422() throws Exception {
    routes(with(LOOP_3K, "\"waypoints\":[{\"lat\":37.5552,\"lng\":126.9600}]"))
        .andExpect(status().isUnprocessableContent())
        .andExpect(jsonPath("$.code").value("WAYPOINT_OUT_OF_SERVICE_AREA"))
        .andExpect(jsonPath("$.index").value(0))
        .andExpect(jsonPath("$.message", not(containsString("37."))))
        .andExpect(jsonPath("$.message", not(containsString("126."))));
  }

  @Test
  void waypointFarFromRoadIs422() throws Exception {
    // fixture 행정동 폴리곤 안(가동), 한강 쪽 — 200m 안에 걷는 길이 없다
    routes(with(LOOP_3K, "\"waypoints\":[{\"lat\":37.5330,\"lng\":126.9050}]"))
        .andExpect(status().isUnprocessableContent())
        .andExpect(jsonPath("$.code").value("WAYPOINT_NOT_NEAR_ROAD"))
        .andExpect(jsonPath("$.index").value(0));
  }

  @Test
  void noWaypointRoutesHaveEmptyWaypointAtM() throws Exception {
    routes(LOOP_3K)
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.routes[0].waypointAtM").isArray())
        .andExpect(jsonPath("$.routes[*].waypointAtM[*]").isEmpty());
  }

  private static final String B = "{\"lat\":37.5552,\"lng\":126.9326}";

  @Test
  void oneWayViaWithin10Percent() throws Exception {
    String json =
        oneWay(B, W, 3000)
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.routes.length()").value(lessThanOrEqualTo(3)))
            .andExpect(jsonPath("$.routes[*].type", everyItem(is("ONE_WAY"))))
            .andExpect(
                jsonPath(
                    "$.routes[*].distanceM",
                    everyItem(both(greaterThanOrEqualTo(2700)).and(lessThanOrEqualTo(3300)))))
            .andReturn()
            .getResponse()
            .getContentAsString();
    assertWaypointInside(json);
  }

  @Test
  void destinationFartherWinsOverWaypoint() throws Exception {
    oneWay("{\"lat\":37.5640,\"lng\":126.9360}", W, 1000)
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.warnings[0]").value("DESTINATION_FARTHER_THAN_DISTANCE"));
  }

  @Test
  void waypointFartherThanDistance() throws Exception {
    oneWay(B, "{\"lat\":37.5640,\"lng\":126.9236}", 1500)
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.routes").isEmpty())
        .andExpect(jsonPath("$.warnings[0]").value("WAYPOINT_FARTHER_THAN_DISTANCE"))
        .andExpect(jsonPath("$.shortestDistanceM").value(greaterThan(1500)));
  }

  @Test
  void waypointEqualsEndStillOk() throws Exception {
    oneWay(B, B, 3000).andExpect(status().isOk());
  }

  private static final String LOOP_3K_VIA_W = with(LOOP_3K, "\"waypoints\":[" + W + "]");

  @Test
  void loopViaWithin15Percent() throws Exception {
    String json =
        routes(LOOP_3K_VIA_W)
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.routes[*].type", everyItem(is("LOOP"))))
            .andExpect(
                jsonPath(
                    "$.routes[*].distanceM",
                    everyItem(both(greaterThanOrEqualTo(2550)).and(lessThanOrEqualTo(3450)))))
            .andReturn()
            .getResponse()
            .getContentAsString();
    assertWaypointInside(json);
  }

  @Test
  void loopViaWaypointFarther() throws Exception {
    routes(
            """
            {"mapVersion":"2026-10-27","start":{"lat":37.5552,"lng":126.9236},"distanceM":1000,\
            "waypoints":[{"lat":37.5640,"lng":126.9360}]}""")
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.routes").isEmpty())
        .andExpect(jsonPath("$.warnings[0]").value("WAYPOINT_FARTHER_THAN_DISTANCE"))
        .andExpect(jsonPath("$.shortestDistanceM").value(greaterThan(1000)));
  }

  @Test
  void loopViaSameRequestSameResponse() throws Exception {
    String a = routes(LOOP_3K_VIA_W).andReturn().getResponse().getContentAsString();
    String b = routes(LOOP_3K_VIA_W).andReturn().getResponse().getContentAsString();
    assertThat(a).isEqualTo(b);
  }
}
