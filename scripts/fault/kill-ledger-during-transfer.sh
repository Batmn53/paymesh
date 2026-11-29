#!/usr/bin/env bash
set -euo pipefail

POSTGRES_PORT="${POSTGRES_PORT:-5432}"
export POSTGRES_PORT
LEDGER_URL="${LEDGER_URL:-http://127.0.0.1:8081}"
LEDGER_DB="${LEDGER_DB:-ledger_db}"
LEDGER_APP_USER="${LEDGER_APP_USER:-ledger_app}"
LEDGER_APP_PASSWORD="${LEDGER_APP_PASSWORD:-paymesh_local_ledger_app}"
HOLD_LOCK_SEC="${HOLD_LOCK_SEC:-1.8}"

ROOT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)"
cd "$ROOT_DIR"
OUT_DIR="build/fault-results"
mkdir -p "$OUT_DIR"

RUN_TS="$(date -u +%Y%m%dT%H%M%SZ)"
RUN_ID="$(date -u +%s)-$$"
GIT_COMMIT="$(git rev-parse --short HEAD 2>/dev/null || echo unknown)"
HOST_OS="$(uname -srm | tr -d '\r\n')"
DOCKER_VERSION="$(docker --version 2>/dev/null | tr -d '\r\n' || echo unknown)"
RESULT_FILE="$OUT_DIR/kill-ledger-$RUN_TS.json"

TMP_DIR="build/fault-tmp-$$"
mkdir -p "$TMP_DIR"
BLOCKER_PID=""
CURL_PID=""
cleanup() {
  if [ -n "$BLOCKER_PID" ]; then kill "$BLOCKER_PID" 2>/dev/null || true; fi
  if [ -n "$CURL_PID" ]; then kill "$CURL_PID" 2>/dev/null || true; fi
  rm -rf "$TMP_DIR"
}
trap cleanup EXIT

psql_app() {
  docker exec -i \
    -e PGPASSWORD="$LEDGER_APP_PASSWORD" \
    paymesh-postgres psql -U "$LEDGER_APP_USER" -d "$LEDGER_DB" -t -A -v ON_ERROR_STOP=1 "$@" | tr -d '\r'
}

extract_json_string() {
  local json="$1"
  local key="$2"
  printf '%s' "$json" | tr -d '\r\n' | sed -n "s/.*\"$key\":\"\([^\"]*\)\".*/\1/p"
}

wait_for_readiness() {
  local attempts=60
  for ((i=1; i<=attempts; i++)); do
    local code body
    body="$(curl -sS "$LEDGER_URL/actuator/health/readiness" 2>/dev/null || true)"
    if printf '%s' "$body" | grep -q '"status":"UP"'; then
      return 0
    fi
    sleep 1
  done
  echo "ERROR: ledger-service did not become ready within ${attempts}s" >&2
  return 1
}

echo "[fault] Checking initial ledger-service readiness at $LEDGER_URL..."
wait_for_readiness

# 1. Create fresh SYSTEM_FUNDING, WALLET source, MERCHANT dest accounts
FUND_ACCT_JSON="$(curl -fsS -X POST "$LEDGER_URL/api/v1/accounts" \
  -H "Content-Type: application/json" \
  -d "{\"externalId\":\"fault-fund-$RUN_ID\",\"currency\":\"USD\",\"accountType\":\"SYSTEM_FUNDING\",\"allowOverdraft\":true}")"
FUND_ID="$(extract_json_string "$FUND_ACCT_JSON" "id")"

SRC_ACCT_JSON="$(curl -fsS -X POST "$LEDGER_URL/api/v1/accounts" \
  -H "Content-Type: application/json" \
  -d "{\"externalId\":\"fault-src-$RUN_ID\",\"currency\":\"USD\",\"accountType\":\"WALLET\"}")"
SRC_ID="$(extract_json_string "$SRC_ACCT_JSON" "id")"

DST_ACCT_JSON="$(curl -fsS -X POST "$LEDGER_URL/api/v1/accounts" \
  -H "Content-Type: application/json" \
  -d "{\"externalId\":\"fault-dst-$RUN_ID\",\"currency\":\"USD\",\"accountType\":\"MERCHANT\"}")"
DST_ID="$(extract_json_string "$DST_ACCT_JSON" "id")"

if [ -z "$FUND_ID" ] || [ -z "$SRC_ID" ] || [ -z "$DST_ID" ]; then
  echo "ERROR: Failed to parse created account IDs" >&2
  exit 1
fi

# 2. Fund source wallet with 10,000 minor units USD
curl -fsS -X POST "$LEDGER_URL/api/v1/funding" \
  -H "Content-Type: application/json" \
  -H "Idempotency-Key: fault-init-$RUN_ID" \
  -H "X-Caller-Id: fault-script" \
  -d "{\"fundingAccountId\":\"$FUND_ID\",\"destinationAccountId\":\"$SRC_ID\",\"currency\":\"USD\",\"amountMinor\":10000,\"referenceId\":\"fault-init-ref-$RUN_ID\"}" \
  >/dev/null

XFER_KEY="fault-xfer-key-$RUN_ID"
XFER_REF="fault-xfer-ref-$RUN_ID"
XFER_BODY="{\"sourceAccountId\":\"$SRC_ID\",\"destinationAccountId\":\"$DST_ID\",\"currency\":\"USD\",\"amountMinor\":2500,\"referenceId\":\"$XFER_REF\"}"

echo "[fault] Acquiring temporary PostgreSQL FOR UPDATE lock on dest account $DST_ID..."
docker exec -i \
  -e PGPASSWORD="$LEDGER_APP_PASSWORD" \
  -e PGAPPNAME="paymesh_fault_blocker" \
  paymesh-postgres psql -U "$LEDGER_APP_USER" -d "$LEDGER_DB" -v ON_ERROR_STOP=1 -c \
  "BEGIN; SELECT id FROM accounts WHERE id = '$DST_ID'::uuid FOR UPDATE; SELECT pg_sleep($HOLD_LOCK_SEC); ROLLBACK;" \
  >"$TMP_DIR/blocker.out" 2>"$TMP_DIR/blocker.err" &
BLOCKER_PID=$!

# Wait inside PostgreSQL (zero per-poll process spawns) until blocker holds the row lock
if ! psql_app -c "
DO \$\$
DECLARE v_cnt INT;
BEGIN
  FOR i IN 1..100 LOOP
    SELECT COUNT(*) INTO v_cnt FROM pg_stat_activity
     WHERE usename = '$LEDGER_APP_USER' AND application_name = 'paymesh_fault_blocker';
    IF v_cnt >= 1 THEN RETURN; END IF;
    PERFORM pg_sleep(0.02);
  END LOOP;
  RAISE EXCEPTION 'Blocker psql session did not appear in pg_stat_activity';
END \$\$;
" >/dev/null; then
  cat "$TMP_DIR/blocker.err" >&2 || true
  wait "$BLOCKER_PID" || true
  exit 1
fi
sleep 0.05

echo "[fault] Sending in-flight POST /api/v1/transfers (Idempotency-Key=$XFER_KEY)..."
CURL_OUT="$TMP_DIR/curl_first.out"
CURL_STATUS_FILE="$TMP_DIR/curl_first.status"
(
  set +e
  curl -sS -D "$TMP_DIR/curl_first.headers" -o "$CURL_OUT" -w "%{http_code}" \
    -X POST "$LEDGER_URL/api/v1/transfers" \
    -H "Content-Type: application/json" \
    -H "Idempotency-Key: $XFER_KEY" \
    -H "X-Caller-Id: fault-script" \
    -d "$XFER_BODY" >"$CURL_STATUS_FILE" 2>"$TMP_DIR/curl_first.err"
  echo "$?" >"$TMP_DIR/curl_first.rc"
) &
CURL_PID=$!

# Poll inside PostgreSQL until ledger-service is actively waiting on the Lock
if ! psql_app -c "
DO \$\$
DECLARE v_cnt INT;
BEGIN
  FOR i IN 1..150 LOOP
    SELECT COUNT(*) INTO v_cnt FROM pg_stat_activity
     WHERE usename = '$LEDGER_APP_USER'
       AND application_name <> 'paymesh_fault_blocker'
       AND wait_event_type = 'Lock'
       AND state = 'active';
    IF v_cnt >= 1 THEN RETURN; END IF;
    PERFORM pg_sleep(0.02);
  END LOOP;
  RAISE EXCEPTION 'Transfer transaction was not observed waiting on Lock before timeout';
END \$\$;
" >/dev/null; then
  echo "blocker.out=$(cat "$TMP_DIR/blocker.out" 2>/dev/null) blocker.err=$(cat "$TMP_DIR/blocker.err" 2>/dev/null)" >&2
  wait "$CURL_PID" || true
  echo "curl_rc=$(cat "$TMP_DIR/curl_first.rc" 2>/dev/null) curl_http=$(cat "$CURL_STATUS_FILE" 2>/dev/null) curl_out=$(cat "$CURL_OUT" 2>/dev/null) curl_err=$(cat "$TMP_DIR/curl_first.err" 2>/dev/null)" >&2
  wait "$BLOCKER_PID" || true
  exit 1
fi

echo "[fault] Observed active transfer in PostgreSQL lock wait; sending SIGKILL to paymesh-ledger-service..."
docker kill --signal=SIGKILL paymesh-ledger-service >/dev/null

wait "$CURL_PID" || true
wait "$BLOCKER_PID" || true

FIRST_RC="$(tr -d '\r\n' < "$TMP_DIR/curl_first.rc")"
FIRST_HTTP="$(tr -d '\r\n' < "$CURL_STATUS_FILE" 2>/dev/null || echo "000")"
echo "[fault] Initial HTTP request interrupted: curl_exit=$FIRST_RC, http_code=$FIRST_HTTP"
if [ "$FIRST_RC" -eq 0 ] && [ "$FIRST_HTTP" = "201" ]; then
  echo "ERROR: Initial transfer finished HTTP 201 before SIGKILL interrupted it; aborting test." >&2
  exit 1
fi

# 3. Inspect PostgreSQL WHILE ledger-service is dead
TX_COUNT_AFTER_KILL="$(psql_app -c "SELECT COUNT(*) FROM journal_transactions WHERE reference_id = '$XFER_REF';")"
IDEM_COUNT_AFTER_KILL="$(psql_app -c "SELECT COUNT(*) FROM idempotency_records WHERE caller_id = 'fault-script' AND operation = 'TRANSFER' AND idempotency_key = '$XFER_KEY';")"
SRC_BAL_AFTER_KILL="$(psql_app -c "SELECT balance_minor FROM accounts WHERE id = '$SRC_ID'::uuid;")"
DST_BAL_AFTER_KILL="$(psql_app -c "SELECT balance_minor FROM accounts WHERE id = '$DST_ID'::uuid;")"

if [ "$TX_COUNT_AFTER_KILL" -ne "$IDEM_COUNT_AFTER_KILL" ]; then
  echo "ERROR: Split state after SIGKILL! tx=$TX_COUNT_AFTER_KILL idem=$IDEM_COUNT_AFTER_KILL" >&2
  exit 1
fi

if [ "$TX_COUNT_AFTER_KILL" -eq 0 ]; then
  KILL_SIDE="PRE_COMMIT"
  EXPECTED_REPLAYED="false"
elif [ "$TX_COUNT_AFTER_KILL" -eq 1 ]; then
  KILL_SIDE="POST_COMMIT"
  EXPECTED_REPLAYED="true"
else
  echo "ERROR: Unexpected tx_count_after_kill=$TX_COUNT_AFTER_KILL" >&2
  exit 1
fi

echo "[fault] DB inspection while ledger-service dead: kill_side=$KILL_SIDE, tx_count=$TX_COUNT_AFTER_KILL, idem_count=$IDEM_COUNT_AFTER_KILL, src_bal=$SRC_BAL_AFTER_KILL, dst_bal=$DST_BAL_AFTER_KILL"

# 4. Restart ledger-service and retry with exact same Idempotency-Key
echo "[fault] Restarting ledger-service..."
docker compose up -d ledger-service >/dev/null
wait_for_readiness

echo "[fault] Retrying POST /api/v1/transfers with same Idempotency-Key=$XFER_KEY..."
RETRY_HTTP="$(curl -sS -D "$TMP_DIR/curl_retry.headers" -o "$TMP_DIR/curl_retry.body" -w "%{http_code}" \
  -X POST "$LEDGER_URL/api/v1/transfers" \
  -H "Content-Type: application/json" \
  -H "Idempotency-Key: $XFER_KEY" \
  -H "X-Caller-Id: fault-script" \
  -d "$XFER_BODY" | tr -d '\r\n')"
RETRY_REPLAYED="$(grep -i '^Idempotency-Replayed:' "$TMP_DIR/curl_retry.headers" | awk '{print $2}' | tr -d '\r\n')"
RETRY_TX_ID="$(extract_json_string "$(cat "$TMP_DIR/curl_retry.body")" "transactionId")"

if [ "$RETRY_HTTP" != "201" ]; then
  echo "ERROR: Expected retry HTTP 201, got $RETRY_HTTP body=$(cat "$TMP_DIR/curl_retry.body")" >&2
  exit 1
fi
if [ "$RETRY_REPLAYED" != "$EXPECTED_REPLAYED" ]; then
  echo "ERROR: Expected Idempotency-Replayed=$EXPECTED_REPLAYED for $KILL_SIDE, got '$RETRY_REPLAYED'" >&2
  exit 1
fi

# 5. Verify final DB counts and ledger invariants
TX_COUNT_AFTER_RETRY="$(psql_app -c "SELECT COUNT(*) FROM journal_transactions WHERE reference_id = '$XFER_REF';")"
ENTRY_COUNT_AFTER_RETRY="$(psql_app -c "SELECT COUNT(*) FROM journal_entries je JOIN journal_transactions jt ON jt.id = je.transaction_id WHERE jt.reference_id = '$XFER_REF';")"
IDEM_COUNT_AFTER_RETRY="$(psql_app -c "SELECT COUNT(*) FROM idempotency_records WHERE caller_id = 'fault-script' AND operation = 'TRANSFER' AND idempotency_key = '$XFER_KEY';")"
SRC_BAL_AFTER_RETRY="$(psql_app -c "SELECT balance_minor FROM accounts WHERE id = '$SRC_ID'::uuid;")"
DST_BAL_AFTER_RETRY="$(psql_app -c "SELECT balance_minor FROM accounts WHERE id = '$DST_ID'::uuid;")"
INVARIANTS_JSON="$(curl -fsS "$LEDGER_URL/api/v1/ledger/invariants")"

if [ "$TX_COUNT_AFTER_RETRY" -ne 1 ] || [ "$ENTRY_COUNT_AFTER_RETRY" -ne 2 ] || [ "$IDEM_COUNT_AFTER_RETRY" -ne 1 ]; then
  echo "ERROR: Unexpected post-retry DB counts: tx=$TX_COUNT_AFTER_RETRY entries=$ENTRY_COUNT_AFTER_RETRY idem=$IDEM_COUNT_AFTER_RETRY" >&2
  exit 1
fi
if [ "$SRC_BAL_AFTER_RETRY" -ne 7500 ] || [ "$DST_BAL_AFTER_RETRY" -ne 2500 ]; then
  echo "ERROR: Unexpected balances: src=$SRC_BAL_AFTER_RETRY dst=$DST_BAL_AFTER_RETRY" >&2
  exit 1
fi
if ! printf '%s' "$INVARIANTS_JSON" | grep -q '"balanced":true'; then
  echo "ERROR: Ledger invariants failed: $INVARIANTS_JSON" >&2
  exit 1
fi

cat > "$RESULT_FILE" <<EOF
{
  "timestampUtc": "$RUN_TS",
  "gitCommit": "$GIT_COMMIT",
  "hostOs": "$HOST_OS",
  "dockerVersion": "$DOCKER_VERSION",
  "postgresPort": "$POSTGRES_PORT",
  "holdLockSec": "$HOLD_LOCK_SEC",
  "killSideObserved": "$KILL_SIDE",
  "idempotencyKey": "$XFER_KEY",
  "referenceId": "$XFER_REF",
  "initialCurlExitCode": $FIRST_RC,
  "initialHttpCode": "$FIRST_HTTP",
  "afterKill": {
    "transactionCount": $TX_COUNT_AFTER_KILL,
    "idempotencyRecordCount": $IDEM_COUNT_AFTER_KILL,
    "sourceBalanceMinor": $SRC_BAL_AFTER_KILL,
    "destBalanceMinor": $DST_BAL_AFTER_KILL
  },
  "afterRestartRetry": {
    "httpStatus": $RETRY_HTTP,
    "idempotencyReplayed": "$RETRY_REPLAYED",
    "transactionId": "$RETRY_TX_ID",
    "transactionCount": $TX_COUNT_AFTER_RETRY,
    "entryCount": $ENTRY_COUNT_AFTER_RETRY,
    "idempotencyRecordCount": $IDEM_COUNT_AFTER_RETRY,
    "sourceBalanceMinor": $SRC_BAL_AFTER_RETRY,
    "destBalanceMinor": $DST_BAL_AFTER_RETRY,
    "balanced": true
  }
}
EOF

echo "[fault] PASS: killSide=$KILL_SIDE, retryStatus=$RETRY_HTTP, idempotencyReplayed=$RETRY_REPLAYED, txCount=$TX_COUNT_AFTER_RETRY, entryCount=$ENTRY_COUNT_AFTER_RETRY, idemCount=$IDEM_COUNT_AFTER_RETRY, srcBal=$SRC_BAL_AFTER_RETRY, dstBal=$DST_BAL_AFTER_RETRY"
echo "[fault] Saved artifact to $RESULT_FILE"
