# Patched `swap` CLI: non-interactive `buy-xmr` and `list-sellers`

eigenwallet removed `buy-xmr` and `list-sellers` from its CLI in 3.4.1. The code for both is still in the `swap` library, but only the GUI uses it. `eigenwallet-5.2.0-buy-xmr.patch` brings both commands back without the GUI. It only touches `swap/src/cli/command.rs` and `swap/src/cli/api/request.rs`.

## `list-sellers`: the offers of all makers

```
swap [--testnet] [-d <data-dir>] --json list-sellers \
    [--duration-seconds 90]       # how long to keep discovering makers
    [--rendezvous-point <multiaddr> ...]   # default: eigenwallet's rendezvous points
    [--electrum-rpc <url> ...] [--monero-node-address <url>] [--enable-tor]
```

It finds makers through the rendezvous points, the same way the GUI does, and asks each one for its quote. Every time the set of quotes changes, it prints one JSON line:

```json
{"sellers":[{"peer_id":"12D3KooW...","multiaddr":"/onion3/...","version":"5.2.0",
  "price_sat":400000,"min_quantity_sat":50000,"max_quantity_sat":5000000,"has_reserve_proof":true}]}
```

- `price_sat` is the price in satoshis per 1 XMR.
- `min_quantity_sat` / `max_quantity_sat` is the swap size range in satoshis. A maximum of 0 means the maker offers nothing right now.
- `has_reserve_proof` means the maker proved it holds the XMR.

The last line is the most complete. In Java: `TakerCli.listSellers(Duration.ofSeconds(90))`.

## `buy-xmr`

```
swap [--testnet] [-d <data-dir>] --json buy-xmr \
    --receive-address <xmr address> \
    --max-price 0.0042            # highest price, BTC per XMR
    [--max-btc 0.01]              # lock at most this much BTC (default: whole spendable balance)
    [--change-address <btc address>]
    [--seller-peer-id <peer id>]  # only this maker
    [--rendezvous-point <multiaddr> ...]   # default: eigenwallet's rendezvous points
    [--max-offer-difference-percent 1]
    [--electrum-rpc <url> ...] [--monero-node-address <url>] [--enable-tor] [--apollo]
```

What it does:

1. Discovers makers through the rendezvous points.
2. Logs `deposit_address`. Send BTC there, unless the CLI's internal wallet already has enough.
3. As soon as there is BTC and a maker with a price at or below `--max-price`, it swaps with the **cheapest** such maker. It locks `min(balance, --max-btc, the maker's max)`. Any rest stays in the internal wallet.
4. It runs the swap to the end and logs `Swap completed` with the final state (`xmr is redeemed` on success).

What the patch changes:

- **Maker selection:** `buy_xmr` is split into `buy_xmr_with_auto_approval`. With `AutoBuy` rules set, a maker is approved by price and quantity instead of by a GUI dialog. The GUI path is unchanged.
- **Amount cap:** `--max-btc` caps the amount that is locked.
- **Extra log lines:** the deposit address (`Waiting for Bitcoin…`), the chosen maker (`Selected maker`, `Swap starting` with `btc_lock_amount_sat` / `price_sat`) and `Swap completed` are now logged at INFO level.
- **`swap history`:** now prints the swap list as JSON.
- **`list-sellers`:** new command, see above.

## Get the binary

**GitHub Actions:** the `Build patched swap CLI (buy-xmr)` workflow in this repository builds it for x86_64 Linux on every change in `taker/`. Download it from the run's artifacts.

**Build it yourself** (Ubuntu, Rust 1.92):

```bash
sudo apt-get install -y autoconf build-essential pkg-config libtool ccache make cmake gcc g++ git curl \
    lbzip2 gperf libgtk-3-dev libappindicator3-dev librsvg2-dev libwebkit2gtk-4.1-dev libjavascriptcoregtk-4.1-dev
git clone --recursive --branch 5.2.0 https://github.com/eigenwallet/core.git eigenwallet
cd eigenwallet
git apply /path/to/eigenwallet-java-client/taker/eigenwallet-5.2.0-buy-xmr.patch
cargo build --release -p swap --bin swap      # binary: target/release/swap
```

The first build compiles Monero from source and takes a while.

## Notes

- **Data directory:** the CLI and the GUI use the same data directory. Don't run both at the same time, or give the CLI its own data directory with `-d`.
- **Testnet first:** use `--testnet`. Makers on testnet are rare, so you may need to run your own ASB on testnet.
- **Patch version:** the patch is written for tag `5.2.0`. For a newer eigenwallet it may need small adjustments.
