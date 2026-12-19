package com.anezium.rokidbus.plugin.lens

internal data class LiveFrameParagraphLine(
    val source: String,
    val bounds: FrozenLayoutRect,
)

internal data class LiveFrameParagraphBlock(
    val lines: List<LiveFrameParagraphLine>,
)

internal data class LiveFrameParagraph(
    val source: String,
    val bounds: FrozenLayoutRect,
    val lineBounds: List<FrozenLayoutRect>,
    val columnIndex: Int,
    val gapBelow: Float,
)

/** Segments current-frame OCR blocks before any stable paragraph identity is assigned. */
internal fun segmentLiveFrameParagraphs(
    blocks: List<LiveFrameParagraphBlock>,
): List<LiveFrameParagraph> =
    segmentFrozenParagraphs(
        blocks.map { block ->
            FrozenLayoutBlock(
                lines = block.lines.map { line ->
                    FrozenLayoutLine(text = line.source, bounds = line.bounds)
                },
            )
        },
    ).map { paragraph ->
        LiveFrameParagraph(
            source = paragraph.source,
            bounds = paragraph.bounds,
            lineBounds = paragraph.lines.map { it.bounds },
            columnIndex = paragraph.columnIndex,
            gapBelow = paragraph.gapBelow,
        )
    }

