package io.github.russianranger.esteria.companion;

import android.app.Activity;
import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.RectF;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.text.SpannableStringBuilder;
import android.text.Spanned;
import android.text.TextUtils;
import android.text.style.ForegroundColorSpan;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.BaseAdapter;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.ListView;
import android.widget.ScrollView;
import android.widget.TextView;
import io.github.russianranger.esteria.core.companion.CompanionState;
import io.github.russianranger.esteria.core.companion.CompanionText;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * The companion on the bottom screen: Map, Bags and Quests pages fed by the game (CompanionHub), drawn
 * with the client's own icons and map textures. Item and quest details open over the page; an item or a
 * quest item can be used from there out of combat, and quests can be tracked. The screen never takes
 * input focus (BottomScreenActivity), so the controller stays with the game. "Close screen" closes the
 * whole bottom screen after the activity asks; "Back" in a detail only leaves the detail.
 */
public final class CompanionScreen implements CompanionHub.Listener {
    static final int GOLD = 0xffe1bc76, TEXT = 0xffd6dde4, MUTED = 0xff8f9aa5, BACKGROUND = 0xff080a0e, SURFACE = 0xff141920,
        GREEN = 0xff40c040, RED = 0xffff4040;

    /** The game's item quality colors (ITEM_QUALITY_COLORS in 3.3.5). */
    static int quality(int quality) {
        switch (quality) {
            case 0: return 0xff9d9d9d;
            case 2: return 0xff1eff00;
            case 3: return 0xff0070dd;
            case 4: return 0xffa335ee;
            case 5: return 0xffff8000;
            case 6: case 7: return 0xffe6cc80;
            default: return 0xffffffff;
        }
    }

    private static final String[] PAGES = {"map", "bags", "quests"};
    private static final String[] TITLES = {"Map", "Bags", "Quests"};
    private final Activity activity;
    private final float density;
    private final LinearLayout page;
    private final TextView[] tabs = new TextView[PAGES.length];
    private final TextView status;
    private final MoneyView money;
    private final FrameLayout content;
    private final LinearLayout mapPage, zoneQuests;
    private final MapCanvas map;
    private final ScrollView bagsPage;
    private final ListView questsPage;
    private final QuestAdapter questAdapter = new QuestAdapter();
    private final BagGrid bagGrid;
    private final FrameLayout detail;
    private final LinearLayout detailBody;
    /** Icons waiting for their textures: in the quest list, and in the open detail. */
    private final List<View> questIcons = new ArrayList<>(), detailIcons = new ArrayList<>();
    private String shown = "map";
    /** The open detail: a quest id, or a bag and slot. */
    private int openQuest, openBag = -1, openSlot = -1;
    private String useMessage = "";

    /** askToClose: the activity's question before the whole screen closes. */
    public CompanionScreen(Activity activity, Runnable askToClose) {
        this.activity = activity;
        density = activity.getResources().getDisplayMetrics().density;
        page = new LinearLayout(activity);
        page.setOrientation(LinearLayout.VERTICAL);
        page.setBackgroundColor(BACKGROUND);

        LinearLayout bar = new LinearLayout(activity);
        bar.setOrientation(LinearLayout.HORIZONTAL);
        bar.setBackgroundColor(SURFACE);
        for (int i = 0; i < PAGES.length; i++) {
            String name = PAGES[i];
            TextView tab = label(TITLES[i], 16, TEXT);
            tab.setGravity(Gravity.CENTER);
            tab.setPadding(0, dp(10), 0, dp(10));
            tab.setOnClickListener(view -> select(name));
            tabs[i] = tab;
            bar.addView(tab, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1));
        }
        // Closing gives the whole screen back to Android: a labelled red control apart from the tabs, and the
        // activity asks first (owner report on v52: a bare ✕ beside the tabs closed it by accident).
        TextView close = label("Close screen", 13, 0xffff786e);
        close.setGravity(Gravity.CENTER);
        close.setPadding(dp(12), dp(6), dp(12), dp(6));
        GradientDrawable outline = new GradientDrawable();
        outline.setColor(0xff281010);
        outline.setStroke(dp(1), 0xffc8463c);
        outline.setCornerRadius(dp(14));
        close.setBackground(outline);
        close.setContentDescription("Close the whole bottom screen");
        close.setOnClickListener(view -> askToClose.run());
        LinearLayout.LayoutParams closeAt = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        closeAt.gravity = Gravity.CENTER_VERTICAL;
        closeAt.setMarginStart(dp(14));
        closeAt.setMarginEnd(dp(8));
        bar.addView(close, closeAt);
        page.addView(bar, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        LinearLayout strip = new LinearLayout(activity);
        strip.setOrientation(LinearLayout.HORIZONTAL);
        strip.setGravity(Gravity.CENTER_VERTICAL);
        strip.setPadding(dp(10), dp(4), dp(10), dp(4));
        status = label("", 13, MUTED);
        status.setSingleLine(true);
        status.setEllipsize(TextUtils.TruncateAt.END);
        strip.addView(status, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1));
        money = new MoneyView(activity);
        strip.addView(money, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(20)));
        page.addView(strip, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        content = new FrameLayout(activity);
        page.addView(content, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1));

        mapPage = new LinearLayout(activity);
        mapPage.setOrientation(LinearLayout.VERTICAL);
        map = new MapCanvas(activity, this::openQuest);
        mapPage.addView(map, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        ScrollView zoneScroll = new ScrollView(activity);
        zoneQuests = new LinearLayout(activity);
        zoneQuests.setOrientation(LinearLayout.VERTICAL);
        zoneQuests.setPadding(dp(10), dp(6), dp(10), dp(10));
        zoneScroll.addView(zoneQuests);
        mapPage.addView(zoneScroll, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1));
        content.addView(mapPage);

        bagsPage = new ScrollView(activity);
        bagGrid = new BagGrid(activity, this::openItem);
        bagsPage.addView(bagGrid);
        content.addView(bagsPage);

        // A recycling list: the Esteria quest log can hold a thousand quests.
        questsPage = new ListView(activity);
        questsPage.setDivider(null);
        questsPage.setPadding(dp(10), dp(6), dp(10), dp(16));
        questsPage.setClipToPadding(false);
        questsPage.setAdapter(questAdapter);
        content.addView(questsPage);

        detail = new FrameLayout(activity);
        detail.setBackgroundColor(0xf00a0d12);
        detail.setClickable(true);
        ScrollView detailScroll = new ScrollView(activity);
        detailBody = new LinearLayout(activity);
        detailBody.setOrientation(LinearLayout.VERTICAL);
        detailBody.setPadding(dp(14), dp(12), dp(14), dp(20));
        detailScroll.addView(detailBody);
        detail.addView(detailScroll);
        detail.setVisibility(View.GONE);
        content.addView(detail);
    }

    public View view() { return page; }

    /** From the activity's onResume. */
    public void start() {
        CompanionHub.listen(this);
        select(shown);
        refreshStatus();
        refreshZoneQuests();
        refreshQuests();
        bagGrid.requestLayout();
    }

    /** From the activity's onPause: no more positions while nothing shows them. */
    public void stop() {
        CompanionHub.unlisten(this);
        CompanionHub.page("");
    }

    @Override public void changed(String kind) {
        switch (kind) {
            case "player":
                refreshStatus();
                money.requestLayout();
                money.invalidate();
                break;
            case "link":
                // A new connection: everything shown asks for its textures again.
                refreshStatus();
                refreshQuests();
                bagGrid.requestLayout();
                redrawTextures();
                break;
            case "map":
                map.invalidate();
                refreshZoneQuests();
                refreshStatus();
                break;
            case "pos":
                map.invalidate();
                refreshStatus();
                break;
            case "bags":
                bagGrid.requestLayout();
                bagGrid.invalidate();
                if (openBag >= 0) showItem();
                break;
            case "quests":
                refreshQuests();
                refreshZoneQuests();
                if (openQuest > 0) showQuest();
                break;
            case "questinfo":
                if (openQuest > 0) showQuest();
                break;
            case "iteminfo":
                if (openBag >= 0) showItem();
                break;
            case "use":
                useMessage = useText(CompanionHub.lastUse());
                if (openBag >= 0) showItem();
                else if (openQuest > 0) showQuest();
                break;
            case "texture":
                redrawTextures();
                break;
            default:
        }
    }

    private void redrawTextures() {
        map.invalidate();
        bagGrid.invalidate();
        money.requestLayout();
        money.invalidate();
        for (View icon : questIcons) icon.invalidate();
        for (View icon : detailIcons) icon.invalidate();
    }

    private void select(String name) {
        shown = name;
        for (int i = 0; i < PAGES.length; i++) {
            boolean on = PAGES[i].equals(name);
            tabs[i].setTextColor(on ? GOLD : MUTED);
            tabs[i].setTypeface(Typeface.DEFAULT, on ? Typeface.BOLD : Typeface.NORMAL);
        }
        mapPage.setVisibility("map".equals(name) ? View.VISIBLE : View.GONE);
        bagsPage.setVisibility("bags".equals(name) ? View.VISIBLE : View.GONE);
        questsPage.setVisibility("quests".equals(name) ? View.VISIBLE : View.GONE);
        closeDetail();
        CompanionHub.page(name);
        refreshStatus();
    }

    private void refreshStatus() {
        if (!CompanionHub.connected()) {
            status.setText("Waiting for the game…");
            status.setTextColor(MUTED);
            return;
        }
        CompanionState.Player player = CompanionHub.player();
        if (player == null) {
            // Connected at the login screen; the game sends its data once a character is in the world.
            status.setText("Waiting for your character…");
            status.setTextColor(MUTED);
            return;
        }
        StringBuilder line = new StringBuilder(player.zone);
        if (!player.subzone.isEmpty() && !player.subzone.equals(player.zone)) line.append(" · ").append(player.subzone);
        if ("map".equals(shown)) {
            CompanionState.Position at = CompanionHub.position();
            CompanionState.GameMap shownMap = CompanionHub.map();
            if (at == null && shownMap != null) at = shownMap.position();
            if (at != null && at.onMap()) line.append(String.format(Locale.ROOT, "  %.1f, %.1f", at.x * 100, at.y * 100));
        }
        if ("bags".equals(shown) && CompanionHub.bags() != null) {
            CompanionState.Bags bags = CompanionHub.bags();
            line.append(line.length() > 0 ? "  " : "").append(bags.total() - bags.used()).append(" free");
        }
        if (player.combat) line.insert(0, "In combat · ");
        status.setText(line);
        status.setTextColor(player.combat ? RED : MUTED);
    }

    // Quests ---------------------------------------------------------------------------------------------

    private void refreshQuests() {
        questAdapter.show(CompanionHub.quests());
    }

    /**
     * The quest log as rows: a count, zone headers (tap: expand or collapse in the game's log), quests (tap:
     * details; star: track; icon: use the quest item) and, for a log too long for one message, what was
     * left out. Rows are recycled, so only the ones on screen exist.
     */
    private final class QuestAdapter extends BaseAdapter {
        private static final int INFO = 0, HEADER = 1, QUEST = 2;
        private final List<Object> rows = new ArrayList<>();

        void show(CompanionState.Quests quests) {
            rows.clear();
            if (quests == null) {
                rows.add(CompanionHub.connected() ? "Waiting for the quest log…" : "Waiting for the game…");
            } else {
                int count = 0;
                for (CompanionState.QuestLine line : quests.lines) if (!line.header) count++;
                rows.add((count + quests.more) + " quests · " + quests.watches + " tracked");
                rows.addAll(quests.lines);
                if (quests.more > 0)
                    rows.add(quests.more + " more quests did not fit; collapse the zones you are not working on to see the rest.");
            }
            notifyDataSetChanged();
        }

        @Override public int getCount() { return rows.size(); }
        @Override public Object getItem(int position) { return rows.get(position); }
        @Override public long getItemId(int position) { return position; }
        @Override public int getViewTypeCount() { return 3; }
        @Override public int getItemViewType(int position) {
            Object row = rows.get(position);
            if (!(row instanceof CompanionState.QuestLine)) return INFO;
            return ((CompanionState.QuestLine) row).header ? HEADER : QUEST;
        }

        @Override public View getView(int position, View reuse, ViewGroup parent) {
            Object row = rows.get(position);
            switch (getItemViewType(position)) {
                case INFO: {
                    TextView view = reuse instanceof TextView ? (TextView) reuse : label("", 13, MUTED);
                    view.setPadding(0, dp(6), 0, dp(6));
                    view.setText((String) row);
                    return view;
                }
                case HEADER: {
                    CompanionState.QuestLine line = (CompanionState.QuestLine) row;
                    TextView view = reuse instanceof TextView ? (TextView) reuse : label("", 15, GOLD);
                    view.setTypeface(Typeface.DEFAULT, Typeface.BOLD);
                    view.setPadding(0, dp(12), 0, dp(4));
                    view.setText((line.collapsed ? "▸  " : "▾  ") + line.title);
                    view.setOnClickListener(clicked -> CompanionHub.command((line.collapsed ? "expand " : "collapse ") + line.index));
                    return view;
                }
                default: {
                    QuestRow view = reuse instanceof QuestRow ? (QuestRow) reuse : new QuestRow();
                    view.bind((CompanionState.QuestLine) row);
                    return view;
                }
            }
        }
    }

    /** One quest of the log; recycled by the list. */
    private final class QuestRow extends LinearLayout {
        private final TextView title, state, objectives, track;
        private final IconView item;
        private CompanionState.QuestLine quest;

        QuestRow() {
            super(activity);
            setOrientation(LinearLayout.VERTICAL);
            setPadding(dp(8), dp(6), dp(4), dp(6));
            LinearLayout top = new LinearLayout(activity);
            top.setOrientation(LinearLayout.HORIZONTAL);
            top.setGravity(Gravity.CENTER_VERTICAL);
            title = label("", 15, TEXT);
            top.addView(title, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1));
            item = new IconView(activity, "", 64, 0);
            item.setContentDescription("Use the quest item");
            // The quest opens so the use's answer has a place to show.
            item.setOnClickListener(clicked -> {
                if (quest == null) return;
                openQuest(quest.id);
                useQuestItem(quest.id);
            });
            questIcons.add(item);
            top.addView(item, new LinearLayout.LayoutParams(dp(34), dp(34)));
            track = label("", 22, MUTED);
            track.setPadding(dp(10), 0, dp(6), 0);
            track.setOnClickListener(clicked -> {
                if (quest != null) CompanionHub.command((quest.watched ? "untrack " : "track ") + quest.id);
            });
            top.addView(track);
            addView(top);
            state = label("", 13, GREEN);
            addView(state);
            objectives = label("", 13, TEXT);
            addView(objectives);
            setOnClickListener(clicked -> { if (quest != null) openQuest(quest.id); });
        }

        void bind(CompanionState.QuestLine line) {
            quest = line;
            title.setText(questTitle(line));
            title.setTextColor(color(line.color));
            item.setPath(line.item);
            item.setVisibility(line.item.isEmpty() ? View.GONE : View.VISIBLE);
            track.setText(line.watched ? "★" : "☆");
            track.setTextColor(line.watched ? GOLD : MUTED);
            track.setContentDescription(line.watched ? "Stop tracking" : "Track");
            state.setVisibility(line.complete == 0 ? View.GONE : View.VISIBLE);
            state.setText(line.complete > 0 ? "Ready to turn in" : "Failed");
            state.setTextColor(line.complete > 0 ? GREEN : RED);
            SpannableStringBuilder text = new SpannableStringBuilder();
            for (CompanionState.Objective objective : line.objectives) {
                if (text.length() > 0) text.append('\n');
                int start = text.length();
                text.append("  ").append(objective.text);
                text.setSpan(new ForegroundColorSpan(objective.done ? 0xff7f8a80 : TEXT), start, text.length(), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
            }
            objectives.setVisibility(text.length() == 0 ? View.GONE : View.VISIBLE);
            objectives.setText(text);
        }
    }

    private static String questTitle(CompanionState.QuestLine quest) {
        StringBuilder title = new StringBuilder();
        if (quest.level > 0) title.append('[').append(quest.level).append("] ");
        title.append(quest.title);
        if (!quest.tag.isEmpty()) title.append(" (").append(quest.tag).append(')');
        if (quest.daily) title.append(" · Daily");
        return title.toString();
    }

    /** Under the map: this zone's quests with markers, numbered as on the map. */
    private void refreshZoneQuests() {
        zoneQuests.removeAllViews();
        CompanionState.GameMap shownMap = CompanionHub.map();
        CompanionState.Quests quests = CompanionHub.quests();
        if (shownMap == null) return;
        zoneQuests.addView(label(shownMap.zone.isEmpty() ? "This area" : shownMap.zone, 15, GOLD));
        if (shownMap.markers.isEmpty()) {
            zoneQuests.addView(label("No quest markers on this map. Double-tap the map to zoom.", 13, MUTED));
            return;
        }
        for (int i = 0; i < shownMap.markers.size(); i++) {
            CompanionState.Marker marker = shownMap.markers.get(i);
            CompanionState.QuestLine quest = quests == null ? null : quests.quest(marker.quest);
            String name = quest == null ? "Quest " + marker.quest : quest.title;
            TextView line = label((marker.complete ? "?  " : (i + 1) + "  ") + name, 14, quest == null ? TEXT : color(quest.color));
            line.setPadding(0, dp(6), 0, dp(6));
            line.setOnClickListener(clicked -> openQuest(marker.quest));
            zoneQuests.addView(line);
        }
    }

    private void openQuest(int id) {
        openBag = -1; openSlot = -1; openQuest = id; useMessage = "";
        CompanionHub.command("questinfo " + id);
        showQuest();
    }

    private void showQuest() {
        CompanionState.Quests quests = CompanionHub.quests();
        CompanionState.QuestLine quest = quests == null ? null : quests.quest(openQuest);
        CompanionState.QuestInfo info = CompanionHub.questInfo();
        if (info != null && info.id != openQuest) info = null;
        beginDetail();
        if (quest == null) {
            detailBody.addView(label(info != null && info.missing ? "That quest is no longer in the log." : "Loading the quest…", 15, MUTED));
            endDetail(null);
            return;
        }
        TextView title = label(questTitle(quest), 18, color(quest.color));
        title.setTypeface(Typeface.DEFAULT, Typeface.BOLD);
        detailBody.addView(title);
        if (!quest.zone.isEmpty()) detailBody.addView(label(quest.zone, 13, MUTED));
        if (quest.complete != 0) detailBody.addView(label(quest.complete > 0 ? "Ready to turn in" : "Failed", 14, quest.complete > 0 ? GREEN : RED));
        for (CompanionState.Objective objective : quest.objectives)
            detailBody.addView(label("• " + objective.text, 14, objective.done ? 0xff7f8a80 : TEXT));
        if (info != null) {
            if (!info.objectives.isEmpty()) section("Objectives", info.objectives);
            if (!info.description.isEmpty()) section("Description", info.description);
            if (!info.choices.isEmpty()) {
                detailBody.addView(heading("Choose one reward"));
                for (CompanionState.Reward reward : info.choices) detailBody.addView(reward(reward));
            }
            if (!info.rewards.isEmpty()) {
                detailBody.addView(heading(info.choices.isEmpty() ? "Rewards" : "You also receive"));
                for (CompanionState.Reward reward : info.rewards) detailBody.addView(reward(reward));
            }
            StringBuilder extra = new StringBuilder();
            if (info.money > 0) extra.append(CompanionText.money(info.money));
            if (info.xp > 0) extra.append(extra.length() > 0 ? " · " : "").append(info.xp).append(" XP");
            if (extra.length() > 0) detailBody.addView(label(extra.toString(), 14, TEXT));
        } else {
            detailBody.addView(label("Loading the quest text…", 13, MUTED));
        }
        LinearLayout buttons = buttons();
        buttons.addView(button(quest.watched ? "Stop tracking" : "Track",
            () -> CompanionHub.command((quest.watched ? "untrack " : "track ") + quest.id)));
        if (!quest.item.isEmpty()) buttons.addView(button("Use quest item", () -> useQuestItem(quest.id)));
        endDetail(buttons);
    }

    private void useQuestItem(int quest) {
        useMessage = CompanionHub.useQuest(quest) ? "Using…" : "The game is not connected.";
        showQuest();
    }

    private void section(String name, String body) {
        detailBody.addView(heading(name));
        detailBody.addView(label(body, 14, TEXT));
    }

    private View reward(CompanionState.Reward reward) {
        LinearLayout row = new LinearLayout(activity);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setPadding(0, dp(4), 0, dp(4));
        row.addView(icon(detailIcons, reward.icon, 64, reward.quality >= 2 ? quality(reward.quality) : 0), new LinearLayout.LayoutParams(dp(36), dp(36)));
        TextView name = label((reward.count > 1 ? reward.count + " × " : "") + reward.name, 14, quality(reward.quality));
        name.setPadding(dp(10), 0, 0, 0);
        row.addView(name);
        return row;
    }

    // Items ----------------------------------------------------------------------------------------------

    private void openItem(int bag, int slot) {
        openQuest = 0; openBag = bag; openSlot = slot; useMessage = "";
        CompanionHub.command("iteminfo " + bag + " " + slot);
        showItem();
    }

    private void showItem() {
        CompanionState.Bags bags = CompanionHub.bags();
        CompanionState.Item item = null;
        if (bags != null) for (CompanionState.Bag bag : bags.bags) if (bag.bag == openBag) item = bag.at(openSlot);
        beginDetail();
        if (item == null) {
            detailBody.addView(label("That item is no longer there.", 15, MUTED));
            endDetail(null);
            return;
        }
        CompanionState.ItemInfo info = CompanionHub.itemInfo();
        if (info != null && (info.bag != openBag || info.slot != openSlot)) info = null;
        LinearLayout top = new LinearLayout(activity);
        top.setOrientation(LinearLayout.HORIZONTAL);
        top.setGravity(Gravity.CENTER_VERTICAL);
        top.addView(icon(detailIcons, item.icon, 64, item.quality >= 2 ? quality(item.quality) : 0), new LinearLayout.LayoutParams(dp(52), dp(52)));
        TextView name = label((item.count > 1 ? item.count + " × " : "") + item.name, 18, quality(item.quality));
        name.setTypeface(Typeface.DEFAULT, Typeface.BOLD);
        name.setPadding(dp(12), 0, 0, 0);
        top.addView(name, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1));
        detailBody.addView(top);
        if (info == null) {
            detailBody.addView(label("Loading the tooltip…", 13, MUTED));
        } else {
            // The first line is the name, shown above.
            for (int i = 1; i < info.lines.size(); i++) {
                CompanionState.TooltipLine line = info.lines.get(i);
                if (line.right.isEmpty()) {
                    detailBody.addView(label(line.text, 14, color(line.color)));
                } else {
                    LinearLayout pair = new LinearLayout(activity);
                    pair.setOrientation(LinearLayout.HORIZONTAL);
                    pair.addView(label(line.text, 14, color(line.color)), new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1));
                    pair.addView(label(line.right, 14, color(line.rightColor)));
                    detailBody.addView(pair);
                }
            }
        }
        int bag = openBag, slot = openSlot;
        LinearLayout buttons = buttons();
        buttons.addView(button("Use", () -> {
            useMessage = CompanionHub.use(bag, slot) ? "Using…" : "The game is not connected.";
            showItem();
        }));
        endDetail(buttons);
    }

    private static String useText(CompanionState.Use use) {
        if (use == null) return "";
        if (use.ok) return "Used.";
        switch (use.reason) {
            case "combat": return "The game allows this only out of combat.";
            case "window": return "Close the vendor, bank, mail, trade or auction window first: there a use sells or moves the item.";
            case "missing": return "That item is no longer there.";
            case "binding": return "The game did not take the companion's key.";
            default: return "Not used.";
        }
    }

    // Detail panel ---------------------------------------------------------------------------------------

    private void beginDetail() {
        detailBody.removeAllViews();
        detailIcons.clear();
        detail.setVisibility(View.VISIBLE);
    }

    private void endDetail(LinearLayout buttons) {
        if (!useMessage.isEmpty()) {
            boolean refused = !useMessage.equals("Used.") && !useMessage.equals("Using…");
            detailBody.addView(label(useMessage, 14, refused ? RED : GREEN));
        }
        if (buttons == null) buttons = buttons();
        // "Back" leaves the detail; only "Close screen" closes the bottom screen.
        buttons.addView(button("Back", this::closeDetail));
        detailBody.addView(buttons);
    }

    private void closeDetail() {
        openQuest = 0; openBag = -1; openSlot = -1; useMessage = "";
        detail.setVisibility(View.GONE);
        detailBody.removeAllViews();
        detailIcons.clear();
    }

    private LinearLayout buttons() {
        LinearLayout buttons = new LinearLayout(activity);
        buttons.setOrientation(LinearLayout.HORIZONTAL);
        buttons.setPadding(0, dp(16), 0, 0);
        return buttons;
    }

    private TextView button(String text, Runnable action) {
        TextView button = label(text, 15, GOLD);
        button.setGravity(Gravity.CENTER);
        button.setPadding(dp(16), dp(10), dp(16), dp(10));
        GradientDrawable shape = new GradientDrawable();
        shape.setColor(SURFACE);
        shape.setStroke(dp(1), 0xff5a4a2c);
        shape.setCornerRadius(dp(6));
        button.setBackground(shape);
        button.setOnClickListener(clicked -> action.run());
        LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        params.setMarginEnd(dp(10));
        button.setLayoutParams(params);
        return button;
    }

    private TextView heading(String text) {
        TextView view = label(text, 15, GOLD);
        view.setTypeface(Typeface.DEFAULT, Typeface.BOLD);
        view.setPadding(0, dp(14), 0, dp(4));
        return view;
    }

    private TextView label(String text, int sp, int color) {
        TextView view = new TextView(activity);
        view.setText(text);
        view.setTextSize(TypedValue.COMPLEX_UNIT_SP, sp);
        view.setTextColor(color);
        return view;
    }

    private View icon(List<View> list, String path, int max, int border) {
        IconView view = new IconView(activity, path, max, border);
        list.add(view);
        return view;
    }

    private static int color(String hex) {
        try { return 0xff000000 | Integer.parseInt(hex, 16); } catch (NumberFormatException damaged) { return 0xffffffff; }
    }

    private int dp(int value) { return Math.round(value * density); }

    /** A client texture, drawn when it arrives; a dark square until then or if the client has none. */
    static final class IconView extends View {
        private String path;
        private final int max, border;
        private final Paint paint = new Paint(Paint.FILTER_BITMAP_FLAG | Paint.ANTI_ALIAS_FLAG);
        private final RectF bounds = new RectF();
        private final float density;

        IconView(Context context, String path, int max, int border) {
            super(context);
            this.path = path; this.max = max; this.border = border;
            density = context.getResources().getDisplayMetrics().density;
        }

        void setPath(String next) {
            if (next.equals(path)) return;
            path = next;
            invalidate();
        }

        @Override protected void onDraw(Canvas canvas) {
            bounds.set(0, 0, getWidth(), getHeight());
            Bitmap image = path.isEmpty() ? null : CompanionHub.texture(path, max);
            paint.setStyle(Paint.Style.FILL);
            if (image == null) {
                paint.setColor(Color.rgb(28, 32, 38));
                canvas.drawRoundRect(bounds, 4 * density, 4 * density, paint);
            } else {
                canvas.drawBitmap(image, null, bounds, paint);
            }
            if (border != 0) {
                paint.setStyle(Paint.Style.STROKE);
                paint.setStrokeWidth(2 * density);
                paint.setColor(border);
                bounds.inset(density, density);
                canvas.drawRoundRect(bounds, 4 * density, 4 * density, paint);
            }
        }
    }

    /** Money as the game shows it: numbers with the client's gold, silver and copper coins. */
    static final class MoneyView extends View {
        private static final String[] COINS = {"Interface\\MoneyFrame\\UI-GoldIcon", "Interface\\MoneyFrame\\UI-SilverIcon",
            "Interface\\MoneyFrame\\UI-CopperIcon"};
        private static final int[] COLORS = {0xffffd700, 0xffc7c7cf, 0xffeda55f};
        private final Paint text = new Paint(Paint.ANTI_ALIAS_FLAG), images = new Paint(Paint.FILTER_BITMAP_FLAG | Paint.ANTI_ALIAS_FLAG),
            fallback = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final RectF coin = new RectF();
        private final float density;

        MoneyView(Context context) {
            super(context);
            density = context.getResources().getDisplayMetrics().density;
            text.setTextSize(14 * density);
            text.setColor(0xffffffff);
        }

        private long[] parts() {
            CompanionState.Player player = CompanionHub.player();
            if (player == null) return null;
            long copper = Math.max(0, player.money);
            return new long[] {copper / 10000, copper / 100 % 100, copper % 100};
        }

        @Override protected void onMeasure(int widthSpec, int heightSpec) {
            long[] parts = parts();
            float width = 0;
            if (parts != null) for (int i = 0; i < 3; i++) if (parts[i] > 0 || i == 2 || (i == 1 && parts[0] > 0))
                width += text.measureText(Long.toString(parts[i])) + 18 * density;
            setMeasuredDimension((int) Math.ceil(width), MeasureSpec.getSize(heightSpec));
        }

        @Override protected void onDraw(Canvas canvas) {
            long[] parts = parts();
            if (parts == null) return;
            float x = 0, middle = getHeight() / 2f, size = 13 * density;
            for (int i = 0; i < 3; i++) {
                if (!(parts[i] > 0 || i == 2 || (i == 1 && parts[0] > 0))) continue;
                String number = Long.toString(parts[i]);
                canvas.drawText(number, x, middle + 5 * density, text);
                x += text.measureText(number) + 2 * density;
                Bitmap image = CompanionHub.texture(COINS[i], 32);
                coin.set(x, middle - size / 2, x + size, middle + size / 2);
                if (image != null) canvas.drawBitmap(image, null, coin, images);
                else {
                    fallback.setColor(COLORS[i]);
                    canvas.drawOval(coin, fallback);
                }
                x += 16 * density;
            }
        }
    }
}
