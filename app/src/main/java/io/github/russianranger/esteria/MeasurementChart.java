package io.github.russianranger.esteria;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.RectF;
import android.view.View;
import io.github.russianranger.esteria.core.serverbuild.BuildText;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;

/**
 * Worker measurements as bars: for each worker count, the time the same objects took (shorter is
 * faster) and the build jobs' peak memory. The fastest count that kept at least 1 GB of memory free
 * is drawn in gold as the suggestion.
 */
final class MeasurementChart extends View {
    static final class Run {
        final int workers;
        final long millis, peakBytes, lowestFreeBytes;
        Run(int workers, long millis, long peakBytes, long lowestFreeBytes) {
            this.workers = workers; this.millis = millis; this.peakBytes = peakBytes; this.lowestFreeBytes = lowestFreeBytes;
        }
    }

    private final Paint bar = new Paint(Paint.ANTI_ALIAS_FLAG), label = new Paint(Paint.ANTI_ALIAS_FLAG), value = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final float density;
    private List<Run> runs = Collections.emptyList();
    private int best = -1;

    MeasurementChart(Context context) {
        super(context);
        density = context.getResources().getDisplayMetrics().density;
        label.setColor(RealmLauncher.PAPER);
        label.setTextSize(13 * context.getResources().getDisplayMetrics().scaledDensity);
        value.setColor(Ui.MUTED);
        value.setTextSize(12 * context.getResources().getDisplayMetrics().scaledDensity);
        setContentDescription("Worker measurement chart");
    }

    /** The runs to draw; an empty list hides the chart. */
    void show(List<Run> next) {
        runs = new ArrayList<>(next);
        best = -1;
        long fastest = Long.MAX_VALUE;
        for (int i = 0; i < runs.size(); i++) {
            Run run = runs.get(i);
            if (run.millis > 0 && run.millis < fastest && (run.lowestFreeBytes < 0 || run.lowestFreeBytes >= (1L << 30))) { fastest = run.millis; best = i; }
        }
        setVisibility(runs.isEmpty() ? GONE : VISIBLE);
        StringBuilder spoken = new StringBuilder("Worker measurements: ");
        for (Run run : runs) spoken.append(run.workers).append(" workers ").append(BuildText.duration(run.millis)).append("; ");
        setContentDescription(spoken.toString());
        requestLayout();
        invalidate();
    }

    /** "4 workers" or "" when nothing was measured. */
    String suggestion() { return best < 0 ? "" : runs.get(best).workers + (runs.get(best).workers == 1 ? " worker" : " workers"); }

    @Override protected void onMeasure(int widthSpec, int heightSpec) {
        int rows = Math.max(1, runs.size());
        setMeasuredDimension(MeasureSpec.getSize(widthSpec), Math.round(rows * 40 * density + 8 * density));
    }

    @Override protected void onDraw(Canvas canvas) {
        if (runs.isEmpty()) return;
        long longest = 1;
        for (Run run : runs) longest = Math.max(longest, run.millis);
        float left = 78 * density, right = getWidth() - 4 * density, row = 40 * density;
        for (int i = 0; i < runs.size(); i++) {
            Run run = runs.get(i);
            float top = 4 * density + i * row;
            canvas.drawText(run.workers + (run.workers == 1 ? " worker" : " workers"), 0, top + 15 * density, label);
            float width = Math.max(4 * density, (right - left) * run.millis / (float) longest);
            bar.setColor(i == best ? RealmLauncher.GOLD : 0xff5b6b63);
            canvas.drawRoundRect(new RectF(left, top + 3 * density, left + width, top + 17 * density), 3 * density, 3 * density, bar);
            String text = BuildText.duration(run.millis) + " · jobs " + BuildText.gib(run.peakBytes)
                + (run.lowestFreeBytes >= 0 ? " · lowest free " + BuildText.gib(run.lowestFreeBytes) : "") + (i == best ? " · fastest" : "");
            canvas.drawText(text, left, top + 33 * density, value);
        }
    }

    /** "4 workers: 6 min 12 s" lines for copying. */
    String summary() {
        StringBuilder text = new StringBuilder();
        for (Run run : runs)
            text.append(String.format(Locale.ROOT, "%d worker%s: %s, jobs peak %s%n", run.workers, run.workers == 1 ? "" : "s",
                BuildText.duration(run.millis), BuildText.gib(run.peakBytes)));
        return text.toString();
    }
}
