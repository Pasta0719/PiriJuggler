package jp.pirijuggler.fabric.render;

/**
 * World-render dispatch boundary for machine families.
 *
 * Only the existing JUGGLER renderer is registered today. Unknown/new families are
 * intentionally not drawn as a Juggler cabinet.
 */
public final class MachineWorldRendererRegistry {
    private MachineWorldRendererRegistry() {}

    public static boolean hasRenderer(String machineType) {
        return "PACHINKO".equals(machineType)||"SKILL_STOP".equals(machineType)||"JUGGLER".equals(machineType)||"JUGGLER_GOD".equals(machineType)||"JUGGLER_GOD_EXTREME".equals(machineType)||"HYPER_DOG".equals(machineType)||"NO_LCD".equals(machineType);
    }
}
