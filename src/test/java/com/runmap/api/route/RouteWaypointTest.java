package com.runmap.api.route;

import static com.runmap.api.TestBodies.LOOP_3K;
import static com.runmap.api.TestBodies.with;
import static org.assertj.core.api.Assertions.assertThat;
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
}
