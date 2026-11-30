# load/ip-limit-check.sh : run.sh·steady.sh 가 source 한다. COMPOSE 배열이 정의돼 있어야 한다
# k6 컨테이너 한 IP에서 수천 명이 로그인하므로 앱의 IP당 로그인 제한(1분 30회)을 끄고 띄웠는지 확인한다.
# Nginx 쪽 제한은 k6 가 쓰는 8081 포트에 걸지 않아 따로 할 일이 없다 (nginx.conf, decisions.md 6장 "로그인 폭주")
check_login_ip_limit_off() {
  local app
  for app in app1 app2 app3; do
    if [[ "$("${COMPOSE[@]}" exec -T "$app" printenv LOGIN_IP_LIMIT_PER_MINUTE 2>/dev/null)" != "0" ]]; then
      echo "$app 의 로그인 IP 제한이 켜져 있다. LOGIN_IP_LIMIT_PER_MINUTE=0 으로 앱을 띄운다:" >&2
      echo "  LOGIN_IP_LIMIT_PER_MINUTE=0 docker compose -f compose.full.yaml up -d --wait app1 app2 app3" >&2
      exit 1
    fi
  done
}
