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

    private long filledBtcSats;
    private long filledXmrPico;
    private long pendingBtcSats;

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
        return "Order{" + id + " " + side + " " + status
                + " target=" + getTargetBtc() + " BTC @ " + (side == OrderSide.BUY_XMR ? "<= " : ">= ")
                + getLimitPrice() + " BTC/XMR"
                + (depositAddress != null && status == OrderStatus.OPEN ? " deposit=" + depositAddress : "")
                + " filled=" + getFilledBtc() + " BTC / " + getFilledXmr() + " XMR"
                + " pending=" + Units.satsToBtc(pendingBtcSats) + " BTC"
                + " swaps=" + swapIds.size() + (message != null ? " (" + message + ")" : "") + "}";
    }
}
