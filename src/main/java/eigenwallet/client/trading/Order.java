package eigenwallet.client.trading;

import com.fasterxml.jackson.annotation.JsonIgnore;
import eigenwallet.client.Units;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;

/**
 * A limit order kept by {@link EigenwalletTradingApi}. eigenwallet itself has no orders; this object records what
 * you asked for and which ASB swaps were made for it.
 *
 * <p>Amounts are stored in satoshis and piconero. Prices are in satoshis per 1 XMR.
 */
public class Order {

    private UUID id;
    private OrderSide side;
    private OrderStatus status;
    private Instant createdAt;
    private Instant updatedAt;

    /** SELL_XMR: BTC to receive in total. BUY_XMR: most BTC to spend. */
    private long targetBtcSats;
    /** SELL_XMR: lowest acceptable price. BUY_XMR: highest acceptable price. Satoshis per XMR. */
    private long limitPriceSats;
    /** Smallest and largest single swap, in satoshis. */
    private long minSwapSats;
    private long maxSwapSats;

    /**
     * SELL_XMR placed with {@code sellXmrExact}: the XMR to sell in total, in piconero. The BTC target is then
     * recomputed from the market price on every sync. 0 for orders sized in BTC.
     */
    private long targetXmrPico;

    private long filledBtcSats;
    private long filledXmrPico;
    /** SELL_XMR: the ASB's Bitcoin fees for collecting the BTC of the filled swaps (redeem fees). */
    private long filledFeeSats;
    private long pendingBtcSats;
    private long pendingXmrPico;

    /** Swaps that already existed when the order went live; they never count toward it. */
    private Set<String> preexistingSwapIds = new LinkedHashSet<>();
    /** Swaps made while this order was live. */
    private List<String> swapIds = new ArrayList<>();

    /** Taker orders: the swap CLI's swap id, BTC deposit address and XMR receive address. */
    private String takerSwapId;
    private String depositAddress;
    private String receiveAddress;

    private String message;

    public Order() {
        // for Jackson
    }

    Order(UUID id, OrderSide side, long targetBtcSats, long limitPriceSats, long minSwapSats, long maxSwapSats,
          Instant now) {
        this.id = id;
        this.side = side;
        this.status = OrderStatus.NEW;
        this.targetBtcSats = targetBtcSats;
        this.limitPriceSats = limitPriceSats;
        this.minSwapSats = minSwapSats;
        this.maxSwapSats = maxSwapSats;
        this.createdAt = now;
        this.updatedAt = now;
    }

    // ---------------------------------------------------------------- derived

    /** BTC still to be sold for, not counting swaps in progress. */
    @JsonIgnore
    public long getRemainingBtcSats() {
        return Math.max(0, targetBtcSats - filledBtcSats - pendingBtcSats);
    }

    @JsonIgnore
    public boolean isOpen() {
        return status == OrderStatus.OPEN || status == OrderStatus.COMPLETING;
    }

    @JsonIgnore
    public BigDecimal getLimitPrice() {
        return Units.satsToBtc(limitPriceSats);
    }

    @JsonIgnore
    public BigDecimal getTargetBtc() {
        return Units.satsToBtc(targetBtcSats);
    }

    @JsonIgnore
    public BigDecimal getFilledBtc() {
        return Units.satsToBtc(filledBtcSats);
    }

    @JsonIgnore
    public BigDecimal getFilledXmr() {
        return Units.picoToXmr(filledXmrPico);
    }

    /** Average price of the filled part in BTC per XMR, or {@code null} when nothing is filled yet. */
    @JsonIgnore
    public BigDecimal getAveragePrice() {
        if (filledXmrPico == 0) {
            return null;
        }
        return getFilledBtc().divide(getFilledXmr(), 8, java.math.RoundingMode.HALF_UP);
    }

    /**
     * SELL_XMR: the BTC you actually received, after the ASB's Bitcoin fee for collecting it (the swap amount minus
     * the redeem fee). For BUY_XMR the same as {@link #getFilledBtc()}.
     */
    @JsonIgnore
    public BigDecimal getFilledNetBtc() {
        return Units.satsToBtc(filledBtcSats - filledFeeSats);
    }

    /** {@link #getAveragePrice()} after fees, or {@code null} when nothing is filled yet. */
    @JsonIgnore
    public BigDecimal getNetAveragePrice() {
        if (filledXmrPico == 0) {
            return null;
        }
        return getFilledNetBtc().divide(getFilledXmr(), 8, java.math.RoundingMode.HALF_UP);
    }

    /** {@code true} for a sell order with a fixed XMR amount ({@code sellXmrExact}). */
    @JsonIgnore
    public boolean isSizedInXmr() {
        return targetXmrPico > 0;
    }

    /** XMR still to sell for an order sized in XMR, not counting swaps in progress (piconero). */
    @JsonIgnore
    public long getRemainingXmrPico() {
        return Math.max(0, targetXmrPico - filledXmrPico - pendingXmrPico);
    }

    // ---------------------------------------------------------------- accessors

    public UUID getId() {
        return id;
    }

    public void setId(UUID id) {
        this.id = id;
    }

    public OrderSide getSide() {
        return side;
    }

    public void setSide(OrderSide side) {
        this.side = side;
    }

    public OrderStatus getStatus() {
        return status;
    }

    public void setStatus(OrderStatus status) {
        this.status = status;
    }

    public Instant getCreatedAt() {
        return createdAt;
    }

    public void setCreatedAt(Instant createdAt) {
        this.createdAt = createdAt;
    }

    public Instant getUpdatedAt() {
        return updatedAt;
    }

    public void setUpdatedAt(Instant updatedAt) {
        this.updatedAt = updatedAt;
    }

    public long getTargetBtcSats() {
        return targetBtcSats;
    }

    public void setTargetBtcSats(long targetBtcSats) {
        this.targetBtcSats = targetBtcSats;
    }

    public long getLimitPriceSats() {
        return limitPriceSats;
    }

    public void setLimitPriceSats(long limitPriceSats) {
        this.limitPriceSats = limitPriceSats;
    }

    public long getMinSwapSats() {
        return minSwapSats;
    }

    public void setMinSwapSats(long minSwapSats) {
        this.minSwapSats = minSwapSats;
    }

    public long getMaxSwapSats() {
        return maxSwapSats;
    }

    public void setMaxSwapSats(long maxSwapSats) {
        this.maxSwapSats = maxSwapSats;
    }

    public long getFilledBtcSats() {
        return filledBtcSats;
    }

    public void setFilledBtcSats(long filledBtcSats) {
        this.filledBtcSats = filledBtcSats;
    }

    public long getFilledXmrPico() {
        return filledXmrPico;
    }

    public void setFilledXmrPico(long filledXmrPico) {
        this.filledXmrPico = filledXmrPico;
    }

    public long getTargetXmrPico() {
        return targetXmrPico;
    }

    public void setTargetXmrPico(long targetXmrPico) {
        this.targetXmrPico = targetXmrPico;
    }

    public long getFilledFeeSats() {
        return filledFeeSats;
    }

    public void setFilledFeeSats(long filledFeeSats) {
        this.filledFeeSats = filledFeeSats;
    }

    public long getPendingXmrPico() {
        return pendingXmrPico;
    }

    public void setPendingXmrPico(long pendingXmrPico) {
        this.pendingXmrPico = pendingXmrPico;
    }

    public long getPendingBtcSats() {
        return pendingBtcSats;
    }

    public void setPendingBtcSats(long pendingBtcSats) {
        this.pendingBtcSats = pendingBtcSats;
    }

    public Set<String> getPreexistingSwapIds() {
        return preexistingSwapIds;
    }

    public void setPreexistingSwapIds(Set<String> preexistingSwapIds) {
        this.preexistingSwapIds = new LinkedHashSet<>(preexistingSwapIds);
    }

    public List<String> getSwapIds() {
        return swapIds;
    }

    public void setSwapIds(List<String> swapIds) {
        this.swapIds = new ArrayList<>(swapIds);
    }

    public String getTakerSwapId() {
        return takerSwapId;
    }

    public void setTakerSwapId(String takerSwapId) {
        this.takerSwapId = takerSwapId;
    }

    /** Taker orders: send the BTC for the order here (the swap CLI's internal wallet). */
    public String getDepositAddress() {
        return depositAddress;
    }

    public void setDepositAddress(String depositAddress) {
        this.depositAddress = depositAddress;
    }

    public String getReceiveAddress() {
        return receiveAddress;
    }

    public void setReceiveAddress(String receiveAddress) {
        this.receiveAddress = receiveAddress;
    }

    public String getMessage() {
        return message;
    }

    public void setMessage(String message) {
        this.message = message;
    }

    @Override
    public String toString() {
        StringBuilder b = new StringBuilder("Order{").append(id).append(' ').append(side).append(' ').append(status);
        if (isSizedInXmr()) {
            b.append(" target=").append(Units.picoToXmr(targetXmrPico).toPlainString()).append(" XMR (~")
                    .append(getTargetBtc().toPlainString()).append(" BTC)");
        } else {
            b.append(" target=").append(getTargetBtc().toPlainString()).append(" BTC");
        }
        b.append(" @ ").append(side == OrderSide.BUY_XMR ? "<= " : ">= ").append(getLimitPrice().toPlainString())
                .append(" BTC/XMR");
        if (depositAddress != null && status == OrderStatus.OPEN) {
            b.append(" deposit=").append(depositAddress);
        }
        b.append(" filled=").append(getFilledBtc().toPlainString()).append(" BTC / ")
                .append(getFilledXmr().toPlainString()).append(" XMR");
        if (filledFeeSats > 0) {
            b.append(" (net ").append(getFilledNetBtc().toPlainString()).append(" BTC after ")
                    .append(filledFeeSats).append(" sat fee");
            BigDecimal net = getNetAveragePrice();
            if (net != null) {
                b.append(", net price ").append(net.toPlainString());
            }
            b.append(')');
        }
        if (pendingBtcSats > 0) {
            b.append(" pending=").append(Units.satsToBtc(pendingBtcSats).toPlainString()).append(" BTC");
        }
        b.append(" swaps=").append(swapIds.size());
        if (message != null) {
            b.append(" (").append(message).append(')');
        }
        return b.append('}').toString();
    }
}
