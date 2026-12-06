package io.github.russianranger.esteria.companion;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.Rect;
import android.graphics.RectF;
import android.view.GestureDetector;
import android.view.MotionEvent;
import android.view.View;
import io.github.russianranger.esteria.core.companion.CompanionState;
import io.github.russianranger.esteria.core.companion.MapTiles;
import java.util.ArrayList;
import java.util.List;
import java.util.function.IntConsumer;

/**
 * The player's zone map drawn from the client's own map textures: the detail tiles, explored-area overlays,
 * numbered quest markers and the player's arrow. A tap on a marker opens its quest; a double tap zooms in
 * on the player (and out again).
 */
final class MapCanvas extends View {
    private static final String ARROW = "Interface\\Minimap\\MinimapArrow";
    private final Paint bitmaps = new Paint(Paint.FILTER_BITMAP_FLAG | Paint.ANTI_ALIAS_FLAG);
    private final Paint fill = new Paint(Paint.ANTI_ALIAS_FLAG), text = new Paint(Paint.ANTI_ALIAS_FLAG), edge = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Rect source = new Rect();
    private final RectF target = new RectF();
    private final Path arrow = new Path();
    private final GestureDetector gestures;
    private final float density;
    private final IntConsumer openQuest;
    private boolean zoomed;
    /** The tiles of the map last drawn, worked out once per map message. */
    private CompanionState.GameMap tilesFor;
    private final List<MapTiles.Tile> tiles = new ArrayList<>();
    /** Map pixels (of 1002 x 668) to view pixels, and the view position of the map's top-left corner. */
    private float scale = 1, left, top;

    MapCanvas(Context context, IntConsumer openQuest) {
        super(context);
        this.openQuest = openQuest;
        density = context.getResources().getDisplayMetrics().density;
        text.setTextAlign(Paint.Align.CENTER);
        text.setFakeBoldText(true);
        edge.setStyle(Paint.Style.STROKE);
        gestures = new GestureDetector(context, new GestureDetector.SimpleOnGestureListener() {
            @Override public boolean onDown(MotionEvent event) { return true; }
            @Override public boolean onSingleTapConfirmed(MotionEvent event) { performClick(); tap(event.getX(), event.getY()); return true; }
            @Override public boolean onDoubleTap(MotionEvent event) { zoomed = !zoomed; invalidate(); return true; }
        });
        setContentDescription("Zone map");
    }

    @Override protected void onMeasure(int widthSpec, int heightSpec) {
        int width = MeasureSpec.getSize(widthSpec);
        int height = Math.round(width * MapTiles.HEIGHT / (float) MapTiles.WIDTH);
        if (MeasureSpec.getMode(heightSpec) != MeasureSpec.UNSPECIFIED) height = Math.min(height, MeasureSpec.getSize(heightSpec));
        setMeasuredDimension(width, height);
    }

    @Override public boolean onTouchEvent(MotionEvent event) { return gestures.onTouchEvent(event) || super.onTouchEvent(event); }

    @Override public boolean performClick() { return super.performClick(); }

    private void layoutMap(CompanionState.Position at) {
        float fit = Math.min(getWidth() / (float) MapTiles.WIDTH, getHeight() / (float) MapTiles.HEIGHT);
        if (!zoomed || at == null || !at.onMap()) {
            scale = fit;
            left = (getWidth() - MapTiles.WIDTH * scale) / 2;
            top = (getHeight() - MapTiles.HEIGHT * scale) / 2;
            return;
        }
        scale = fit * 2.5f;
        float x = (float) at.x * MapTiles.WIDTH * scale, y = (float) at.y * MapTiles.HEIGHT * scale;
        left = clamp(getWidth() / 2f - x, getWidth() - MapTiles.WIDTH * scale, 0);
        top = clamp(getHeight() / 2f - y, getHeight() - MapTiles.HEIGHT * scale, 0);
    }

    private static float clamp(float value, float low, float high) { return Math.max(low, Math.min(high, value)); }

    @Override protected void onDraw(Canvas canvas) {
        canvas.drawColor(Color.rgb(12, 14, 18));
        CompanionState.GameMap map = CompanionHub.map();
        CompanionState.Position at = position(map);
        layoutMap(at);
        if (map == null || map.tiles.isEmpty()) {
            message(canvas, CompanionHub.connected() ? "No map for this place" : "Waiting for the game…");
            return;
        }
        canvas.save();
        canvas.clipRect(Math.max(left, 0), Math.max(top, 0), Math.min(left + MapTiles.WIDTH * scale, getWidth()),
            Math.min(top + MapTiles.HEIGHT * scale, getHeight()));
        if (tilesFor != map) {
            tilesFor = map;
            tiles.clear();
            tiles.addAll(MapTiles.detail(map.tiles));
            for (CompanionState.Overlay overlay : map.overlays)
                tiles.addAll(MapTiles.overlay(overlay.name, overlay.width, overlay.height, overlay.x, overlay.y));
        }
        boolean any = false;
        for (MapTiles.Tile tile : tiles) any |= draw(canvas, tile, 256);
        canvas.restore();
        if (!any) message(canvas, "Loading the map…");
        List<CompanionState.Marker> markers = map.markers;
        for (int i = 0; i < markers.size(); i++) marker(canvas, markers.get(i), i + 1);
        if (at != null && at.onMap()) player(canvas, at);
    }

    /** The newest position for this map: a position update, or the map's own. */
    private static CompanionState.Position position(CompanionState.GameMap map) {
        CompanionState.Position at = CompanionHub.position();
        if (map == null) return at;
        if (at != null && at.file.equals(map.file)) return at;
        return map.position();
    }

    private boolean draw(Canvas canvas, MapTiles.Tile tile, int max) {
        Bitmap bitmap = CompanionHub.texture(tile.path, max);
        if (bitmap == null) return false;
        source.set(0, 0, Math.max(1, Math.round(bitmap.getWidth() * tile.u)), Math.max(1, Math.round(bitmap.getHeight() * tile.v)));
        target.set(left + tile.x * scale, top + tile.y * scale, left + (tile.x + tile.width) * scale, top + (tile.y + tile.height) * scale);
        canvas.drawBitmap(bitmap, source, target, bitmaps);
        return true;
    }

    private void marker(Canvas canvas, CompanionState.Marker marker, int number) {
        float x = left + (float) marker.x * MapTiles.WIDTH * scale, y = top + (float) marker.y * MapTiles.HEIGHT * scale, r = 10 * density;
        fill.setColor(Color.BLACK);
        canvas.drawCircle(x, y, r + density, fill);
        fill.setColor(marker.complete ? Color.rgb(255, 209, 0) : Color.rgb(242, 196, 34));
        canvas.drawCircle(x, y, r, fill);
        text.setColor(Color.BLACK);
        text.setTextSize(13 * density);
        canvas.drawText(marker.complete ? "?" : Integer.toString(number), x, y + 4.5f * density, text);
    }

    private void player(Canvas canvas, CompanionState.Position at) {
        float x = left + (float) at.x * MapTiles.WIDTH * scale, y = top + (float) at.y * MapTiles.HEIGHT * scale;
        canvas.save();
        canvas.translate(x, y);
        // The game's facing turns counter-clockwise from north; the canvas turns clockwise.
        canvas.rotate((float) -Math.toDegrees(at.facing));
        Bitmap image = CompanionHub.texture(ARROW, 64);
        float size = 30 * density;
        if (image != null) {
            target.set(-size / 2, -size / 2, size / 2, size / 2);
            canvas.drawBitmap(image, null, target, bitmaps);
        } else {
            arrow.reset();
            arrow.moveTo(0, -size / 2);
            arrow.lineTo(size / 3, size / 2.5f);
            arrow.lineTo(0, size / 5);
            arrow.lineTo(-size / 3, size / 2.5f);
            arrow.close();
            fill.setColor(Color.WHITE);
            canvas.drawPath(arrow, fill);
            edge.setColor(Color.BLACK);
            edge.setStrokeWidth(density);
            canvas.drawPath(arrow, edge);
        }
        canvas.restore();
    }

    private void message(Canvas canvas, String line) {
        text.setColor(Color.rgb(160, 170, 180));
        text.setTextSize(15 * density);
        canvas.drawText(line, getWidth() / 2f, getHeight() / 2f, text);
    }

    private void tap(float x, float y) {
        CompanionState.GameMap map = CompanionHub.map();
        if (map == null) return;
        int best = 0;
        float bestDistance = 28 * density;
        for (CompanionState.Marker marker : map.markers) {
            float mx = left + (float) marker.x * MapTiles.WIDTH * scale, my = top + (float) marker.y * MapTiles.HEIGHT * scale;
            float distance = (float) Math.hypot(mx - x, my - y);
            if (distance < bestDistance) { bestDistance = distance; best = marker.quest; }
        }
        if (best > 0) openQuest.accept(best);
    }
}
