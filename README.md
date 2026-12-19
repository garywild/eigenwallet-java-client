# eigenwallet Java Client

A Java library for running an [eigenwallet](https://github.com/eigenwallet/core) maker (the `asb` daemon) from your own code. It has two layers:

- **`AsbRpcClient`**: a client for the ASB's JSON-RPC API (quote, balances, swaps, withdraw, and so on).
- **`EigenwalletTradingApi`**: limit orders in both directions, with `sellXmr` / `buyBtc` (maker side, through your ASB), `buyXmr` / `sellBtc` (taker side, through a patched `swap` CLI), `cancel`, `getOpenOrders` and `getOrder`.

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
| Sell XMR / buy BTC | maker (your ASB) | `sellXmr(xmr, limit)` / `buyBtc(btc, limit)`. The ASB's quote is set to your limit. |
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

**Overfill risk:** the ASB does not know your order size. If two takers start a swap at the same moment, together they can take up to one swap more than what was left of the order. To limit this, keep the max swap size small, or keep only the XMR you want to sell in the ASB wallet.

## Key storage

The ASB and the `swap` CLI keep `seed.pem` and their wallets **unencrypted** on disk. Whoever has a copy of `seed.pem` can take the funds. [`deploy/`](deploy/README.md) has scripts that move these directories into an encrypted gocryptfs vault that you unlock after each reboot. `VaultGuard` makes the Java API refuse to trade while the vault is locked or the keys are outside it.

## Setup

1. **Run an ASB.** The easiest way is eigenwallet's `orchestrator`, which sets up bitcoind, electrs, monerod and the asb in Docker. Generate the RPC password file with `orchestrator gen-rpc-auth`. Start on **testnet**.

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
AsbRpcClient rpc = new AsbRpcClient(URI.create("http://127.0.0.1:9944"), password);
AsbConfigFile config = new AsbConfigFile(Path.of("/opt/eigenwallet/config.toml"));
AsbRestarter restarter = AsbRestarter.command(
        List.of("docker", "compose", "-f", "/opt/eigenwallet/docker-compose.yml", "restart", "asb"));
OrderStore store = new OrderStore(Path.of("eigenwallet-orders.json"));

try (EigenwalletTradingApi api = new EigenwalletTradingApi(rpc, config, restarter, store)) {
    api.addListener(order -> System.out.println(order));
    api.start(Duration.ofSeconds(30));             // sync fills and prices in the background

    // Sell 0.5 XMR at 0.0042 BTC/XMR or better, single swaps 0.001–0.01 BTC
    Order order = api.sellXmr(new BigDecimal("0.5"), new BigDecimal("0.0042"),
                              new BigDecimal("0.001"), new BigDecimal("0.01"));
    // or the same trade expressed in BTC:
    // api.buyBtc(new BigDecimal("0.0021"), new BigDecimal("0.0042"));

    List<Order> open = api.getOpenOrders();
    api.cancel(order.getId());

    // Plain RPC is always available
    long xmr = rpc.moneroBalancePico();
    List<AsbRpcClient.Swap> swaps = rpc.getSwaps();
}
```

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

## Build

Requirements: Java 17+ and Maven 3.8+.

```
mvn package
```

The tests run against an in-process fake ASB (a real HTTP JSON-RPC server), so they don't need a node. Test against an ASB on testnet before using real funds.

## License

AGPL-3.0
