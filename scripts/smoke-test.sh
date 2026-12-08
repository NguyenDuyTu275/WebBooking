#!/usr/bin/env bash
# Smoke test for the docker compose stack: the first things a visitor and an operator would check.
#
#   bash scripts/smoke-test.sh                  # the app (frontend, API, security rules)
#   MONITORING=1 bash scripts/smoke-test.sh     # also Prometheus targets, alert rules and Grafana
#
# URLs default to the ports in docker-compose.yml; override with FRONTEND_URL, BACKEND_URL,
# PROMETHEUS_URL, GRAFANA_URL (and GRAFANA_ADMIN_PASSWORD if you changed it). Needs curl and node.
# With CORS_EXTRA_ORIGINS set (as for the stack), its first origin is checked the way the tunnel forwards it.
set -euo pipefail

FRONTEND_URL=${FRONTEND_URL:-http://localhost:8088}
BACKEND_URL=${BACKEND_URL:-http://localhost:8080}
PROMETHEUS_URL=${PROMETHEUS_URL:-http://localhost:9090}
GRAFANA_URL=${GRAFANA_URL:-http://localhost:3000}
GRAFANA_ADMIN_PASSWORD=${GRAFANA_ADMIN_PASSWORD:-admin}
MONITORING=${MONITORING:-0}

failures=0
pass() { printf '  \033[32mPASS\033[0m %s\n' "$1"; }
fail() { printf '  \033[31mFAIL\033[0m %s\n' "$1"; failures=$((failures + 1)); }

# HTTP status of a request; 000 when the server cannot be reached
http_status() {
  local method=$1 url=$2
  shift 2
  curl -s -o /dev/null -w '%{http_code}' --max-time 20 -X "$method" "$@" "$url" || true
}

expect_status() { # <description> <expected codes, regex> <method> <url> [curl options...]
  local description=$1 expected=$2 method=$3 url=$4 got
  shift 4
  got=$(http_status "$method" "$url" "$@")
  if [[ $got =~ ^($expected)$ ]]; then
    pass "$description ($got)"
  else
    fail "$description: expected $expected, got $got"
  fi
}

# Prints a JavaScript expression evaluated over the JSON read from stdin (as d)
json() {
  node -e '
    let input = "";
    process.stdin.on("data", chunk => input += chunk).on("end", () => {
      const d = JSON.parse(input);
      const value = eval(process.argv[1]);
      console.log(typeof value === "object" ? JSON.stringify(value) : value);
    });' "$1"
}

# Retries a check function for up to <seconds>: scrapes and probes need a few intervals after startup
eventually() { # <seconds> <function> [args...]
  local deadline=$((SECONDS + $1))
  shift
  until "$@"; do
    if ((SECONDS >= deadline)); then
      return 1
    fi
    sleep 5
  done
}

echo "App: $FRONTEND_URL (API $BACKEND_URL)"

html=$(curl -fsS --max-time 20 "$FRONTEND_URL/" || true)
if [[ $html == *'<div id="root">'* ]]; then pass "frontend serves the React app"; else fail "frontend did not return index.html"; fi

route_html=$(curl -fsS --max-time 20 "$FRONTEND_URL/hotels/1" || true)
if [[ $route_html == *'<div id="root">'* ]]; then pass "client-side routes fall back to index.html"; else fail "client-side route did not return index.html"; fi

asset=$(grep -oE '/assets/[^"]+\.js' <<<"$html" | head -1 || true)
# Headers are read first: with pipefail, grep -q at the end of a pipe can report a failure when it stops reading early
asset_headers=''
if [[ -n $asset ]]; then asset_headers=$(curl -fsSI --max-time 20 "$FRONTEND_URL$asset" || true); fi
if grep -qi '^cache-control:.*immutable' <<<"$asset_headers"; then
  pass "hashed assets are cached long-term ($asset)"
else
  fail "hashed asset ${asset:-<none found>} is missing the immutable Cache-Control header"
fi

hotels=$(curl -fsS --max-time 20 "$FRONTEND_URL/proxy/hotels" || echo '[]')
hotel_count=$(json 'Array.isArray(d) ? d.length : -1' <<<"$hotels" || echo -1)
if ((hotel_count > 0)); then pass "API through nginx returns the seeded hotels ($hotel_count)"; else fail "GET /proxy/hotels returned no hotels"; fi

expect_status "backend answers directly" '200' GET "$BACKEND_URL/hotels"
expect_status "liveness probe (Render health check) answers" '200' GET "$BACKEND_URL/livez"
expect_status "readiness probe: the API and its database are up" '200' GET "$BACKEND_URL/readyz"

expect_status "AI chat requires login" '401|403' POST "$FRONTEND_URL/proxy/api/chat" \
  -H 'Content-Type: application/json' --data '{"messages":[{"role":"user","content":"hi"}]}'

expect_status "Sepay webhook rejects callers without the configured key" '401' POST "$FRONTEND_URL/proxy/api/webhook/sepay" \
  -H 'Content-Type: application/json' -H 'Authorization: Apikey guessed-key' --data '{"id":1,"transferAmount":1000,"content":"BOOKING1"}'

expect_status "wrong password is refused" '401' POST "$BACKEND_URL/auth/login" \
  -H 'Content-Type: application/json' --data "{\"username\":\"smoke-$RANDOM-$RANDOM\",\"password\":\"not-the-password\"}"

expect_status "metrics are not published through the public site" '403|404' GET "$FRONTEND_URL/proxy/actuator/prometheus"

# A WebSocket upgrade answers 101 and keeps the connection open, so curl is stopped after a few seconds.
# The key must be 16 random bytes in base64; this is the sample nonce from RFC 6455, not a secret.
ws_key='dGhlIHNhbXBsZSBub25jZQ==' # gitleaks:allow
expect_ws() { # <description> <expected status> <origin> [curl options...]
  local description=$1 expected=$2 origin=$3 got
  shift 3
  got=$(curl -s -o /dev/null -w '%{http_code}' --max-time 3 --http1.1     -H 'Connection: Upgrade' -H 'Upgrade: websocket' -H 'Sec-WebSocket-Version: 13'     -H "Sec-WebSocket-Key: $ws_key" -H "Origin: $origin" "$@" "$FRONTEND_URL/ws" || true)
  if [[ $got == "$expected" ]]; then pass "$description ($got)"; else fail "$description: expected $expected, got $got"; fi
}

expect_ws "support-chat WebSocket upgrades through nginx" 101 "$FRONTEND_URL"

# CORS and the WebSocket origin check: a page on another website cannot use the API through its visitors' browsers
expect_status "browsers on other websites cannot call the API" '403' POST "$FRONTEND_URL/proxy/auth/login"   -H 'Origin: https://evil.example' -H 'Content-Type: application/json' --data '{"username":"x","password":"y"}'
expect_ws "browsers on other websites cannot open the chat WebSocket" 403 https://evil.example

# The public address served through Cloudflare Tunnel: cloudflared forwards the visitor's Host and Origin
if [[ -n ${CORS_EXTRA_ORIGINS:-} ]]; then
  public_origin=$(tr -d ' ' <<<"${CORS_EXTRA_ORIGINS%%,*}")
  public_origin=${public_origin%/}
  public_host=${public_origin#*://}
  expect_status "browsers on $public_origin can call the API" '401' POST "$FRONTEND_URL/proxy/auth/login"     -H "Host: $public_host" -H "Origin: $public_origin" -H 'Content-Type: application/json'     --data "{\"username\":\"smoke-$RANDOM-$RANDOM\",\"password\":\"not-the-password\"}"
  expect_ws "browsers on $public_origin can open the chat WebSocket" 101 "$public_origin" -H "Host: $public_host"
fi

if [[ $MONITORING == 1 ]]; then
  echo "Monitoring: Prometheus $PROMETHEUS_URL, Grafana $GRAFANA_URL"

  expect_status "Prometheus is ready" '200' GET "$PROMETHEUS_URL/-/ready"

  targets_up() {
    [[ $(curl -fsS --max-time 10 "$PROMETHEUS_URL/api/v1/targets" |
      json 'd.data.activeTargets.length > 0 && d.data.activeTargets.every(t => t.health === "up")') == true ]]
  }
  if eventually 90 targets_up; then
    pass "every scrape target is up"
  else
    down=$(curl -fsS "$PROMETHEUS_URL/api/v1/targets" |
      json 'd.data.activeTargets.filter(t => t.health !== "up").map(t => t.scrapeUrl + " " + t.lastError).join("; ")' || true)
    fail "scrape targets not up: $down"
  fi

  probes_ok() {
    [[ $(curl -fsS --max-time 10 "$PROMETHEUS_URL/api/v1/query" --data-urlencode 'query=min(probe_success{job="blackbox-http"})' |
      json 'd.data.result.length ? d.data.result[0].value[1] : "none"') == 1 ]]
  }
  if eventually 90 probes_ok; then pass "blackbox probes of all 4 URLs succeed"; else fail "a blackbox probe is failing"; fi

  backend_metrics() {
    [[ $(curl -fsS --max-time 10 "$PROMETHEUS_URL/api/v1/query" --data-urlencode 'query=sum(http_server_requests_seconds_count{job="backend"})' |
      json 'd.data.result.length > 0 && Number(d.data.result[0].value[1]) > 0') == true ]]
  }
  if eventually 90 backend_metrics; then pass "Prometheus collects the backend's request metrics (Actuator)"; else fail "no http_server_requests metrics from the backend"; fi

  rules=$(curl -fsS --max-time 10 "$PROMETHEUS_URL/api/v1/rules" | json 'd.data.groups.flatMap(g => g.rules).length' || true)
  if ((${rules:-0} >= 8)); then pass "alert rules loaded ($rules)"; else fail "expected at least 8 alert rules, found $rules"; fi

  firing=$(curl -fsS --max-time 10 "$PROMETHEUS_URL/api/v1/alerts" |
    json 'd.data.alerts.filter(a => a.state === "firing").map(a => a.labels.alertname).join(", ")' || echo "unknown (Prometheus did not answer)")
  if [[ -z $firing ]]; then pass "no alerts firing"; else fail "alerts firing: $firing"; fi

  expect_status "Grafana is healthy" '200' GET "$GRAFANA_URL/api/health"

  datasource=$(curl -fsS --max-time 10 -u "admin:$GRAFANA_ADMIN_PASSWORD" "$GRAFANA_URL/api/datasources/uid/prometheus/health" |
    json 'd.status' || true)
  if [[ $datasource == OK ]]; then pass "Grafana can query Prometheus"; else fail "Grafana Prometheus datasource health: ${datasource:-no answer}"; fi

  dashboard=$(curl -fsS --max-time 10 -u "admin:$GRAFANA_ADMIN_PASSWORD" "$GRAFANA_URL/api/dashboards/uid/webbooking-overview" |
    json 'd.dashboard.title' || true)
  if [[ -n $dashboard ]]; then pass "dashboard provisioned: $dashboard"; else fail "dashboard webbooking-overview is missing"; fi
fi

echo
if ((failures > 0)); then
  echo "$failures check(s) failed"
  exit 1
fi
echo "All checks passed"
