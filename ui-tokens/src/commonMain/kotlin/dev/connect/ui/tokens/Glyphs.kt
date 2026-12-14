package dev.connect.ui.tokens

/**
 * The CONNECT icon language: small bitmap patterns rendered as dot grids by [DotGlyph] (visual-language-and-tokens.md
 * "DotGlyph — the component that carries the identity"). No imported icon set — every icon is one of these.
 */
class GlyphPattern(val name: String, val size: Int, val bits: BooleanArray) {
    init { require(bits.size == size * size) { "$name: ${bits.size} bits for a ${size}x$size glyph" } }
    operator fun get(x: Int, y: Int) = bits[y * size + x]

    companion object {
        /** Rows of `#` (dot) and `.` (no dot). */
        fun parse(name: String, vararg rows: String): GlyphPattern {
            val n = rows.size
            require(rows.all { it.length == n }) { "$name must be square" }
            return GlyphPattern(name, n, BooleanArray(n * n) { rows[it / n][it % n] == '#' })
        }
    }
}

object Glyphs {
    val PHONE = GlyphPattern.parse("phone",
        "..####..",
        "..#..#..",
        "..#..#..",
        "..#..#..",
        "..#..#..",
        "..#..#..",
        "..#.##..",
        "..####..")
    val TABLET = GlyphPattern.parse("tablet",
        ".######.",
        ".#....#.",
        ".#....#.",
        ".#....#.",
        ".#....#.",
        ".#....#.",
        ".#..#.#.",
        ".######.")
    val LAPTOP = GlyphPattern.parse("laptop",
        "........",
        ".######.",
        ".#....#.",
        ".#....#.",
        ".#....#.",
        ".######.",
        "########",
        "........")
    val DESKTOP = GlyphPattern.parse("desktop",
        "########",
        "#......#",
        "#......#",
        "#......#",
        "########",
        "...##...",
        "..####..",
        "........")
    val FILE = GlyphPattern.parse("file",
        ".####...",
        ".#..##..",
        ".#...##.",
        ".#....#.",
        ".#....#.",
        ".#....#.",
        ".#....#.",
        ".######.")
    val SEND = GlyphPattern.parse("send",
        "...##...",
        "..####..",
        ".#.##.#.",
        "...##...",
        "...##...",
        "...##...",
        "...##...",
        "........")
    val RECEIVE = GlyphPattern.parse("receive",
        "........",
        "...##...",
        "...##...",
        "...##...",
        "...##...",
        ".#.##.#.",
        "..####..",
        "...##...")
    val LINK = GlyphPattern.parse("link",
        "........",
        "........",
        "##....##",
        "#.#..#.#",
        "#..##..#",
        "#.#..#.#",
        "##....##",
        "........")
    val UNLINK = GlyphPattern.parse("unlink",
        "........",
        "........",
        "##....##",
        "#.#..#.#",
        "#......#",
        "#.#..#.#",
        "##....##",
        "........")
    val BELL = GlyphPattern.parse("bell",
        "...##...",
        "..####..",
        ".#....#.",
        ".#....#.",
        ".#....#.",
        "#......#",
        "########",
        "...##...")
    val CLIPBOARD = GlyphPattern.parse("clipboard",
        "..####..",
        ".##..##.",
        ".#....#.",
        ".#.##.#.",
        ".#....#.",
        ".#.##.#.",
        ".#....#.",
        ".######.")
    val CURSOR = GlyphPattern.parse("cursor",
        "#.......",
        "##......",
        "#.#.....",
        "#..#....",
        "#...#...",
        "#..###..",
        "#.#.....",
        "##......")
    val BATTERY = GlyphPattern.parse("battery",
        "........",
        "........",
        "#######.",
        "#.####.#",
        "#.####.#",
        "#######.",
        "........",
        "........")
    val LOCK = GlyphPattern.parse("lock",
        "..####..",
        ".#....#.",
        ".#....#.",
        "########",
        "#......#",
        "#..##..#",
        "#......#",
        "########")
    val CHECK = GlyphPattern.parse("check",
        "........",
        ".......#",
        "......#.",
        ".....#..",
        "#...#...",
        ".#.#....",
        "..#.....",
        "........")
    val CROSS = GlyphPattern.parse("cross",
        "........",
        ".#....#.",
        "..#..#..",
        "...##...",
        "...##...",
        "..#..#..",
        ".#....#.",
        "........")
    val PLUS = GlyphPattern.parse("plus",
        "........",
        "...##...",
        "...##...",
        ".######.",
        ".######.",
        "...##...",
        "...##...",
        "........")
    val WIFI = GlyphPattern.parse("wifi",
        "........",
        "..####..",
        ".#....#.",
        "#..##..#",
        "..#..#..",
        "........",
        "...##...",
        "........")
    val ALERT = GlyphPattern.parse("alert",
        "...##...",
        "...##...",
        "...##...",
        "...##...",
        "...##...",
        "........",
        "...##...",
        "...##...")
    val GEAR = GlyphPattern.parse("gear",
        "...##...",
        ".#.##.#.",
        "..####..",
        "###..###",
        "###..###",
        "..####..",
        ".#.##.#.",
        "...##...")
    val PAIR = GlyphPattern.parse("pair",
        "........",
        "##....##",
        "##....##",
        "..#..#..",
        "...##...",
        "..#..#..",
        "##....##",
        "##....##")
    val PAUSE = GlyphPattern.parse("pause",
        "........",
        ".##..##.",
        ".##..##.",
        ".##..##.",
        ".##..##.",
        ".##..##.",
        ".##..##.",
        "........")
    val PLAY = GlyphPattern.parse("play",
        "........",
        ".##.....",
        ".####...",
        ".######.",
        ".######.",
        ".####...",
        ".##.....",
        "........")
    val SEARCH = GlyphPattern.parse("search",
        "..###...",
        ".#...#..",
        "#.....#.",
        "#.....#.",
        "#.....#.",
        ".#...#..",
        "..####..",
        "......##")

    val NEXT = GlyphPattern.parse("next",
        "........",
        "#...#..#",
        "##..##.#",
        "###.####",
        "###.####",
        "##..##.#",
        "#...#..#",
        "........")
    val PREV = GlyphPattern.parse("prev",
        "........",
        "#..#...#",
        "#.##..##",
        "####.###",
        "####.###",
        "#.##..##",
        "#..#...#",
        "........")
    val MUSIC = GlyphPattern.parse("music",
        "........",
        "..######",
        "..#....#",
        "..#....#",
        "..#....#",
        "###..###",
        "###..###",
        "........")

    // app-shell.md: the four destinations and the PC window's own controls.
    val HOME = GlyphPattern.parse("home",
        "...##...",
        "..####..",
        ".##..##.",
        "##....##",
        ".#....#.",
        ".#.##.#.",
        ".#.##.#.",
        ".######.")
    val GRID = GlyphPattern.parse("grid",
        "###..###",
        "###..###",
        "###..###",
        "........",
        "........",
        "###..###",
        "###..###",
        "###..###")
    val KEYBOARD = GlyphPattern.parse("keyboard",
        "........",
        "########",
        "#.#.#.##",
        "########",
        "##.#.#.#",
        "########",
        "#..##..#",
        "########")
    val MINUS = GlyphPattern.parse("minus",
        "........",
        "........",
        "........",
        "........",
        "########",
        "........",
        "........",
        "........")
    val SQUARE = GlyphPattern.parse("square",
        "........",
        ".######.",
        ".#....#.",
        ".#....#.",
        ".#....#.",
        ".#....#.",
        ".######.",
        "........")

    /** 5×5 so it fits the ~10 px Island stub at the tiny dot size. */
    val CHEVRON_DOWN = GlyphPattern.parse("chevron-down",
        ".....",
        "#...#",
        ".#.#.",
        "..#..",
        ".....")
    val CHEVRON_UP = GlyphPattern.parse("chevron-up",
        ".....",
        "..#..",
        ".#.#.",
        "#...#",
        ".....")

    val CHEVRON_LEFT = GlyphPattern.parse("chevron-left",
        ".....",
        "..#..",
        ".#...",
        "..#..",
        ".....")
    val CHEVRON_RIGHT = GlyphPattern.parse("chevron-right",
        ".....",
        "..#..",
        "...#.",
        "..#..",
        ".....")

    val all: List<GlyphPattern> = listOf(PHONE, TABLET, LAPTOP, DESKTOP, FILE, SEND, RECEIVE, LINK, UNLINK, BELL, CLIPBOARD,
        CURSOR, BATTERY, LOCK, CHECK, CROSS, PLUS, WIFI, ALERT, GEAR, PAIR, PAUSE, PLAY, NEXT, PREV, MUSIC, SEARCH,
        CHEVRON_DOWN, CHEVRON_UP, CHEVRON_LEFT, CHEVRON_RIGHT, HOME, GRID, KEYBOARD, MINUS, SQUARE)

    /** The device glyph for a platform name from the API. */
    fun forPlatform(platform: String, tablet: Boolean = false) = when (platform.uppercase()) {
        "ANDROID" -> if (tablet) TABLET else PHONE
        "WINDOWS", "LINUX", "MACOS" -> LAPTOP
        else -> DESKTOP
    }
}
