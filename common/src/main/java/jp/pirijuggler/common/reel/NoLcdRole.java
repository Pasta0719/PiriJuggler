package jp.pirijuggler.common.reel;

/** One draw on the no-LCD machine. CHANCE pays nothing; it only aligns. */
public enum NoLcdRole {
    MISS(0), REPLAY(0), BELL(6), CHERRY(2), WATERMELON(5), CHANCE(0), MIDDLE_CHERRY(0);

    private final int payout;

    NoLcdRole(int payout) { this.payout = payout; }

    public int payout() { return payout; }

    /** Rare roles that feed the omen upgrade draw. */
    public boolean rare() { return this == CHERRY || this == WATERMELON || this == CHANCE; }
}
