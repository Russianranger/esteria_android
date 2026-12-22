package io.github.russianranger.esteria.runtime;

import android.content.Context;
import android.content.res.AssetManager;
import io.github.russianranger.esteria.core.profile.ServerProfile;
import io.github.russianranger.esteria.core.profile.ServerRecipe;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;

/**
 * The server recipes this installation knows: the ones in the APK (server-recipes/, copied from
 * config/server-recipes) and the ones the owner imported, one file per recipe in private storage and
 * shared by every profile. They are registered with {@link ServerProfile} when the app starts and after
 * every change, so the profile switcher, Setup and the guest helper all read the same documents.
 */
public final class ServerRecipes {
    private ServerRecipes() { }

    static final String ASSETS = "server-recipes", FOLDER = "server-recipes";
    /** The order the APK's recipes are offered in; one that is not listed here follows them. */
    private static final List<String> ORDER = Arrays.asList("stock-3.3.5a", "esteria-custom", "fta", "azerothcore");

    /** Reads every recipe and registers it. An imported one that no longer reads is left out, never deleted. */
    public static synchronized void register(Context context) throws IOException {
        List<ServerRecipe> recipes = new ArrayList<>(shipped(context));
        recipes.addAll(imported(folder(context)));
        ServerProfile.register(recipes);
    }

    private static List<ServerRecipe> shipped(Context context) throws IOException {
        AssetManager assets = context.getAssets();
        String[] names = assets.list(ASSETS);
        List<ServerRecipe> recipes = new ArrayList<>();
        for (String name : names == null ? new String[0] : names) {
            if (!name.endsWith(".json")) continue;
            try (InputStream input = assets.open(ASSETS + "/" + name)) { recipes.add(read(input)); }
        }
        recipes.sort((a, b) -> {
            int first = ORDER.indexOf(a.id), second = ORDER.indexOf(b.id);
            return first < 0 || second < 0 ? first == second ? a.id.compareTo(b.id) : first < 0 ? 1 : -1 : first - second;
        });
        return recipes;
    }

    private static Path folder(Context context) throws IOException {
        return context.getFilesDir().getCanonicalFile().toPath().resolve(FOLDER);
    }

    private static List<ServerRecipe> imported(Path folder) throws IOException {
        List<ServerRecipe> recipes = new ArrayList<>();
        if (!Files.isDirectory(folder, LinkOption.NOFOLLOW_LINKS)) return recipes;
        List<Path> files = new ArrayList<>();
        try (DirectoryStream<Path> entries = Files.newDirectoryStream(folder, "*.json")) { for (Path entry : entries) files.add(entry); }
        Collections.sort(files);
        for (Path file : files) {
            if (!Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)) continue;
            try (InputStream input = Files.newInputStream(file)) {
                ServerRecipe recipe = read(input);
                if (file.getFileName().toString().equals(recipe.id + ".json")) recipes.add(recipe);
            } catch (IOException unreadable) { /* Kept on disk; its profiles say their recipe is missing. */ }
        }
        return recipes;
    }

    /** True when the APK itself carries this recipe. */
    public static boolean isShipped(Context context, String id) throws IOException {
        for (ServerRecipe recipe : shipped(context)) if (recipe.id.equals(id)) return true;
        return false;
    }

    /** Checks and stores a recipe file the owner chose; an imported recipe of the same id is replaced. */
    public static synchronized ServerRecipe add(Context context, InputStream input) throws IOException {
        if (input == null) throw new IOException("The selected file cannot be opened");
        ServerRecipe recipe = read(input);
        if (recipe.stockEngine()) throw new IOException("A recipe file describes an AzerothCore server; the stock setup is part of the app");
        if (isShipped(context, recipe.id)) throw new IOException("The app already has a recipe named " + recipe.id + ". Give yours another id.");
        Path folder = folder(context);
        Files.createDirectories(folder, PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------")));
        Path target = folder.resolve(recipe.id + ".json"), temporary = folder.resolve(recipe.id + ".json.new");
        Files.write(temporary, recipe.json.getBytes(StandardCharsets.UTF_8));
        Files.move(temporary, target, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        register(context);
        return recipe;
    }

    /** Forgets an imported recipe; the caller has checked that no profile uses it. */
    public static synchronized void remove(Context context, String id) throws IOException {
        if (isShipped(context, id)) throw new IOException("This recipe is part of the app");
        Files.deleteIfExists(folder(context).resolve(ServerProfile.byId(id).id + ".json"));
        register(context);
    }

    private static ServerRecipe read(InputStream input) throws IOException {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        byte[] block = new byte[8192];
        for (int count; (count = input.read(block)) != -1;) {
            if (bytes.size() + count > ServerRecipe.MAX_BYTES) throw new IOException("Choose a server recipe smaller than " + (ServerRecipe.MAX_BYTES >> 10) + " KiB");
            bytes.write(block, 0, count);
        }
        try {
            return ServerRecipe.parse(StandardCharsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT).decode(ByteBuffer.wrap(bytes.toByteArray())).toString());
        } catch (CharacterCodingException invalid) { throw new IOException("Choose a UTF-8 server recipe"); }
    }
}
