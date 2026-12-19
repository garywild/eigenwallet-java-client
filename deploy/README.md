# Encrypted key storage (vault)

The ASB and the `swap` CLI keep their keys (`seed.pem`, wallet files) unencrypted on disk. These scripts put those directories into a **gocryptfs** vault:

- On disk there is only ciphertext. A stolen disk, laptop or backup gives nothing away.
- After a reboot the vault is locked, and you unlock it with your password.
- The usual paths stay the same: they become symlinks into the vault. The ASB, the CLI and your Java code need no changes.
- While the vault is locked, the symlinks point to nothing. The ASB and the CLI then refuse to start instead of quietly creating a new unencrypted seed.

```
~/.eigenwallet-vault.enc/              encrypted (what is actually on disk)
~/eigenwallet-vault/                   unlocked view (only after eigenwallet-unlock)
├── xmr-btc-swap/                      ASB keys (mainnet + testnet), CLI default dir
└── taker-data/                        swap CLI keys (TakerCli dataDir)

~/.local/share/xmr-btc-swap        -> ~/eigenwallet-vault/xmr-btc-swap
~/eigenwallet-mainnet/taker-data   -> ~/eigenwallet-vault/taker-data
```

All paths can be changed with environment variables. See the top of `vault-init.sh`.

## Setup (once)

```bash
sudo apt install -y gocryptfs
cd /path/to/eigenwallet-java-client
mkdir -p ~/bin && install -m 700 deploy/eigenwallet-unlock deploy/eigenwallet-lock ~/bin/

# Stop the ASB and any swap CLI first, then choose:
deploy/vault-init.sh --fresh   # no real funds on these keys yet: delete them, start over inside the vault (safest)
deploy/vault-init.sh --move    # funds on them: copy into the vault, verify, then delete the originals
```

`vault-init.sh` creates the vault and asks for a password. gocryptfs then shows a **master key**: write it on paper and keep it offline. With the master key you can open the vault if you lose the password or the config file gets damaged.

With `--move`, the old unencrypted files may still be recoverable from the disk (SSDs in particular). If real funds are on those keys, move them to new keys later. New keys are created inside the vault.

### ASB as a service (optional)

```bash
mkdir -p ~/.config/systemd/user
cp deploy/asb.service ~/.config/systemd/user/asb.service   # check the paths in it
systemctl --user daemon-reload
systemctl --user enable asb
sudo loginctl enable-linger "$USER"
```

The service only starts while the vault is unlocked. `eigenwallet-unlock` starts it.

## Daily use

| When | Command |
|---|---|
| After a reboot | `eigenwallet-unlock` (asks for the vault password, then starts the ASB) |
| Before shutting down or leaving the machine | `eigenwallet-lock` |

`eigenwallet-lock` refuses while a swap CLI process (buy-xmr / resume) is running. Before stopping the ASB it asks for confirmation: check first that no swaps are running (`OpenOrders`). A swap interrupted for long enough to pass its timelocks can cost money.

## Replacing keys

```bash
deploy/rotate-keys.sh taker            # new seed.pem for the swap CLI
deploy/rotate-keys.sh asb              # new seed.pem, Monero wallet and peer id for the ASB
deploy/rotate-keys.sh asb --testnet    # the same for testnet
```

The script refuses when:
- the vault is locked;
- a swap is still running (it checks the CLI history or the ASB's swaps);
- a wallet still holds funds. It checks the CLI's BTC balance, and the ASB's BTC and XMR balance over RPC, so the ASB has to be running for the check.

The old key directory is renamed to `<dir>.old-<date-time>` inside the vault, not deleted. The program creates new keys on its next start. After rotating the ASB, write down the new backups (`export-monero-wallet`, `export-bitcoin-wallet`). Takers then see it as a new maker.

To empty the wallets first:
- **ASB BTC:** `AsbRpcClient.withdrawBtc(address, null)`.
- **ASB XMR:** the ASB has no withdraw command for XMR. Restore its 25 words in a Monero wallet such as Feather and send the XMR from there.
- **CLI BTC:** `TakerCli.withdrawBtc(address, null)`.

## Java: refuse to trade outside the vault

```java
Path home = Path.of(System.getProperty("user.home"));
VaultGuard vault = VaultGuard.gocryptfs(home.resolve("eigenwallet-vault"));

taker.withVault(vault);                       // every swap CLI command checks its data dir first
api.requireVault(vault,                       // placing orders checks these dirs
        home.resolve(".local/share/xmr-btc-swap"),
        home.resolve("eigenwallet-mainnet/taker-data"));
```

With the vault locked, or a key directory outside it, these calls throw an `EigenwalletException` before anything is started or stored.

## Backup

- **Ciphertext:** copy `~/.eigenwallet-vault.enc` as it is, to a USB stick or the NAS. It is encrypted, including `gocryptfs.conf`.
- **Password or master key:** you need one of them to open the copy.
- **Test once:** check that you can restore. Mount the copy somewhere else with `gocryptfs <copy> <empty dir>`.

## Calling the ASB RPC from the terminal: `asb-rpc`

`asb-rpc` calls one ASB JSON-RPC method and says plainly what went wrong if it fails. Messages are in Dutch.

```bash
install -m 700 deploy/asb-rpc ~/bin/
asb-rpc                     # XMR deposit address (monero_address)
asb-rpc monero_balance
asb-rpc get_current_quote
asb-rpc get_swaps
```

- Password: taken from `ASB_RPC_PASSWORD` if set, otherwise asked for without echo. The script allows 3 attempts. This is the RPC password from `gen-rpc-auth`, not the vault password.
- The password goes to curl on stdin, so it does not show up in `ps`.
- Exit codes: 0 ok, 2 usage, 3 ASB not reachable or time-out, 4 password refused, 5 unexpected reply, 6 RPC error (e.g. unknown method).
- `ASB_RPC_URL` overrides the default `http://127.0.0.1:9944`.
