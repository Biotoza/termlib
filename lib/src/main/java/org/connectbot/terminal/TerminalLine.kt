/*
 * ConnectBot Terminal
 * Copyright 2025 Kenny Root
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package org.connectbot.terminal

import androidx.compose.runtime.Immutable
import androidx.compose.ui.graphics.Color

/**
 * Represents a single line in the terminal screen.
 *
 * Each line is immutable and tracks its last modification time for efficient redraws.
 * This is part of the architecture where each terminal line is a separate Kotlin class.
 *
 * Storage is run-compressed: cells with identical formatting share one [LineRun]
 * instead of one [Cell] object per column (see [LineRun] for the memory math).
 * The legacy [cells] constructor remains for callers/tests that think per-cell;
 * it converts eagerly and groups adjacent same-style cells into runs.
 */
@Immutable
internal class TerminalLine(
    val row: Int,
    val runs: List<LineRun>,
    val lastModified: Long = System.nanoTime(),
    val semanticSegments: List<SemanticSegment> = emptyList(),
    /**
     * True if this line ended with a soft wrap (visual line break due to terminal width),
     * false if it ended with a hard break (actual newline character).
     *
     * This is used when copying text to avoid inserting spurious newlines in wrapped
     * long commands. For example, a command like "echo foo bar baz..." that wraps to
     * multiple lines should be copied as a single line without embedded newlines.
     */
    val softWrapped: Boolean = false,
    // Inline images visible on this line (#583), sorted by z band then asset id.
    // Filled in by the emulator when building a snapshot; empty otherwise.
    val images: List<ImageSlice> = emptyList(),
) {
    /**
     * Legacy per-cell factory: converts [cells] to runs, grouping adjacent
     * cells whose style renders identically. Content is preserved byte-for-byte.
     * Declared as a companion `invoke` so `TerminalLine(row = …, cells = …)`
     * call sites keep working with named arguments.
     */

    /**
     * Structural copy (replaces the compiler-generated data-class copy()).
     */
    fun copy(
        row: Int = this.row,
        runs: List<LineRun> = this.runs,
        lastModified: Long = this.lastModified,
        semanticSegments: List<SemanticSegment> = this.semanticSegments,
        softWrapped: Boolean = this.softWrapped,
        images: List<ImageSlice> = this.images,
    ): TerminalLine = TerminalLine(row, runs, lastModified, semanticSegments, softWrapped, images)

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is TerminalLine) return false
        return row == other.row &&
            runs == other.runs &&
            lastModified == other.lastModified &&
            semanticSegments == other.semanticSegments &&
            softWrapped == other.softWrapped &&
            images == other.images
    }

    override fun hashCode(): Int {
        var result = row
        result = 31 * result + runs.hashCode()
        result = 31 * result + lastModified.hashCode()
        result = 31 * result + semanticSegments.hashCode()
        result = 31 * result + softWrapped.hashCode()
        result = 31 * result + images.hashCode()
        return result
    }

    override fun toString(): String =
        "TerminalLine(row=$row, runs=${runs.size}, softWrapped=$softWrapped, images=${images.size})"

    /** Number of cells (columns) in this line. */
    val cellCount: Int by lazy {
        var n = 0
        for (r in runs) n += r.cellCount
        n
    }

    /**
     * Legacy per-cell view of this line, materialized on first access and
     * cached. Bulk storage stays run-compressed; consumers that still speak
     * per-cell (selection, accessibility, resize paths) pay the expansion
     * only when they actually touch the line — the render hot path iterates
     * [runs] directly and never triggers this.
     */
    val cells: List<Cell> by lazy { materializeCells() }

    /**
     * Get the text content of this line as a string.
     */
    val text: String by lazy {
        buildString {
            runs.forEach { run ->
                for (i in run.text.indices) {
                    if (run.isImagePlaceholderAt(i)) {
                        append(' ')
                    } else {
                        append(run.text[i])
                        run.combiningAt(i).forEach { append(it) }
                    }
                }
            }
        }
    }

    /**
     * Text with one character per terminal cell.
     *
     * This keeps string indexes aligned with cell columns for hit-testing and
     * URL range calculations. Combining characters are intentionally omitted
     * because they do not occupy their own terminal cells.
     */
    internal val columnText: String by lazy {
        buildString {
            runs.forEach { run ->
                for (i in run.text.indices) {
                    append(if (run.isImagePlaceholderAt(i)) ' ' else run.text[i])
                }
            }
        }
    }

    /**
     * Get the semantic type at a specific column.
     * Returns DEFAULT if no segment covers that column.
     */
    fun getSemanticTypeAt(col: Int): SemanticType = semanticSegments.firstOrNull { it.contains(col) }?.semanticType
        ?: SemanticType.DEFAULT

    /**
     * Get all segments of a specific semantic type.
     */
    fun getSegmentsOfType(type: SemanticType): List<SemanticSegment> = semanticSegments.filter { it.semanticType == type }

    /**
     * Check if this line contains any prompt segments.
     */
    fun hasPrompt(): Boolean = semanticSegments.any { it.semanticType == SemanticType.PROMPT }

    /**
     * Materialize the cell at column [col] in the legacy per-cell model.
     * Intended for consumers that still speak cells (selection, accessibility).
     * Returns null when [col] is outside the line.
     */
    fun getCellAt(col: Int): Cell? {
        if (col < 0) return null
        var offset = 0
        for (run in runs) {
            val n = run.cellCount
            if (col < offset + n) {
                return run.cellAt(col - offset)
            }
            offset += n
        }
        return null
    }

    /**
     * Display width (1 or 2) of the cell at column [col]; 1 when out of range.
     */
    fun widthAt(col: Int): Int {
        if (col < 0) return 1
        var offset = 0
        for (run in runs) {
            val n = run.cellCount
            if (col < offset + n) return run.widthAt(col - offset)
            offset += n
        }
        return 1
    }

    /**
     * Iterate this line's runs.
     */
    fun forEachRun(block: (LineRun) -> Unit) {
        runs.forEach(block)
    }

    /**
     * Auto-detected URLs in the line text (not from OSC 8 semanticSegments).
     * Lazily computed and cached per TerminalLine instance.
     * Each triple is (startCol, endColExclusive, url).
     */
    internal val autoDetectedUrls: List<Triple<Int, Int, String>> by lazy {
        if (cellCount == 0) return@lazy emptyList()
        URL_REGEX.findAll(columnText).mapNotNull { match ->
            val trimmed = match.value.trimDetectedUrl()
            if (trimmed.isEmpty()) {
                null
            } else {
                Triple(match.range.first, match.range.first + trimmed.length, trimmed)
            }
        }.toList()
    }

    /**
     * Get the hyperlink URL at a specific column, if any.
     * Checks OSC 8 semantic segments first. If no OSC 8 segment covers the column and
     * [autoDetectUrls] is true, falls back to plain-text URL auto-detection.
     * Returns null if no hyperlink covers that column.
     *
     * @param col The zero-based column index to query.
     * @param autoDetectUrls Whether to fall back to auto-detected plain-text URLs when no
     *                       OSC 8 segment is present. Defaults to false.
     */
    fun getHyperlinkUrlAt(col: Int, autoDetectUrls: Boolean = false): String? {
        // OSC 8 segments take priority
        val osc8 = semanticSegments.firstOrNull {
            it.semanticType == SemanticType.HYPERLINK && it.contains(col)
        }?.metadata
        if (osc8 != null) return osc8
        // Fallback: auto-detected plain-text URLs (only when enabled)
        if (!autoDetectUrls) return null
        return autoDetectedUrls.firstOrNull { col >= it.first && col < it.second }?.third
    }

    /**
     * Get the prompt ID for this line (from the first segment that has one).
     */
    val promptId: Int
        get() = semanticSegments.firstOrNull { it.promptId >= 0 }?.promptId ?: -1

    /**
     * A single cell in the terminal line with character and formatting.
     * Retained as the per-cell materialized view (and legacy construction API);
     * bulk storage uses [LineRun].
     */
    @Immutable
    data class Cell(
        val char: Char,
        val combiningChars: List<Char> = emptyList(),
        val fgColor: Color,
        val bgColor: Color,
        val bold: Boolean = false,
        val italic: Boolean = false,
        // 0=none, 1=single, 2=double, 3=curly
        val underline: Int = 0,
        val blink: Boolean = false,
        val reverse: Boolean = false,
        val strike: Boolean = false,
        // 1 for normal, 2 for fullwidth (CJK)
        val width: Int = 1,
        // Kitty unicode-placeholder metadata (#583): the low image id (native chars[14])
        // and the placement id carried on the raw foreground colour. 0 for normal cells.
        val imageId: Long = 0L,
        val placementId: Long = 0L,
    )

    companion object {
        /**
         * Legacy per-cell factory: `TerminalLine(row = …, cells = …)` with
         * named arguments resolves to this invoke when no constructor matches.
         */
        operator fun invoke(
            row: Int,
            cells: List<Cell>,
            lastModified: Long = System.nanoTime(),
            semanticSegments: List<SemanticSegment> = emptyList(),
            softWrapped: Boolean = false,
            images: List<ImageSlice> = emptyList(),
        ): TerminalLine = TerminalLine(
            row = row,
            runs = packCells(cells),
            lastModified = lastModified,
            semanticSegments = semanticSegments,
            softWrapped = softWrapped,
            images = images,
        )

        /**
         * Shared empty list to avoid allocation for 99% of cells without combining chars.
         * This single shared instance prevents ~1,920 empty list allocations per frame.
         */
        val EMPTY_COMBINING_CHARS = emptyList<Char>()

        /**
         * URL regex for auto-detection in terminal text. Matches:
         * - http://, https://, and ftp:// URLs (with any host including IP:port)
         * - Bare domain names with common TLDs, optional :port and /path
         * - IP:port patterns (e.g. 192.168.1.1:8080, 10.0.0.1:3000)
         *
         * Pure Kotlin regex (no android.util.Patterns dependency) for JUnit testability.
         */
        internal val URL_REGEX = Regex(
            // Scheme URLs: http(s)://... or ftp://...
            """(?:https?://|ftp://)[^\s<>"{}|\\^`\[\]]+""" +
                // Bare domains with common TLDs, optional :port and /path.
                // `in`, `cc` and `app` are deliberately absent: as file extensions
                // and package suffixes (`Makefile.in`, `main.cc`, `sh.haven.app`)
                // they turn up in terminal output far more often than as domains. (#385)
                """|(?:[a-zA-Z0-9](?:[a-zA-Z0-9-]*[a-zA-Z0-9])?\.)+""" +
                """(?:com|org|net|edu|gov|io|dev|co|uk|de|fr|jp|ru|br|au|us|info|biz|me|tv)""" +
                // The TLD has to end the token: no trailing letter/digit/hyphen (else
                // `nginx.conf` matches `nginx.co`) and no further dotted segment (else
                // `scipy.io.wavfile` matches `scipy.io`). A trailing `.` with nothing
                // word-like after it is fine — trimDetectedUrl drops it. (#385)
                """(?![a-zA-Z0-9-]|\.[a-zA-Z0-9])""" +
                """(?::\d{1,5})?""" +
                """(?:/[^\s<>"{}|\\^`\[\]]*)?""" +
                // IP:port (e.g. 192.168.1.1:8080) — require port to avoid matching version numbers
                """|(?:\d{1,3}\.){3}\d{1,3}:\d{1,5}(?:/[^\s<>"{}|\\^`\[\]]*)?""",
        )

        /**
         * Create an empty line with default cells.
         */
        fun empty(row: Int, cols: Int, defaultFg: Color = Color.White, defaultBg: Color = Color.Black): TerminalLine {
            val style = RunStyle.fromCell(
                Cell(
                    char = '\u0000',
                    fgColor = defaultFg,
                    bgColor = defaultBg,
                ),
            )
            val run = LineRun(
                text = String(CharArray(cols) { '\u0000' }),
                style = style,
            )
            return TerminalLine(row = row, runs = listOf(run), softWrapped = false)
        }

        /**
         * Pack a per-cell list into runs, grouping adjacent cells with an
         * identical render style. Content is preserved byte-for-byte.
         */
        private fun packCells(cells: List<Cell>): List<LineRun> {
            if (cells.isEmpty()) return emptyList()
            val out = ArrayList<LineRun>(4)
            var groupStart = 0
            var groupStyle = RunStyle.fromCell(cells[0])
            for (i in 1 until cells.size) {
                if (!groupStyle.matches(cells[i])) {
                    out.add(LineRun.fromCells(cells.subList(groupStart, i)))
                    groupStart = i
                    groupStyle = RunStyle.fromCell(cells[i])
                }
            }
            out.add(LineRun.fromCells(cells.subList(groupStart, cells.size)))
            return out
        }
    }

    /** Expand runs back into the per-cell model (used by the lazy [cells] view). */
    private fun materializeCells(): List<Cell> {
        if (runs.isEmpty()) return emptyList()
        val out = ArrayList<Cell>(cellCount)
        for (run in runs) {
            for (i in run.text.indices) {
                out.add(run.cellAt(i))
            }
        }
        return out
    }
}

/**
 * True when this cell is a Kitty unicode placeholder for an inline-image slice
 * (#583): the base codepoint U+10EEEE stored as a surrogate pair across
 * [TerminalLine.Cell.char] (high) and `combiningChars[0]` (low). The payload
 * diacritics follow in `combiningChars[1..3]`.
 */
internal val TerminalLine.Cell.isImagePlaceholder: Boolean
    get() = char == '\uDBFB' && combiningChars.firstOrNull() == '\uDEEE'

/**
 * True when [codepoint] is an invisible Unicode format control (Category Cf) that
 * has no visual glyph in a character-cell terminal and does not participate in
 * glyph shaping (ZWNJ U+200C, ZWJ U+200D, and emoji tag characters U+E0020..U+E007F
 * are preserved so emoji ZWJ/flag sequences and cursive shaping work).
 *
 * Notably includes U+FFF9..U+FFFB (Interlinear Annotation Anchor/Separator/Terminator)
 * and U+1D173..U+1D17A (Musical Symbol Begin/End Beam/Tie/Slur/Phrase): libvterm
 * classifies them as zero-width combining codepoints attached to the preceding cell,
 * and Unicode omits them from Default_Ignorable_Code_Point, so HarfBuzz/Minikin would
 * otherwise draw a missing-glyph .notdef box one cell to the right (around the next
 * cell's character).
 */
internal fun isNonRenderingFormatCodepoint(codepoint: Int): Boolean = when (codepoint) {
    0x200B, // ZERO WIDTH SPACE
    0x200E,
    0x200F, // LRM, RLM
    0xFEFF, // ZERO WIDTH NO-BREAK SPACE (BOM)
    0xE0001, // LANGUAGE TAG
    -> true

    in 0x202A..0x202E, // Bidi embedding/override controls
    in 0x2060..0x206F, // Word joiner, invisible operators, bidi isolates, deprecated format controls
    in 0xFFF9..0xFFFB, // Interlinear annotation anchor/separator/terminator
    in 0x1D173..0x1D17A, // Musical symbol beam/tie/slur/phrase controls
    -> true

    else -> false
}

internal fun TerminalLine.Cell.renderableText(): String? {
    if (isImagePlaceholder) return null
    return renderableRunText(char, combiningChars)
}

/**
 * Run-storage mirror of [TerminalLine.Cell.renderableText] for the hd8 render
 * path: the same format-control filtering, fed from a run's [char] plus
 * [combiningChars] slice instead of a Cell object (the render hot path never
 * materializes Cells). Returns null when nothing should be drawn.
 */
internal fun renderableRunText(char: Char, combiningChars: List<Char>): String? {
    if (combiningChars.isEmpty()) {
        if (char == ' ' || char == '\u0000' || isNonRenderingFormatCodepoint(char.code)) {
            return null
        }
        return char.toString()
    }

    var needsFilter = char == '\u0000' || char.isHighSurrogate() || isNonRenderingFormatCodepoint(char.code)
    if (!needsFilter) {
        for (i in combiningChars.indices) {
            val ch = combiningChars[i]
            if (ch == '\u0000' || ch.isHighSurrogate() || isNonRenderingFormatCodepoint(ch.code)) {
                needsFilter = true
                break
            }
        }
    }
    if (!needsFilter) {
        return buildString(1 + combiningChars.size) {
            append(char)
            for (i in combiningChars.indices) append(combiningChars[i])
        }
    }

    val totalUnits = 1 + combiningChars.size
    val filtered = buildString(totalUnits) {
        var idx = 0
        while (idx < totalUnits) {
            val hi = if (idx == 0) char else combiningChars[idx - 1]
            if (hi.isHighSurrogate() && idx + 1 < totalUnits) {
                val lo = combiningChars[idx]
                if (lo.isLowSurrogate()) {
                    val cp = Character.toCodePoint(hi, lo)
                    if (!isNonRenderingFormatCodepoint(cp)) {
                        append(hi)
                        append(lo)
                    }
                    idx += 2
                    continue
                }
            }
            if (hi != '\u0000' && !isNonRenderingFormatCodepoint(hi.code)) {
                append(hi)
            }
            idx += 1
        }
    }
    if (filtered.isEmpty() || filtered == " ") {
        return null
    }
    return filtered
}

/**
 * Append [cell]'s plain-text representation for clipboard copy: inline-image
 * placeholders copy as a space, and non-Default_Ignorable annotation/scoping
 * anchors (U+FFF9..U+FFFB, U+1D173..U+1D17A) are omitted per Unicode §23.8 so
 * pasted text does not render .notdef boxes in target apps.
 */
internal fun StringBuilder.appendCopyableCell(cell: TerminalLine.Cell) {
    if (cell.isImagePlaceholder) {
        append(' ')
        return
    }
    val extra = cell.combiningChars
    if (extra.isEmpty()) {
        val c = cell.char
        if (c.code !in 0xFFF9..0xFFFB) {
            append(c)
        }
        return
    }
    val totalUnits = 1 + extra.size
    var idx = 0
    while (idx < totalUnits) {
        val hi = if (idx == 0) cell.char else extra[idx - 1]
        if (hi.isHighSurrogate() && idx + 1 < totalUnits) {
            val lo = extra[idx]
            if (lo.isLowSurrogate()) {
                val cp = Character.toCodePoint(hi, lo)
                if (cp !in 0x1D173..0x1D17A) {
                    append(hi)
                    append(lo)
                }
                idx += 2
                continue
            }
        }
        if (hi.code !in 0xFFF9..0xFFFB) {
            append(hi)
        }
        idx += 1
    }
}

/**
 * True when the cell at [index] inside this run is a Kitty unicode placeholder
 * (#583). Mirror of [TerminalLine.Cell.isImagePlaceholder] for run storage.
 */
internal fun LineRun.isImagePlaceholderAt(index: Int): Boolean {
    if (text[index] != '\uDBFB') return false
    val c = combining
    if (c == null) return false
    return c[index].firstOrNull() == '\uDEEE'
}
