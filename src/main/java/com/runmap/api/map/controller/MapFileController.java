package com.runmap.api.map.controller;

import java.net.URI;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RestController;

/**
 * 앱은 지도 파일도 API 와 같은 주소(/maps)에서 받는다. Cloud Run 에는 앞단 프록시가 없어 파일 저장소로 넘겨준다. 주소가 설정됐을 때만 켜진다 (프록시가
 * 파일을 직접 주는 배포에서는 쓰지 않는다).
 */
@RestController
@ConditionalOnProperty("runveal.map.public-base-url")
public class MapFileController {

  private final String baseUrl;

  public MapFileController(@Value("${runveal.map.public-base-url}") String baseUrl) {
    this.baseUrl = baseUrl;
  }

  // 정규식에 맞는 이름만 받는다 (다른 경로나 줄바꿈이 Location 에 들어가지 않게)
  @GetMapping("/maps/{version:\\d{4}-\\d{2}-\\d{2}}/{file:[A-Za-z0-9_-]+\\.[a-z]+}")
  public ResponseEntity<Void> file(@PathVariable String version, @PathVariable String file) {
    return ResponseEntity.status(HttpStatus.FOUND)
        .location(URI.create(baseUrl + "/maps/" + version + "/" + file))
        .build();
  }
}
