package jp.pirijuggler.common.protocol;

import com.google.gson.JsonObject;
import java.util.Map;
import java.util.Objects;

/**
 * Public display state for the no-LCD machine, following
 * SkillStopPresentation. Internal omen bonus state is never included.
 * Phase names: NORMAL, OMEN_WEAK, OMEN_STRONG, AT_RED, AT_JUDGE, AT_BLUE.
 */
public record NoLcdPresentation(String phase, int remaining, boolean blueStockLamp) {
    public NoLcdPresentation {
        Objects.requireNonNull(phase);
        if (!phase.equals("NORMAL") && !phase.equals("OMEN_WEAK") && !phase.equals("OMEN_STRONG")
                && !phase.equals("AT_RED") && !phase.equals("AT_JUDGE") && !phase.equals("AT_BLUE"))
            throw new IllegalArgumentException("phase");
        if (remaining < 0 || remaining > 99) throw new IllegalArgumentException("remaining");
    }

    public static final NoLcdPresentation EMPTY = new NoLcdPresentation("NORMAL", 0, false);

    public static NoLcdPresentation normal() { return EMPTY; }

    public static NoLcdPresentation read(JsonObject body) {
        if (!body.has("noLcdPhase") && !body.has("noLcdRemaining") && !body.has("noLcdBlueStockLamp"))
            return EMPTY;
        if (!body.has("noLcdPhase") || !body.has("noLcdRemaining") || !body.has("noLcdBlueStockLamp"))
            throw new IllegalArgumentException("incomplete noLcd presentation");
        var number = body.get("noLcdRemaining");
        if (!number.isJsonPrimitive() || !number.getAsJsonPrimitive().isNumber())
            throw new IllegalArgumentException("noLcdRemaining");
        return new NoLcdPresentation(body.get("noLcdPhase").getAsString(),
                number.getAsBigDecimal().intValueExact(), body.get("noLcdBlueStockLamp").getAsBoolean());
    }

    public void write(JsonObject body) {
        body.addProperty("noLcdPhase", phase);
        body.addProperty("noLcdRemaining", remaining);
        body.addProperty("noLcdBlueStockLamp", blueStockLamp);
    }

    public Map<String, Object> fields() {
        return Map.of("noLcdPhase", phase, "noLcdRemaining", remaining, "noLcdBlueStockLamp", blueStockLamp);
    }

    public static NoLcdPresentation from(Map<String, Object> packet) {
        Object phase = packet.get("noLcdPhase");
        Object remaining = packet.get("noLcdRemaining");
        Object lamp = packet.get("noLcdBlueStockLamp");
        if (!(phase instanceof String) || !(remaining instanceof Number) || !(lamp instanceof Boolean))
            throw new IllegalArgumentException("noLcd presentation");
        return new NoLcdPresentation((String) phase, ((Number) remaining).intValue(), (Boolean) lamp);
    }
}
