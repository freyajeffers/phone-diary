package com.jeffers.phonediary

import com.jeffers.phonediary.media.QrFrameReader
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * The decoder half of the code scanner, tested without a camera.
 *
 * The squares are rendered here by the app's own small encoder... which it does not
 * have. So they are baked strings: the same reference symbols the portal's encoder is
 * checked against (portal/test/qr-reference.json), so a square this test reads was drawn
 * by an encoder sharing no code with the one on the phone.
 */
class QrFrameReaderTest {
    /** "A" at version 1, error correction M, mask 3, from portal/test/qr-reference.json. */
    private val a =
        listOf(
            "#######.##.#..#######",
            "#.....#.##..#.#.....#",
            "#.###.#...###.#.###.#",
            "#.###.#.#.#...#.###.#",
            "#.###.#...##..#.###.#",
            "#.....#..#.##.#.....#",
            "#######.#.#.#.#######",
            "........#..##........",
            "#.##.###...##.#..#.##",
            "##.##....######..#...",
            "#..##.##.#.#.....##.#",
            ".#.#.#.....#..######.",
            "########.##.#..#..##.",
            "........#..#..#..#.##",
            "#######.#####..#.#.##",
            "#.....#.##.....##.#..",
            "#.###.#..##.#####...#",
            "#.###.#.##.#..######.",
            "#.###.#.##..#.##.....",
            "#.....#..##..#.#..#..",
            "#######.##...#..#..#.",
        )

    private fun pixels(
        rows: List<String>,
        scale: Int = 4,
        quiet: Int = 4,
    ): Pair<ByteArray, Pair<Int, Int>> {
        val size = rows.size
        val side = (size + quiet * 2) * scale
        val out = ByteArray(side * side) { 0xFF.toByte() }
        for (row in 0 until size) {
            for (column in 0 until size) {
                if (rows[row][column] != '#') continue
                for (dy in 0 until scale) {
                    for (dx in 0 until scale) {
                        val y = (row + quiet) * scale + dy
                        val x = (column + quiet) * scale + dx
                        out[y * side + x] = 0
                    }
                }
            }
        }
        return out to (side to side)
    }

    @Test
    fun `reads a QR square drawn by an independent encoder`() {
        val (bytes, size) = pixels(a)
        assertEquals("A", QrFrameReader.decodeLuminance(bytes, size.first, size.second))
    }

    @Test
    fun `reads it even when a module is wrong, because the error correction can repair it`() {
        val damaged = a.toMutableList()
        damaged[10] = damaged[10].replaceRange(5, 6, if (damaged[10][5] == '#') "." else "#")
        val (bytes, size) = pixels(damaged)
        assertEquals("A", QrFrameReader.decodeLuminance(bytes, size.first, size.second))
    }

    @Test
    fun `a plain wall is not a code`() {
        assertNull(QrFrameReader.decodeLuminance(ByteArray(64 * 64) { 0x80.toByte() }, 64, 64))
    }

    @Test
    fun `a frame with no pixels is refused rather than read`() {
        assertNull(QrFrameReader.decodeLuminance(ByteArray(0), 0, 0))
        assertNull(QrFrameReader.decodeLuminance(ByteArray(10), 64, 64))
    }
}
