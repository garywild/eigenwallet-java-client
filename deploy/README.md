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
├── taker-data/                        swap CLI keys (TakerCli dataDir)
└── orders.json                        your orders (used by the programs in examples/)

~/.local/share/xmr-btc-swap        -> ~/eigenwallet-vault/xmr-btc-swap
~/eigenwallet-mainnet/taker-data   -> ~/eigenwallet-vault/taker-data
```

All paths can be changed with environment variables. See the top of `vault-init.sh`.

## Setup (once)

```bash
sudo apt install -y gocryptfs
cd /path/to/eigenwallet-java-client
mkdir -p ~/bin && install -m 700 deploy/eigenwallet-unlock deploy/eigenwallet-lock deploy/asb-rpc \
  deploy/asb-login deploy/market-offers deploy/vault-backup.sh deploy/tor-refresh deploy/offers-page ~/bin/
grep -q 'HOME/bin' ~/.bashrc || echo 'export PATH="$HOME/bin:$PATH"' >> ~/.bashrc   # then open a new terminal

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
| After a reboot | `eigenwallet-unlock`: asks for the vault password, starts the ASB and waits until it answers (`--no-asb` only unlocks) |
| Before using `asb-rpc` or `market-offers` | `. ~/bin/asb-login` (with the dot): asks for the RPC password once, checks it, and keeps it for this terminal |
| Before shutting down or leaving the machine | `eigenwallet-lock` |

`eigenwallet-lock` refuses while a swap CLI process (buy-xmr / resume) is running, or while the ASB has unfinished swaps (it asks the ASB with `asb-rpc`). `--force` locks anyway after you type `FORCE`: the ASB must then be back well within about 5 hours, and the keys of the running swap exist only in the vault.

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

The paper seeds cover the wallets, **not a running swap**: the ASB makes its half of each swap's Monero key at random and keeps it only in its database. So back up the vault itself, regularly.

`vault-backup.sh` copies the encrypted vault to a folder, for example a mounted NAS share:

```bash
vault-backup.sh /path/to/nas/eigenwallet-backups
```

- It copies **ciphertext only**: useless without the vault password or the master key, so a NAS is a fine place for it.
- Files the ASB writes during the copy are copied again until the copy matches. Exit code 3 means a file kept changing; run it again.
- Next to the vault it copies `config.toml`, `rpc-auth` (a hash) and `asb.service`, which you need to set things up again. No keys.
- Each run makes a new folder `eigenwallet-vault-<date-time>`; the newest 48 are kept (`BACKUP_KEEP`).

**Every hour, automatically:**

```bash
mkdir -p ~/.config/eigenwallet
echo 'BACKUP_DIR=/path/to/nas/eigenwallet-backups' > ~/.config/eigenwallet/backup.env
cp deploy/vault-backup.service deploy/vault-backup.timer ~/.config/systemd/user/
systemctl --user daemon-reload
systemctl --user enable --now vault-backup.timer
systemctl --user list-timers vault-backup.timer      # next run
journalctl --user -u vault-backup -n 5               # last result
```

The target must be mounted when the timer runs. A share opened in the file manager (`/run/user/1000/gvfs/...`) only exists while you are logged in; a permanent mount (`/etc/fstab` with cifs or nfs) also works without a login.

**Restore:** stop the ASB, lock the vault, and copy the `vault` folder of a backup back to `~/.eigenwallet-vault.enc`. To only look inside: `gocryptfs <backup>/vault <empty dir>`. Test this once.

## Market offers in the terminal: `market-offers`

```bash
market-offers        # searches 120 seconds
market-offers 60
```

Lists every maker that takers can see, cheapest first, with `<== JIJ` behind your own ASB. If your ASB is missing, it says so. It uses the patched swap CLI over Tor (like the eigenwallet app), so the vault must be unlocked. Messages are in Dutch.

## All offers on one page: `offers-page`

Writes `~/eigenwallet-mainnet/offers/index.html` (and `offers.json`): every maker with price and limits, cheapest first, with your own ASB in it and whether takers can reach it. Your own row comes straight from your ASB over RPC, because a search from the same machine often does not find it. Open the page in a browser (`file:///home/<you>/eigenwallet-mainnet/offers/index.html`); it reloads itself every minute. Messages are in Dutch.

Every 10 minutes, automatically:

```bash
# the RPC password in a file inside the vault, so the timer can read it only while the vault is unlocked
( umask 077; read -r -s -p "RPC password: " pw; echo; printf '%s\n' "$pw" > ~/eigenwallet-vault/rpc-password )
cp deploy/offers-page.service deploy/offers-page.timer ~/.config/systemd/user/
systemctl --user daemon-reload
systemctl --user enable --now offers-page.timer
```

With the vault locked the page says so. While a purchase (`buy-xmr`) runs, a round is skipped, because two swap CLIs must not use the same data at the same time. Whoever can read files as your user while the vault is unlocked can also read that password file; the same holds for the keys in the vault.

## Calling the ASB RPC from the terminal: `asb-rpc`

`asb-rpc` calls one ASB JSON-RPC method and says plainly what went wrong if it fails. Messages are in Dutch.

```bash
install -m 700 deploy/asb-rpc ~/bin/
asb-rpc                     # XMR deposit address (monero_address)
asb-rpc monero_balance
asb-rpc get_current_quote
asb-rpc get_swaps
```

- Password: taken from `ASB_RPC_PASSWORD` if set (`. ~/bin/asb-login` sets it), else from the file named in `ASB_RPC_PASSWORD_FILE`, otherwise asked for without echo. The script allows 3 attempts. This is the RPC password from `gen-rpc-auth`, not the vault password.
- The password goes to curl on stdin, so it does not show up in `ps`.
- Exit codes: 0 ok, 2 usage, 3 ASB not reachable or time-out, 4 password refused, 5 unexpected reply, 6 RPC error (e.g. unknown method).
- `ASB_RPC_URL` overrides the default `http://127.0.0.1:9944`.

## Troubleshooting: takers cannot find your ASB

Your ASB is registered at the rendezvous points, but `market-offers` (or the eigenwallet app) does not list it, not even with "geen voorraad". Check its Tor onion service:

```bash
asb-rpc onion_service_status | jq '{state, reachable}'
```

| State | Meaning |
|---|---|
| `Running`, reachable `true` | Fine. |
| `DegradedReachable`, reachable `true` | The onion descriptor was published on *some* Tor directory servers. Some takers find you, others do not. |
| `DegradedUnreachable`, reachable `false` | The descriptor could not be published anywhere (`DescriptorUpload … Timeout`). With only an onion address, **nobody** can reach your ASB. |

Fixes, in this order:

1. **`tor-refresh`**: checks that no swap runs, stops the ASB, moves only `tor/cache` aside (the keys of your onion address in `tor/state` stay, so the address does not change), starts the ASB and shows the onion status every 30 seconds for up to 15 minutes. Messages are in Dutch.
2. **Let it be fixed automatically**: `AsbWatchdog` (in the Java programs) restarts the ASB when the onion service has been unreachable for 30 minutes and no swap runs, at most once an hour.
3. **A second route that does not show your home IP**: a VPN with port forwarding, or a small VPS that forwards TCP 9939 to your machine over WireGuard. Announce that address in `config.toml` under `[network]` with `external_addresses = ["/dns4/<name>/tcp/9939"]`. (Forwarding port 9939 in your own router also works, but then your home IP is public as a maker's address.)

**What the outside world sees:** your own `market-offers` runs on the same machine as the ASB, and reaching your own onion service from there often fails, so it may not list you even when takers do. Better signs:

```bash
asb-rpc onion_service_status | jq '{state, reachable}'
journalctl --user -u asb --since "-10 min" -o cat | grep -c "Computed quote"
```

The ASB only computes a quote when someone asks for one (and keeps it for about 30 seconds), so regular `Computed quote` lines while none of your own programs run mean takers reach you: roughly 15 or more in 10 minutes. `bid-quote` lines in the log are *failed* quote requests only; successful ones are not logged. `market-offers` prints this check itself when it does not find your ASB. To be completely sure, open the eigenwallet app on a phone over mobile data.

Other things worth knowing:
- `Failed to make quote … Wallet is not synchronized` right after a start: the Monero wallet is catching up. Wait.
- `Computed quote` lines stop while the ASB keeps running: it hangs (often a public node or server that stopped answering). `AsbWatchdog` restarts it after three missed quotes; by hand: `systemctl --user restart asb`.

## Vaste prijs (fixed-price)

Standaard rekent de ASB met de marktprijs plus `ask_spread`. Wil je voor precies één prijs verkopen, laat de
ASB dan zijn koers uit `fixed-price` halen: een kleine server op 127.0.0.1:9955 die zich voordoet als de
HTX-bron en het getal uit `~/eigenwallet-mainnet/fixed-price.txt` teruggeeft.

```bash
cp deploy/fixed-price ~/bin/ && chmod +x ~/bin/fixed-price
cp deploy/fixed-price.service ~/.config/systemd/user/
echo 0.00814 > ~/eigenwallet-mainnet/fixed-price.txt
systemctl --user daemon-reload && systemctl --user enable --now fixed-price
```

In `config.toml` onder `[maker]`:

```toml
ask_spread = 0
price_ticker_source_kraken_enabled = false
price_ticker_source_bitfinex_enabled = false
price_ticker_source_hyperliquid_enabled = false
price_ticker_source_htx_enabled = true
price_ticker_rest_url_htx = "http://127.0.0.1:9955/market/detail/merged"
```

Dan `systemctl --user restart asb`. Een andere prijs: zet een ander getal in het bestand; de ASB neemt hem
binnen ongeveer 40 seconden over, zonder herstart. Let op: de ASB volgt de markt dan niet meer. Stijgt de markt
ver boven je prijs, dan verkoop je goedkoop. Is het bestand leeg of ongeldig, of draait fixed-price niet, dan
heeft de ASB na 10 minuten geen prijs en verkoopt hij niets. Terug naar de marktprijs: zet de bronnen weer op
`true`, haal de `price_ticker_rest_url_htx`-regel weg en herstart de ASB.
