#!/usr/bin/env bash
#
# Executa uma compra por falha da Parte 2 e imprime as observações em CSV.
# O IMDTravel permanece na versão baseline: não há tolerância implementada aqui.
#
# Uso:
#   ./cenario.sh | tee resultados-falhas.csv
#   MAX_TIME=5 ./cenario.sh
#
# A recriação dos containers não apaga o volume de vendas.

set -u

IMDTRAVEL="${IMDTRAVEL:-http://localhost:${IMDTRAVEL_HOST_PORT:-8080}}"
FAULT_FLIGHT_TTL_SEC="${FAULT_FLIGHT_TTL_SEC:-3}"
FAULT_SELL_TTL_SEC="${FAULT_SELL_TTL_SEC:-5}"
FAULT_CONVERT_TTL_SEC="${FAULT_CONVERT_TTL_SEC:-0}"
FAULT_BONUS_TTL_SEC="${FAULT_BONUS_TTL_SEC:-10}"
MAX_TIME="${MAX_TIME:-5}"

for ttl in "$FAULT_FLIGHT_TTL_SEC" "$FAULT_SELL_TTL_SEC" \
        "$FAULT_CONVERT_TTL_SEC" "$FAULT_BONUS_TTL_SEC"; do
    case "$ttl" in
        ''|*[!0-9]*) echo "FAULT_*_TTL_SEC deve ser um inteiro não negativo." >&2; exit 2 ;;
    esac
done
case "$MAX_TIME" in
    ''|*[!0-9]*|0) echo "MAX_TIME deve ser um inteiro positivo." >&2; exit 2 ;;
esac
cd "$(dirname "$0")"

if [ -z "${COMPOSE_FILE:-}" ] && [ ! -f docker-compose.yml ] && [ ! -f compose.yaml ] \
        && [ -f docker-compose.hub.yml ]; then
    export COMPOSE_FILE=docker-compose.hub.yml
fi

for cmd in docker curl jq; do
    command -v "$cmd" >/dev/null || { echo "falta o comando: $cmd" >&2; exit 2; }
done

if [ "${IMAGE_TAG:-parte2}" != "parte2" ]; then
    echo "cenario.sh requer IMAGE_TAG=parte2 para habilitar a injeção de falhas." >&2
    exit 2
fi
export IMAGE_TAG=parte2

TMP="$(mktemp -d)"
CLEANUP_FAULTS=0

disable_faults() {
    FAULT_FLIGHT_P=0 FAULT_FLIGHT_TTL_SEC=0 \
    FAULT_SELL_P=0 FAULT_SELL_TTL_SEC=0 \
    FAULT_CONVERT_P=0 FAULT_CONVERT_TTL_SEC=0 \
    FAULT_BONUS_P=0 FAULT_BONUS_TTL_SEC=0 \
        docker compose up -d --force-recreate --wait >"$TMP/cleanup.log" 2>&1
}

cleanup() {
    if [ "$CLEANUP_FAULTS" = 1 ]; then
        if ! disable_faults; then
            echo "aviso: não foi possível desativar as falhas ao finalizar:" >&2
            tail -20 "$TMP/cleanup.log" >&2
        fi
    fi
    rm -rf "$TMP"
}
trap cleanup EXIT

compose_up() {
    local fault="$1" target="${2:-}" build="${3:-0}"
    local flight_p=0 flight_ttl=0 sell_p=0 sell_ttl=0
    local convert_p=0 convert_ttl=0 bonus_p=0 bonus_ttl=0
    local compose_args=()
    local build_args=()

    [ -z "$target" ] || compose_args=(--no-deps "$target")
    [ "$build" != 1 ] || build_args=(--build)

    case "$fault" in
        none) ;;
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
        docker compose up -d --force-recreate --wait "${build_args[@]}" "${compose_args[@]}" \
        >"$TMP/compose.log" 2>&1 || {
            echo "falha ao subir os serviços para o cenário '$fault':" >&2
            tail -20 "$TMP/compose.log" >&2
            return 1
        }
}

interno() {
    docker compose exec -T "$1" curl -fsS "http://localhost:8080$2" < /dev/null
}

assentos() {
    interno airlineshub "/flight?flight=$1&day=$2" | jq -er '.seatsAvailable'
}

total_vendas() {
    curl -fsS "$IMDTRAVEL/sales" | jq -er 'length'
}

pontos() {
    interno fidelity "/points?user=$1" | jq -er '.totalPoints | select(type == "number")'
}

pares_do_catalogo() {
    docker compose exec -T airlineshub sh -c '
        for v in $(echo "$CATALOG_FLIGHTS" | tr "," " "); do
            d=0
            while [ "$d" -lt "$CATALOG_DAYS" ]; do
                echo "$v $(date -u -d "$CATALOG_START_DATE + $d day" +%F)"
                d=$((d + 1))
            done
        done'
}

echo "Preparando imagens da Parte 2..." >&2
docker compose pull airlineshub exchange fidelity >"$TMP/pull.log" 2>&1 || {
    echo "falha ao baixar as imagens parte2:" >&2
    tail -20 "$TMP/pull.log" >&2
    exit 1
}
CLEANUP_FAULTS=1
compose_up none "" 1 || exit 1
curl -fsS "$IMDTRAVEL/health" >/dev/null || {
    echo "IMDTravel não responde em $IMDTRAVEL/health." >&2
    exit 1
}

PARES="$(pares_do_catalogo)" || {
    echo "não foi possível ler o catálogo do AirlinesHub." >&2
    exit 1
}
[ -n "$PARES" ] || { echo "catálogo vazio." >&2; exit 1; }
read -r FLIGHT DAY <<< "$(printf '%s\n' "$PARES" | head -n 1)"

printf '%s\n' 'fault,http_status,duration_s,flight,day,seats_before,seats_after,sales_before,sales_after,rate,value_usd,value_brl,points_before,points_after'

for fault in flight sell convert bonus; do
    echo "Executando falha: $fault" >&2
    case "$fault" in
        flight|sell) target=airlineshub ;;
        convert) target=exchange ;;
        bonus) target=fidelity ;;
    esac
    label="$(date +%s)-$$-$fault"
    user="part2-$label"
    seats_before="$(assentos "$FLIGHT" "$DAY")" || exit 1
    sales_before="$(total_vendas)" || exit 1
    points_before="$(pontos "$user")" || exit 1
    request="$(jq -nc --arg flight "$FLIGHT" --arg day "$DAY" --arg user "$user" \
        '{flight:$flight,day:$day,user:$user}')"

    compose_up "$fault" "$target" || exit 1
    fault_started="$(date +%s)"
    result="$(curl -sS -o "$TMP/$fault.json" -w '%{http_code},%{time_total}' \
        --max-time "$MAX_TIME" -H 'Content-Type: application/json' \
        -d "$request" "$IMDTRAVEL/buyTicket")"
    IFS=, read -r status duration <<< "$result"
    status="${status:-000}"
    duration="${duration:-0}"

    if [ "$fault" = flight ]; then
        elapsed=$(( $(date +%s) - fault_started ))
        remaining=$(( FAULT_FLIGHT_TTL_SEC - elapsed + 2 ))
        if [ "$remaining" -gt 0 ]; then
            echo "Aguardando ${remaining}s para o fim da falha em /flight antes de consultar o estoque." >&2
            sleep "$remaining"
        fi
    fi

    seats_after="$(assentos "$FLIGHT" "$DAY")" || exit 1
    sales_after="$(total_vendas)" || exit 1
    points_after=unavailable
    if docker compose ps --status running --services | grep -qx fidelity; then
        if points_value="$(pontos "$user" 2>"$TMP/points-after.err")"; then
            case "$points_value" in
                ''|*[!0-9]*) points_after=unavailable ;;
                *) points_after="$points_value" ;;
            esac
        else
            echo "  Fidelity não respondeu à consulta de pontos." >&2
            head -c 500 "$TMP/points-after.err" >&2
            echo >&2
        fi
    else
        points_after=service-down
    fi

    if [ "$status" != 201 ]; then
        printf '  resposta %s: %s\n' "$fault" \
            "$(head -c 500 "$TMP/$fault.json" 2>/dev/null)" >&2
    fi

    rate="$(jq -r '.rate // empty' "$TMP/$fault.json" 2>/dev/null)"
    value_usd="$(jq -r '.valueUSD // empty' "$TMP/$fault.json" 2>/dev/null)"
    value_brl="$(jq -r '.valueBRL // empty' "$TMP/$fault.json" 2>/dev/null)"
    printf '%s,%s,%s,%s,%s,%s,%s,%s,%s,%s,%s,%s,%s,%s\n' \
        "$fault" "$status" "$duration" "$FLIGHT" "$DAY" \
        "$seats_before" "$seats_after" "$sales_before" "$sales_after" \
        "$rate" "$value_usd" "$value_brl" "$points_before" "$points_after"

    compose_up none "$target" || exit 1
done
