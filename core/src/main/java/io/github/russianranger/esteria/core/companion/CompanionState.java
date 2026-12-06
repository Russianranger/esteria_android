package io.github.russianranger.esteria.core.companion;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;

import static io.github.russianranger.esteria.core.companion.CompanionJson.bool;
import static io.github.russianranger.esteria.core.companion.CompanionJson.integer;
import static io.github.russianranger.esteria.core.companion.CompanionJson.number;
import static io.github.russianranger.esteria.core.companion.CompanionJson.objects;
import static io.github.russianranger.esteria.core.companion.CompanionJson.string;
import static io.github.russianranger.esteria.core.companion.CompanionJson.whole;

/**
 * The companion add-on's messages (profiles/esteria/addons/_EsteriaControllerSetup/Companion.lua) as
 * immutable values. Lists are bounded so a damaged message cannot grow the app without limit; a missing
 * field reads as empty or zero.
 */
public final class CompanionState {
    /** Enough for the Esteria client's 1000-quest log with its headers; a message is at most 256 KiB anyway. */
    static final int MAX_LIST = 2048;

    private CompanionState() { }

    /** The game UI loaded (a login, a reload or a loading screen): the app sends its page again. */
    public static final class Ready {
        static final Ready INSTANCE = new Ready();
        private Ready() { }
    }

    public static final class Objective {
        public final String text;
        public final boolean done;
        Objective(Map<String, Object> m) { text = CompanionText.plain(string(m, "text")); done = bool(m, "done"); }
    }

    /** A quest log line: a zone header, or a quest under the zone {@link #zone}; {@link #index} is its line in the log. */
    public static final class QuestLine {
        /** brief: sent without objectives to keep a long log within one message (the details have them). */
        public final boolean header, collapsed, daily, watched, brief;
        public final int id, index, level;
        /** 1 complete, -1 failed, 0 in progress. */
        public final int complete;
        public final String title, tag, zone, item;
        /** The game's difficulty color for the quest's level, six hex digits. */
        public final String color;
        public final List<Objective> objectives;
        QuestLine(Map<String, Object> m) {
            header = !m.containsKey("id") && m.containsKey("header");
            collapsed = bool(m, "collapsed");
            title = CompanionText.plain(header ? string(m, "header") : string(m, "title"));
            zone = string(m, "header");
            id = integer(m, "id");
            index = integer(m, "index");
            level = integer(m, "level");
            tag = string(m, "tag");
            complete = Integer.signum(integer(m, "complete"));
            daily = bool(m, "daily");
            watched = bool(m, "watched");
            brief = bool(m, "brief");
            item = string(m, "item");
            color = hexColor(string(m, "color"), "ffd100");
            List<Objective> list = new ArrayList<>();
            for (Map<String, Object> o : bounded(objects(m, "objectives"))) list.add(new Objective(o));
            objectives = Collections.unmodifiableList(list);
        }
    }

    public static final class Quests {
        public final List<QuestLine> lines;
        /** more: quests left out at the end of a log too long for one message. */
        public final int watches, more;
        Quests(Map<String, Object> m) {
            List<QuestLine> list = new ArrayList<>();
            for (Map<String, Object> o : bounded(objects(m, "list"))) list.add(new QuestLine(o));
            lines = Collections.unmodifiableList(list);
            watches = integer(m, "watches");
            more = Math.max(0, integer(m, "more"));
        }
        public QuestLine quest(int id) {
            for (QuestLine line : lines) if (!line.header && line.id == id) return line;
            return null;
        }
    }

    public static final class Item {
        public final int slot, id, count, quality;
        public final String icon, name;
        public final boolean locked;
        Item(Map<String, Object> m) {
            slot = integer(m, "slot"); id = integer(m, "id"); count = integer(m, "count"); quality = integer(m, "quality");
            icon = string(m, "icon"); name = CompanionText.plain(string(m, "name")); locked = bool(m, "locked");
        }
    }

    public static final class Bag {
        public final int bag, slots;
        public final String name, icon;
        public final List<Item> items;
        Bag(Map<String, Object> m) {
            bag = integer(m, "bag"); slots = Math.max(0, Math.min(integer(m, "slots"), 64));
            name = CompanionText.plain(string(m, "name")); icon = string(m, "icon");
            List<Item> list = new ArrayList<>();
            for (Map<String, Object> o : bounded(objects(m, "items"))) {
                Item item = new Item(o);
                if (item.slot >= 1 && item.slot <= slots) list.add(item);
            }
            items = Collections.unmodifiableList(list);
        }
        public Item at(int slot) {
            for (Item item : items) if (item.slot == slot) return item;
            return null;
        }
    }

    public static final class Bags {
        public final List<Bag> bags;
        Bags(Map<String, Object> m) {
            List<Bag> list = new ArrayList<>();
            for (Map<String, Object> o : bounded(objects(m, "bags"))) list.add(new Bag(o));
            bags = Collections.unmodifiableList(list);
        }
        public int used() { int n = 0; for (Bag bag : bags) n += bag.items.size(); return n; }
        public int total() { int n = 0; for (Bag bag : bags) n += bag.slots; return n; }
    }

    /** An explored area drawn over the zone map: a texture name and its place on the 1002 x 668 map. */
    public static final class Overlay {
        public final String name;
        public final int width, height, x, y;
        Overlay(Map<String, Object> m) {
            name = string(m, "name"); width = integer(m, "w"); height = integer(m, "h"); x = integer(m, "x"); y = integer(m, "y");
        }
    }

    /** A quest's marker; x and y are fractions of the map. */
    public static final class Marker {
        public final int quest;
        public final double x, y;
        public final boolean complete;
        Marker(Map<String, Object> m) { quest = integer(m, "id"); x = number(m, "x"); y = number(m, "y"); complete = bool(m, "complete"); }
    }

    /** The player's zone map. x, y are fractions of the map (0, 0 when the player is not on it). */
    public static final class GameMap {
        public final String file, tiles, zone, subzone;
        public final int floor;
        public final double x, y, facing;
        public final List<Overlay> overlays;
        public final List<Marker> markers;
        /** The player's place when the map was sent. */
        public Position position() { return new Position(x, y, facing, file); }
        GameMap(Map<String, Object> m) {
            file = string(m, "file"); tiles = string(m, "tiles"); zone = CompanionText.plain(string(m, "zone"));
            subzone = CompanionText.plain(string(m, "subzone")); floor = integer(m, "floor");
            x = number(m, "x"); y = number(m, "y"); facing = number(m, "facing");
            List<Overlay> overlayList = new ArrayList<>();
            for (Map<String, Object> o : bounded(objects(m, "overlays"))) overlayList.add(new Overlay(o));
            overlays = Collections.unmodifiableList(overlayList);
            List<Marker> markerList = new ArrayList<>();
            for (Map<String, Object> o : bounded(objects(m, "markers"))) markerList.add(new Marker(o));
            markers = Collections.unmodifiableList(markerList);
        }
    }

    public static final class Position {
        public final double x, y, facing;
        public final String file;
        Position(Map<String, Object> m) { x = number(m, "x"); y = number(m, "y"); facing = number(m, "facing"); file = string(m, "file"); }
        public Position(double x, double y, double facing, String file) { this.x = x; this.y = y; this.facing = facing; this.file = file; }
        /** False when the player is not on the shown map. */
        public boolean onMap() { return x > 0 || y > 0; }
    }

    public static final class Player {
        public final long money;
        public final int level;
        public final String zone, subzone;
        public final boolean combat;
        Player(Map<String, Object> m) {
            money = whole(m, "money"); level = integer(m, "level"); zone = CompanionText.plain(string(m, "zone"));
            subzone = CompanionText.plain(string(m, "subzone")); combat = bool(m, "combat");
        }
    }

    public static final class Reward {
        public final String name, icon;
        public final int count, quality;
        Reward(Map<String, Object> m) {
            name = CompanionText.plain(string(m, "name")); icon = string(m, "icon"); count = integer(m, "count"); quality = integer(m, "quality");
        }
    }

    public static final class QuestInfo {
        public final int id, xp;
        public final boolean missing;
        public final String description, objectives;
        public final List<Reward> rewards, choices;
        public final long money;
        QuestInfo(Map<String, Object> m) {
            id = integer(m, "id"); xp = integer(m, "xp"); missing = bool(m, "missing");
            description = CompanionText.plain(string(m, "description")); objectives = CompanionText.plain(string(m, "objectives"));
            rewards = rewards(m, "rewards"); choices = rewards(m, "choices"); money = whole(m, "money");
        }
        private static List<Reward> rewards(Map<String, Object> m, String key) {
            List<Reward> list = new ArrayList<>();
            for (Map<String, Object> o : bounded(objects(m, key))) list.add(new Reward(o));
            return Collections.unmodifiableList(list);
        }
    }

    /** One tooltip line; colors are six hex digits. */
    public static final class TooltipLine {
        public final String text, color, right, rightColor;
        TooltipLine(Map<String, Object> m) {
            text = CompanionText.plain(string(m, "text")); color = hexColor(string(m, "color"), "ffffff");
            right = CompanionText.plain(string(m, "right")); rightColor = hexColor(string(m, "rightColor"), "ffffff");
        }
    }

    static String hexColor(String value, String fallback) { return value.matches("[0-9a-fA-F]{6}") ? value : fallback; }

    public static final class ItemInfo {
        public final int bag, slot, count;
        public final String icon;
        public final List<TooltipLine> lines;
        ItemInfo(Map<String, Object> m) {
            bag = integer(m, "bag"); slot = integer(m, "slot"); count = integer(m, "count"); icon = string(m, "icon");
            List<TooltipLine> list = new ArrayList<>();
            for (Map<String, Object> o : bounded(objects(m, "lines"))) list.add(new TooltipLine(o));
            lines = Collections.unmodifiableList(list);
        }
    }

    /** The add-on's answer to a use: ready (press {@link #key}) or why not (combat, window, missing, binding). */
    public static final class Use {
        public final int bag, slot, quest;
        public final boolean ok;
        public final String reason, key;
        Use(Map<String, Object> m) {
            bag = m.containsKey("bag") ? integer(m, "bag") : -1; slot = m.containsKey("slot") ? integer(m, "slot") : -1;
            quest = integer(m, "quest"); ok = bool(m, "ok"); reason = string(m, "reason"); key = string(m, "key");
        }
    }

    /** The add-on caught a Lua error in one of its parts (reported once per part per UI load). */
    public static final class AddOnError {
        public final String where, message;
        AddOnError(Map<String, Object> m) {
            where = clip(string(m, "where"), 40);
            message = clip(string(m, "message"), 300);
        }
        private static String clip(String text, int length) {
            StringBuilder out = new StringBuilder();
            for (int i = 0; i < text.length() && out.length() < length; i++) {
                char c = text.charAt(i);
                out.append(c < 32 ? ' ' : c);
            }
            return out.toString();
        }
    }

    /** One message as its value above, or null for a kind this app does not know. */
    public static Object parse(String json) throws IOException {
        Map<String, Object> m = CompanionJson.object(json);
        switch (string(m, "t")) {
            case "ready": return Ready.INSTANCE;
            case "quests": return new Quests(m);
            case "bags": return new Bags(m);
            case "map": return new GameMap(m);
            case "pos": return new Position(m);
            case "player": return new Player(m);
            case "questinfo": return new QuestInfo(m);
            case "iteminfo": return new ItemInfo(m);
            case "use": return new Use(m);
            case "error": return new AddOnError(m);
            default: return null;
        }
    }

    private static List<Map<String, Object>> bounded(List<Map<String, Object>> list) {
        return list.size() > MAX_LIST ? list.subList(0, MAX_LIST) : list;
    }
}
