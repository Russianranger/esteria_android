package io.github.russianranger.esteria.core.companion;

/** Game UI text for plain Android text views. */
public final class CompanionText {
    private CompanionText() { }

    /**
     * Removes the game's inline escapes: colors (|cAARRGGBB and |r), textures (|T...|t), link markup
     * (|H...|h and the closing |h); "|n" becomes a line break and "||" a bar.
     */
    public static String plain(String text) {
        if (text == null || text.indexOf('|') < 0) return text == null ? "" : text;
        StringBuilder out = new StringBuilder(text.length());
        int i = 0, n = text.length();
        while (i < n) {
            char c = text.charAt(i);
            if (c != '|' || i + 1 >= n) { out.append(c); i++; continue; }
            char e = text.charAt(i + 1);
            switch (e) {
                case '|': out.append('|'); i += 2; break;
                case 'n': out.append('\n'); i += 2; break;
                case 'r': i += 2; break;
                case 'h': i += 2; break;
                case 'c':
                    if (i + 10 <= n && hex(text, i + 2, 8)) { i += 10; break; }
                    out.append(c); i++; break;
                case 'T': {
                    int end = text.indexOf("|t", i + 2);
                    i = end < 0 ? n : end + 2;
                    break;
                }
                case 'H': {
                    int end = text.indexOf("|h", i + 2);
                    i = end < 0 ? n : end + 2;
                    break;
                }
                default: out.append(c); i++;
            }
        }
        return out.toString();
    }

    private static boolean hex(String text, int from, int count) {
        for (int i = from; i < from + count; i++) if (Character.digit(text.charAt(i), 16) < 0) return false;
        return true;
    }

    /** Copper as "12g 3s 45c", leaving out leading zero units. */
    public static String money(long copper) {
        if (copper < 0) copper = 0;
        long gold = copper / 10000, silver = copper / 100 % 100, rest = copper % 100;
        StringBuilder out = new StringBuilder();
        if (gold > 0) out.append(gold).append("g ");
        if (gold > 0 || silver > 0) out.append(silver).append("s ");
        return out.append(rest).append('c').toString();
    }
}
