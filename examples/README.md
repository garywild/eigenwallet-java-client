# Example programs

Small programs for an ASB set up as in [`deploy/README.md`](../deploy/README.md): the ASB runs as a systemd user service, its keys are in a gocryptfs vault, and the patched `swap` CLI is in `~/eigenwallet-mainnet/taker`. The paths are in [`Setup.java`](eigenwallet/examples/Setup.java); change them there if yours differ.

| Program | What it does |
|---|---|
| `Health` | Everything that decides whether takers can trade with your ASB, and whether a newer eigenwallet exists. |
| `OpenOrders` | Your orders, the current quote and unfinished swaps. Changes nothing. |
| `SellXmr` | Sells exactly 0.2 XMR, never below 0.0077 BTC/XMR (arguments: `<xmr> <limit>`). Keep it running while the order is open. |
| `ResumeOrders` | Picks up open orders again after your program or computer was restarted. |
| `CancelOrder` | Cancels all open sell orders (the ASB stops quoting). |
| `MarketOffers` | All makers that takers see, cheapest first, with your own ASB marked. Takes about two minutes. |
| `ShowBackup` | Prints the seeds to copy onto paper. |
| `WithdrawBtc` | Sends BTC from the ASB to your own wallet (arguments: `<address> [amount]`; asks you to confirm). |
| `RedeemAddress` | Shows or sets where future swaps pay their BTC (arguments: none, `<address>` or `clear`). |

**RPC password:** the programs ask for it in a dialog (Eclipse) or in the terminal. They also take it from `ASB_RPC_PASSWORD` (for example after `. ~/bin/asb-login`) or from a file named in `ASB_RPC_PASSWORD_FILE`. Never write it in the code.

**Orders** are kept in `~/eigenwallet-vault/orders.json`, inside the vault, because they hold swap ids and addresses. If you used `~/eigenwallet-mainnet/orders.json` before, move it once (with no program running):

```bash
mv ~/eigenwallet-mainnet/orders.json ~/eigenwallet-vault/orders.json
```

## Running them in Eclipse

1. Pull the repository and install the library into your local Maven repository: right-click the `eigenwallet-java-client` project > **Run As** > **Maven install** (or `mvn install` in its folder).
2. In your own project, set the dependency to the new version:
   ```xml
   <dependency>
       <groupId>io.github.garywild</groupId>
       <artifactId>eigenwallet-java-client</artifactId>
       <version>0.2.0</version>
   </dependency>
   ```
   Then right-click the project > **Maven** > **Update Project**.
3. Copy the folder `examples/eigenwallet` into your project's `src/main/java`. The programs are then in the package `eigenwallet.examples`. Right-click one > **Run As** > **Java Application**. Arguments go under **Run As** > **Run Configurations…** > **Arguments**.
