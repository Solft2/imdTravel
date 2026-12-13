#!/usr/bin/env bash
#
# Testes funcionais de tolerância a falhas da Parte 2 (P1–P7).
# Recria containers, mas não apaga o volume persistente de vendas.
#
# Uso: bash ./evidencias/testes-p2.sh

set -u
SCRIPT_DIR="$(cd "$(dirname "$0")" && pwd)"
PROJECT_ROOT="$(cd "$SCRIPT_DIR/.." && pwd)"
cd "$SCRIPT_DIR"

IMDTRAVEL="${IMDTRAVEL:-http://localhost:${IMDTRAVEL_HOST_PORT:-8080}}"
IMAGE_TAG="${IMAGE_TAG:-parte2}"
MAX_TIME="${MAX_TIME:-5}"
FAULT_FLIGHT_TTL_SEC="${FAULT_FLIGHT_TTL_SEC:-3}"
FAULT_SELL_TTL_SEC="${FAULT_SELL_TTL_SEC:-5}"
FAULT_CONVERT_TTL_SEC="${FAULT_CONVERT_TTL_SEC:-0}"
FAULT_BONUS_TTL_SEC="${FAULT_BONUS_TTL_SEC:-10}"
BONUS_RECOVERY_TIMEOUT_SEC="${BONUS_RECOVERY_TIMEOUT_SEC:-90}"
CIRCUIT_BREAKER_FAILURE_THRESHOLD="${CIRCUIT_BREAKER_FAILURE_THRESHOLD:-2}"
CIRCUIT_BREAKER_OPEN_DURATION_MS="${CIRCUIT_BREAKER_OPEN_DURATION_MS:-5000}"
CIRCUIT_BREAKER_MAX_CONCURRENT_CALLS="${CIRCUIT_BREAKER_MAX_CONCURRENT_CALLS:-4}"

# Por padrão, usa o Compose do Hub na raiz, independentemente do diretório atual.
if [ -z "${COMPOSE_FILE:-}" ] && [ -f "$PROJECT_ROOT/docker-compose.hub.yml" ]; then
    export COMPOSE_FILE="$PROJECT_ROOT/docker-compose.hub.yml"
fi

for cmd in docker curl jq awk seq; do
    command -v "$cmd" >/dev/null || {
        echo "falta o comando: $cmd" >&2
        exit 2
    }
done

if [ "$IMAGE_TAG" != parte2 ]; then
    echo "testes-p2.sh requer IMAGE_TAG=parte2 para habilitar a injeção de falhas." >&2
    exit 2
fi
export IMAGE_TAG
export CIRCUIT_BREAKER_FAILURE_THRESHOLD
export CIRCUIT_BREAKER_OPEN_DURATION_MS
export CIRCUIT_BREAKER_MAX_CONCURRENT_CALLS

for ttl in "$FAULT_FLIGHT_TTL_SEC" "$FAULT_SELL_TTL_SEC" \
        "$FAULT_CONVERT_TTL_SEC" "$FAULT_BONUS_TTL_SEC"; do
    case "$ttl" in
        ''|*[!0-9]*) echo "FAULT_*_TTL_SEC deve ser um inteiro não negativo." >&2; exit 2 ;;
    esac
done
for seconds in "$MAX_TIME" "$BONUS_RECOVERY_TIMEOUT_SEC"; do
    case "$seconds" in
        ''|*[!0-9]*|0) echo "MAX_TIME e BONUS_RECOVERY_TIMEOUT_SEC devem ser inteiros positivos." >&2; exit 2 ;;
    esac
done
for value in "$CIRCUIT_BREAKER_FAILURE_THRESHOLD" \
        "$CIRCUIT_BREAKER_OPEN_DURATION_MS" "$CIRCUIT_BREAKER_MAX_CONCURRENT_CALLS"; do
    case "$value" in
        ''|*[!0-9]*|0)
            echo "Os parâmetros do Circuit Breaker devem ser inteiros positivos." >&2
            exit 2
            ;;
    esac
done

TMP="$(mktemp -d)"
PASS=0
FAIL=0
RESET_ON_EXIT=0
PAUSED_SERVICE=""
HTTP_STATUS=000
REQUEST_SECONDS=0

report_failure() {
    printf '  FALHOU %s\n' "$1"
    FAIL=$((FAIL + 1))
}

report_success() {
    printf '  ok %s\n' "$1"
    PASS=$((PASS + 1))
}

check_equal() {
    local description="$1" actual="$2" expected="$3"
    if [ "$actual" = "$expected" ]; then
        report_success "$description"
    else
        report_failure "$description (obtido: $actual; esperado: $expected)"
    fi
}

check_less_than_five_seconds() {
    local description="$1" duration="$2"
    if awk -v duration="$duration" 'BEGIN { exit !(duration > 0 && duration < 5) }'; then
        report_success "$description (${duration}s)"
    else
        report_failure "$description (${duration}s; esperado: menos de 5s)"
    fi
}

check_json() {
    local description="$1" file="$2" filter="$3"
    if jq -e "$filter" "$file" >/dev/null 2>&1; then
        report_success "$description"
    else
        report_failure "$description"
        if [ -f "$file" ]; then
            printf '    resposta: ' >&2
            head -c 500 "$file" >&2
            printf '\n' >&2
        fi
    fi
}

all_faults_off() {
    FAULT_FLIGHT_P=0 FAULT_FLIGHT_TTL_SEC=0 \
    FAULT_SELL_P=0 FAULT_SELL_TTL_SEC=0 \
    FAULT_CONVERT_P=0 FAULT_CONVERT_TTL_SEC=0 \
    FAULT_BONUS_P=0 FAULT_BONUS_TTL_SEC=0 \
        docker compose "$@"
}

cleanup() {
    local exit_status=$?
    if [ -n "$PAUSED_SERVICE" ]; then
        docker compose unpause "$PAUSED_SERVICE" >/dev/null 2>&1 || true
    fi
    if [ "$RESET_ON_EXIT" = 1 ]; then
        if ! all_faults_off up -d --force-recreate --wait >"$TMP/cleanup.log" 2>&1; then
            echo "aviso: não foi possível restaurar todos os serviços sem falhas:" >&2
            tail -20 "$TMP/cleanup.log" >&2
        fi
    fi
    rm -rf "$TMP"
    exit "$exit_status"
}
trap cleanup EXIT

set_fault() {
    local fault="$1" target="$2"
    local flight_p=0 flight_ttl=0 sell_p=0 sell_ttl=0
    local convert_p=0 convert_ttl=0 bonus_p=0 bonus_ttl=0

    case "$fault" in
        flight) flight_p=1; flight_ttl="$FAULT_FLIGHT_TTL_SEC" ;;
        sell) sell_p=1; sell_ttl="$FAULT_SELL_TTL_SEC" ;;
        convert) convert_p=1; convert_ttl="$FAULT_CONVERT_TTL_SEC" ;;
        bonus) bonus_p=1; bonus_ttl="$FAULT_BONUS_TTL_SEC" ;;
        *) echo "falha desconhecida: $fault" >&2; return 2 ;;
    esac

    FAULT_FLIGHT_P="$flight_p" FAULT_FLIGHT_TTL_SEC="$flight_ttl" \
    FAULT_SELL_P="$sell_p" FAULT_SELL_TTL_SEC="$sell_ttl" \
    FAULT_CONVERT_P="$convert_p" FAULT_CONVERT_TTL_SEC="$convert_ttl" \
    FAULT_BONUS_P="$bonus_p" FAULT_BONUS_TTL_SEC="$bonus_ttl" \
        docker compose up -d --force-recreate --no-deps --wait "$target" \
        >"$TMP/compose-$fault.log" 2>&1 || {
            echo "falha ao ativar '$fault':" >&2
            tail -20 "$TMP/compose-$fault.log" >&2
            return 1
        }
}

clear_fault() {
    local target="$1"
    all_faults_off up -d --force-recreate --no-deps --wait "$target" \
        >"$TMP/compose-clear-$target.log" 2>&1 || {
            echo "falha ao desativar a falha em '$target':" >&2
            tail -20 "$TMP/compose-clear-$target.log" >&2
            return 1
        }
}

restart_imdtravel() {
    if ! docker compose restart imdtravel >"$TMP/restart-imdtravel.log" 2>&1 \
            || ! docker compose up -d --no-deps --wait imdtravel >>"$TMP/restart-imdtravel.log" 2>&1; then
        echo "falha ao reiniciar o IMDTravel após recriar uma dependência:" >&2
        tail -20 "$TMP/restart-imdtravel.log" >&2
        return 1
    fi
}

sales_total() {
    curl -fsS "$IMDTRAVEL/sales" | jq -er 'length'
}

available_seats() {
    docker compose exec -T airlineshub curl -fsS \
        "http://localhost:8080/flight?flight=$1&day=$2" | jq -er '.seatsAvailable'
}

bonus_points_json() {
    docker compose exec -T fidelity curl -fsS \
        "http://localhost:8080/points?user=$1"
}

buy_ticket() {
    local name="$1" flight="$2" day="$3" user="$4" cid="$5"
    local body result
    body="$(jq -nc --arg flight "$flight" --arg day "$day" --arg user "$user" \
        '{flight:$flight,day:$day,user:$user}')"
    result="$(curl -sS -o "$TMP/$name.json" \
        -w '%{http_code},%{time_total}' --max-time "$MAX_TIME" \
        -H 'Content-Type: application/json' \
        -H "X-Correlation-Id: $cid" \
        -d "$body" "$IMDTRAVEL/buyTicket" 2>"$TMP/$name.curl.err" || true)"
    IFS=, read -r HTTP_STATUS REQUEST_SECONDS <<< "$result"
    HTTP_STATUS="${HTTP_STATUS:-000}"
    REQUEST_SECONDS="${REQUEST_SECONDS:-0}"
}

test_paused_dependency_budget() {
    local target="$1" label="$2" user cid
    user="p2-paused-$label-$(date +%s)-$$"
    cid="${user}-cid"
    if ! docker compose pause "$target" >"$TMP/pause-$target.log" 2>&1; then
        report_failure "P1: pausar $target"
        return
    fi
    PAUSED_SERVICE="$target"
    buy_ticket "paused-$label" "$FLIGHT" "$DAY" "$user" "$cid"
    if docker compose unpause "$target" >"$TMP/unpause-$target.log" 2>&1; then
        PAUSED_SERVICE=""
    else
        report_failure "retomar $target após o teste P1"
        return
    fi
    check_less_than_five_seconds "P1: compra com $target pausado" "$REQUEST_SECONDS"
}

echo "Preparando o ambiente da Parte 2..." >&2
RESET_ON_EXIT=1
docker compose pull airlineshub exchange fidelity >"$TMP/pull.log" 2>&1 || {
    echo "falha ao baixar as imagens da Parte 2:" >&2
    tail -20 "$TMP/pull.log" >&2
    exit 1
}
all_faults_off up -d --build --wait >"$TMP/compose-start.log" 2>&1 || {
    echo "falha ao iniciar os serviços:" >&2
    tail -20 "$TMP/compose-start.log" >&2
    exit 1
}
curl -fsS "$IMDTRAVEL/health" >/dev/null || {
    echo "IMDTravel não responde em $IMDTRAVEL/health." >&2
    exit 1
}

PAIRS="$(docker compose exec -T airlineshub sh -c '
    for flight in $(echo "$CATALOG_FLIGHTS" | tr "," " "); do
        day_index=0
        while [ "$day_index" -lt "$CATALOG_DAYS" ]; do
            echo "$flight $(date -u -d "$CATALOG_START_DATE + $day_index day" +%F)"
            day_index=$((day_index + 1))
        done
    done
')" || {
    echo "não foi possível ler o catálogo do AirlinesHub." >&2
    exit 1
}
read -r FLIGHT DAY <<< "$(printf '%s\n' "$PAIRS" | head -n 1)"
if [ -z "${FLIGHT:-}" ] || [ -z "${DAY:-}" ]; then
    echo "catálogo vazio." >&2
    exit 1
fi

echo
echo "== P1. Prazo máximo com dependências pausadas"
test_paused_dependency_budget airlineshub airlineshub
test_paused_dependency_budget exchange exchange
test_paused_dependency_budget fidelity fidelity

echo
echo "== P1. Prazo máximo com falha injetada"
set_fault flight airlineshub || exit 1
USER_ID="p2-flight-$(date +%s)-$$"
buy_ticket flight "$FLIGHT" "$DAY" "$USER_ID" "$USER_ID-cid"
check_less_than_five_seconds "P1: falha em GET /flight" "$REQUEST_SECONDS"
clear_fault airlineshub || exit 1

echo
echo "== P2/P6. Cotação inválida usa fallback válido antes de vender"
set_fault convert exchange || exit 1
SEATS_BEFORE="$(available_seats "$FLIGHT" "$DAY")" || exit 1
SALES_BEFORE="$(sales_total)" || exit 1
USER_ID="p2-convert-$(date +%s)-$$"
buy_ticket convert "$FLIGHT" "$DAY" "$USER_ID" "$USER_ID-cid"
check_less_than_five_seconds "P1: falha em GET /convert" "$REQUEST_SECONDS"
check_equal "P2/P6: compra continua possível com a cotação de fallback" "$HTTP_STATUS" 201
check_json "P2: cotação usada e valor derivado permanecem válidos" "$TMP/convert.json" \
    '.rate >= 5 and .rate <= 6 and (.valueBRL - (.valueUSD * .rate)) >= -0.0051 and (.valueBRL - (.valueUSD * .rate)) <= 0.0051'
check_json "P6: resposta declara o fallback do Exchange" "$TMP/convert.json" \
    '.degraded == true and (.degradations | index("exchange-fallback") != null)'
SEATS_AFTER="$(available_seats "$FLIGHT" "$DAY")" || exit 1
SALES_AFTER="$(sales_total)" || exit 1
check_equal "P2/P6: uma venda válida consumiu exatamente um assento" \
    "$((SEATS_BEFORE - SEATS_AFTER))" 1
check_equal "P2/P6: compra confirmada foi persistida" \
    "$((SALES_AFTER - SALES_BEFORE))" 1
clear_fault exchange || exit 1

echo
echo "== P3/P4. Venda ambígua não é repetida e a resposta é explícita"
set_fault sell airlineshub || exit 1
SEATS_BEFORE="$(available_seats "$FLIGHT" "$DAY")" || exit 1
SALES_BEFORE="$(sales_total)" || exit 1
USER_ID="p2-sell-$(date +%s)-$$"
buy_ticket sell "$FLIGHT" "$DAY" "$USER_ID" "$USER_ID-cid"
check_less_than_five_seconds "P1: omissão da resposta em POST /sell" "$REQUEST_SECONDS"
check_equal "P4: resultado de venda incerto usa HTTP 200" "$HTTP_STATUS" 200
check_json "P3/P4: venda marcada como desconhecida" "$TMP/sell.json" \
    '.transactionId == null and .degraded == true and (.degradations | index("sell-unknown") != null)'
SEATS_AFTER="$(available_seats "$FLIGHT" "$DAY")" || exit 1
SALES_AFTER="$(sales_total)" || exit 1
if [ "$((SEATS_BEFORE - SEATS_AFTER))" -eq 1 ]; then
    report_success "P3: a venda omitida consumiu exatamente um assento"
else
    report_failure "P3: esperado exatamente um assento consumido, obtido $((SEATS_BEFORE - SEATS_AFTER))"
fi
check_equal "P3: venda incerta não foi registrada como confirmada" \
    "$SALES_AFTER" "$SALES_BEFORE"
clear_fault airlineshub || exit 1

echo
echo "== P5. Bônus pendente é entregue uma única vez após a recuperação"
set_fault bonus fidelity || exit 1
SEATS_BEFORE="$(available_seats "$FLIGHT" "$DAY")" || exit 1
SALES_BEFORE="$(sales_total)" || exit 1
USER_ID="p2-bonus-$(date +%s)-$$"
CID="$USER_ID-cid"
buy_ticket bonus "$FLIGHT" "$DAY" "$USER_ID" "$CID"
check_less_than_five_seconds "P1: queda do Fidelity" "$REQUEST_SECONDS"
check_equal "P5: venda continua confirmada" "$HTTP_STATUS" 201
check_json "P5: venda confirmada declara o estado degradado do bônus" "$TMP/bonus.json" \
    '.transactionId != null and .degraded == true and (.degradations | (index("bonus-pending") != null or index("bonus-reconciling") != null or index("bonus-unknown") != null))'
SEATS_AFTER="$(available_seats "$FLIGHT" "$DAY")" || exit 1
SALES_AFTER="$(sales_total)" || exit 1
check_equal "P5: exatamente um assento foi consumido" \
    "$((SEATS_BEFORE - SEATS_AFTER))" 1
check_equal "P5: venda confirmada foi persistida" \
    "$((SALES_AFTER - SALES_BEFORE))" 1
SALES_WITH_CID="$(curl -fsS "$IMDTRAVEL/sales" \
    | jq --arg cid "$CID" '[.[] | select(.correlationId == $cid)] | length')" || exit 1
check_equal "P5: venda persistida tem o correlation ID da compra" "$SALES_WITH_CID" 1

echo "  aguardando a recuperação do Fidelity..."
FIDELITY_READY=0
for attempt in $(seq 1 30); do
    if docker compose exec -T fidelity curl -fsS \
            http://localhost:8080/health >/dev/null 2>&1; then
        FIDELITY_READY=1
        break
    fi
    sleep 2
done
if [ "$FIDELITY_READY" = 1 ]; then
    report_success "P5: Fidelity voltou a responder"
    echo "  desativando a falha contínua para permitir a entrega pendente..."
    clear_fault fidelity || exit 1
    restart_imdtravel || exit 1
else
    report_failure "P5: Fidelity não recuperou dentro de 60s"
fi

BONUS="$(jq -er '.bonus | select(type == "number")' "$TMP/bonus.json" 2>/dev/null || true)"
BONUS_CREDITED=0
if [ -n "$BONUS" ] && [ "$FIDELITY_READY" = 1 ]; then
    recovery_checks=$((BONUS_RECOVERY_TIMEOUT_SEC / 2))
    [ "$recovery_checks" -gt 0 ] || recovery_checks=1
    for attempt in $(seq 1 "$recovery_checks"); do
        if bonus_points_json "$USER_ID" >"$TMP/points.json" 2>/dev/null \
                && jq -e --arg cid "$CID" --argjson bonus "$BONUS" \
                    '.totalPoints == $bonus and ([.entries[]? | select(.cid == $cid)] | length) == 1' \
                    "$TMP/points.json" >/dev/null 2>&1; then
            BONUS_CREDITED=1
            break
        fi
        sleep 2
    done
fi
if [ "$BONUS_CREDITED" = 1 ]; then
    report_success "P5: bônus creditado uma vez com o mesmo correlation ID"
else
    report_failure "P5: bônus não foi confirmado exatamente uma vez após a recuperação"
    docker compose logs --no-color --since=5m imdtravel 2>&1 | tail -50 >&2
fi

echo
echo "== P7. Circuit Breaker falha rápido, limita chamadas e recupera"
if docker compose pause airlineshub >"$TMP/pause-p7.log" 2>&1; then
    PAUSED_SERVICE=airlineshub
else
    report_failure "P7: pausar AirlinesHub"
fi

if [ "$PAUSED_SERVICE" = airlineshub ]; then
    P7_FLIGHT="P7-UNCACHED-$(date +%s)-$$"
    p7_attempt=1
    while [ "$p7_attempt" -le "$CIRCUIT_BREAKER_FAILURE_THRESHOLD" ]; do
        USER_ID="p7-failure-$(date +%s)-$$-$p7_attempt"
        buy_ticket "p7-failure-$p7_attempt" "$P7_FLIGHT" "$DAY" \
            "$USER_ID" "$USER_ID-cid"
        check_equal "P7: falha persistente retorna HTTP 503" "$HTTP_STATUS" 503
        if awk -v duration="$REQUEST_SECONDS" 'BEGIN { exit !(duration > 0 && duration < 2) }'; then
            report_success "P7: chamada afetada responde antes de 2s (${REQUEST_SECONDS}s)"
        else
            report_failure "P7: chamada afetada demorou ${REQUEST_SECONDS}s (esperado: menos de 2s)"
        fi
        p7_attempt=$((p7_attempt + 1))
    done

    if curl -fsS "$IMDTRAVEL/status" >"$TMP/p7-status.json"; then
        check_equal "P7: circuito de GET /flight abriu" \
            "$(jq -er '.circuits["airlineshub-flight"].state' "$TMP/p7-status.json")" OPEN
        check_equal "P7: chamadas externas limitadas ao limiar" \
            "$(jq -er '.circuits["airlineshub-flight"].totalCalls' "$TMP/p7-status.json")" \
            "$CIRCUIT_BREAKER_FAILURE_THRESHOLD"
    else
        report_failure "P7: GET /status responde após as falhas"
    fi

    p7_rejected=1
    while [ "$p7_rejected" -le 3 ]; do
        USER_ID="p7-open-$(date +%s)-$$-$p7_rejected"
        buy_ticket "p7-open-$p7_rejected" "$P7_FLIGHT" "$DAY" \
            "$USER_ID" "$USER_ID-cid"
        check_equal "P7: circuito aberto rejeita a chamada" "$HTTP_STATUS" 503
        if awk -v duration="$REQUEST_SECONDS" 'BEGIN { exit !(duration > 0 && duration < 1) }'; then
            report_success "P7: circuito aberto responde rapidamente (${REQUEST_SECONDS}s)"
        else
            report_failure "P7: circuito aberto demorou ${REQUEST_SECONDS}s (esperado: menos de 1s)"
        fi
        p7_rejected=$((p7_rejected + 1))
    done

    if curl -fsS "$IMDTRAVEL/status" >"$TMP/p7-open-status.json"; then
        check_equal "P7: circuito aberto não chama mais a dependência" \
            "$(jq -er '.circuits["airlineshub-flight"].totalCalls' "$TMP/p7-open-status.json")" \
            "$CIRCUIT_BREAKER_FAILURE_THRESHOLD"
        rejected_calls="$(jq -er '.circuits["airlineshub-flight"].rejectedCalls' \
            "$TMP/p7-open-status.json")"
        if [ "$rejected_calls" -ge 3 ]; then
            report_success "P7: rejeições do circuito foram contabilizadas"
        else
            report_failure "P7: rejeições do circuito não foram contabilizadas"
        fi
    else
        report_failure "P7: GET /status responde com circuito aberto"
    fi

    if docker compose unpause airlineshub >"$TMP/unpause-p7.log" 2>&1; then
        PAUSED_SERVICE=""
        report_success "P7: AirlinesHub recuperado"
    else
        report_failure "P7: retomar AirlinesHub"
    fi

    if [ -z "$PAUSED_SERVICE" ]; then
        max_wait_attempts=$(((CIRCUIT_BREAKER_OPEN_DURATION_MS + 199) / 200 + 10))
        p7_wait_attempt=1
        p7_retry_after=1
        while [ "$p7_wait_attempt" -le "$max_wait_attempts" ]; do
            if ! curl -fsS "$IMDTRAVEL/status" >"$TMP/p7-recovery-status.json"; then
                report_failure "P7: consultar o circuito durante a recuperação"
                break
            fi
            p7_retry_after="$(jq -er \
                '.circuits["airlineshub-flight"].retryAfterMs' \
                "$TMP/p7-recovery-status.json")"
            [ "$p7_retry_after" -gt 0 ] || break
            sleep 0.2
            p7_wait_attempt=$((p7_wait_attempt + 1))
        done

        if [ "$p7_retry_after" -gt 0 ]; then
            report_failure "P7: circuito não chegou à janela de sondagem"
        else
            USER_ID="p7-recovered-$(date +%s)-$$"
            buy_ticket p7-recovered "$FLIGHT" "$DAY" "$USER_ID" "$USER_ID-cid"
            check_equal "P7: compra volta a funcionar após a recuperação" "$HTTP_STATUS" 201
            if curl -fsS "$IMDTRAVEL/status" >"$TMP/p7-closed-status.json"; then
                check_equal "P7: sondagem bem-sucedida fecha o circuito" \
                    "$(jq -er '.circuits["airlineshub-flight"].state' \
                        "$TMP/p7-closed-status.json")" CLOSED
            else
                report_failure "P7: GET /status responde após a recuperação"
            fi
        fi
    fi
fi

echo
echo "== P6. Compra possível com o catálogo lento"
USER_ID="p2-p6-seed-$(date +%s)-$$"
buy_ticket p6-seed "$FLIGHT" "$DAY" "$USER_ID" "$USER_ID-cid"
check_equal "P6: dados válidos do catálogo foram carregados" "$HTTP_STATUS" 201
SEED_PRICE="$(jq -er '.valueUSD | numbers' "$TMP/p6-seed.json" 2>/dev/null || true)"
SALES_BEFORE="$(sales_total)" || exit 1
set_fault flight airlineshub || exit 1
USER_ID="p2-p6-flight-$(date +%s)-$$"
buy_ticket p6-flight "$FLIGHT" "$DAY" "$USER_ID" "$USER_ID-cid"
check_equal "P6: compra continua possível com GET /flight lento" "$HTTP_STATUS" 201
check_less_than_five_seconds "P1/P6: compra com catálogo lento" "$REQUEST_SECONDS"
check_json "P6: resposta declara o fallback do catálogo" "$TMP/p6-flight.json" \
    '.degraded == true and (.degradations | index("flight-fallback") != null)'
if [ -n "$SEED_PRICE" ] && jq -e --argjson price "$SEED_PRICE" \
        '.valueUSD == $price' "$TMP/p6-flight.json" >/dev/null 2>&1; then
    report_success "P6: preço corresponde ao dado válido previamente carregado"
else
    report_failure "P6: preço não corresponde ao dado válido previamente carregado"
fi
SALES_AFTER="$(sales_total)" || exit 1
check_equal "P6: compra degradada foi persistida" "$((SALES_AFTER - SALES_BEFORE))" 1
clear_fault airlineshub || exit 1

echo
printf 'Resumo: %s passaram, %s falharam\n' "$PASS" "$FAIL"
if [ "$FAIL" -gt 0 ]; then
    exit 1
fi
