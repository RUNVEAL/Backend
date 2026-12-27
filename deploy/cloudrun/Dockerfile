# Cloud Run 이미지 = JRE + 지도 + 앱 + CDS 보관본. 빌드 폴더: build/libs
# CDS: 빌드할 때 한 번 띄워 읽은 클래스를 저장해 둔다. 서버 뜨는 시간이 줄어든다 (2026-12-27 측정: 14초대 → 10~12초).
ARG MAP_IMAGE
FROM ${MAP_IMAGE} AS map

FROM eclipse-temurin:21-jre
WORKDIR /app
COPY --from=map /maps /maps
ARG MAP_VERSION
# Cloud Run 에는 /readyz · /actuator 를 막아 줄 앞단 프록시가 없다 → 전부 닫는다 (기동 확인은 포트가 열리는지로 한다)
ENV RUNVEAL_MAP_VERSION=${MAP_VERSION} \
    RUNVEAL_MAP_OSM_FILE=/none \
    RUNVEAL_MAP_GRAPH_LOCATION=/maps/graph \
    RUNVEAL_MAP_SRTM_DIR=/maps/srtm \
    RUNVEAL_MAP_ADMIN_DIR=/maps/admin \
    RUNVEAL_MAP_DATA_ACCESS=MMAP_RO \
    MANAGEMENT_ENDPOINTS_WEB_EXPOSURE_EXCLUDE='*'
COPY app.jar /tmp/app.jar
RUN java -Djarmode=tools -jar /tmp/app.jar extract --destination /app \
 && java -XX:ArchiveClassesAtExit=/app/app.jsa -Dspring.context.exit=onRefresh -Xmx1g -jar /app/app.jar \
 && test -s /app/app.jsa \
 && rm -f /tmp/app.jar /maps/graph/gh.lock
ENTRYPOINT ["java", "-XX:SharedArchiveFile=/app/app.jsa", "-Xmx1g", "-XX:+ExitOnOutOfMemoryError", "-XX:-HeapDumpOnOutOfMemoryError", "-jar", "/app/app.jar"]
