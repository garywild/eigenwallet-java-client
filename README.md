# eigenwallet Java Client

A Java library for running an [eigenwallet](https://github.com/eigenwallet/core) maker (the `asb` daemon) from your own code. It has two layers:

- **`AsbRpcClient`**: a client for the ASB's JSON-RPC API (quote, balances, swaps, withdraw, and so on).
- **`EigenwalletTradingApi`**: limit orders on top of the ASB, with `sellXmr` / `buyBtc`, `cancel`, `getOpenOrders` and `getOrder`.

It is written against eigenwallet **5.2.0** (December 2026). The RPC method names and payloads come from `swap-controller-api/src/lib.rs`, and the config keys from `swap-env/src/config.rs`.

## What eigenwallet can and cannot do

eigenwallet has no order book. Instead, a maker (ASB) offers XMR for BTC at one quote:

```
price = reference XMR/BTC price from public exchanges × (1 + ask_spread)
single swap size between min_buy_btc and max_buy_btc
```

This library turns that quote into limit orders. Some limits come from the protocol itself:

| You want | Possible? | How |
|---|---|---|
| Sell XMR / buy BTC (limit) | ✅ | `sellXmr(xmr, limit)` or `buyBtc(btc, limit)` |
| Buy XMR / sell BTC | ❌ | The ASB only ever *sells* XMR. The `swap` CLI lost `buy-xmr` in 3.4.1, so starting a swap as taker only works in the GUI. `buyXmr` / `sellBtc` throw `UnsupportedOperationException`. |
| Cancel | ✅ | Stops quoting (max swap size 0). Swaps that have already started run to the end. |
| Open orders | ✅ | Kept by this library in a JSON file and matched against the ASB's swaps. |
| Several orders at once | ❌ | One ASB has one quote. |

**Every change restarts the ASB.** The ASB reads `min_buy_btc`, `max_buy_btc` and `ask_spread` only on start; no RPC call can change them. During a restart, takers can't reach the ASB for a few minutes (Tor and rendezvous registration). Running swaps are resumed. For this reason, repricing is throttled:

- The quote is aimed at `limit × (1 + spreadBuffer)` (0.3% by default), so small market moves don't push it below your limit.
- If the quote drops **below your limit**, or the max swap size is larger than what is left of the order, the ASB is reconfigured immediately.
- If the quote is just too high (more than `repriceTolerance` = 0.5% above target), the ASB is reconfigured at most once every `minRestartInterval` (15 min).
- If the market is above your limit, `ask_spread` becomes 0 and you sell at market price.

**Overfill risk:** the ASB does not know your order size. If two takers start a swap at the same moment, together they can take up to one swap more than what was left of the order. To limit this, keep the max swap size small, or keep only the XMR you want to sell in the ASB wallet.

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

Options (swap size defaults, buffer, tolerance, restart interval) are set with `TradingOptions.defaults().with…(…)`. See also `src/test/java/eigenwallet/client/Example.java`.

### Order life cycle

`NEW` → `OPEN` → `COMPLETING` (target reached, swaps still running) → `FILLED`. `cancel` → `CANCELLED`; swaps that are still running keep being counted. A swap counts as filled once the ASB reports it as complete with BTC redeemed (or the taker punished). Aborted or refunded swaps don't count, and their amount becomes available to the order again.

### Taker side

`TakerCli` wraps the `swap` CLI for swaps you started in the GUI: `history`, `resume`, `cancelAndRefund`, `balance`, `withdrawBtc`. It cannot start a swap. Don't use it while the GUI has the same data directory open.

## Build

Requirements: Java 17+ and Maven 3.8+.

```
mvn package
```

The tests run against an in-process fake ASB (a real HTTP JSON-RPC server), so they don't need a node. Test against an ASB on testnet before using real funds.

## License

AGPL-3.0
