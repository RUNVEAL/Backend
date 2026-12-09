"""OSM PBF -> GraphHopper custom areas (parks.geojson, rivers.geojson, signals.geojson).

공원(leisure=park) 20m, 하천(waterway=river|stream|canal, natural=water) 50m 버퍼.
신호(highway=traffic_signals 신호등 · highway=crossing 횡단보도)는 점이라 20m 버퍼로 원을 만든다.
사용: python -I build_areas.py <in.osm.pbf> <out_dir>
"""
import json, math, sys
from pathlib import Path
import osmium
import shapely
from shapely import wkb
from shapely.geometry import Point

RULES = [  # (kind, 태그 판정, 버퍼 m) — way/area 대상
    ("park", lambda t: t.get("leisure") == "park", 20),
    ("river", lambda t: t.get("waterway") in ("river", "stream", "canal") or t.get("natural") == "water", 50),
]

# 신호등·횡단보도는 노드(점). 합쳐서 "멈춰야 하는 지점" kind=signal 로 20m 버퍼. (/routes 가 신호 적은 코스 판정에 쓴다)
SIGNAL_BUFFER_M = 20
def is_signal(t):
    return t.get("highway") in ("traffic_signals", "crossing")

def buffer_to_deg(g, buf):
    """지오메트리를 m 단위로 buf 만큼 버퍼링한 뒤 다시 도 좌표로 (centroid 위도 기준 스케일)."""
    scale = [math.cos(math.radians(g.centroid.y)) * 111320, 111320]
    return shapely.transform(shapely.transform(g, lambda c: c * scale).buffer(buf), lambda c: c / scale)


def main(src, out_dir):
    fab = osmium.geom.WKBFactory()
    feats = {kind: [] for kind, _, _ in RULES}
    feats["signal"] = []
    # 1) way/area: 공원·하천
    for o in osmium.FileProcessor(src).with_areas().with_filter(osmium.filter.EntityFilter(osmium.osm.WAY | osmium.osm.AREA)):
        for kind, match, buf in RULES:
            if not match(o.tags):
                continue
            if o.is_way() and o.is_closed():
                continue  # 닫힌 way는 area로 한 번 더 들어온다 (중복 방지)
            try:
                g = wkb.loads(fab.create_multipolygon(o) if o.is_area() else fab.create_linestring(o), hex=True)
            except Exception:  # 닫히지 않은 경계·위치 없는 노드
                continue
            feats[kind].append((o.tags.get("name"), buffer_to_deg(g, buf)))
    # 2) node: 신호등·횡단보도 → 점을 버퍼링한 원
    for o in osmium.FileProcessor(src).with_filter(osmium.filter.EntityFilter(osmium.osm.NODE)):
        if not is_signal(o.tags):
            continue
        try:
            back = buffer_to_deg(Point(o.location.lon, o.location.lat), SIGNAL_BUFFER_M)
        except Exception:  # 위치 없는 노드
            continue
        feats["signal"].append((None, back))
    out = Path(out_dir)
    out.mkdir(parents=True, exist_ok=True)
    for kind, items in feats.items():
        fc = {"type": "FeatureCollection", "features": [
            {"type": "Feature", "id": f"{kind}_{i}", "properties": {"kind": kind, "name": name},
             "geometry": g.__geo_interface__}
            for i, (name, g) in enumerate(items)]}
        (out / f"{kind}s.geojson").write_text(json.dumps(fc, ensure_ascii=False))
        print(kind, len(items))

if __name__ == "__main__":
    main(sys.argv[1], sys.argv[2])
