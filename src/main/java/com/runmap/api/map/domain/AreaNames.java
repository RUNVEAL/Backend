package com.runmap.api.map.domain;

import com.graphhopper.GraphHopper;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Collection;
import java.util.List;
import org.springframework.stereotype.Component;

/**
 * 공원·하천 이름 번호 → 이름 (경로 정보 milestones 용). 번호는 지도를 만들 때 도로마다 구워 두었고({@link
 * AreaEncodedValues#AREA_NAME}), 여기서는 그래프 옆의 이름 표만 읽는다. 줄 번호(1부터)가 이름 번호다.
 */
@Component
public class AreaNames {

  static final String FILE = "area-names.txt";

  private final List<String> names;

  /** GraphHopper 를 받아 import·bake 가 끝난 뒤에 읽는다. */
  public AreaNames(GraphHopper gh) {
    Path file = Path.of(gh.getGraphHopperLocation(), FILE);
    if (!gh.getEncodingManager().hasEncodedValue(AreaEncodedValues.AREA_NAME)
        || !Files.exists(file)) {
      // 그대로 뜨면 모든 추천이 조용히 "코스 없음"이 된다
      throw new IllegalStateException(
          "map has no " + FILE + " or area_name — 옛 지도다. 새 지도로 바꾸거나, 로컬이면 그래프 폴더를 지우고 다시 띄운다");
    }
    try {
      this.names = Files.readAllLines(file);
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
  }

  static void write(Path graphDir, Collection<String> names) {
    try {
      Files.write(graphDir.resolve(FILE), names);
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
  }

  /** 이름이 없으면(0) null. */
  public String nameOf(int id) {
    return id >= 1 && id <= names.size() ? names.get(id - 1) : null;
  }
}
