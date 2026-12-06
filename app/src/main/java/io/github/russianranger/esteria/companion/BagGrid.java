package io.github.russianranger.esteria.companion;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.RectF;
import android.view.GestureDetector;
import android.view.MotionEvent;
import android.view.View;
import io.github.russianranger.esteria.core.companion.CompanionState;
import java.util.ArrayList;
import java.util.List;

/**
 * The backpack and bags as the game lays them out: each bag's icon, name and fill, then its slots with the
 * client's item icons, quality borders and stack counts. A tap on an item opens it.
 */
final class BagGrid extends View {
    interface Opener { void open(int bag, int slot); }

    private final Paint bitmaps = new Paint(Paint.FILTER_BITMAP_FLAG | Paint.ANTI_ALIAS_FLAG);
    private final Paint fill = new Paint(Paint.ANTI_ALIAS_FLAG), edge = new Paint(Paint.ANTI_ALIAS_FLAG), text = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final RectF cell = new RectF();
    private final GestureDetector gestures;
    private final float density;
    private final Opener opener;
    /** Where each slot goes: bag, slot, left, top; laid out with the bags, not while drawing. */
    private final List<float[]> slots = new ArrayList<>();
    private final List<float[]> headers = new ArrayList<>();
    private float cellSize, gap, headerHeight;
    private int columns;

    BagGrid(Context context, Opener opener) {
        super(context);
        this.opener = opener;
        density = context.getResources().getDisplayMetrics().density;
        edge.setStyle(Paint.Style.STROKE);
        gap = 4 * density;
        headerHeight = 30 * density;
        gestures = new GestureDetector(context, new GestureDetector.SimpleOnGestureListener() {
            @Override public boolean onDown(MotionEvent event) { return true; }
            @Override public boolean onSingleTapUp(MotionEvent event) { performClick(); tap(event.getX(), event.getY()); return true; }
        });
        setContentDescription("Bags");
    }

    @Override public boolean onTouchEvent(MotionEvent event) { return gestures.onTouchEvent(event) || super.onTouchEvent(event); }

    @Override public boolean performClick() { return super.performClick(); }

    @Override protected void onMeasure(int widthSpec, int heightSpec) {
        int width = MeasureSpec.getSize(widthSpec);
        columns = Math.max(4, Math.min(10, (int) (width / (54 * density))));
        cellSize = (width - gap * (columns + 1)) / columns;
        slots.clear();
        headers.clear();
        float y = gap;
        CompanionState.Bags bags = CompanionHub.bags();
        if (bags == null) y = 120 * density;
        else for (CompanionState.Bag bag : bags.bags) {
            headers.add(new float[] {bag.bag, y});
            y += headerHeight;
            for (int slot = 1; slot <= bag.slots; slot++) {
                int index = slot - 1;
                slots.add(new float[] {bag.bag, slot, gap + (index % columns) * (cellSize + gap), y + (index / columns) * (cellSize + gap)});
            }
            y += rows(bag) * (cellSize + gap) + gap;
        }
        setMeasuredDimension(width, (int) Math.ceil(y));
    }

    private int rows(CompanionState.Bag bag) { return (bag.slots + columns - 1) / columns; }

    @Override protected void onDraw(Canvas canvas) {
        canvas.drawColor(Color.rgb(8, 10, 14));
        CompanionState.Bags bags = CompanionHub.bags();
        if (bags == null) {
            text.setColor(Color.rgb(160, 170, 180));
            text.setTextSize(15 * density);
            text.setTextAlign(Paint.Align.CENTER);
            canvas.drawText(CompanionHub.connected() ? "Waiting for the bags…" : "Waiting for the game…", getWidth() / 2f, 60 * density, text);
            return;
        }
        // Drawn from the layout of the bags measured last; a new bags message measures again first.
        for (float[] header : headers) {
            CompanionState.Bag bag = find(bags, (int) header[0]);
            if (bag != null) header(canvas, bag, header[1]);
        }
        for (float[] slot : slots) {
            CompanionState.Bag bag = find(bags, (int) slot[0]);
            if (bag != null && slot[1] <= bag.slots) slot(canvas, bag.at((int) slot[1]), slot[2], slot[3]);
        }
    }

    private static CompanionState.Bag find(CompanionState.Bags bags, int id) {
        for (CompanionState.Bag bag : bags.bags) if (bag.bag == id) return bag;
        return null;
    }

    private void header(Canvas canvas, CompanionState.Bag bag, float y) {
        float icon = 22 * density;
        Bitmap image = bag.icon.isEmpty() ? null : CompanionHub.texture(bag.icon, 64);
        if (image != null) {
            cell.set(gap, y + 2 * density, gap + icon, y + 2 * density + icon);
            canvas.drawBitmap(image, null, cell, bitmaps);
        }
        text.setTextAlign(Paint.Align.LEFT);
        text.setTextSize(14 * density);
        text.setColor(CompanionScreen.GOLD);
        String name = bag.name.isEmpty() ? (bag.bag == 0 ? "Backpack" : "Bag " + bag.bag) : bag.name;
        canvas.drawText(name, gap + icon + 8 * density, y + 18 * density, text);
        text.setTextAlign(Paint.Align.RIGHT);
        text.setColor(Color.rgb(150, 160, 170));
        canvas.drawText(bag.items.size() + " / " + bag.slots, getWidth() - gap, y + 18 * density, text);
    }

    private void slot(Canvas canvas, CompanionState.Item item, float x, float y) {
        cell.set(x, y, x + cellSize, y + cellSize);
        float corner = 4 * density;
        fill.setColor(Color.rgb(24, 27, 33));
        canvas.drawRoundRect(cell, corner, corner, fill);
        if (item == null) return;
        Bitmap icon = item.icon.isEmpty() ? null : CompanionHub.texture(item.icon, 64);
        float inset = 2 * density;
        cell.set(x + inset, y + inset, x + cellSize - inset, y + cellSize - inset);
        if (icon != null) canvas.drawBitmap(icon, null, cell, bitmaps);
        if (item.locked) {
            fill.setColor(0x99000000);
            canvas.drawRect(cell, fill);
        }
        edge.setStrokeWidth(2 * density);
        edge.setColor(item.quality >= 2 ? CompanionScreen.quality(item.quality) : Color.rgb(60, 64, 72));
        cell.set(x + density, y + density, x + cellSize - density, y + cellSize - density);
        canvas.drawRoundRect(cell, corner, corner, edge);
        if (item.count > 1) {
            text.setTextAlign(Paint.Align.RIGHT);
            text.setTextSize(13 * density);
            text.setFakeBoldText(true);
            float bx = x + cellSize - 4 * density, by = y + cellSize - 4 * density;
            text.setColor(Color.BLACK);
            canvas.drawText(Integer.toString(item.count), bx + density, by + density, text);
            text.setColor(Color.WHITE);
            canvas.drawText(Integer.toString(item.count), bx, by, text);
            text.setFakeBoldText(false);
        }
    }

    private void tap(float x, float y) {
        CompanionState.Bags bags = CompanionHub.bags();
        if (bags == null) return;
        for (float[] slot : slots) {
            if (x >= slot[2] && x <= slot[2] + cellSize && y >= slot[3] && y <= slot[3] + cellSize) {
                CompanionState.Bag bag = find(bags, (int) slot[0]);
                if (bag != null && bag.at((int) slot[1]) != null) opener.open((int) slot[0], (int) slot[1]);
                return;
            }
        }
    }
}
