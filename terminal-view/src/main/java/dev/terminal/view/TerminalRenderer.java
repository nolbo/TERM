package dev.terminal.view;

import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.Picture;
import android.graphics.Rect;
import android.graphics.RectF;
import android.graphics.Typeface;

import dev.terminal.emulator.TerminalBuffer;
import dev.terminal.emulator.TerminalGraphics;
import dev.terminal.emulator.KittyPlaceholders;
import dev.terminal.emulator.TerminalImage;
import dev.terminal.emulator.TerminalEmulator;
import dev.terminal.emulator.TerminalRow;
import dev.terminal.emulator.TextStyle;
import dev.terminal.emulator.WcWidth;

import java.util.Arrays;
import java.util.IdentityHashMap;
import java.util.Iterator;
import java.util.List;
import java.util.Map;

/**
 * Renderer of a {@link TerminalEmulator} into a {@link Canvas}.
 * <p/>
 * Saves font metrics, so needs to be recreated each time the typeface or font size changes.
 */
public final class TerminalRenderer {

    final int mTextSize;
    final TerminalFontFamily mFontFamily;
    final Typeface mTypeface;
    final boolean mForceFixedWidth;
    final TerminalGlyphRenderOptions mGlyphRenderOptions;
    private final Paint mTextPaint = new Paint();
    private int mDrawPass; // 0: ordinary text, 1: backgrounds only, 2: glyphs/cursor only
    // Decoded images are immutable, so a bitmap is keyed by image identity and reused across
    // frames while the image stays visible. Only visible images are retained.
    private final Map<TerminalImage, Bitmap> mImageBitmaps = new IdentityHashMap<>();
    private final Map<TerminalImage, Boolean> mVisibleImages = new IdentityHashMap<>();
    private final Rect mImageSource = new Rect();
    private final RectF mImageDestination = new RectF();
    private final Rect mGlyphBounds = new Rect();
    private final TerminalGlyphPlacement.Result mGlyphPlacement = new TerminalGlyphPlacement.Result();

    /**
     * One analysed text run of a frame. A frame is analysed once and the runs are then drawn in
     * a background pass and a glyph pass, so glyphs overhanging their cells are never covered by
     * a neighbouring cell's background (and graphics can sit between the two layers).
     */
    private static final class TextRun {
        char[] text;
        float y, measuredWidth;
        int startColumn, columns, startChar, chars, cursorColor;
        Typeface typeface;
        long style;
        boolean reverseVideo, forceCellWidth, naturalWideGlyph;
    }
    private TextRun[] mRuns = new TextRun[0];
    private int mRunCount;

    // Direct-mapped cache of the fallback typeface and advance of single code points per
    // bold/italic style. A renderer is recreated on font or size change, which invalidates it.
    private static final int GLYPH_CACHE_BITS = 12;
    private final int[] mGlyphKeys = new int[1 << GLYPH_CACHE_BITS];
    private final Typeface[] mGlyphTypefaces = new Typeface[1 << GLYPH_CACHE_BITS];
    private final float[] mGlyphAdvances = new float[1 << GLYPH_CACHE_BITS];
    private Typeface mCachedTypeface;
    private float mCachedAdvance;

    /** The width of a single mono spaced character obtained by {@link Paint#measureText(String)} on a single 'X'. */
    final float mFontWidth;
    /** The {@link Paint#getFontSpacing()}. See http://www.fampennings.nl/maarten/android/08numgrid/font.png */
    final int mFontLineSpacing;
    /** The {@link Paint#ascent()}. See http://www.fampennings.nl/maarten/android/08numgrid/font.png */
    private final int mFontAscent;
    /** The {@link #mFontLineSpacing} + {@link #mFontAscent}. */
    final int mFontLineSpacingAndAscent;

    // One presented display list, not a copy of scrollback or another PTY owner.
    // The Picture object is reused for every recording; mPresentedFrame is null when no frame
    // is presented.
    private final Picture mFrame = new Picture();
    private Picture mPresentedFrame;
    private TerminalEmulator mPresentedEmulator;
    private int mPresentedTopRow, mPresentedColumns, mPresentedRows;
    private float mPresentedScrollOffset;
    private int mPresentedTopInset;
    /** Drop the presented display list. Cached image bitmaps survive while still visible. */
    public void clearPresentedFrame() { mPresentedFrame = null; mPresentedEmulator = null; }

    /** Drop the presented display list and release every cached image bitmap. */
    public void releaseResources() { clearPresentedFrame(); mImageBitmaps.clear(); }

    private final float[] asciiMeasures = new float[127];

    public TerminalRenderer(int textSize, Typeface typeface) {
        this(textSize, new TerminalFontFamily(typeface), true);
    }

    public TerminalRenderer(int textSize, TerminalFontFamily fontFamily) {
        this(textSize, fontFamily, true);
    }

    public TerminalRenderer(int textSize, TerminalFontFamily fontFamily, boolean forceFixedWidth) {
        this(textSize, fontFamily, forceFixedWidth, TerminalGlyphRenderOptions.DEFAULT);
    }

    public TerminalRenderer(int textSize, TerminalFontFamily fontFamily, boolean forceFixedWidth,
                            TerminalGlyphRenderOptions glyphRenderOptions) {
        mTextSize = textSize;
        mFontFamily = fontFamily == null ? new TerminalFontFamily(Typeface.MONOSPACE) : fontFamily;
        mTypeface = mFontFamily.getPrimaryTypeface();
        mForceFixedWidth = forceFixedWidth;
        mGlyphRenderOptions = glyphRenderOptions == null ? TerminalGlyphRenderOptions.DEFAULT : glyphRenderOptions;

        mTextPaint.setTypeface(mTypeface);
        mTextPaint.setAntiAlias(true);
        mTextPaint.setTextSize(textSize);

        mFontLineSpacing = (int) Math.ceil(mTextPaint.getFontSpacing());
        mFontAscent = (int) Math.ceil(mTextPaint.ascent());
        mFontLineSpacingAndAscent = mFontLineSpacing + mFontAscent;
        mFontWidth = mTextPaint.measureText("X");
        Arrays.fill(mGlyphKeys, -1);

        StringBuilder sb = new StringBuilder(" ");
        for (int i = 0; i < asciiMeasures.length; i++) {
            sb.setCharAt(0, (char) i);
            asciiMeasures[i] = mTextPaint.measureText(sb, 0, 1);
        }
    }

    private int[] mPaletteOverride;
    private Integer mCanvasBackgroundOverride;

    public void setPaletteOverride(int[] colors) { mPaletteOverride = colors; }
    /** Canvas margins only; cell backgrounds and terminal palette remain unchanged. */
    public void setCanvasBackgroundOverride(Integer color) { mCanvasBackgroundOverride = color; }

    private int canvasBackground(TerminalEmulator emulator) {
        return mCanvasBackgroundOverride != null ? mCanvasBackgroundOverride :
            palette(emulator)[emulator.isReverseVideo()
                ? TextStyle.COLOR_INDEX_FOREGROUND : TextStyle.COLOR_INDEX_BACKGROUND];
    }

    private int[] palette(TerminalEmulator emulator) {
        return mPaletteOverride != null ? mPaletteOverride : emulator.mColors.mCurrentColors;
    }

    /** Render graphics in the protocol's three layers around text backgrounds and glyphs. */
    public final void render(TerminalEmulator emulator, Canvas canvas, int topRow,
                             int selectionY1, int selectionY2, int selectionX1, int selectionX2) {
        render(emulator, canvas, topRow, selectionY1, selectionY2, selectionX1, selectionX2, 0);
    }

    public final void render(TerminalEmulator emulator, Canvas canvas, int topRow,
                             int selectionY1, int selectionY2, int selectionX1, int selectionX2,
                             float scrollOffset) {
        render(emulator, canvas, topRow, selectionY1, selectionY2, selectionX1, selectionX2, scrollOffset, 0);
    }

    public final void render(TerminalEmulator emulator, Canvas canvas, int topRow,
                             int selectionY1, int selectionY2, int selectionX1, int selectionX2,
                             float scrollOffset, int topInset) {
        boolean sameViewport = mPresentedEmulator == emulator && mPresentedFrame != null &&
            mPresentedFrame.getWidth() == canvas.getWidth() && mPresentedFrame.getHeight() == canvas.getHeight() &&
            mPresentedColumns == emulator.mColumns && mPresentedRows == emulator.mRows && mPresentedTopRow == topRow
            && mPresentedScrollOffset == scrollOffset && mPresentedTopInset == topInset;
        // A user scroll/viewport change must remain visible during output batching.
        // Freeze only the viewport the presented frame actually represents.
        if (emulator.getSynchronizedOutputDelayMillis() > 0 && sameViewport) {
            canvas.drawPicture(mPresentedFrame);
            return;
        }
        // Without a presented frame for this emulator (first draw, session switch), an opaque
        // view must still paint: render the current state once rather than leave stale pixels.
        // Record a complete terminal frame so cursor/IME/system invalidations cannot
        // expose a partially received synchronized update between PTY packets.
        Picture frame = mFrame;
        mPresentedFrame = null; // The shared Picture is re-recorded below.
        Canvas recording = frame.beginRecording(Math.max(1, canvas.getWidth()), Math.max(1, canvas.getHeight()));
        int visibleRows = emulator.mRows + (scrollOffset > 0 && topRow < 0 ? 1 : 0);
        int firstRow = TerminalViewport.firstDrawnRow(topRow, emulator.getScreen().getActiveTranscriptRows(),
            topInset, mFontLineSpacing);
        // Include preceding transcript in the inset rather than clipping it at the safe boundary.
        recording.drawColor(canvasBackground(emulator));
        recording.translate(0, topInset + (firstRow - topRow - scrollOffset) * mFontLineSpacing);
        try { renderFrame(emulator, recording, firstRow, selectionY1, selectionY2, selectionX1, selectionX2,
            visibleRows + topRow - firstRow); }
        finally { frame.endRecording(); }
        mPresentedFrame = frame;
        mPresentedEmulator = emulator;
        mPresentedColumns = emulator.mColumns; mPresentedRows = emulator.mRows; mPresentedTopRow = topRow;
        mPresentedScrollOffset = scrollOffset;
        mPresentedTopInset = topInset;
        canvas.drawPicture(frame);
    }

    private void renderFrame(TerminalEmulator emulator, Canvas canvas, int topRow,
                             int selectionY1, int selectionY2, int selectionX1, int selectionX2, int visibleRows) {
        List<TerminalGraphics.Placement> images = emulator.getGraphics().getRenderPlacements(
            emulator.getScreen(), topRow, topRow + visibleRows, emulator.mColumns, System.nanoTime() / 1_000_000);
        retainVisibleImageBitmaps(images, topRow, visibleRows);
        mRunCount = 0;
        try {
            collectTextRuns(emulator, topRow, selectionY1, selectionY2, selectionX1, selectionX2, visibleRows);
            boolean hasImages = !images.isEmpty();
            if (hasImages) drawImages(canvas, images, emulator, topRow, Integer.MIN_VALUE, -1073741825, visibleRows);
            mDrawPass = 1;
            drawRuns(canvas, palette(emulator));
            if (hasImages) drawImages(canvas, images, emulator, topRow, -1073741824, -1, visibleRows);
            mDrawPass = 2;
            drawRuns(canvas, palette(emulator));
            if (hasImages) drawImages(canvas, images, emulator, topRow, 0, Integer.MAX_VALUE, visibleRows);
        } finally {
            mDrawPass = 0;
            // Do not retain row text arrays between frames.
            for (int i = 0; i < mRunCount; i++) mRuns[i].text = null;
            mRunCount = 0;
        }
    }

    private void retainVisibleImageBitmaps(List<TerminalGraphics.Placement> images, int topRow, int visibleRows) {
        if (mImageBitmaps.isEmpty()) return;
        mVisibleImages.clear();
        for (int i = 0, n = images.size(); i < n; i++) {
            TerminalGraphics.Placement p = images.get(i);
            if (p.row + p.clipBottom > topRow && p.row + p.clipTop < topRow + visibleRows) mVisibleImages.put(p.image, Boolean.TRUE);
        }
        for (Iterator<TerminalImage> iterator = mImageBitmaps.keySet().iterator(); iterator.hasNext(); )
            if (!mVisibleImages.containsKey(iterator.next())) iterator.remove();
        mVisibleImages.clear();
    }

    private void drawRuns(Canvas canvas, int[] palette) {
        for (int i = 0; i < mRunCount; i++) {
            TextRun run = mRuns[i];
            drawTextRun(canvas, run.text, palette, run.y, run.startColumn, run.columns, run.startChar, run.chars,
                run.measuredWidth, run.cursorColor, mRunCursorStyle, run.typeface, run.style, run.reverseVideo,
                run.forceCellWidth, run.naturalWideGlyph);
        }
    }

    private int mRunCursorStyle;

    private void addRun(char[] text, float y, int startColumn, int columns, int startChar, int chars,
                        float measuredWidth, int cursorColor, Typeface typeface, long style,
                        boolean reverseVideo, boolean forceCellWidth, boolean naturalWideGlyph) {
        if (mRunCount == mRuns.length) {
            mRuns = Arrays.copyOf(mRuns, Math.max(64, mRuns.length * 2));
            for (int i = mRunCount; i < mRuns.length; i++) mRuns[i] = new TextRun();
        }
        TextRun run = mRuns[mRunCount++];
        run.text = text; run.y = y; run.startColumn = startColumn; run.columns = columns;
        run.startChar = startChar; run.chars = chars; run.measuredWidth = measuredWidth;
        run.cursorColor = cursorColor; run.typeface = typeface; run.style = style;
        run.reverseVideo = reverseVideo; run.forceCellWidth = forceCellWidth; run.naturalWideGlyph = naturalWideGlyph;
    }

    /** {@link WcWidth#width(int)} with the printable ASCII fast path. */
    private static int cellWidth(int codePoint) {
        return codePoint >= 0x20 && codePoint < 0x7f ? 1 : WcWidth.width(codePoint);
    }

    /** Resolve and measure one code point in its style, filling {@link #mCachedTypeface}/{@link #mCachedAdvance}. */
    private void resolveGlyph(char[] line, int index, int chars, int codePoint, boolean bold, boolean italic) {
        if (chars != Character.charCount(codePoint)) {
            // Clusters with combining marks are rare; resolve them directly.
            mCachedTypeface = mFontFamily.getTypefaceForText(line, index, chars, bold, italic);
            mCachedAdvance = measure(line, index, chars, codePoint, bold, italic, mCachedTypeface);
            return;
        }
        int key = codePoint << 2 | (bold ? 1 : 0) | (italic ? 2 : 0);
        int slot = (key * 0x9E3779B1) >>> (32 - GLYPH_CACHE_BITS);
        if (mGlyphKeys[slot] != key) {
            Typeface typeface = mFontFamily.getTypefaceForText(line, index, chars, bold, italic);
            mGlyphTypefaces[slot] = typeface;
            mGlyphAdvances[slot] = measure(line, index, chars, codePoint, bold, italic, typeface);
            mGlyphKeys[slot] = key;
        }
        mCachedTypeface = mGlyphTypefaces[slot];
        mCachedAdvance = mGlyphAdvances[slot];
    }

    private float measure(char[] line, int index, int chars, int codePoint, boolean bold, boolean italic,
                          Typeface typeface) {
        if (!bold && !italic && typeface == mTypeface && chars == 1 && codePoint < asciiMeasures.length)
            return asciiMeasures[codePoint];
        mTextPaint.setTypeface(typeface);
        mTextPaint.setFakeBoldText(false);
        mTextPaint.setTextSkewX(0.f);
        return mTextPaint.measureText(line, index, chars);
    }

    private void collectTextRuns(TerminalEmulator mEmulator, int topRow,
                                 int selectionY1, int selectionY2, int selectionX1, int selectionX2, int visibleRows) {
        final boolean reverseVideo = mEmulator.isReverseVideo();
        final int endRow = Math.min(mEmulator.mRows, topRow + visibleRows);
        final int columns = mEmulator.mColumns;
        final int cursorCol = mEmulator.getCursorCol();
        final int cursorRow = mEmulator.getCursorRow();
        final boolean cursorVisible = mEmulator.shouldCursorBeVisible();
        final TerminalBuffer screen = mEmulator.getScreen();
        final int[] palette = palette(mEmulator);
        final int cursorShape = mEmulator.getCursorStyle();
        final int cursorPaletteColor = palette[TextStyle.COLOR_INDEX_CURSOR];
        final boolean naturalWideGlyphs = mGlyphRenderOptions.naturalWideGlyphs();
        mRunCursorStyle = cursorShape;

        float heightOffset = mFontLineSpacingAndAscent;
        for (int row = topRow; row < endRow; row++) {
            heightOffset += mFontLineSpacing;

            final int cursorX = (row == cursorRow && cursorVisible) ? cursorCol : -1;
            int selx1 = -1, selx2 = -1;
            if (row >= selectionY1 && row <= selectionY2) {
                selx1 = (row == selectionY1) ? selectionX1 : 0;
                selx2 = (row == selectionY2) ? selectionX2 : mEmulator.mColumns;
            }

            TerminalRow lineObject = screen.allocateFullLineIfNecessary(screen.externalToInternalRow(row));
            final char[] line = lineObject.mText;
            final int charsUsedInLine = lineObject.getSpaceUsed();

            long lastRunStyle = 0;
            boolean lastRunInsideCursor = false;
            boolean lastRunInsideSelection = false;
            int lastRunStartColumn = -1;
            int lastRunStartIndex = 0;
            boolean lastRunFontWidthMismatch = false;
            boolean lastRunNaturalWideGlyph = false;
            boolean lastRunPlaceholder = false;
            Typeface lastRunTypeface = null;
            int currentCharIndex = 0;
            float measuredWidthForRun = 0.f;

            for (int column = 0; column < columns; ) {
                final char charAtIndex = line[currentCharIndex];
                final boolean charIsHighsurrogate = Character.isHighSurrogate(charAtIndex);
                int charsForCodePoint = charIsHighsurrogate ? 2 : 1;
                final int codePoint = charIsHighsurrogate ? Character.toCodePoint(charAtIndex, line[currentCharIndex + 1]) : charAtIndex;
                final int codePointWcWidth = cellWidth(codePoint);
                final boolean placeholder = codePoint == KittyPlaceholders.CODE_POINT;
                while (currentCharIndex + charsForCodePoint < charsUsedInLine) {
                    int combiningIndex = currentCharIndex + charsForCodePoint;
                    char next = line[combiningIndex];
                    int nextWidth = next >= 0x20 && next < 0x7f ? 1 : WcWidth.width(line, combiningIndex);
                    if (nextWidth > 0) break;
                    charsForCodePoint += Character.isHighSurrogate(next) ? 2 : 1;
                }
                final boolean insideCursor = (cursorX == column || (codePointWcWidth == 2 && cursorX == column + 1));
                final boolean insideSelection = TerminalGlyphPlacement.intersectsSelection(
                    column, codePointWcWidth, selx1, selx2);
                final long style = lineObject.getStyle(column);
                final int effect = TextStyle.decodeEffect(style);
                final boolean bold = (effect & (TextStyle.CHARACTER_ATTRIBUTE_BOLD | TextStyle.CHARACTER_ATTRIBUTE_BLINK)) != 0;
                final boolean italic = (effect & TextStyle.CHARACTER_ATTRIBUTE_ITALIC) != 0;
                resolveGlyph(line, currentCharIndex, charsForCodePoint, codePoint, bold, italic);
                final Typeface typeface = mCachedTypeface;

                // Check if the measured text width for this code point is not the same as that expected by wcwidth().
                // This could happen for some fonts which are not truly monospace, or for more exotic characters such as
                // smileys which android font renders as wide.
                // If this is detected, we draw this code point scaled to match what wcwidth() expects.
                final float measuredCodePointWidth = mCachedAdvance;
                final boolean naturalWideGlyph = naturalWideGlyphs && codePointWcWidth == 2;
                final boolean fontWidthMismatch = !naturalWideGlyph && mForceFixedWidth &&
                    Math.abs(measuredCodePointWidth / mFontWidth - codePointWcWidth) > 0.01;

                if (style != lastRunStyle || insideCursor != lastRunInsideCursor ||
                    insideSelection != lastRunInsideSelection || typeface != lastRunTypeface ||
                    fontWidthMismatch || lastRunFontWidthMismatch ||
                    naturalWideGlyph || lastRunNaturalWideGlyph || placeholder || lastRunPlaceholder) {
                    if (column == 0) {
                        // Skip first column as there is nothing to draw, just record the current style.
                    } else {
                        final int columnWidthSinceLastRun = column - lastRunStartColumn;
                        final int charsSinceLastRun = currentCharIndex - lastRunStartIndex;
                        int cursorColor = lastRunInsideCursor ? cursorPaletteColor : 0;
                        boolean invertCursorTextColor = lastRunInsideCursor && cursorShape == TerminalEmulator.TERMINAL_CURSOR_STYLE_BLOCK;
                        addRun(line, heightOffset, lastRunStartColumn, columnWidthSinceLastRun,
                            lastRunStartIndex, charsSinceLastRun, measuredWidthForRun,
                            cursorColor, lastRunTypeface, lastRunStyle,
                            reverseVideo || invertCursorTextColor || lastRunInsideSelection,
                            mForceFixedWidth || lastRunFontWidthMismatch, lastRunNaturalWideGlyph);
                    }
                    measuredWidthForRun = 0.f;
                    lastRunStyle = style;
                    lastRunInsideCursor = insideCursor;
                    lastRunInsideSelection = insideSelection;
                    lastRunStartColumn = column;
                    lastRunStartIndex = currentCharIndex;
                    lastRunFontWidthMismatch = fontWidthMismatch;
                    lastRunNaturalWideGlyph = naturalWideGlyph;
                    lastRunPlaceholder = placeholder;
                    lastRunTypeface = typeface;
                }
                measuredWidthForRun += measuredCodePointWidth;
                column += codePointWcWidth;
                currentCharIndex += charsForCodePoint;
            }

            final int columnWidthSinceLastRun = columns - lastRunStartColumn;
            final int charsSinceLastRun = currentCharIndex - lastRunStartIndex;
            int cursorColor = lastRunInsideCursor ? cursorPaletteColor : 0;
            boolean invertCursorTextColor = lastRunInsideCursor && cursorShape == TerminalEmulator.TERMINAL_CURSOR_STYLE_BLOCK;
            addRun(line, heightOffset, lastRunStartColumn, columnWidthSinceLastRun, lastRunStartIndex, charsSinceLastRun,
                measuredWidthForRun, cursorColor, lastRunTypeface, lastRunStyle,
                reverseVideo || invertCursorTextColor || lastRunInsideSelection,
                mForceFixedWidth || lastRunFontWidthMismatch, lastRunNaturalWideGlyph);
        }
    }

    private void drawImages(Canvas canvas, List<TerminalGraphics.Placement> images, TerminalEmulator emulator,
                            int topRow, int minimumZ, int maximumZ, int visibleRows) {
        int save = canvas.save();
        canvas.clipRect(0, mFontLineSpacingAndAscent, emulator.mColumns * mFontWidth,
            mFontLineSpacingAndAscent + visibleRows * mFontLineSpacing);
        for (int i = 0, n = images.size(); i < n; i++) {
            TerminalGraphics.Placement p = images.get(i);
            if (p.z < minimumZ || p.z > maximumZ || p.row + p.clipBottom <= topRow ||
                p.row + p.clipTop >= topRow + visibleRows || p.sourceWidth <= 0 || p.sourceHeight <= 0) continue;
            int imageSave = canvas.save();
            float left = p.column * mFontWidth;
            float top = mFontLineSpacingAndAscent + (p.row - topRow) * mFontLineSpacing;
            canvas.clipRect(left + p.clipLeft * mFontWidth, top + p.clipTop * mFontLineSpacing,
                left + p.clipRight * mFontWidth, top + p.clipBottom * mFontLineSpacing);
            float width = p.widthCells * mFontWidth, height = p.heightCells * mFontLineSpacing;
            float scale = Math.min(width / p.sourceWidth, height / p.sourceHeight);
            float drawnWidth = p.sourceWidth * scale, drawnHeight = p.sourceHeight * scale;
            left += p.offsetXCells * mFontWidth + (width - drawnWidth) / 2;
            top += p.offsetYCells * mFontLineSpacing + (height - drawnHeight) / 2;
            Bitmap bitmap = mImageBitmaps.get(p.image);
            if (bitmap == null) {
                bitmap = Bitmap.createBitmap(p.image.pixels, p.image.width, p.image.height, Bitmap.Config.ARGB_8888);
                mImageBitmaps.put(p.image, bitmap);
            }
            mImageSource.set(p.sourceX, p.sourceY, p.sourceX + p.sourceWidth, p.sourceY + p.sourceHeight);
            mImageDestination.set(left, top, left + drawnWidth, top + drawnHeight);
            canvas.drawBitmap(bitmap, mImageSource, mImageDestination, null);
            canvas.restoreToCount(imageSave);
        }
        canvas.restoreToCount(save);
    }

    private void drawTextRun(Canvas canvas, char[] text, int[] palette, float y, int startColumn, int runWidthColumns,
                             int startCharIndex, int runWidthChars, float mes, int cursor, int cursorStyle,
                             Typeface typeface, long textStyle, boolean reverseVideo, boolean forceCellWidth,
                             boolean naturalWideGlyph) {
        int foreColor = TextStyle.decodeForeColor(textStyle);
        final int effect = TextStyle.decodeEffect(textStyle);
        int backColor = TextStyle.decodeBackColor(textStyle);
        final boolean bold = (effect & (TextStyle.CHARACTER_ATTRIBUTE_BOLD | TextStyle.CHARACTER_ATTRIBUTE_BLINK)) != 0;
        final boolean underline = (effect & TextStyle.CHARACTER_ATTRIBUTE_UNDERLINE) != 0;
        final boolean strikeThrough = (effect & TextStyle.CHARACTER_ATTRIBUTE_STRIKETHROUGH) != 0;
        final boolean dim = (effect & TextStyle.CHARACTER_ATTRIBUTE_DIM) != 0;

        if ((foreColor & 0xff000000) != 0xff000000) {
            // Let bold have bright colors if applicable (one of the first 8):
            if (bold && foreColor >= 0 && foreColor < 8) foreColor += 8;
            foreColor = palette[foreColor];
        }

        if ((backColor & 0xff000000) != 0xff000000) {
            backColor = palette[backColor];
        }

        // Reverse video here if _one and only one_ of the reverse flags are set:
        final boolean reverseVideoHere = reverseVideo ^ (effect & (TextStyle.CHARACTER_ATTRIBUTE_INVERSE)) != 0;
        if (reverseVideoHere) {
            int tmp = foreColor;
            foreColor = backColor;
            backColor = tmp;
        }

        float left = startColumn * mFontWidth;
        float right = left + runWidthColumns * mFontWidth;

        if (mDrawPass != 2 && (backColor != palette[TextStyle.COLOR_INDEX_BACKGROUND] ||
            (mCanvasBackgroundOverride != null && backColor != mCanvasBackgroundOverride) ||
            TextStyle.decodeBackColor(textStyle) != TextStyle.COLOR_INDEX_BACKGROUND || reverseVideoHere)) {
            // Default cells also need paint when the canvas margins use a different color.
            mTextPaint.setColor(backColor);
            canvas.drawRect(left, y - mFontLineSpacingAndAscent + mFontAscent, right, y, mTextPaint);
        }

        if (mDrawPass == 1) return;

        if (cursor != 0) {
            mTextPaint.setColor(cursor);
            float cursorHeight = mFontLineSpacingAndAscent - mFontAscent;
            float cursorRight = right;
            if (cursorStyle == TerminalEmulator.TERMINAL_CURSOR_STYLE_UNDERLINE) cursorHeight /= 4.;
            else if (cursorStyle == TerminalEmulator.TERMINAL_CURSOR_STYLE_BAR)
                cursorRight -= ((cursorRight - left) * 3) / 4.;
            canvas.drawRect(left, y - cursorHeight, cursorRight, y, mTextPaint);
        }

        if (runWidthChars > 0 && Character.codePointAt(text, startCharIndex, startCharIndex + runWidthChars) == KittyPlaceholders.CODE_POINT)
            return; // Placeholder colors/combining marks are metadata, never visible glyphs.

        if ((effect & TextStyle.CHARACTER_ATTRIBUTE_INVISIBLE) == 0) {
            if (dim) {
                int red = (0xFF & (foreColor >> 16));
                int green = (0xFF & (foreColor >> 8));
                int blue = (0xFF & foreColor);
                // Dim color handling used by libvte which in turn took it from xterm
                // (https://bug735245.bugzilla-attachments.gnome.org/attachment.cgi?id=284267):
                red = red * 2 / 3;
                green = green * 2 / 3;
                blue = blue * 2 / 3;
                foreColor = 0xFF000000 + (red << 16) + (green << 8) + blue;
            }

            mTextPaint.setTypeface(typeface == null ? mTypeface : typeface);
            mTextPaint.setFakeBoldText(false);
            mTextPaint.setTextSkewX(0.f);
            mTextPaint.setColor(foreColor);

            final float primaryBaseline = y - mFontLineSpacingAndAscent;
            if (naturalWideGlyph) {
                // Keep the cell geometry above untouched. Only the shaped glyph is transformed.
                // Text bounds, rather than advance, account for left/right bearings when centering.
                mTextPaint.setUnderlineText(false);
                mTextPaint.setStrikeThruText(false);
                Rect visualBounds = mGlyphBounds;
                mTextPaint.getTextBounds(text, startCharIndex, runWidthChars, visualBounds);
                TerminalGlyphPlacement.Result placement = TerminalGlyphPlacement.place(
                    left, right - left, y - mFontLineSpacing, y, primaryBaseline,
                    visualBounds.left, visualBounds.top, visualBounds.right, visualBounds.bottom, mes,
                    mGlyphRenderOptions.fallbackScale() * mFontFamily.getScale(typeface),
                    (mGlyphRenderOptions.fallbackBaselineOffsetEm() +
                        mFontFamily.getBaselineOffsetEm(typeface)) * mTextSize, mGlyphPlacement);

                canvas.save();
                canvas.translate(placement.originX, placement.baselineY);
                canvas.scale(placement.scale, placement.scale);
                canvas.drawTextRun(text, startCharIndex, runWidthChars, startCharIndex, runWidthChars,
                    0.0f, 0.0f, false, mTextPaint);
                canvas.restore();

                if (underline) drawLogicalDecoration(canvas, left, right,
                    placement.baselineY + placement.scale * mTextPaint.getUnderlinePosition(),
                    placement.scale * mTextPaint.getUnderlineThickness());
                if (strikeThrough) drawLogicalDecoration(canvas, left, right,
                    placement.baselineY + placement.scale * mTextPaint.getStrikeThruPosition(),
                    placement.scale * mTextPaint.getStrikeThruThickness());
            } else {
                mTextPaint.setUnderlineText(underline);
                mTextPaint.setStrikeThruText(strikeThrough);
                float measuredCellWidth = mes / mFontWidth;
                if (forceCellWidth && measuredCellWidth > 0.0f &&
                    Math.abs(measuredCellWidth - runWidthColumns) > 0.01) {
                    canvas.save();
                    canvas.scale(runWidthColumns / measuredCellWidth, 1.0f);
                    float scaledLeft = left * measuredCellWidth / runWidthColumns;
                    canvas.drawTextRun(text, startCharIndex, runWidthChars, startCharIndex, runWidthChars,
                        scaledLeft, primaryBaseline, false, mTextPaint);
                    canvas.restore();
                } else {
                    // The text alignment is the default Paint.Align.LEFT.
                    canvas.drawTextRun(text, startCharIndex, runWidthChars, startCharIndex, runWidthChars,
                        left, primaryBaseline, false, mTextPaint);
                }
            }
        }
    }

    private void drawLogicalDecoration(Canvas canvas, float left, float right, float centerY,
                                       float requestedThickness) {
        float thickness = Math.max(1.0f, requestedThickness);
        canvas.drawRect(left, centerY - thickness * 0.5f, right, centerY + thickness * 0.5f, mTextPaint);
    }

    /** Draw an underlined IME pre-edit buffer at the terminal cursor. */
    public void renderComposingText(TerminalEmulator emulator, Canvas canvas, int topRow,
                                    char[] text, int start, int len, int cursorOffsetInChars) {
        if (emulator == null || len <= 0) return;

        int cursorRow = emulator.getCursorRow();
        int cursorCol = emulator.getCursorCol();
        int visibleRow = cursorRow - topRow;
        if (visibleRow < 0 || visibleRow >= emulator.mRows) return;

        int[] palette = palette(emulator);
        boolean reverseVideo = emulator.isReverseVideo();
        long style = emulator.getScreen().getStyleAt(cursorRow, cursorCol) |
            TextStyle.CHARACTER_ATTRIBUTE_UNDERLINE;
        int effect = TextStyle.decodeEffect(style);
        boolean bold = (effect & (TextStyle.CHARACTER_ATTRIBUTE_BOLD | TextStyle.CHARACTER_ATTRIBUTE_BLINK)) != 0;
        boolean italic = (effect & TextStyle.CHARACTER_ATTRIBUTE_ITALIC) != 0;

        int runWidthColumns = columnsOccupied(text, start, len);
        if (runWidthColumns <= 0) runWidthColumns = 1;

        float heightOffset = mFontLineSpacingAndAscent + (visibleRow + 1) * mFontLineSpacing;
        float left = cursorCol * mFontWidth;

        // Erase the terminal cursor/cell beneath the preview, including the default background
        // which drawTextRun intentionally does not repaint.
        int backColor = TextStyle.decodeBackColor(style);
        if ((backColor & 0xff000000) != 0xff000000) backColor = palette[backColor];
        int foreColor = TextStyle.decodeForeColor(style);
        if ((foreColor & 0xff000000) != 0xff000000) {
            if ((effect & (TextStyle.CHARACTER_ATTRIBUTE_BOLD | TextStyle.CHARACTER_ATTRIBUTE_BLINK)) != 0 &&
                foreColor >= 0 && foreColor < 8) foreColor += 8;
            foreColor = palette[foreColor];
        }
        boolean reverseVideoHere = reverseVideo ^
            ((effect & TextStyle.CHARACTER_ATTRIBUTE_INVERSE) != 0);
        int visualBackground = reverseVideoHere ? foreColor : backColor;
        mTextPaint.setColor(visualBackground);
        mTextPaint.setStyle(Paint.Style.FILL);
        canvas.drawRect(left, heightOffset - mFontLineSpacing,
            left + runWidthColumns * mFontWidth, heightOffset, mTextPaint);

        int end = start + len;
        int columnOffset = 0;
        for (int charIndex = start; charIndex < end; ) {
            int clusterChars = glyphClusterLength(text, charIndex, end);
            int codePoint = Character.codePointAt(text, charIndex, end);
            int clusterColumns = Math.max(0, WcWidth.width(codePoint));
            if (clusterColumns == 0 && columnOffset == 0) clusterColumns = 1;
            Typeface typeface = mFontFamily.getTypefaceForText(text, charIndex, clusterChars, bold, italic);
            mTextPaint.setTypeface(typeface);
            mTextPaint.setFakeBoldText(false);
            mTextPaint.setTextSkewX(0.f);
            float measuredWidth = mTextPaint.measureText(text, charIndex, clusterChars);
            boolean naturalWideGlyph = mGlyphRenderOptions.naturalWideGlyphs() && clusterColumns == 2;
            drawTextRun(canvas, text, palette, heightOffset, cursorCol + columnOffset, clusterColumns,
                charIndex, clusterChars, measuredWidth, 0, 0, typeface, style, reverseVideo,
                !naturalWideGlyph && mForceFixedWidth, naturalWideGlyph);
            columnOffset += clusterColumns;
            charIndex += clusterChars;
        }

        // Show the IME's selection within its own composing span as a slim pre-edit cursor.
        if (cursorOffsetInChars >= 0 && cursorOffsetInChars <= len) {
            int columnsBeforeCursor = columnsOccupied(text, start, cursorOffsetInChars);
            float cursorX = left + columnsBeforeCursor * mFontWidth;
            float barWidth = Math.max(2.0f, mFontWidth * 0.12f);
            mTextPaint.setColor(foreColor);
            mTextPaint.setStyle(Paint.Style.FILL);
            canvas.drawRect(cursorX, heightOffset - mFontLineSpacing,
                cursorX + barWidth, heightOffset, mTextPaint);
        }
    }

    private int glyphClusterLength(char[] text, int start, int end) {
        int firstCodePoint = Character.codePointAt(text, start, end);
        int length = Character.charCount(firstCodePoint);
        while (start + length < end && WcWidth.width(text, start + length) <= 0) {
            int codePoint = Character.codePointAt(text, start + length, end);
            length += Character.charCount(codePoint);
        }
        return length;
    }

    private int columnsOccupied(char[] text, int start, int len) {
        int columns = 0;
        for (int offset = 0; offset < len; ) {
            char first = text[start + offset];
            int chars = Character.isHighSurrogate(first) && offset + 1 < len ? 2 : 1;
            int codePoint = chars == 2 ? Character.toCodePoint(first, text[start + offset + 1]) : first;
            columns += Math.max(0, WcWidth.width(codePoint));
            offset += chars;
        }
        return columns;
    }

    public float getFontWidth() {
        return mFontWidth;
    }

    public int getFontLineSpacing() {
        return mFontLineSpacing;
    }
}
