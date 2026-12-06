package io.github.russianranger.esteria.core.companion;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * The pieces of a zone map, placed as the stock WorldMapFrame_Update (FrameXML WorldMapFrame.lua) places
 * them: twelve 256 x 256 detail tiles, four across and three down, of which the map shows the top-left
 * 1002 x 668; explored-area overlays cut into 256-pixel tiles whose last row and column are stored in the
 * next power-of-two size from 16 up.
 */
public final class MapTiles {
    public static final int WIDTH = 1002, HEIGHT = 668;
    static final int TILE = 256, DETAIL_TILES = 12, ACROSS = 4, MAX_OVERLAY_SIDE = 2048;

    private MapTiles() { }

    /** One texture and where it goes; u and v are the fractions of the texture's width and height it shows. */
    public static final class Tile {
        public final String path;
        public final int x, y, width, height;
        public final float u, v;
        Tile(String path, int x, int y, int width, int height, float u, float v) {
            this.path = path; this.x = x; this.y = y; this.width = width; this.height = height; this.u = u; this.v = v;
        }
    }

    /** The detail tiles for the add-on's tile prefix (Interface\WorldMap\file\file or file + level + "_"). */
    public static List<Tile> detail(String prefix) {
        if (prefix == null || prefix.isEmpty()) return Collections.emptyList();
        List<Tile> tiles = new ArrayList<>(DETAIL_TILES);
        for (int i = 1; i <= DETAIL_TILES; i++) {
            tiles.add(new Tile(prefix + i, (i - 1) % ACROSS * TILE, (i - 1) / ACROSS * TILE, TILE, TILE, 1, 1));
        }
        return tiles;
    }

    /** One overlay's tiles: name + 1 .. name + n, row by row. */
    public static List<Tile> overlay(String name, int width, int height, int x, int y) {
        if (name == null || name.isEmpty() || width <= 0 || height <= 0 || width > MAX_OVERLAY_SIDE || height > MAX_OVERLAY_SIDE)
            return Collections.emptyList();
        int across = (width + TILE - 1) / TILE, down = (height + TILE - 1) / TILE;
        List<Tile> tiles = new ArrayList<>(across * down);
        for (int j = 1; j <= down; j++) {
            int pixelHeight = j < down ? TILE : remainder(height), fileHeight = j < down ? TILE : file(pixelHeight);
            for (int k = 1; k <= across; k++) {
                int pixelWidth = k < across ? TILE : remainder(width), fileWidth = k < across ? TILE : file(pixelWidth);
                tiles.add(new Tile(name + ((j - 1) * across + k), x + TILE * (k - 1), y + TILE * (j - 1), pixelWidth, pixelHeight,
                    pixelWidth / (float) fileWidth, pixelHeight / (float) fileHeight));
            }
        }
        return tiles;
    }

    private static int remainder(int size) {
        int rest = size % TILE;
        return rest == 0 ? TILE : rest;
    }

    private static int file(int pixels) {
        int size = 16;
        while (size < pixels) size *= 2;
        return size;
    }
}
