package jp.pirijuggler.fabric.ui;

/**
 * NO_LCD PIRI CHANCE lamp presentation.
 *
 * The lamp blinks only during the 700 ms reverse-spin omen entry
 * (BAR / STRONG_BAR alignment). After that window it follows the
 * server lamp state exactly: steady on while a bonus is held during
 * the omen, off otherwise. It never blinks during the omen itself,
 * and the RED7 announcement / BLUE7 stock reverse spins do not blink.
 *
 * Omen entry is the only NO_LCD reverse spin that starts from the
 * NORMAL phase: the announcement starts from an omen phase, the red-7
 * and blue-7 set entries start from AT_JUDGE, and a blue-7 stock spin
 * starts from AT_BLUE. Judging by the phase tracked before the spin
 * therefore identifies the entry spin regardless of whether the
 * SPIN_START packet itself carries the pre- or post-transition phase.
 */
public final class NoLcdChanceLamp {
    /** Reverse-spin announcement duration; the blink window matches it. */
    public static final long BLINK_WINDOW_NANOS = 700_000_000L;
    private static final long TOGGLE_NANOS = 100_000_000L;

    private NoLcdChanceLamp() {}

    public static boolean isOmenEntryReverse(String phaseBeforeSpin, boolean reverseFast) {
        return reverseFast && "NORMAL".equals(phaseBeforeSpin);
    }

    public static boolean blinkActive(long elapsedNanos) {
        return elapsedNanos >= 0 && elapsedNanos < BLINK_WINDOW_NANOS;
    }

    /** Lamp lit at an elapsed time inside the entry reverse spin. */
    public static boolean blinkVisible(long elapsedNanos) {
        return blinkActive(elapsedNanos) && (elapsedNanos / TOGGLE_NANOS) % 2 == 0;
    }
}
