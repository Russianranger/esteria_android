package io.github.russianranger.esteria.core.windowsclient;

import io.github.russianranger.esteria.core.runtime.process.ProotLaunch;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.util.List;

/** Finding a server's own client in a linked folder, and the owner's word that it may run (host only). */
public final class WindowsClientFolderTests {
    public static void main(String[] args) throws Exception {
        Path root = Files.createTempDirectory("windows-client").toRealPath();
        Path folder = Files.createDirectory(root.resolve("FTA client")), state = Files.createDirectory(root.resolve("state"));
        refused(() -> WindowsClientFolder.inspect(folder, null), "no Data folder");
        Files.createDirectory(folder.resolve("Data"));
        refused(() -> WindowsClientFolder.inspect(folder, null), "no Wow.exe");
        Files.write(folder.resolve("wow.EXE"), program(0x14c, 5 << 20));
        Files.write(folder.resolve("Launcher.exe"), program(0x14c, 5 << 20));
        Files.write(folder.resolve("WarcraftXLHost.exe"), program(0x14c, 4 << 20));
        Files.write(folder.resolve("WarcraftXL.dll"), new byte[8]); Files.write(folder.resolve("d3d9.dll"), new byte[8]);
        WindowsClientFolder client = WindowsClientFolder.inspect(folder, null);
        check(client.name().equals("wow.EXE") && client.libraries.equals(List.of("d3d9.dll", "WarcraftXL.dll"))
            && client.programs.equals(List.of("Launcher.exe", "WarcraftXLHost.exe")), "the client and what comes with it");
        check(client.describe("ab").contains("Libraries beside it: d3d9.dll, WarcraftXL.dll") && !client.describe("ab").contains(root.toString()), "no folder names in the text");

        // The owner's word counts for exactly this program.
        check(WindowsClientFolder.allowed(state).none() && !WindowsClientFolder.allowed(state).looksLike(client), "nothing allowed yet");
        refused(() -> WindowsClientFolder.allow(state, client, "0".repeat(64)), "changed since it was shown");
        String digest = client.sha256(); WindowsClientFolder.allow(state, client, digest);
        WindowsClientFolder.Allowed allowed = WindowsClientFolder.allowed(state);
        check(allowed.looksLike(client) && allowed.same(client, digest) && !allowed.same(client, "0".repeat(64)), "the allowed program");
        FileTime time = Files.getLastModifiedTime(client.program);
        byte[] other = program(0x14c, 5 << 20); other[4000] = 1; Files.write(client.program, other); Files.setLastModifiedTime(client.program, time);
        check(allowed.looksLike(client) && !allowed.same(client, client.sha256()), "a swapped program is found by its digest");
        Files.setLastModifiedTime(client.program, FileTime.fromMillis(time.toMillis() + 5000));
        check(!allowed.looksLike(client), "a changed program asks again");
        Files.writeString(state.resolve(WindowsClientFolder.RECORD), "sha256=x\n");
        check(WindowsClientFolder.allowed(state).none(), "a broken record allows nothing");

        // Another name, chosen or alone; a 64-bit program is another kind of client.
        Files.move(client.program, folder.resolve("Ascension Client.exe"));
        refused(() -> WindowsClientFolder.inspect(folder, null), "several programs");
        check(WindowsClientFolder.inspect(folder, "Ascension Client.exe").name().equals("Ascension Client.exe"), "a chosen name");
        refused(() -> WindowsClientFolder.inspect(folder, "Gone.exe"), "no longer has Gone.exe");
        Files.delete(folder.resolve("WarcraftXLHost.exe"));
        check(WindowsClientFolder.inspect(folder, "").name().equals("Ascension Client.exe"), "the only candidate");
        Files.write(folder.resolve("Wow.exe"), program(0x8664, 5 << 20));
        refused(() -> WindowsClientFolder.inspect(folder, null), "not a 32-bit client");
        Files.write(folder.resolve("Wow.exe"), new byte[100]);
        refused(() -> WindowsClientFolder.inspect(folder, null), "not a Windows program");

        List<String> arguments = client.arguments(digest, "EST0123456789ABCD", "From the Ashes", "enUS", "1280x720", 30, "/esteria-addons", List.of("ConsolePort"));
        check(arguments.contains(digest) && arguments.contains("ConsolePort") && arguments.contains("--realm-name=From the Ashes") && !arguments.toString().contains(root.toString()),
            "the runner's arguments");
        // The server names its realm as it likes; a name the settings cannot hold is left out, and the player chooses the realm.
        for (String name : new String[]{"AzerothCore", "-x-", "Dunkler Turm (PvE) #1", "\u041f\u0435\u043f\u0435\u043b"}) check(WindowsClientFolder.realmName(name).equals(name), "a realm called " + name);
        for (String name : new String[]{null, "", "a\"b", "a\\b", "a\nb", "\ud83d\udd25", "x".repeat(65)})
            check(WindowsClientFolder.realmName(name).isEmpty() && !client.arguments(digest, "", name, "enUS", "1280x720", 0, null, List.of()).toString().contains("realm"), "a realm's name was taken");

        // The folder is mounted whole, and only as that.
        ProotLaunch.Mount mount = ProotLaunch.Mount.clientFolder(folder);
        check(mount.linked && mount.destination.equals("/client-folder"), "the mount");
        try { new ProotLaunch.Mount(folder, "/client-folder"); throw new AssertionError("a provider mount took the client folder"); }
        catch (IllegalArgumentException expected) { }
        try { ProotLaunch.Mount.clientFolder(Path.of("/storage/a:b")); throw new AssertionError("a path with a colon"); }
        catch (IllegalArgumentException expected) { }
        System.out.println("WindowsClientFolderTests passed");
    }

    private static byte[] program(int machine, int size) {
        ByteBuffer file = ByteBuffer.allocate(size).order(ByteOrder.LITTLE_ENDIAN);
        file.put(0, (byte) 'M').put(1, (byte) 'Z').putInt(60, 128).putInt(128, 0x4550).putShort(132, (short) machine);
        return file.array();
    }
    private interface Step { void run() throws Exception; }
    private static void refused(Step step, String message) throws Exception {
        try { step.run(); } catch (IOException expected) {
            if (expected.getMessage().contains(message)) return;
            throw new AssertionError("expected \"" + message + "\", got \"" + expected.getMessage() + "\"");
        }
        throw new AssertionError("not refused: " + message);
    }
    private static void check(boolean condition, String what) { if (!condition) throw new AssertionError(what); }
}
