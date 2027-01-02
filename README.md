# eigenwallet Java Client

A Java library for running an [eigenwallet](https://github.com/eigenwallet/core) maker (the `asb` daemon) from your own code. It has two layers:

- **`AsbRpcClient`**: a client for the ASB's JSON-RPC API (quote, balances, swaps, withdraw, and so on).
- **`EigenwalletTradingApi`**: limit orders in both directions, with `sellXmrExact` / `sellXmr` / `buyBtc` (maker side, through your ASB), `buyXmr` / `sellBtc` (taker side, through a patched `swap` CLI), `cancel`, `getOpenOrders` and `getOrder`.
- **`AsbHealth`**: one check of everything that decides whether takers can trade with your ASB.
- **`RpcPassword`**: gets the RPC password from a file, the environment, a dialog or the terminal, so it never sits in your code.

Ready-to-run programs are in [`examples/`](examples/README.md); scripts for the vault, backups and the terminal are in [`deploy/`](deploy/README.md).

It is written against eigenwallet **5.2.0** (December 2026). The RPC method names and payloads come from `swap-controller-api/src/lib.rs`, and the config keys from `swap-env/src/config.rs`.

## How it works

eigenwallet has no order book. There are two roles:

- **Maker (ASB).** Always sells XMR for BTC, at one quote:
  ```
  price = reference XMR/BTC price from public exchanges × (1 + ask_spread)
  single swap size between min_buy_btc and max_buy_btc
  ```
- **Taker (`swap` CLI / GUI).** Always buys XMR with BTC from a maker of its choice.

This library builds limit orders on both:

| You want | Side | How |
|---|---|---|
| Sell an exact amount of XMR | maker (your ASB) | `sellXmrExact(xmr, limit)`. Sells at the market price, never below your limit; the BTC target follows the price. |
| Sell XMR / buy BTC, sized in BTC | maker (your ASB) | `sellXmr(xmr, limit)` (target `xmr × limit` BTC) / `buyBtc(btc, limit)`. When the market is above your limit you get that BTC for *less* XMR. |
| Buy XMR / sell BTC | taker (patched CLI) | `buyXmr(xmr, limit)` / `sellBtc(btc, limit)`. Runs `swap buy-xmr`, which takes the cheapest maker at or below your limit. |
| Cancel | both | Maker: stops quoting. Taker: stops the CLI, as long as no maker has been chosen yet. |
| Open orders | both | Kept in a JSON file, matched against the ASB's swaps and the CLI's log. |
| Market offers of all makers | taker (patched CLI) | `TakerCli.listSellers(Duration.ofSeconds(90))` returns every maker's price and swap size range, cheapest first. |

**Buying and listing makers need a patched CLI.** eigenwallet removed `buy-xmr` and `list-sellers` from its CLI in 3.4.1; since then only the GUI can do these. [`taker/`](taker/README.md) has a small patch for eigenwallet 5.2.0 that brings it back without the GUI, and a GitHub Actions workflow that builds it.

Rules per side:

- **One open order per side.** One ASB has one quote, and the swap CLI locks its data directory.
- **A buy can only be cancelled before a maker is chosen.** After that the swap runs to the end. If it gets stuck, use `refund(orderId)` once the cancel timelock has expired, or `resume(orderId)` if your program was restarted mid-swap.

### Sell orders (maker)

**Every change restarts the ASB.** The ASB reads `min_buy_btc`, `max_buy_btc` and `ask_spread` only on start; no RPC call can change them. During a restart, takers can't reach the ASB for a few minutes (Tor and rendezvous registration). Running swaps are resumed. For this reason, repricing is throttled:

- The quote is aimed at `limit × (1 + spreadBuffer)` (0.3% by default), so small market moves don't push it below your limit.
- If the quote drops **below your limit**, or the max swap size is larger than what is left of the order, the ASB is reconfigured immediately.
- If the quote is just too high (more than `repriceTolerance` = 0.5% above target), the ASB is reconfigured at most once every `minRestartInterval` (15 min).
- If the market is above your limit, `ask_spread` becomes 0 and you sell at market price.

**After a restart** the API waits until the ASB can quote again (its Monero wallet needs a moment to sync; up to `restartWaitTimeout`). A restart is postponed while a swap is between its start and the taker's BTC lock (up to `maxRestartDeferral`, 5 min): the ASB would resume it, but there is no need to take the risk.

**Net proceeds:** to collect the BTC of a swap the ASB pays a Bitcoin fee (`btc_redeem_fee`). `Order.getFilledNetBtc()` and `getNetAveragePrice()` show what you actually received; `toString()` prints both.

**Overfill risk:** the ASB does not know your order size. If two takers start a swap at the same moment, together they can take up to one swap more than what was left of the order. To limit this, keep the max swap size small, or keep only the XMR you want to sell in the ASB wallet.

## Key storage

The ASB and the `swap` CLI keep `seed.pem` and their wallets **unencrypted** on disk. Whoever has a copy of `seed.pem` can take the funds. [`deploy/`](deploy/README.md) has scripts that move these directories into an encrypted gocryptfs vault that you unlock after each reboot. `VaultGuard` makes the Java API refuse to trade while the vault is locked or the keys are outside it.

## Setup

1. **Run an ASB.** Without Docker: run the `asb` binary as a systemd user service with its keys in an encrypted vault, as described in [`deploy/README.md`](deploy/README.md); the [`examples/`](examples/README.md) use that layout. With Docker: eigenwallet's `orchestrator` sets up bitcoind, electrs, monerod and the asb. Generate the RPC password file with `orchestrator gen-rpc-auth`. Start on **testnet**.

2. **Expose the RPC port to the host.** The orchestrator's compose file does not publish port 9944. Add a `docker-compose.override.yml` next to `docker-compose.yml`:
   ```yaml
   services:
     asb:
       ports:
         - '127.0.0.1:9944:9944'
   ```
   Then run `docker compose up -d`.

3. **Point the library at it:**
   - RPC: `http://127.0.0.1:9944` plus the password you chose (not the hashed file).
   - Config: the orchestrator puts `config.toml` next to `docker-compose.yml`. Without Docker it is at `~/.config/xmr-btc-swap/asb/{mainnet,testnet}/config.toml`.
   - Restart: `docker compose -f …/docker-compose.yml restart asb`, or your systemd unit.

   The user running your Java program needs write access to `config.toml` and permission to run the restart command.

## Usage

```java
// password from ASB_RPC_PASSWORD_FILE or ASB_RPC_PASSWORD, else a dialog (Eclipse) or a terminal prompt
AsbRpcClient rpc = RpcPassword.connect(URI.create("http://127.0.0.1:9944"));
AsbConfigFile config = new AsbConfigFile(Path.of("/opt/eigenwallet/config.toml"));
AsbRestarter restarter = AsbRestarter.command(
        List.of("docker", "compose", "-f", "/opt/eigenwallet/docker-compose.yml", "restart", "asb"));
OrderStore store = new OrderStore(Path.of("eigenwallet-orders.json"));

try (EigenwalletTradingApi api = new EigenwalletTradingApi(rpc, config, restarter, store)) {
    api.addListener(order -> System.out.println(order));
    api.start(Duration.ofSeconds(30));             // sync fills and prices in the background

    // Sell exactly 0.5 XMR at the market price, never below 0.0042 BTC/XMR, single swaps 0.001–0.01 BTC
    Order order = api.sellXmrExact(new BigDecimal("0.5"), new BigDecimal("0.0042"),
                                   new BigDecimal("0.001"), new BigDecimal("0.01"));
    // or sized in BTC: receive 0.0021 BTC, at 0.0042 BTC/XMR or better
    // api.buyBtc(new BigDecimal("0.0021"), new BigDecimal("0.0042"));

    List<Order> open = api.getOpenOrders();
    api.cancel(order.getId());

    // Plain RPC is always available
    BigDecimal xmr = rpc.moneroBalanceXmr();
    BigDecimal btc = rpc.bitcoinBalanceBtc();       // syncs the ASB's Bitcoin wallet first
    List<AsbRpcClient.Swap> swaps = rpc.getSwaps();
}
```

### Health check

```java
AsbHealth health = AsbHealth.check(rpc, "5.2.0");   // the version you run; null skips the version check
System.out.print(health.report());
```

It reports: reachable, peer id, quote, balances, rendezvous registrations, the Tor onion service, addresses, connections, running swaps, and whether a newer eigenwallet release exists. `problems()` lists what needs attention (for example "not registered at any rendezvous point", or an onion service that is down while the ASB has only an onion address); `notes()` lists what is fine but worth knowing.

### Watchdog

A running ASB can get stuck: it stays up, but stops answering quote requests (for example when a public Monero node or Electrum server stops answering). Takers then see no offer. `AsbWatchdog` notices and restarts it:

```java
AsbRestarter restarter = AsbRestarter.command(List.of("systemctl", "--user", "restart", "asb"));
try (AsbWatchdog watchdog = new AsbWatchdog(rpc, restarter).start()) {   // checks every 2 minutes
    ...
}
```

It only restarts after three quote requests in a row timed out, never while a swap is running, and at most once per 15 minutes. It also restarts an ASB whose Tor onion service stays unreachable for 30 minutes while it has no other address (at most once an hour), because then no taker can reach it. "Wallet is not synchronized" (catching up after a start), a wrong password or an ASB that is not running are left alone. It only works while your program runs.

### Errors

Everything throws `EigenwalletException`. `getReason()` tells what kind:

| Reason | Meaning |
|---|---|
| `UNREACHABLE` | Nothing answers on the RPC port: the ASB is not running, or the vault is locked. Temporary. |
| `NOT_READY` | The ASB runs but cannot answer yet, for example "Wallet is not synchronized" right after a start. Temporary. |
| `UNAUTHORIZED` | Wrong RPC password. |
| `RPC_ERROR` | Any other error from the ASB. |

`isTemporary()` is true for the first two. The background sync logs those in one line and retries; only when they keep coming back does it log the full stack trace. An order's message (`Order.getMessage()`) shows the last problem and is cleared once things work again.

### Buying XMR (taker)

```java
TakerCli taker = new TakerCli(Path.of("/opt/eigenwallet/swap-patched"), false, null,
        List.of("tcp://127.0.0.1:50001"));                  // your electrs, or List.of() for public servers
api.withTaker(taker, "4YourMoneroAddress...");               // or EigenwalletTradingApi.takerOnly(...)

Order buy = api.buyXmr(new BigDecimal("1"), new BigDecimal("0.0042"));  // spend at most 0.0042 BTC
// once it appears, send the BTC to buy.getDepositAddress() (re-read with api.getOrder(buy.getId()))
// status: OPEN (waiting for BTC/maker) -> COMPLETING (swap running) -> FILLED or FAILED

api.cancel(buy.getId());       // only while still OPEN
// api.sellBtc(new BigDecimal("0.01"), new BigDecimal("0.0042"));  // same trade, sized in BTC
```

Options (swap size defaults, buffer, tolerance, restart interval) are set with `TradingOptions.defaults().with…(…)`. See also `src/test/java/eigenwallet/client/Example.java`.

### Order life cycle

**Sell (maker):** `NEW` → `OPEN` → `COMPLETING` (target reached, swaps still running) → `FILLED`.
- `cancel` → `CANCELLED`. Swaps that are still running keep being counted.
- A swap counts as filled once the ASB reports it as complete with BTC redeemed (or the taker punished).
- Aborted or refunded swaps don't count, and their amount becomes available to the order again.

**Buy (taker):** `OPEN` (waiting for BTC and a maker) → `COMPLETING` (swap running) → `FILLED`, or `FAILED` if the swap ended refunded.
- `cancel` while `OPEN` → `CANCELLED`. The BTC stays in the CLI's internal wallet; take it out with `TakerCli.withdrawBtc`.
- The filled XMR amount is computed from the locked BTC and the maker's price.

### TakerCli directly

`TakerCli.startBuyXmr(...)` returns a `BuyXmrProcess` that reports stage, deposit address, chosen maker, locked amount and final state. `history`/`historyEntries`, `resume`, `cancelAndRefund`, `balance` and `withdrawBtc` are there too. Don't use the CLI while the GUI has the same data directory open.

## Changes

**0.4.0**
- `FixedPriceFeed`: sell at one fixed price. The ASB takes its rate from your program (127.0.0.1:9955, served as its HTX feed) instead of the market; `configure(config.toml)` sets that up once. `EigenwalletTradingApi.withFixedPrice(feed)`: a sell order then quotes exactly its limit price with `ask_spread` 0, never reprices, and cancelling or filling pauses the feed instead of restarting the ASB. Paused or stopped means no price, so the ASB sells nothing; it never falls back to the market price.
- `deploy/fixed-price` (the Python version) is gone.
- `EigenwalletTradingApi.setMinSwap(orderId, minSwapBtc)`: change the smallest swap of an open sell order (for example to keep fees below a percentage when Bitcoin fees rise); restarts the ASB only when its swap sizes change.
- Reachability by takers actually connecting: `AsbRpcClient.takerConnections()` (connections minus rendezvous points). `AsbWatchdog` counts the ASB as unreachable only when Tor says so *and* no taker connected in the last 15 minutes, so a flapping Tor status no longer warns or restarts needlessly. `offers-page` and `market-offers` show takers connected instead of `Computed quote` counts, which included your own programs' requests.

**0.3.1**
- `AsbWatchdog` also restarts the ASB when it can only be reached over Tor and its onion service has been unreachable for 30 minutes (no swap running, at most once an hour). `withOnionCheck(...)` changes or turns off this check.
- `deploy/tor-refresh` and a troubleshooting section in `deploy/README.md` for an ASB that takers cannot find.

**0.3.0**
- `AsbWatchdog`: restarts the ASB when it keeps running but stops answering quote requests (three timeouts in a row, no swap running, at most once per 15 minutes). It leaves a syncing, stopped or locked ASB alone.

**0.2.2**
- Placing a sell order right after the ASB (re)started waits until the ASB can quote (at most `restartWaitTimeout`, 5 min) instead of failing the order.
- An RPC call that times out (the ASB runs but is busy, typically syncing its wallets after a start) is `NOT_READY`, so it is retried quietly.

**0.2.1**
- `TakerCli` stops with "Is the vault locked? Run eigenwallet-unlock" when its data dir is a link into a locked vault, instead of the CLI's "Error reading the log directory/files … File exists (os error 17)". Also without `withVault(...)`.

**0.2.0**
- `sellXmrExact`: sell an exact XMR amount at the market price, never below the limit.
- Net proceeds after the redeem fee on orders; amounts printed without exponent (`0.00000000`, not `0E-8`).
- `RpcPassword`, `AsbHealth`, `moneroBalanceXmr()`, `bitcoinBalanceBtc()`.
- `EigenwalletException.getReason()`; temporary errors are logged in one line; stale order messages are cleared.
- After a restart, wait until the ASB can quote; postpone a restart while a swap waits for the taker's BTC lock.
- `TradingOptions` has a new field `maxRestartDeferral` (code that calls its constructor directly must add it).
- `examples/` and new scripts in `deploy/`: `asb-login`, `market-offers`, `vault-backup.sh`; `eigenwallet-lock` checks the ASB's swaps.

## Build

Requirements: Java 17+ and Maven 3.8+.

```
mvn package
```

The tests run against an in-process fake ASB (a real HTTP JSON-RPC server), so they don't need a node. Test against an ASB on testnet before using real funds.

## License

AGPL-3.0
