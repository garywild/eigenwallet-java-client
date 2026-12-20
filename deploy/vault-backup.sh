#!/usr/bin/env bash
# Copies the ENCRYPTED vault (~/.eigenwallet-vault.enc) to a backup folder, for example on a NAS.
#
#   vault-backup.sh /pad/naar/backupmap
#   vault-backup.sh                       uses BACKUP_DIR (from the environment or ~/.config/eigenwallet/backup.env)
#
# Why: during a swap the ASB keeps its half of the swap's Monero key only in its database (made at random per
# swap, not derived from the seed). The paper seeds do not cover a running swap; this backup does.
#
# What is copied:
#   - the encrypted vault directory, file by file. Each file is copied until source and copy are identical, so a
#     file the ASB writes during the copy is copied again. The copy is still ciphertext: useless without the vault
#     password or the master key.
#   - next to it, in plain/: config.toml, rpc-auth (a hash, not the password) and asb.service, which you need to
#     set things up again. No keys.
# Each run makes a new folder eigenwallet-vault-<date-time>; the newest BACKUP_KEEP (default 48) are kept.
#
# Restore: copy a backup folder back to ~/.eigenwallet-vault.enc (with the ASB stopped and the vault locked), or
# open it elsewhere with: gocryptfs <backup>/vault <empty dir>
#
# Settings (environment variables or ~/.config/eigenwallet/backup.env, defaults shown):
#   BACKUP_DIR=                           target folder (must exist and be writable, e.g. a mounted NAS share)
#   BACKUP_KEEP=48                        backups to keep
#   VAULT_ENC=~/.eigenwallet-vault.enc
#   ASB_CONFIG=~/.config/xmr-btc-swap/asb/mainnet/config.toml
#   RPC_AUTH=~/eigenwallet-mainnet/rpc-auth
set -euo pipefail

ENV_FILE="${EIGENWALLET_BACKUP_ENV:-$HOME/.config/eigenwallet/backup.env}"
if [ -f "$ENV_FILE" ]; then
  # shellcheck disable=SC1090
  . "$ENV_FILE"
fi

VAULT_ENC="${VAULT_ENC:-$HOME/.eigenwallet-vault.enc}"
BACKUP_DIR="${1:-${BACKUP_DIR:-}}"
BACKUP_KEEP="${BACKUP_KEEP:-48}"
ASB_CONFIG="${ASB_CONFIG:-$HOME/.config/xmr-btc-swap/asb/mainnet/config.toml}"
RPC_AUTH="${RPC_AUTH:-$HOME/eigenwallet-mainnet/rpc-auth}"
ASB_UNIT="${ASB_UNIT:-$HOME/.config/systemd/user/asb.service}"

die() { echo "ERROR: $*" >&2; exit 1; }

[ -n "$BACKUP_DIR" ] || die "no target. Usage: $0 /path/to/backup/folder   (or set BACKUP_DIR in $ENV_FILE)"
[ -d "$BACKUP_DIR" ] || die "target $BACKUP_DIR does not exist (is the NAS share mounted?)"
[ -w "$BACKUP_DIR" ] || die "target $BACKUP_DIR is not writable"
[[ "$BACKUP_KEEP" =~ ^[0-9]+$ ]] && [ "$BACKUP_KEEP" -ge 1 ] || die "BACKUP_KEEP must be a number >= 1"
[ -f "$VAULT_ENC/gocryptfs.conf" ] || die "$VAULT_ENC is not a gocryptfs vault"

src_real="$(readlink -f -- "$VAULT_ENC")"
dst_real="$(readlink -f -- "$BACKUP_DIR")"
case "$dst_real/" in
  "$src_real"/*) die "the target is inside the vault itself";;
esac
mounted_vault="$(readlink -f -- "${VAULT:-$HOME/eigenwallet-vault}")"
case "$dst_real/" in
  "$mounted_vault"/*) die "the target is inside the UNLOCKED vault view; that would not be a backup";;
esac

stamp="$(date +%Y%m%d-%H%M%S)"
dest="$BACKUP_DIR/eigenwallet-vault-$stamp"
tmp="$dest.partial"
trap 'rm -rf -- "$tmp"' EXIT
mkdir -m 700 -- "$tmp" "$tmp/vault"

# Directories first, then every file until the copy equals the source.
(cd "$VAULT_ENC" && find . -mindepth 1 -type d -print0) | while IFS= read -r -d '' d; do
  mkdir -p -- "$tmp/vault/$d"
done

unstable=0
files=0
while IFS= read -r -d '' f; do
  files=$((files + 1))
  ok=no
  for _ in 1 2 3 4 5; do
    cp -p -- "$VAULT_ENC/$f" "$tmp/vault/$f" 2>/dev/null || { sleep 1; continue; }
    if cmp -s -- "$VAULT_ENC/$f" "$tmp/vault/$f"; then ok=yes; break; fi
    sleep 1
  done
  if [ "$ok" != yes ]; then
    unstable=$((unstable + 1))
    echo "WARNING: $f kept changing during the copy" >&2
  fi
done < <(cd "$VAULT_ENC" && find . -type f -print0)

mkdir -m 700 -- "$tmp/plain"
for f in "$ASB_CONFIG" "$RPC_AUTH" "$ASB_UNIT"; do
  if [ -f "$f" ]; then cp -p -- "$f" "$tmp/plain/"; fi
done
date -Iseconds > "$tmp/created"

mv -- "$tmp" "$dest"
trap - EXIT

# Keep the newest BACKUP_KEEP backups (only folders with exactly our name pattern).
mapfile -t old < <(find "$BACKUP_DIR" -mindepth 1 -maxdepth 1 -type d \
  -regextype posix-extended -regex '.*/eigenwallet-vault-[0-9]{8}-[0-9]{6}' -printf '%f\n' | sort)
excess=$(( ${#old[@]} - BACKUP_KEEP ))
for ((i = 0; i < excess; i++)); do
  rm -rf -- "${BACKUP_DIR:?}/${old[$i]}"
done

echo "Backup: $dest ($files files$( [ "$unstable" -gt 0 ] && echo ", $unstable unstable" ))"
[ "$unstable" -eq 0 ] || exit 3
