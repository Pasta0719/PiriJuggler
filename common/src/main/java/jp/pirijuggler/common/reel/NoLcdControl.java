package jp.pirijuggler.common.reel;

import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import static jp.pirijuggler.common.reel.NoLcdReels.Icon.*;

/**
 * Deterministic stop control for the no-LCD machine, used by the plugin
 * and exhaustive tests, following SkillStopControl. The plugin never sends
 * stop hints for this machine: a full hint table would let the client
 * infer the internal role, tenpai target and held bonus before stopping.
 *
 * A slip of at most four symbols is allowed. The solver guarantees that a
 * drawn bell / replay / watermelon can still be aligned whatever order and
 * press position the player uses next; if that is impossible for a press it
 * falls back to a display that at least shows no unintended role. CHANCE is
 * only aimable, never guaranteed, so it may miss on a free stop.
 * Presentation targets (omen / bonus / blue-7 alignment) stop on the exact
 * display regardless of press position, like the bonus-auto precedent.
 */
public final class NoLcdControl {
    public enum Target {
        NONE(null, null, null),
        BAR(NoLcdReels.Icon.BAR, NoLcdReels.Icon.BAR, NoLcdReels.Icon.BAR),
        STRONG_BAR(NoLcdReels.Icon.BAR, NoLcdReels.Icon.STRONG_BAR, NoLcdReels.Icon.BAR),
        RED7(NoLcdReels.Icon.RED7, NoLcdReels.Icon.RED7, NoLcdReels.Icon.RED7),
        BLUE7(NoLcdReels.Icon.BLUE7, NoLcdReels.Icon.BLUE7, NoLcdReels.Icon.BLUE7);

        private final NoLcdReels.Icon[] middle;

        Target(NoLcdReels.Icon left, NoLcdReels.Icon center, NoLcdReels.Icon right) {
            this.middle = new NoLcdReels.Icon[]{left, center, right};
        }

        public NoLcdReels.Icon middle(Reel reel) { return middle[reel.ordinal()]; }
    }

    /** Omen state the spin belongs to; NONE outside the 32 omen games. */
    public enum Omen { NONE, WEAK, STRONG }

    /**
     * tenpaiTarget: 0 = ordinary miss, 2 = double-tenpai miss, 3 = triple-tenpai miss.
     * omen / bonusHeld describe the internal omen state at lever time so the
     * first-stop slip can show the omen (left denial, center STRONG_BAR).
     * bonusHeld deliberately does not change the aimed slip by itself: a
     * deterministic bonus tell would leak the held bonus. It only gates the
     * probabilistic weirdRight slip, which the game draws at 75%.
     */
    public record Context(NoLcdRole role, Target target, int tenpaiTarget, boolean weirdRight,
                          Omen omen, boolean bonusHeld, boolean guaranteeBell) {
        public Context {
            Objects.requireNonNull(role);
            Objects.requireNonNull(target);
            Objects.requireNonNull(omen);
            if (tenpaiTarget < 0 || tenpaiTarget > 3) throw new IllegalArgumentException("tenpaiTarget");
            if (tenpaiTarget > 0 && role != NoLcdRole.MISS) throw new IllegalArgumentException("tenpai miss only");
        }

        public Context(NoLcdRole role, Target target, int tenpaiTarget, boolean weirdRight) {
            this(role, target, tenpaiTarget, weirdRight, Omen.NONE, false, false);
        }

        public Context(NoLcdRole role, Target target, int tenpaiTarget, boolean weirdRight,
                       Omen omen, boolean bonusHeld) {
            this(role, target, tenpaiTarget, weirdRight, omen, bonusHeld, false);
        }

        /** AT bell spin: display must align bell because payout is fixed. */
        public static Context atBell() {
            return new Context(NoLcdRole.BELL, Target.NONE, 0, false, Omen.NONE, false, true);
        }

        public static Context normal(NoLcdRole role) { return new Context(role, Target.NONE, 0, false); }

        public static Context omen(NoLcdRole role, Omen omen, int tenpaiTarget, boolean bonusHeld,
                                   boolean weirdRight) {
            return new Context(role, Target.NONE, tenpaiTarget, weirdRight, omen, bonusHeld);
        }
    }

    public record Choice(int pressedIndex, int stopIndex, int slip, int durationMs) {}

    /**
     * Eye-stop judgement flash. Center-first with RED7 aimed at the top
     * row flashes by slip (1 green, 2 yellow, 3 red, 4 purple; 0 none).
     * Right-first with BLUE7 aimed at the top row flashes red only when
     * the bonus-held weird slip actually applied. Left never flashes, a
     * non-aim press never flashes, and neither does a later stop: the
     * flash certifies the first-stop reading only.
     */
    public enum Flash { NONE, GREEN, YELLOW, RED, PURPLE }

    public static Flash flashFor(Context context, int stoppedBefore, Reel reel, int pressed, int slip) {
        if (stoppedBefore != 0 || context.target() != Target.NONE) return Flash.NONE;
        if (preferredFirstSlip(context, reel, pressed) < 0) return Flash.NONE;
        if (slip != aimedFirstSlip(context, reel, pressed)) return Flash.NONE;
        return switch (reel) {
            case LEFT -> Flash.NONE;
            case CENTER -> switch (slip) {
                case 1 -> Flash.GREEN;
                case 2 -> Flash.YELLOW;
                case 3 -> Flash.RED;
                case 4 -> Flash.PURPLE;
                default -> Flash.NONE;
            };
            case RIGHT -> context.weirdRight() ? Flash.RED : Flash.NONE;
        };
    }

    public record Outcome(int payout, boolean replay, boolean satisfied, int tenpaiCount) {}

    private record Key(Context context, int left, int center, int right, int reel) {}

    private record Table(int[] targets, double[] scores) {}

    private static final int[][] LINES = {{-1, -1, -1}, {0, 0, 0}, {1, 1, 1}, {-1, 0, 1}, {1, 0, -1}};
    private static final NoLcdReels.Icon[] ALIGNABLE = {BELL, REPLAY, WATERMELON};

    private final Map<Key, Table> cache = new ConcurrentHashMap<>();

    public Choice choose(Context context, SkillStopHistory history, Reel reel, int pressed) {
        if (pressed < 0 || pressed > 20 || (history.mask() & reel.bit()) != 0)
            throw new IllegalArgumentException("STOP");
        int target;
        if (context.target() != Target.NONE) {
            target = forcedStop(reel, context.target().middle(reel));
        } else {
            target = table(context, history, reel).targets()[pressed];
            if (target < 0) target = fallback(context, history, reel, pressed);
        }
        int slip = ReelMotion.slip(target, pressed);
        return new Choice(pressed, target, slip, ReelMotion.durationMs(slip));
    }

    public Outcome outcome(Context context, SkillStopHistory history) {
        if (history.count() != 3) throw new IllegalArgumentException("incomplete");
        int[] stops = history.stops();
        boolean satisfied = satisfied(context.role(), stops);
        int payout = satisfied ? context.role().payout() : 0;
        boolean replay = aligned(stops, REPLAY);
        return new Outcome(payout, replay, satisfied, tenpaiCount(stops));
    }

    /** Stop index whose middle row shows the icon; each aim icon occurs once per reel. */
    public static int forcedStop(Reel reel, NoLcdReels.Icon icon) {
        for (int i = 0; i < NoLcdReels.LENGTH; i++) if (NoLcdReels.at(reel, i) == icon) return i;
        throw new IllegalArgumentException("icon not on reel: " + reel + " " + icon);
    }

    public static boolean aligned(int[] stops, NoLcdReels.Icon icon) {
        for (int[] line : LINES) {
            boolean match = true;
            for (int r = 0; r < 3; r++)
                if (NoLcdReels.row(Reel.values()[r], stops[r], line[r]) != icon) { match = false; break; }
            if (match) return true;
        }
        return false;
    }

    public static boolean chanceDiagonal(int[] stops) {
        return NoLcdReels.row(Reel.LEFT, stops[0], 0) == BAR
                && NoLcdReels.row(Reel.CENTER, stops[1], 1) == RED7
                && NoLcdReels.row(Reel.RIGHT, stops[2], 0) == BLUE7;
    }

    /** Number of small roles (bell / replay / watermelon) showing a tenpai line. */
    public static int tenpaiCount(int[] stops) {
        int count = 0;
        for (NoLcdReels.Icon icon : ALIGNABLE) {
            for (int[] line : LINES) {
                int seen = 0;
                for (int r = 0; r < 3; r++)
                    if (NoLcdReels.row(Reel.values()[r], stops[r], line[r]) == icon) seen++;
                if (seen == 2) { count++; break; }
            }
        }
        return count;
    }

    /** Tenpai roles already visible from two stopped reels, for the tenpai sound. */
    public static int visibleTenpai(SkillStopHistory history) {
        if (history.count() != 2) return 0;
        int count = 0;
        for (NoLcdReels.Icon icon : ALIGNABLE) {
            for (int[] line : LINES) {
                boolean yes = true;
                for (int r : history.order())
                    if (NoLcdReels.row(Reel.values()[r], history.stop(r), line[r]) != icon) { yes = false; break; }
                if (yes) { count++; break; }
            }
        }
        return count;
    }

    private static boolean satisfied(NoLcdRole role, int[] stops) {
        return switch (role) {
            case BELL -> aligned(stops, BELL);
            case REPLAY -> aligned(stops, REPLAY);
            case WATERMELON -> aligned(stops, WATERMELON);
            case CHERRY -> leftCherry(stops[0]) && NoLcdReels.row(Reel.LEFT, stops[0], 0) != CHERRY;
            case MIDDLE_CHERRY -> NoLcdReels.row(Reel.LEFT, stops[0], 0) == CHERRY;
            case CHANCE -> chanceDiagonal(stops);
            case MISS -> true;
        };
    }

    private static boolean leftCherry(int stop) {
        for (int row = -1; row <= 1; row++) if (NoLcdReels.row(Reel.LEFT, stop, row) == CHERRY) return true;
        return false;
    }

    private Table table(Context context, SkillStopHistory history, Reel reel) {
        int[] stops = history.stops();
        Key key = new Key(context, stops[0], stops[1], stops[2], reel.ordinal());
        Table cached = cache.get(key);
        if (cached != null) return cached;
        int[] targets = new int[21];
        double[] scores = new double[21];
        Arrays.fill(targets, -1);
        Arrays.fill(scores, Double.NEGATIVE_INFINITY);
        int maxSlip = context.guaranteeBell() && history.count() == 2 ? 20 : 4;
        for (int pressed = 0; pressed < 21; pressed++) {
            int aimedSlip = history.count() == 0 ? aimedFirstSlip(context, reel, pressed) : -1;
            int tenpaiRank = secondStopTenpaiRank(context, history, reel, pressed, maxSlip);
            for (int slip = 0; slip <= maxSlip; slip++) {
                // The aimed first-stop slip is the reading the player plays
                // by; it is a hard constraint, not a preference that the
                // completion solver may trade away. Completion is then
                // maximised subject to that reading.
                if (aimedSlip >= 0 && slip != aimedSlip) continue;
                int target = Math.floorMod(pressed - slip, 21);
                if (!partialLegal(context, reel, target)) continue;
                // Second stop of an alignable role: if a tenpai line with
                // the first reel is reachable, show it (straight before
                // diagonal) instead of trading it for free-play completion
                // probability. The player follows that line.
                if (tenpaiRank > 0 && tenpaiRank(context, history, reel, target) < tenpaiRank) continue;
                SkillStopHistory next = history.append(reel, pressed, target);
                double score = preference(context, history, reel, pressed, target, slip);
                if (next.count() == 3) {
                    if (!legalFinal(context, next.stops())) continue;
                    score += finalScore(context, next.stops());
                } else {
                    double continuation = continuationScore(context, next);
                    if (continuation == Double.NEGATIVE_INFINITY) continue;
                    score += continuation;
                }
                if (score > scores[pressed]) {
                    scores[pressed] = score;
                    targets[pressed] = target;
                }
            }
        }
        Table table = new Table(targets, scores);
        cache.put(key, table);
        return table;
    }

    /**
     * Best remaining-reel choice (the player picks the stop order), averaged
     * over press positions. Future press positions are unknown when an early
     * reel stops, so candidates are scored by how often the drawn role can
     * still be completed; a press with no legal completion is heavily
     * penalised rather than vetoing the stop.
     */
    private double continuationScore(Context context, SkillStopHistory history) {
        // A drawn role is followed by the player, who picks the next reel, so
        // the best remaining order is the right expectation. A miss has no
        // role to follow: the tenpai presentation rates are specified for
        // free play (random order and press), so average over the remaining
        // orders instead of assuming the player picks the best one.
        boolean averageOrder = context.role() == NoLcdRole.MISS;
        if (context.guaranteeBell()) {
            // AT bell must align for every remaining order and press
            // position, so score by the worst case, not the average: an
            // average-optimal first stop can still doom some orders.
            double worst = Double.POSITIVE_INFINITY;
            for (Reel other : Reel.values()) {
                if ((history.mask() & other.bit()) != 0) continue;
                Table table = table(context, history, other);
                for (int pressed = 0; pressed < 21; pressed++)
                    worst = Math.min(worst, table.targets()[pressed] < 0
                            ? -1000000 : table.scores()[pressed]);
            }
            return worst;
        }
        double best = Double.NEGATIVE_INFINITY;
        double total = 0;
        int orders = 0;
        for (Reel other : Reel.values()) {
            if ((history.mask() & other.bit()) != 0) continue;
            Table table = table(context, history, other);
            double sum = 0;
            for (int pressed = 0; pressed < 21; pressed++)
                sum += table.targets()[pressed] < 0
                        ? -1000000 : table.scores()[pressed];
            best = Math.max(best, sum / 21.0);
            total += sum / 21.0;
            orders++;
        }
        return averageOrder ? total / orders : best;
    }

    /** Least-bad stop when every candidate breaks a display rule. */
    private int fallback(Context context, SkillStopHistory history, Reel reel, int pressed) {
        int bestTarget = Math.floorMod(pressed, 21);
        double bestScore = Double.NEGATIVE_INFINITY;
        int maxSlip = context.guaranteeBell() && history.count() == 2 ? 20 : 4;
        for (int slip = 0; slip <= maxSlip; slip++) {
            int target = Math.floorMod(pressed - slip, 21);
            double score = -slip * 10.0 + (partialLegal(context, reel, target) ? 0 : -2000000);
            SkillStopHistory next = history.append(reel, pressed, target);
            if (next.count() == 3) score += finalScore(context, next.stops()) - 1000000.0 * violations(context, next.stops());
            if (score > bestScore) { bestScore = score; bestTarget = target; }
        }
        return bestTarget;
    }

    private static int violations(Context context, int[] stops) {
        int count = 0;
        for (NoLcdReels.Icon icon : ALIGNABLE) {
            boolean drawn = (context.role() == NoLcdRole.BELL && icon == BELL)
                    || (context.role() == NoLcdRole.REPLAY && icon == REPLAY)
                    || (context.role() == NoLcdRole.WATERMELON && icon == WATERMELON);
            if (!drawn && aligned(stops, icon)) count++;
        }
        if (context.role() != NoLcdRole.CHANCE && chanceDiagonal(stops)) count++;
        return count;
    }

    private static boolean partialLegal(Context context, Reel reel, int target) {
        if (reel != Reel.LEFT || context.guaranteeBell()) return true;
        boolean middleCherry = NoLcdReels.row(Reel.LEFT, target, 0) == CHERRY;
        boolean anyCherry = leftCherry(target);
        return switch (context.role()) {
            // Cherry is an aim role: it only shows when the player follows it,
            // and a middle cherry is reserved for the premium flag.
            case CHERRY -> !middleCherry;
            case MIDDLE_CHERRY -> middleCherry;
            default -> !anyCherry;
        };
    }

    private static boolean legalFinal(Context context, int[] stops) {
        // AT bell: aligning bell is the display contract (fixed payout);
        // a coincidental second line must not veto the bell alignment.
        if (context.guaranteeBell()) return true;
        // No unintended small-role alignment. The drawn role itself may miss
        // when the press positions make alignment impossible; finalScore
        // makes the solver complete it whenever it can.
        for (NoLcdReels.Icon icon : ALIGNABLE) {
            boolean drawn = (context.role() == NoLcdRole.BELL && icon == BELL)
                    || (context.role() == NoLcdRole.REPLAY && icon == REPLAY)
                    || (context.role() == NoLcdRole.WATERMELON && icon == WATERMELON);
            if (!drawn && aligned(stops, icon)) return false;
        }
        // Aim-symbol lines are presentation only; never show them by accident.
        for (int[] line : LINES) {
            boolean allAim = true;
            for (int r = 0; r < 3; r++) {
                NoLcdReels.Icon icon = NoLcdReels.row(Reel.values()[r], stops[r], line[r]);
                if (icon != BAR && icon != RED7 && icon != BLUE7 && icon != STRONG_BAR) { allAim = false; break; }
            }
            if (allAim && !(context.role() == NoLcdRole.CHANCE && chanceDiagonal(stops))) return false;
        }
        if (context.role() != NoLcdRole.CHANCE && chanceDiagonal(stops)) return false;
        return true;
    }

    private static double finalScore(Context context, int[] stops) {
        // Completion (or the exact drawn tenpai level on an omen miss) is
        // worth 1,000,000 so the continuation average is an expected
        // completion probability and no presentation preference below can
        // trade away a collectable role.
        double score = satisfied(context.role(), stops) ? 1000000 : 0;
        if (context.role() == NoLcdRole.MISS && context.tenpaiTarget() == 0) {
            // Ordinary miss: a single tenpai line is unremarkable, but a
            // double/triple tenpai would inflate the omen presentation rates.
            int tenpai = tenpaiCount(stops);
            score -= tenpai >= 2 ? 1000000.0 + 100000.0 * tenpai : 1000.0 * tenpai;
        } else if (context.role() == NoLcdRole.MISS && context.tenpaiTarget() > 0) {
            int tenpai = tenpaiCount(stops);
            // Exactly the drawn tenpai level; overshooting a double tenpai
            // into a triple would leak the stronger presentation, so it
            // costs extra.
            score += tenpai == context.tenpaiTarget() ? 1000000
                    : -1000000.0 * Math.abs(tenpai - context.tenpaiTarget())
                            - (tenpai > context.tenpaiTarget() ? 200000 : 0);
        } else {
            // Small-role games must not also show double/triple tenpai of
            // the other roles: that presentation belongs to omen misses.
            if (!context.guaranteeBell()) score -= 2000.0 * extraTenpaiCount(context.role(), stops);
        }
        return score;
    }

    /** Tenpai roles other than the drawn alignable role. */
    private static int extraTenpaiCount(NoLcdRole role, int[] stops) {
        int count = 0;
        for (NoLcdReels.Icon icon : ALIGNABLE) {
            boolean drawn = (role == NoLcdRole.BELL && icon == BELL)
                    || (role == NoLcdRole.REPLAY && icon == REPLAY)
                    || (role == NoLcdRole.WATERMELON && icon == WATERMELON);
            if (drawn) continue;
            for (int[] line : LINES) {
                int seen = 0;
                for (int r = 0; r < 3; r++)
                    if (NoLcdReels.row(Reel.values()[r], stops[r], line[r]) == icon) seen++;
                if (seen == 2) { count++; break; }
            }
        }
        return count;
    }

    private static NoLcdReels.Icon drawnIcon(NoLcdRole role) {
        return switch (role) {
            case BELL -> BELL;
            case REPLAY -> REPLAY;
            case WATERMELON -> WATERMELON;
            default -> null;
        };
    }

    /** 2 = straight tenpai with first reel, 1 = diagonal, 0 = none. */
    private static int tenpaiRank(Context context, SkillStopHistory history, Reel reel, int target) {
        NoLcdReels.Icon drawn = drawnIcon(context.role());
        if (drawn == null || history.count() != 1) return 0;
        int first = history.order()[0];
        int rank = 0;
        for (int[] line : LINES) {
            if (NoLcdReels.row(Reel.values()[first], history.stop(first), line[first]) == drawn
                    && NoLcdReels.row(reel, target, line[reel.ordinal()]) == drawn)
                rank = Math.max(rank, line[0] == line[1] && line[1] == line[2] ? 2 : 1);
        }
        return rank;
    }

    private static int secondStopTenpaiRank(Context context, SkillStopHistory history, Reel reel,
                                            int pressed, int maxSlip) {
        if (history.count() != 1 || drawnIcon(context.role()) == null) return 0;
        // Only when the player presses at the aim timing for this reel:
        // that is the follow press, and the tenpai line must show. A free
        // press keeps completion probability as the primary criterion.
        int aimPress = switch (reel) { case LEFT -> 5; case CENTER -> 12; case RIGHT -> 19; };
        if (pressed != aimPress) return 0;
        int best = 0;
        for (int slip = 0; slip <= maxSlip; slip++) {
            int target = Math.floorMod(pressed - slip, 21);
            if (partialLegal(context, reel, target))
                best = Math.max(best, tenpaiRank(context, history, reel, target));
        }
        return best;
    }

    private static double preference(Context context, SkillStopHistory history, Reel reel,
                                     int pressed, int target, int slip) {
        // AT bell final stop may slide past four to align; keep that
        // slide as short as possible once alignment is guaranteed.
        double score = context.guaranteeBell() ? -slip * 1000.0 : -slip * 10.0;
        // Second stop: show the drawn role as a tenpai line with the first
        // reel, preferring a straight row the player can follow.
        NoLcdReels.Icon drawn = switch (context.role()) {
            case BELL -> BELL;
            case REPLAY -> REPLAY;
            case WATERMELON -> WATERMELON;
            default -> null;
        };
        if (drawn != null && history.count() == 1) {
            int first = history.order()[0];
            for (int[] line : LINES) {
                if (NoLcdReels.row(Reel.values()[first], history.stop(first), line[first]) == drawn
                        && NoLcdReels.row(reel, target, line[reel.ordinal()]) == drawn)
                    score += line[0] == line[1] && line[1] == line[2] ? 20000 : 5000;
            }
        }
        return score;
    }

    /** Aimed first-stop slip including the bonus-held weird-right override. */
    private static int aimedFirstSlip(Context context, Reel reel, int pressed) {
        int preferred = preferredFirstSlip(context, reel, pressed);
        if (context.weirdRight() && reel == Reel.RIGHT) {
            // Bonus-internal right-first stop: an unrelated-looking slip.
            // It must override the aimed slip, otherwise aiming at BLUE7
            // (the normal way to play) never shows the weird slip.
            preferred = preferred >= 0 ? Math.min(4, preferred + 3) : 3;
        }
        return preferred;
    }

    /**
     * Slip the player reads when aiming at the top row (left BAR, center RED7,
     * right BLUE7). Pressed index is the nearest symbol position at press
     * time, so the aim presses are left 5, center 12 and right 19, each
     * accepting the half-symbol either side of the aim symbol centred in
     * the top row. Non-aim presses return -1 and keep the ordinary
     * pull-in preference.
     *
     * Left (BAR top): 0 = watermelon/replay, and a miss stopping at 0 denies
     * both, which is the omen tell; 1 = bell/chance (and an ordinary miss,
     * no omen); 2 = cherry; 3 = middle cherry. Bell keeps 1 even in the
     * omen so it stays collectable on the top line, and chance keeps 1 so
     * the BAR/RED7/BLUE7 diagonal can still align; the denial is shown by
     * misses only.
     * Center (RED7 top): 0 = bell/replay or an ordinary miss; 1 = watermelon
     * (top row; follow left BAR middle-aim slip 3, right BLUE7 middle-aim
     * slip 0, top line); 2 = cherry / chance (follow BAR left); omen miss slips
     * 3 in a weak omen (STRONG_BAR shows on the top row) and 4 in a strong
     * omen (STRONG_BAR on the middle row). Small roles keep their ordinary
     * slip in the omen so they stay collectable.
     * Right (BLUE7 top): 0 = watermelon/replay, 1 = miss/chance,
     * 2 = cherry (watermelon shows in the middle and is kicked), 3 = bell
     * (top row). The
     * bonus-held weird slip is applied by the caller of this table.
     */
    private static int preferredFirstSlip(Context context, Reel reel, int pressed) {
        NoLcdRole role = context.role();
        boolean omen = context.omen() != Omen.NONE;
        return switch (reel) {
            case LEFT -> pressed != 5 ? -1 : switch (role) {
                case WATERMELON, REPLAY -> 0;
                case BELL, CHANCE -> 1;
                case MISS -> omen ? 0 : 1;
                case CHERRY -> 2;
                case MIDDLE_CHERRY -> 3;
            };
            case CENTER -> pressed != 12 ? -1 : switch (role) {
                case BELL, REPLAY -> 0;
                case MISS -> switch (context.omen()) {
                    case NONE -> 0;
                    case WEAK -> 3;
                    case STRONG -> 4;
                };
                case WATERMELON -> 1;
                case CHERRY, CHANCE -> 2;
                case MIDDLE_CHERRY -> -1;
            };
            case RIGHT -> pressed != 19 ? -1 : switch (role) {
                case WATERMELON, REPLAY -> 0;
                case MISS, CHANCE -> 1;
                case BELL -> 3;
                case CHERRY -> 2;
                case MIDDLE_CHERRY -> -1;
            };
        };
    }
}
