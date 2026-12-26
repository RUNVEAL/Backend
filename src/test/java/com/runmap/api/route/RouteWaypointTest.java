package com.runmap.api.route;

import static com.runmap.api.TestBodies.LOOP_3K;
import static com.runmap.api.TestBodies.with;
import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.not;
import static org.springframework.http.MediaType.APPLICATION_JSON;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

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
}
