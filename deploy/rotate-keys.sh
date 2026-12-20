#!/usr/bin/env bash
# Replaces the keys of the swap CLI (taker) or the ASB (maker) with new ones.
#
#   rotate-keys.sh taker [--testnet]   new seed.pem for the swap CLI
#   rotate-keys.sh asb   [--testnet]   new seed.pem, Monero wallet and peer id for the ASB
#
# It refuses unless the vault is unlocked, no swap is running and the wallets are empty. The old key
# directory is not deleted but renamed to <dir>.old-<date-time> inside the vault. The program creates new
# keys on its next start.
#
# Settings (environment variables, defaults shown):
#   VAULT=~/eigenwallet-vault
#   TAKER_DATA=~/eigenwallet-mainnet/taker-data      swap CLI data directory (TakerCli dataDir)
#   SWAP_BIN=~/eigenwallet-mainnet/taker/swap         the patched swap CLI
#   ELECTRUM_RPC=ssl://electrum.blockstream.info:50002,ssl://bitcoin.stackwallet.com:50002,tcp://electrum.eigenwallet.org:22293
#   ASB_DATA=~/.local/share/xmr-btc-swap             ASB data (the asb/<network> directory inside it is rotated)
#   ASB_RPC=http://127.0.0.1:9944                    the ASB must be running for the checks
#   ASB_RPC_PASSWORD=                                 asked for when not set
#   ASB_SERVICE=asb                                   systemd user service of the ASB
set -euo pipefail

VAULT="${VAULT:-$HOME/eigenwallet-vault}"
TAKER_DATA="${TAKER_DATA:-$HOME/eigenwallet-mainnet/taker-data}"
SWAP_BIN="${SWAP_BIN:-$HOME/eigenwallet-mainnet/taker/swap}"
ELECTRUM_RPC="${ELECTRUM_RPC:-ssl://electrum.blockstream.info:50002,ssl://bitcoin.stackwallet.com:50002,tcp://electrum.eigenwallet.org:22293}"
ASB_DATA="${ASB_DATA:-$HOME/.local/share/xmr-btc-swap}"
ASB_RPC="${ASB_RPC:-http://127.0.0.1:9944}"
ASB_SERVICE="${ASB_SERVICE:-asb}"

die() { echo "ERROR: $*" >&2; exit 1; }

WHAT="${1:-}"
NET="mainnet"
NETFLAG=()
if [ "${2:-}" = "--testnet" ]; then NET="testnet"; NETFLAG=(--testnet); fi
case "$WHAT" in
  taker|asb) ;;
  *) die "usage: $0 taker|asb [--testnet]";;
esac

command -v jq >/dev/null || die "jq is needed: sudo apt install -y jq"
mountpoint -q "$VAULT" || die "the vault is locked. Unlock it first: eigenwallet-unlock"

# Archive a key directory inside the vault (never outside it).
archive() {
  local dir="$1" real stamp
  real="$(readlink -f -- "$dir")" || die "cannot resolve $dir"
  case "$real" in
    "$(readlink -f -- "$VAULT")"/*) ;;
    *) die "$dir resolves to $real, which is not inside the vault $VAULT. Run vault-init.sh first.";;
  esac
  [ -d "$real" ] || die "nothing to rotate: $real does not exist (new keys are made on the next start anyway)"
  stamp="$(date +%Y%m%d-%H%M%S)"
  mv -- "$real" "$real.old-$stamp"
  echo "Old keys archived: $real.old-$stamp"
}

confirm() {
  local answer
  read -r -p "$1 Type ROTATE to continue: " answer
  [ "$answer" = "ROTATE" ] || die "aborted"
}

if [ "$WHAT" = "taker" ]; then
  [ -x "$SWAP_BIN" ] || die "swap CLI not found at $SWAP_BIN (set SWAP_BIN)"
  if pgrep -f "^$(readlink -f -- "$SWAP_BIN") " >/dev/null || pgrep -f "^$SWAP_BIN " >/dev/null; then
    die "a swap CLI process is running. Wait for it to finish (or stop a list-sellers run) first."
  fi

  echo "== Checking for unfinished swaps"
  history="$("$SWAP_BIN" "${NETFLAG[@]}" -d "$TAKER_DATA" --json history | grep '^{"swaps"' | tail -n 1)" \
    || die "could not read the swap history (is this the patched swap CLI?)"
  # Final states, plus the two early states in which no BTC has been locked yet.
  unfinished="$(jq -r '.swaps[] | select(.state as $s |
      ["xmr is redeemed","btc is refunded","btc is punished","btc is early refunded",
       "btc amnesty is confirmed","safely aborted","quote has been requested",
       "execution setup done"] | index($s) | not) | "\(.swap_id)  \(.state)"' <<<"$history")"
  [ -z "$unfinished" ] || die "unfinished swaps (finish or refund them first):
$unfinished"
  echo "OK    no unfinished swaps"

  echo "== Checking the Bitcoin balance (takes a moment)"
  electrum=()
  IFS=',' read -r -a urls <<<"$ELECTRUM_RPC"
  for u in "${urls[@]}"; do electrum+=(--electrum-rpc "$u"); done
  balance_line="$("$SWAP_BIN" "${NETFLAG[@]}" -d "$TAKER_DATA" --json balance "${electrum[@]}" \
    | grep 'Checked Bitcoin balance' | tail -n 1)" || die "could not read the Bitcoin balance"
  total="$(sed -nE 's/.*total: ([0-9]+) SAT.*/\1/p' <<<"$balance_line")"
  [ -n "$total" ] || die "could not parse the balance from: $balance_line"
  [ "$total" -eq 0 ] || die "the CLI wallet still holds $total sat. Withdraw it first:
  $SWAP_BIN ${NETFLAG[*]} -d $TAKER_DATA withdraw-btc --address <your address> ${electrum[*]}"
  echo "OK    balance is 0"

  confirm "New keys for the swap CLI ($NET)."
  archive "$TAKER_DATA/$NET"
  echo "Done. The next CLI command (e.g. MarketOffers) creates a new seed.pem."
  exit 0
fi

# ---- asb
if [ -z "${ASB_RPC_PASSWORD:-}" ]; then
  read -r -s -p "ASB RPC password: " ASB_RPC_PASSWORD
  echo
fi
rpc() {
  # password via curl's stdin config, so it does not show up in 'ps'
  printf 'header = "Authorization: Bearer %s"\n' "$ASB_RPC_PASSWORD" |
    curl -fsS -K - -H 'Content-Type: application/json' \
      -d "{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"$1\",\"params\":[]}" "$ASB_RPC" \
    | jq -e '.result' 2>/dev/null || die "ASB RPC call $1 failed (is the ASB running on $ASB_RPC, is the password right?)"
}

echo "== Checking for unfinished swaps"
unfinished="$(rpc get_swaps | jq -r '.[] | select(.completed | not) | "\(.swap_id)  \(.state)"')"
[ -z "$unfinished" ] || die "unfinished swaps (let them finish first):
$unfinished"
echo "OK    no unfinished swaps"

echo "== Checking balances"
btc="$(rpc bitcoin_balance | jq -r '.balance')"
xmr="$(rpc monero_balance | jq -r '.balance')"
[ "$btc" = "0" ] || die "the ASB still holds $btc sat. Withdraw it first (AsbRpcClient.withdrawBtc)."
[ "$xmr" = "0" ] || die "the ASB still holds $xmr piconero. Restore its 25 words (asb export-monero-wallet)
in a Monero wallet such as Feather and send the XMR out first."
echo "OK    BTC and XMR balance are 0"

confirm "New keys for the ASB ($NET): new seed.pem, Monero wallet and peer id (takers see a new maker)."

was_service=no
if systemctl --user is-active --quiet "$ASB_SERVICE" 2>/dev/null; then
  systemctl --user stop "$ASB_SERVICE"
  was_service=yes
fi
if pgrep -f '(^|/)asb .*start' >/dev/null; then
  echo "Stop the ASB in its terminal now (Ctrl+C)."
  while pgrep -f '(^|/)asb .*start' >/dev/null; do sleep 2; done
fi

archive "$ASB_DATA/asb/$NET"

if [ "$was_service" = yes ]; then
  systemctl --user start "$ASB_SERVICE"
  echo "ASB restarted; it creates new keys now."
else
  echo "Start the ASB again; it creates new keys on start."
fi
echo "Then write down the new backups (with the ASB stopped):"
echo "  asb ${NETFLAG[*]} export-monero-wallet   and   asb ${NETFLAG[*]} export-bitcoin-wallet"
