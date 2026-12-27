#!/usr/bin/env bash
# 이미지를 Cloud Run 에 배포한다. 새 서버를 사용자 요청 없이 먼저 띄워 smoke 를 돌리고, 통과해야 요청을 넘긴다.
# 실패하면 사용자는 계속 이전 서버를 쓴다 (되돌릴 것이 없다). CI 와 수동 배포가 같이 쓴다.
# 사용: GCP_PROJECT=<프로젝트> deploy/cloudrun/release.sh <이미지>
set -euo pipefail
image=$1
svc=(--project "$GCP_PROJECT" --region "${GCP_REGION:-asia-northeast3}" --quiet)
here=$(cd "$(dirname "$0")" && pwd)

gcloud run deploy api "${svc[@]}" --image "$image" --no-traffic --tag candidate

read -r revision url < <(gcloud run services describe api "${svc[@]}" --format json | python3 -c '
import json, sys
t = next(t for t in json.load(sys.stdin)["status"]["traffic"] if t.get("tag") == "candidate")
print(t["revisionName"], t["url"])')
echo "점검: $revision $url"
python3 "$here/../smoke.py" "$url" --spoof-check

gcloud run services update-traffic api "${svc[@]}" --to-revisions "$revision=100"
echo "배포 완료: $revision"
