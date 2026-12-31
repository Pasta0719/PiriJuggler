package jp.pirijuggler.fabric.ui;

/**
 * NO_LCD phase reel tint: while an omen or the continuation judge is
 * running every reel carries a pale colour so the phase is readable at
 * a glance — pale blue in a weak omen, pale red in a strong omen, pale
 * gold in the 5-game continuation judge, the ordinary reel background
 * otherwise. The phase fed in here is the displayed (held) phase, so
 * the tint never names the result before a reverse spin lands and it
 * clears when the phase ends. The eye-stop flash wins over the tint
 * while it blinks so the slip colour stays readable.
 */
public final class NoLcdOmenTint {
    private static final int WEAK_TINT = 0x789aff;
    private static final int STRONG_TINT = 0xff7a6e;
    private static final int JUDGE_TINT = 0xffd24a;
    /** Fraction of tint mixed into the ordinary reel background. */
    private static final double MIX = 0.38;

    private NoLcdOmenTint() {}

    /** Reel background for a displayed phase; flash (non-zero) wins. */
    public static int reelBackground(String phase, int base, int flash) {
        if (flash != 0) return flash;
        if ("OMEN_WEAK".equals(phase)) return blend(base, WEAK_TINT);
        if ("OMEN_STRONG".equals(phase)) return blend(base, STRONG_TINT);
        if ("AT_JUDGE".equals(phase)) return blend(base, JUDGE_TINT);
        return base;
    }

    private static int blend(int base, int tint) {
        int r = channel((base >> 16) & 0xff, (tint >> 16) & 0xff);
        int g = channel((base >> 8) & 0xff, (tint >> 8) & 0xff);
        int b = channel(base & 0xff, tint & 0xff);
        return 0xff000000 | (r << 16) | (g << 8) | b;
    }

    private static int channel(int base, int tint) {
        return (int) Math.round(base * (1 - MIX) + tint * MIX);
    }
}
