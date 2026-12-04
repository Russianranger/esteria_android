package io.github.russianranger.esteria.core.server;

import java.util.ArrayList;
import java.util.List;

/**
 * The other on/off switches of the module one switch belongs to. A module often splits its parts over
 * several settings files, each with its own switch: Battlemon.Enable stops battles and catching, while
 * the Pokémon-looking critters come from BattlemonOverworld.Enable in another file. Turning one off
 * should not leave the owner wondering why the rest still runs.
 */
public final class ServerModuleSwitches {
    private ServerModuleSwitches() { }

    /** A setting named like a switch: its last part is Enable or Enabled. */
    public static boolean isSwitch(String key) {
        int dot = key.lastIndexOf('.');
        String last = key.substring(dot + 1);
        return dot > 0 && (last.equals("Enable") || last.equals("Enabled"));
    }

    /** The module a switch belongs to: the first part of its name (Battlemon for Battlemon.Follower.Enable). */
    public static String module(String key) {
        int dot = key.indexOf('.');
        return dot > 0 ? key.substring(0, dot) : key;
    }

    /**
     * The owner-changeable switches of the same module in every loaded file, in file order: names whose
     * first part is the module's name, alone or followed by a capitalised word (BattlemonOverworld,
     * BattlemonBattles), never the changed setting itself or one Esteria manages.
     */
    public static List<ServerConfigFile.Setting> related(ServerConfigFile.Setting changed, List<ServerConfigFile> files,
            ServerConfigRules rules) {
        List<ServerConfigFile.Setting> found = new ArrayList<>();
        if (!isSwitch(changed.key)) return found;
        String module = module(changed.key);
        for (ServerConfigFile file : files) {
            for (ServerConfigFile.Setting setting : file.settings) {
                if (setting.kind != ServerConfigFile.Kind.SWITCH || !isSwitch(setting.key) || rules.managed(setting.key)) continue;
                if (setting.key.equals(changed.key) && setting.file.equals(changed.file)) continue;
                String other = module(setting.key);
                if (!other.startsWith(module)) continue;
                if (other.length() > module.length() && !Character.isUpperCase(other.charAt(module.length()))) continue;
                found.add(setting);
            }
        }
        return found;
    }
}
