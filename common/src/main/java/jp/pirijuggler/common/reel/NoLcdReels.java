package jp.pirijuggler.common.reel;

import java.util.List;

/**
 * Reel strips for the no-LCD machine (NO_LCD).
 *
 * Kept separate from every existing machine strip, following the
 * SkillStopReels / HyperDogReelControl precedent of machine-local symbols.
 * BAR, RED7 and BLUE7 sit at equal 7-symbol intervals on every reel and
 * small-role symbols sit behind the aim symbol so a slip of at most four
 * can pull them in. Index 0 is the first symbol of the strip; a stop index
 * is the middle-row symbol index, matching ReelMotion / SlotScreen phase.
 */
public final class NoLcdReels {
    public enum Icon { BAR, RED7, BLUE7, STRONG_BAR, BELL, REPLAY, CHERRY, WATERMELON }

    public static final int LENGTH = 21;

    private static final List<List<Icon>> STRIPS = List.of(
            parse("WATERMELON REPLAY CHERRY BELL BAR REPLAY WATERMELON BELL REPLAY WATERMELON BELL RED7 REPLAY WATERMELON BELL REPLAY WATERMELON BELL BLUE7 REPLAY BELL"),
            parse("WATERMELON REPLAY BELL REPLAY BAR BELL REPLAY WATERMELON STRONG_BAR BELL WATERMELON RED7 BELL REPLAY WATERMELON BELL REPLAY WATERMELON BLUE7 REPLAY BELL"),
            parse("BELL REPLAY WATERMELON BELL BAR REPLAY BELL WATERMELON REPLAY BELL WATERMELON RED7 BELL REPLAY WATERMELON BELL REPLAY WATERMELON BLUE7 REPLAY WATERMELON"));

    public static Icon at(Reel reel, int index) {
        return STRIPS.get(reel.ordinal()).get(Math.floorMod(index, LENGTH));
    }

    /** Row -1 is the top row, 0 the middle row and 1 the bottom row. */
    public static Icon row(Reel reel, int stopIndex, int row) {
        if (row < -1 || row > 1) throw new IllegalArgumentException("row");
        return at(reel, stopIndex + row);
    }

    public static List<Icon> strip(Reel reel) {
        return STRIPS.get(reel.ordinal());
    }

    private static List<Icon> parse(String text) {
        return java.util.Arrays.stream(text.split(" ")).map(Icon::valueOf).toList();
    }

    private NoLcdReels() {}
}
