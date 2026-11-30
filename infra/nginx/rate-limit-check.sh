#!/usr/bin/env bash
# infra/nginx/rate-limit-check.sh : nginx.conf 의 로그인·재발급·가입 IP 제한 확인 (decisions.md 6장 "로그인 폭주")
# 실행(레포 루트에서): ./infra/nginx/rate-limit-check.sh   → 하나라도 기대와 다르면 exit 1. 필요한 것: Docker, nginx:1.27.5 이미지
#
# 실제 nginx.conf 를 그대로 띄우고, app1~3 자리에 늘 200 을 주는 가짜 앱을 둔다. 한 IP에서 20건을 한꺼번에 보내
# Nginx 가 직접 낸 429 수를 센다. 초당 5회 + burst 10(nodelay)이면 처음 11건이 통과하고 나머지 9건이 429다.
# - 로그인 POST, 재발급 PUT, 가입 POST: 80 포트에서 9건 429
# - 대조군: 로그아웃 DELETE(같은 경로), 빵 목록 GET, 80 이 아닌 8081(부하 생성기용) 포트의 로그인: 429 0건
# 제한 상태가 Nginx 에 남으므로 경우마다 Nginx 를 새로 띄운다
set -euo pipefail

cd "$(dirname "$0")/../.."
IMAGE=nginx:1.27.5
NET="rate-limit-check-$$"
STUB_CONF=$(mktemp)
trap 'docker rm -f $(docker ps -aq --filter "label=rate-limit-check=$$") >/dev/null 2>&1 || true; docker network rm "$NET" >/dev/null 2>&1 || true; rm -f "$STUB_CONF"' EXIT

cat > "$STUB_CONF" <<'CONF'
events {}
http {
  server {
    listen 8080;
    location / { return 200 "ok"; }
  }
}
CONF
chmod 644 "$STUB_CONF"

docker network create "$NET" >/dev/null
for app in app1 app2 app3; do
  docker run -d --label "rate-limit-check=$$" --network "$NET" --network-alias "$app" \
    -v "$STUB_CONF:/etc/nginx/nginx.conf:ro" "$IMAGE" >/dev/null
done

docker run --rm --network "$NET" -v "$PWD/infra/nginx/nginx.conf:/etc/nginx/nginx.conf:ro" "$IMAGE" nginx -t 2>&1 | tail -1

FAILED=0
CASE=0
check() {   # check 포트 메서드 경로 기대429수
  local port=$1 method=$2 path=$3 expected=$4
  CASE=$((CASE + 1))
  local lb="$NET-lb-$CASE"
  docker run -d --label "rate-limit-check=$$" --network "$NET" --name "$lb" \
    -v "$PWD/infra/nginx/nginx.conf:/etc/nginx/nginx.conf:ro" "$IMAGE" >/dev/null
  # curl 도 같은 네트워크의 컨테이너 하나에서 보낸다(출발지 IP 하나). 20건을 한꺼번에 보내 1초 안에 끝낸다
  local codes
  codes=$(docker run --rm --network "$NET" --entrypoint sh curlimages/curl:8.10.1 -c '
    for _ in $(seq 1 50); do curl -s -o /dev/null "http://$0:$1/assets/none" && break; sleep 0.1; done
    seq 1 20 | xargs -P 20 -I{} curl -s -o /dev/null -w "%{http_code}\n" -X "$2" \
      -H "Content-Type: application/json" -d "{}" "http://$0:$1$3"' "$lb" "$port" "$method" "$path" 2>/dev/null \
    || true)
  docker rm -f "$lb" >/dev/null
  local limited passed
  limited=$(grep -c '^429$' <<< "$codes" || true)
  passed=$(grep -c '^200$' <<< "$codes" || true)
  if [[ "$limited" -eq "$expected" && $((limited + passed)) -eq 20 ]]; then
    echo "PASS  :$port $method $path → 200 ${passed}건, 429 ${limited}건"
  else
    echo "FAIL  :$port $method $path → 200 ${passed}건, 429 ${limited}건, 기대 429 ${expected}건"
    FAILED=1
  fi
}

check 80   POST   /api/v1/auth/tokens          9
check 80   PUT    /api/v1/auth/tokens/current  9
check 80   POST   /api/v1/members              9
check 80   DELETE /api/v1/auth/tokens/current  0   # 대조군: 로그아웃은 세지 않는다
check 80   GET    /api/v1/sale-dates           0   # 대조군: 다른 API
check 8081 POST   /api/v1/auth/tokens          0   # 대조군: 부하 생성기용 내부 포트

if [[ $FAILED -ne 0 ]]; then
  echo "결과: 실패"
  exit 1
fi
echo "결과: 통과"
