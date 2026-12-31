package jp.pirijuggler.fabric.ui;

/**
 * Japanese display names for the NO_LCD public phases, using the words of
 * the machine specification (前兆 / 赤7 / 青7 / 継続ジャッジ). Raw phase
 * names such as OMEN_WEAK or AT_RED must never reach the screen; an
 * unknown phase is shown as a dash instead of leaking the enum name.
 */
public final class NoLcdPhaseLabel {
    private NoLcdPhaseLabel() {}

    public static String label(String phase) {
        if (phase == null) return "—";
        return switch (phase) {
            case "NORMAL" -> "通常";
            case "OMEN_WEAK" -> "弱前兆";
            case "OMEN_STRONG" -> "強前兆";
            case "AT_RED" -> "赤7";
            case "AT_JUDGE" -> "継続ジャッジ";
            case "AT_BLUE" -> "青7";
            default -> "—";
        };
    }
}
