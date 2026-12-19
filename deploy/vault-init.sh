#!/usr/bin/env bash
# Puts the key directories of the ASB and the swap CLI into a gocryptfs vault.
#
#   vault-init.sh --fresh   delete the existing (unencrypted) keys and start over inside the vault
#   vault-init.sh --move    copy the existing keys into the vault, verify, then delete the originals
#
# After this, each key directory is a symlink into the vault. While the vault is locked the symlinks
# point to nothing, so the ASB and the CLI cannot start or create new unencrypted keys.
#
# Locations can be changed with environment variables (defaults shown):
#   VAULT_ENC=~/.eigenwallet-vault.enc   encrypted directory (the only thing actually on disk)
#   VAULT=~/eigenwallet-vault            unlocked view
#   ASB_DATA=~/.local/share/xmr-btc-swap ASB data (seed.pem, wallets) for mainnet and testnet
#   TAKER_DATA=~/eigenwallet-mainnet/taker-data   data directory of the swap CLI (TakerCli dataDir)
set -euo pipefail

VAULT_ENC="${VAULT_ENC:-$HOME/.eigenwallet-vault.enc}"
VAULT="${VAULT:-$HOME/eigenwallet-vault}"
ASB_DATA="${ASB_DATA:-$HOME/.local/share/xmr-btc-swap}"
TAKER_DATA="${TAKER_DATA:-$HOME/eigenwallet-mainnet/taker-data}"

# link path -> name of its directory inside the vault
LINKS=("$ASB_DATA" "$TAKER_DATA")
NAMES=("xmr-btc-swap" "taker-data")

die() { echo "ERROR: $*" >&2; exit 1; }

MODE="${1:-}"
case "$MODE" in
  --fresh|--move) ;;
  *) die "usage: $0 --fresh | --move   (see the comments at the top of this script)";;
esac

command -v gocryptfs >/dev/null || die "gocryptfs is not installed: sudo apt install -y gocryptfs"

# Nothing may be using the keys while they are moved.
if systemctl --user is-active --quiet asb 2>/dev/null; then
  die "the asb service is running. Stop it first: systemctl --user stop asb"
fi
if pgrep -f '(^|/)(asb|swap) .*(start|buy-xmr|resume|list-sellers|cancel-and-refund)' >/dev/null; then
  die "an asb or swap process is running. Stop it first (Ctrl+C in its terminal)."
fi

# 1. Create the vault (once).
mkdir -p "$VAULT_ENC" "$VAULT"
chmod 700 "$VAULT_ENC" "$VAULT"
if [ ! -f "$VAULT_ENC/gocryptfs.conf" ]; then
  echo "== Creating the vault. Choose a strong password."
  echo "== gocryptfs then shows a MASTER KEY: write it on paper and keep it offline."
  gocryptfs -init "$VAULT_ENC"
fi

# 2. Unlock it.
if ! mountpoint -q "$VAULT"; then
  echo "== Unlocking the vault"
  gocryptfs "$VAULT_ENC" "$VAULT"
fi
mountpoint -q "$VAULT" || die "$VAULT is not mounted"

# 3. Move each key directory into the vault and leave a symlink behind.
for i in "${!LINKS[@]}"; do
  link="${LINKS[$i]}"
  target="$VAULT/${NAMES[$i]}"

  if [ -L "$link" ] && [ "$(readlink "$link")" = "$target" ]; then
    echo "OK    $link -> $target (already done)"
    mkdir -p "$target"
    continue
  fi
  [ -L "$link" ] && die "$link is a symlink to $(readlink "$link"), not to $target. Fix it by hand."

  if [ -e "$link" ]; then
    if [ "$MODE" = "--fresh" ]; then
      echo
      echo "About to DELETE $link (these keys are lost; new ones are made inside the vault)."
      read -r -p "Type DELETE to continue: " answer
      [ "$answer" = "DELETE" ] || die "aborted"
      rm -rf -- "$link"
    else
      echo "== Copying $link into the vault"
      mkdir -p "$target"
      cp -a -- "$link/." "$target/"
      diff -r -- "$link" "$target" >/dev/null || die "copy of $link differs; nothing was deleted"
      rm -rf -- "$link"
    fi
  fi

  mkdir -p "$target" "$(dirname "$link")"
  chmod 700 "$target"
  ln -s "$target" "$link"
  echo "OK    $link -> $target"
done

echo
echo "Done. The keys now live in the vault."
echo "After a reboot: eigenwallet-unlock   Before shutting down or leaving: eigenwallet-lock"
if [ "$MODE" = "--move" ]; then
  echo "NOTE: the old unencrypted files may still be recoverable from the disk. If real funds are"
  echo "      on these keys, move them to new keys (made inside the vault) when convenient."
fi
