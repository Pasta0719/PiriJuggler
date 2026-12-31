package jp.pirijuggler.paper.machine;

/**
 * Persistent machine-family identifier.
 *
 * Keep stable names here so protocol/database code does not depend on Java class names.
 */
public enum MachineType {
    JUGGLER,
    JUGGLER_GOD,
    JUGGLER_GOD_EXTREME,
    OKIDOKI,
    GOD,
    DISC,
    SKILL_STOP,
    PACHINKO,
    HYPER_DOG, // reserved: public creation/selection is intentionally disabled until Phase04+ integration
    NO_LCD
}
