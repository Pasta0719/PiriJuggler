package jp.pirijuggler.fabric.ui;

import jp.pirijuggler.common.reel.NoLcdReels;
import jp.pirijuggler.common.reel.Reel;
import jp.pirijuggler.common.reel.ReelMotion;

/**
 * Client-only display trajectory for NO_LCD reverse-spin announcements.
 *
 * The server sends an arbitrary startPhase and, 700 ms later, automatic
 * REEL_STOP packets naming the aligned display. Playing the raw
 * REVERSE_FAST profile from the server start phase ends at
 * wrap(start + 16.8), which in general is not the aligned display, so the
 * automatic stop visibly jumped. The aligned display is fixed per public
 * presentation phase (weak omen = BAR, strong omen = STRONG_BAR, red set /
 * announcement = RED7, blue set / stock = BLUE7), so the client can
 * back-compute the display start phase whose REVERSE_FAST trajectory ends
 * exactly on the target at 700 ms. The server startPhase itself is not
 * changed; only the local display phase is corrected, and only for
 * NO_LCD REVERSE_FAST spins. Elapsed time is clamped at 700 ms so a late
 * REEL_STOP packet cannot move the reels past the target and snap back:
 * all three reels stay snapped on the alignment from 700 ms on.
 */
public final class NoLcdReverseMotion {
    public static final double STOP_SECONDS = 0.700;

    private NoLcdReverseMotion() {}

    /** Aligned stop index per reel for a public phase, or null when the
     *  phase has no reverse-spin alignment (NORMAL / AT_JUDGE / unknown). */
    public static int[] targetsForPhase(String phase) {
        if (phase == null) return null;
        NoLcdReels.Icon[] icons = switch (phase) {
            case "OMEN_WEAK" -> new NoLcdReels.Icon[]{NoLcdReels.Icon.BAR, NoLcdReels.Icon.BAR, NoLcdReels.Icon.BAR};
            case "OMEN_STRONG" -> new NoLcdReels.Icon[]{NoLcdReels.Icon.BAR, NoLcdReels.Icon.STRONG_BAR, NoLcdReels.Icon.BAR};
            case "AT_RED" -> new NoLcdReels.Icon[]{NoLcdReels.Icon.RED7, NoLcdReels.Icon.RED7, NoLcdReels.Icon.RED7};
            case "AT_BLUE" -> new NoLcdReels.Icon[]{NoLcdReels.Icon.BLUE7, NoLcdReels.Icon.BLUE7, NoLcdReels.Icon.BLUE7};
            default -> null;
        };
        if (icons == null) return null;
        int[] targets = new int[3];
        for (int reel = 0; reel < 3; reel++) {
            targets[reel] = -1;
            for (int i = 0; i < NoLcdReels.LENGTH; i++) {
                if (NoLcdReels.at(Reel.values()[reel], i) == icons[reel]) { targets[reel] = i; break; }
            }
            if (targets[reel] < 0) return null;
        }
        return targets;
    }

    /** Display start phase whose REVERSE_FAST trajectory ends on target. */
    public static double correctedStart(int target) {
        return ReelMotion.wrap(target - ReelMotion.delta(ReelMotion.Profile.REVERSE_FAST, STOP_SECONDS));
    }

    /** Corrected display phase at an elapsed time, clamped at the stop. */
    public static double phaseAt(int target, double seconds) {
        return phaseAt(target, seconds, 0.0);
    }

    /**
     * Signed offset from the corrected start to the display the reel was
     * actually resting on before the spin, in (-10.5, 10.5]. Blending this
     * offset out over the spin (see {@link #phaseAt(int, double, double)})
     * removes the instantaneous jump at reverse-spin start: the trajectory
     * begins exactly on the previous rest display and still ends exactly
     * on the alignment.
     */
    public static double startOffset(double restPhase, int target) {
        double offset = ReelMotion.wrap(restPhase - correctedStart(target));
        return offset > 10.5 ? offset - 21.0 : offset;
    }

    /**
     * Corrected display phase with the previous rest display blended in.
     * The offset decays with a smoothstep (zero slope at both ends, peak
     * extra speed 1.5*|offset|/0.7 &lt;= 22.5 symbols/s, below the 42
     * symbols/s reverse speed), so the reel never visibly reverses
     * direction because of the blend and lands exactly on target.
     */
    public static double phaseAt(int target, double seconds, double startOffset) {
        double elapsed = Math.max(0.0, Math.min(STOP_SECONDS, seconds));
        double t = elapsed / STOP_SECONDS;
        double decay = 1.0 - t * t * (3.0 - 2.0 * t);
        return ReelMotion.wrap(correctedStart(target)
                + ReelMotion.delta(ReelMotion.Profile.REVERSE_FAST, elapsed)
                + startOffset * decay);
    }
}
