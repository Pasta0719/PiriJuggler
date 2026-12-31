package jp.pirijuggler.paper.game;

import jp.pirijuggler.common.reel.NoLcdRole;
import java.util.SplittableRandom;

/**
 * Setting table and draw probabilities for the no-LCD machine.
 *
 * Small-role probabilities and coin holding are setting-independent; setting
 * differences live in omen entry, omen upgrade, continuation and blue-7
 * transition, so odd settings hit less often but pay more per hit and even
 * settings hit more often but pay less. Values are the agreed table:
 * mechanical payout 98.0 / 99.9 / 102.0 / 105.9 / 108.9 / 114.7 percent for
 * settings 1..6, average AT gain 1170 / 1038 / 1224 / 1121 / 1322 / 1244.
 */
public final class NoLcdOdds {
    public static final int BET = 3;
    public static final int OMEN_GAMES = 32;
    public static final int RED_SET_GAMES = 15;
    public static final int JUDGE_GAMES = 5;
    public static final int BLUE_SET_GAMES = 30;
    public static final int SET_PAYOUT = 13;   // bet 3, net +10 per game
    public static final int JUDGE_PAYOUT = 5;  // bet 3, net +2 per game
    public static final double MIDDLE_CHERRY_RATE = 1.0 / 16384;
    public static final double STRONG_OMEN_RATE = 1.0 / 1200;
    public static final double WEAK_DEFAULT_WIN = 0.02;
    public static final double STRONG_DEFAULT_WIN = 0.20;
    public static final double STRONG_UPGRADE_RATE = 0.15;
    public static final double BLUE_STOCK_RATE = 1.0 / 33;
    public static final double WEIRD_RIGHT_RATE = 0.75;
    /** Combined rare-role rate in normal play (cherry + watermelon + chance eye). */
    public static final double NORMAL_RARE_RATE = 1.0 / 32;
    /**
     * Share of omen entries triggered by a rare role: the rare game itself is
     * an ordinary role game and the reverse-spin entry follows on the next
     * game. The remaining share is a "nazo" entry that reverse-spins on the
     * lever that drew it, as before this split existed.
     */
    public static final double OMEN_RARE_TRIGGER_SHARE = 0.75;

    // Index 0 unused; settings are 1..6.
    private static final double[] WEAK_OMEN_RATE = {0, 1.0/245, 1.0/227, 1.0/241, 1.0/220, 1.0/217, 1.0/200};
    private static final double[] WEAK_UPGRADE_RATE = {0, 0.0193, 0.0693, 0.0317, 0.0821, 0.0317, 0.0821};
    private static final double[] CONTINUATION_RATE = {0, 0.743, 0.744, 0.750, 0.748, 0.753, 0.753};
    private static final double[] BLUE_TRANSITION_RATE = {0, 0.06, 0.045, 0.062, 0.052, 0.07, 0.062};
    private static final double[] JUDGE_HIT_RATE = {0, 0.2379, 0.2385, 0.2421, 0.2409, 0.2440, 0.2440};

    public static double weakOmenRate(int setting) { return WEAK_OMEN_RATE[check(setting)]; }
    public static double weakUpgradeRate(int setting) { return WEAK_UPGRADE_RATE[check(setting)]; }
    public static double continuationRate(int setting) { return CONTINUATION_RATE[check(setting)]; }
    public static double blueTransitionRate(int setting) { return BLUE_TRANSITION_RATE[check(setting)]; }
    public static double judgeHitRate(int setting) { return JUDGE_HIT_RATE[check(setting)]; }

    private static int check(int setting) {
        if (setting < 1 || setting > 6) throw new IllegalArgumentException("setting");
        return setting;
    }

    /**
     * Tenpai presentation on an omen miss. The specified rates are display
     * rates under free play (random stop order and press position): double
     * tenpai 20%, triple tenpai 5% without a held bonus and 15% with one.
     * The draw rates below are calibrated against the exhaustive free-play
     * enumeration of NoLcdControl (every order x press combination), because
     * the solver cannot always show exactly the drawn level: a drawn triple
     * sometimes lands as a double, and an ordinary miss sometimes shows a
     * double. Aimed play deviates from these rates; see NO_LCD_MACHINE.md.
     * Index: [strong ? 1 : 0][bonusHeld ? 1 : 0].
     */
    // Calibrated 2026-12-28 by exhaustive enumeration (6 orders x 21^3
    // presses, bonus states mixing the 75% weird-right draw): with these
    // draw rates the free-play display rates are double 20.0% and triple
    // 5.0% / 15.0% in all four weak/strong x bonus states. Re-derive if
    // NoLcdControl stop choice changes; NoLcdGameTest re-enumerates them.
    private static final double[][] TENPAI_DOUBLE_DRAW = {{0.1793, 0.1518}, {0.1813, 0.1535}};
    private static final double[][] TENPAI_TRIPLE_DRAW = {{0.0516, 0.1616}, {0.0518, 0.1619}};

    public static double tenpaiDoubleDrawRate(boolean strong, boolean bonusHeld) {
        return TENPAI_DOUBLE_DRAW[strong ? 1 : 0][bonusHeld ? 1 : 0];
    }

    public static double tenpaiTripleDrawRate(boolean strong, boolean bonusHeld) {
        return TENPAI_TRIPLE_DRAW[strong ? 1 : 0][bonusHeld ? 1 : 0];
    }

    public static boolean chance(SplittableRandom rng, double probability) {
        return rng.nextDouble() < probability;
    }

    /**
     * Omen entry split (75% rare-role trigger / 25% nazo), calibrated so the
     * unconditional rates per normal-phase lever are exactly the agreed
     * table: weak {@link #weakOmenRate}, strong {@link #STRONG_OMEN_RATE},
     * middle cherry {@link #MIDDLE_CHERRY_RATE}, and an ordinary role game
     * otherwise. A pending rare-triggered entry occupies the next lever
     * without drawing, so the draws made on a lever with no pending entry
     * are scaled up by {@code 1 / (1 - share * entryRate)}: pending entries
     * are {@code share * entryRate} of all normal-phase levers, leaving
     * {@code 1 - share * entryRate} of levers to draw on. Without the
     * scaling the extra entry lever after each rare trigger would dilute
     * the total entry rate (and the mechanical payout) by that factor.
     */
    public static double omenEntryRate(int setting) {
        return weakOmenRate(setting) + STRONG_OMEN_RATE;
    }

    private static double freeLeverScale(int setting) {
        return 1.0 / (1.0 - OMEN_RARE_TRIGGER_SHARE * omenEntryRate(setting));
    }

    /** Nazo weak entry probability on a lever with no pending entry. */
    public static double nazoWeakOmenRate(int setting) {
        return (1.0 - OMEN_RARE_TRIGGER_SHARE) * weakOmenRate(setting) * freeLeverScale(setting);
    }

    /** Nazo strong entry probability on a lever with no pending entry. */
    public static double nazoStrongOmenRate(int setting) {
        return (1.0 - OMEN_RARE_TRIGGER_SHARE) * STRONG_OMEN_RATE * freeLeverScale(setting);
    }

    /** Middle cherry probability on a lever with no pending entry. */
    public static double middleCherryRateOnFreeLever(int setting) {
        check(setting);
        return MIDDLE_CHERRY_RATE * freeLeverScale(setting);
    }

    /**
     * Probability that one rare role in normal play holds a weak omen entry
     * for the next game. Role games are {@code 1 - entryRate - middleRate}
     * of normal-phase levers and {@link #NORMAL_RARE_RATE} of those are
     * rare, so this is {@code share * weakRate / ((1 - entryRate -
     * middleRate) * rareRate)}: setting 1 is about 9.84%, against the
     * unscaled {@code 0.75 * (1/245) / (1/32) = 9.80%}.
     */
    public static double rareTriggerWeakRate(int setting) {
        return OMEN_RARE_TRIGGER_SHARE * weakOmenRate(setting)
                / ((1.0 - omenEntryRate(setting) - MIDDLE_CHERRY_RATE) * NORMAL_RARE_RATE);
    }

    /** Same for a strong omen: about 2.01% on every setting (unscaled 2.00%). */
    public static double rareTriggerStrongRate(int setting) {
        check(setting);
        return OMEN_RARE_TRIGGER_SHARE * STRONG_OMEN_RATE
                / ((1.0 - omenEntryRate(setting) - MIDDLE_CHERRY_RATE) * NORMAL_RARE_RATE);
    }

    /** What a normal-phase lever with no pending entry draws. */
    public enum NormalLever { MIDDLE_CHERRY, NAZO_WEAK, NAZO_STRONG, ROLE }

    public static NormalLever drawNormalLever(SplittableRandom rng, int setting) {
        double roll = rng.nextDouble();
        if (roll < middleCherryRateOnFreeLever(setting)) return NormalLever.MIDDLE_CHERRY;
        roll -= middleCherryRateOnFreeLever(setting);
        if (roll < nazoStrongOmenRate(setting)) return NormalLever.NAZO_STRONG;
        roll -= nazoStrongOmenRate(setting);
        if (roll < nazoWeakOmenRate(setting)) return NormalLever.NAZO_WEAK;
        return NormalLever.ROLE;
    }

    /** Omen entry held for the next game by a rare role, if any. */
    public enum PendingOmen { NONE, WEAK, STRONG }

    public static PendingOmen drawRareTrigger(SplittableRandom rng, int setting) {
        double roll = rng.nextDouble();
        if (roll < rareTriggerStrongRate(setting)) return PendingOmen.STRONG;
        if (roll < rareTriggerStrongRate(setting) + rareTriggerWeakRate(setting)) return PendingOmen.WEAK;
        return PendingOmen.NONE;
    }

    /**
     * Role draw. rareTotal is the combined rare-role rate for the phase
     * (normal 1/32, weak omen 1/24, strong omen 1/12); the increase over
     * normal is taken from the replay flag, keeping bell and coin holding.
     */
    public static NoLcdRole drawRole(SplittableRandom rng, double rareTotal) {
        double replay = 1.0 / 7.3 - (rareTotal - 1.0 / 32);
        double bell = 1.0 / 7.2;
        double cherry = rareTotal * 0.5;       // 1/64 of 1/32
        double watermelon = rareTotal * 0.4;   // 1/80 of 1/32
        double chance = rareTotal * 0.1;       // 1/320 of 1/32
        double roll = rng.nextDouble();
        if ((roll -= replay) < 0) return NoLcdRole.REPLAY;
        if ((roll -= bell) < 0) return NoLcdRole.BELL;
        if ((roll -= cherry) < 0) return NoLcdRole.CHERRY;
        if ((roll -= watermelon) < 0) return NoLcdRole.WATERMELON;
        if ((roll -= chance) < 0) return NoLcdRole.CHANCE;
        return NoLcdRole.MISS;
    }

    public static NoLcdRole drawNormalRole(SplittableRandom rng) { return drawRole(rng, 1.0 / 32); }
    public static NoLcdRole drawWeakOmenRole(SplittableRandom rng) { return drawRole(rng, 1.0 / 24); }
    public static NoLcdRole drawStrongOmenRole(SplittableRandom rng) { return drawRole(rng, 1.0 / 12); }

    /** Analytic omen success rate: default win, per-rare upgrade, third rare guaranteed. */
    public static double omenSuccessRate(double defaultWin, double upgradeRate, double rareTotal) {
        double noUpgrade = 0;
        for (int k = 0; k < 3; k++) {
            double binom = binomial(OMEN_GAMES, k) * Math.pow(rareTotal, k) * Math.pow(1 - rareTotal, OMEN_GAMES - k);
            noUpgrade += binom * Math.pow(1 - upgradeRate, k);
        }
        return defaultWin + (1 - defaultWin) * (1 - noUpgrade);
    }

    private static double binomial(int n, int k) {
        double result = 1;
        for (int i = 0; i < k; i++) result = result * (n - i) / (i + 1);
        return result;
    }

    private NoLcdOdds() {}
}
