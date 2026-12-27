package com.runmap.api.map.controller;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.net.URI;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

class MapFileControllerTest {

  private final MockMvc mvc =
      MockMvcBuilders.standaloneSetup(new MapFileController("https://files.example/bucket"))
          .build();

  @Test
  void redirectsToStorage() throws Exception {
    mvc.perform(get("/maps/2026-12-01/segments-11440.geojson"))
        .andExpect(status().isFound())
        .andExpect(
            header()
                .string(
                    "Location",
                    "https://files.example/bucket/maps/2026-12-01/segments-11440.geojson"));
  }

  @ParameterizedTest
  @ValueSource(
      strings = {
        "/maps/2026-12-01/..%2Fsecret",
        "/maps/..%2F..%2Fother/manifest.json",
        "/maps/2026-12-01/a%0d%0aX-Evil:1",
        "/maps/2026-12-01/a%3Fb=1"
      })
  void rejectsOtherPaths(String path) throws Exception {
    mvc.perform(get(URI.create(path))).andExpect(status().is4xxClientError());
  }
}
