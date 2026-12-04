package dev.terminal.view;

/** Pure geometry for fitting a glyph into an immutable terminal-cell slot. */
final class TerminalGlyphPlacement {

    static final class Result {
        float originX;
        float baselineY;
        float scale;

        Result() {}

        Result(float originX, float baselineY, float scale) {
            set(originX, baselineY, scale);
        }

        Result set(float originX, float baselineY, float scale) {
            this.originX = originX;
            this.baselineY = baselineY;
            this.scale = scale;
            return this;
        }
    }

    private TerminalGlyphPlacement() {}

    static Result place(float slotLeft, float slotWidth, float rowTop, float rowBottom,
                        float primaryBaseline, float visualLeft, float visualTop,
                        float visualRight, float visualBottom, float measuredAdvance,
                        float requestedScale, float baselineOffset) {
        return place(slotLeft, slotWidth, rowTop, rowBottom, primaryBaseline, visualLeft, visualTop,
            visualRight, visualBottom, measuredAdvance, requestedScale, baselineOffset, new Result());
    }

    /** As above, writing into a caller-owned result to avoid a per-glyph allocation. */
    static Result place(float slotLeft, float slotWidth, float rowTop, float rowBottom,
                        float primaryBaseline, float visualLeft, float visualTop,
                        float visualRight, float visualBottom, float measuredAdvance,
                        float requestedScale, float baselineOffset, Result into) {
        float effectiveLeft = visualLeft;
        float effectiveRight = visualRight;
        if (!(effectiveRight > effectiveLeft) && measuredAdvance > 0.0f) {
            effectiveLeft = 0.0f;
            effectiveRight = measuredAdvance;
        }

        float baseline = primaryBaseline + baselineOffset;
        float scale = requestedScale;
        float visualWidth = effectiveRight - effectiveLeft;
        if (visualWidth > 0.0f) scale = Math.min(scale, slotWidth / visualWidth);

        if (visualTop < 0.0f) {
            float roomAboveBaseline = Math.max(0.0f, baseline - rowTop);
            scale = Math.min(scale, roomAboveBaseline / -visualTop);
        }
        if (visualBottom > 0.0f) {
            float roomBelowBaseline = Math.max(0.0f, rowBottom - baseline);
            scale = Math.min(scale, roomBelowBaseline / visualBottom);
        }

        float visualCenter = (effectiveLeft + effectiveRight) * 0.5f;
        float origin = slotLeft + slotWidth * 0.5f - visualCenter * scale;
        return into.set(origin, baseline, Math.max(0.0f, scale));
    }

    static boolean intersectsSelection(int column, int width, int selectionStart, int selectionEnd) {
        if (selectionStart < 0 || selectionEnd < selectionStart) return false;
        int occupiedWidth = Math.max(1, width);
        return column <= selectionEnd && column + occupiedWidth - 1 >= selectionStart;
    }
}
