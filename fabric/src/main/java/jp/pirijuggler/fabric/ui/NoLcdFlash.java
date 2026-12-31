package jp.pirijuggler.fabric.ui;

/**
 * NO_LCD eye-stop judgement flash presentation.
 *
 * The server decides the flash (see NoLcdControl.flashFor) and names it
 * on the REEL_STOP packet as {@code noLcdFlash}; the client only plays
 * it: the stopped reel's background blinks in that colour for a short
 * window starting when the reel visually lands. Center-first slip
 * colours are green / yellow / red / purple for slip 1-4; the
 * right-first weird-slip flash is red. No packet field, no flash.
 */
public final class NoLcdFlash {
    /** Total blink window: three 60 ms on-phases separated by off-phases. */
    public static final long WINDOW_NANOS = 360_000_000L;
    private static final long TOGGLE_NANOS = 60_000_000L;

    private NoLcdFlash() {}

    public static boolean isFlashName(String name) {
        return "GREEN".equals(name) || "YELLOW".equals(name)
                || "RED".equals(name) || "PURPLE".equals(name);
    }

    /** Reel background colour at an elapsed time, or 0 for no flash. */
    public static int colorAt(String name, long elapsedNanos) {
        if (name == null || elapsedNanos < 0 || elapsedNanos >= WINDOW_NANOS) return 0;
        if ((elapsedNanos / TOGGLE_NANOS) % 2 != 0) return 0;
        return switch (name) {
            case "GREEN" -> 0xff2ecc40;
            case "YELLOW" -> 0xffffdc00;
            case "RED" -> 0xffff4136;
            case "PURPLE" -> 0xffb10dc9;
            default -> 0;
        };
    }
}
