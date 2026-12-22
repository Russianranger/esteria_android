package io.github.russianranger.esteria;

import android.content.Context;
import io.github.russianranger.esteria.core.profile.ProfileRegistry;
import io.github.russianranger.esteria.core.profile.ServerProfile;
import io.github.russianranger.esteria.core.profile.ServerRecipe;
import io.github.russianranger.esteria.core.server.ServerLoad;
import io.github.russianranger.esteria.core.serverbuild.BuildJournal;
import io.github.russianranger.esteria.core.serverbuild.KitManifest;
import io.github.russianranger.esteria.runtime.BuiltServerSetup;
import io.github.russianranger.esteria.runtime.EsteriaServer;
import io.github.russianranger.esteria.runtime.ServerVersions;
import io.github.russianranger.esteria.serverbuild.BuildKits;
import io.github.russianranger.esteria.serverbuild.BuildStatus;
import io.github.russianranger.esteria.serverbuild.ServerBuild;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.List;
import java.util.Properties;

/**
 * The active profile's setup steps (Setup → 1 Server, 2 Client, 3 World, 4 Extras, 5 Ready to Play),
 * each from the app's own records rather than from which buttons were tapped: the server the profile
 * runs (bundled, or a build on this device), how its client is present, the last world preparation's
 * recorded result (and, for Esteria, its installed map pack), and whether a build Android stopped
 * waits to be resumed. Read by the session service off the UI thread; the launcher shows the snapshot.
 */
final class SetupReadiness {
    enum State { TODO, RUNNING, DONE, ATTENTION, OPTIONAL }

    static final class Step {
        final State state;
        final String text;
        Step(State state, String text) { this.state = state; this.text = text; }
        boolean done() { return state == State.DONE; }
    }

    static final int SERVER = 0, CLIENT = 1, WORLD = 2, EXTRAS = 3, READY = 4;
    static final String PREFERENCES = "setup-steps", EXTRAS_REVIEWED = "extrasReviewed", ACKNOWLEDGED = "acknowledgedInterruptions";

    final Step[] steps;
    /** The step to highlight: the first required one not done, else Ready to Play. */
    final int next;
    /** A server build Android stopped (and nobody answered the prompt for yet). */
    final boolean buildStoppedByAndroid;
    final long buildInterruptions;
    final String buildProgressAtStop, kitId;
    final int resumeWorkers;
    final boolean deviceBuildInUse;
    /** The client does not fit this profile's template (a custom client in a Stock profile); esteriaClient: it looks like Esteria's. */
    final boolean clientMisfit, esteriaClient;
    /** Step 1 needs the server's source (its database files come from it), and the vault does not hold it. */
    final boolean sourceMissing;
    /** Step 1 waits for the owner to choose which source this server is built from. */
    final boolean sourceUnchosen;
    /** The build of the app's own client this profile plays with ("" while it plays with the folder's Windows client, or none fits). */
    final String clientBuild;
    /** Step 2 waits for the owner's word that the linked folder's own client program may run. */
    final boolean clientNeedsWord;
    /** How much of the device this profile's servers may take; null for a stock profile. */
    final ServerLoad load;

    private SetupReadiness(Step[] steps, boolean stopped, long interruptions, String progress, String kitId, int resume, boolean deviceBuild,
            boolean misfit, boolean esteria, boolean noSource, boolean unchosen, boolean needsWord, String clientBuild, ServerLoad load) {
        this.clientBuild = clientBuild; this.load = load;
        clientMisfit = misfit; esteriaClient = esteria; sourceMissing = noSource; sourceUnchosen = unchosen; clientNeedsWord = needsWord;
        this.steps = steps;
        int highlight = READY;
        for (int index : new int[]{SERVER, CLIENT, WORLD}) if (!steps[index].done()) { highlight = index; break; }
        this.next = highlight;
        buildStoppedByAndroid = stopped; buildInterruptions = interruptions; buildProgressAtStop = progress;
        this.kitId = kitId; resumeWorkers = resume; deviceBuildInUse = deviceBuild;
    }

    boolean ready() { return steps[READY].done(); }

    /** Whether a client fits its profile's template, when no record says (see {@link SessionService#CLIENT_FIT}). */
    static final class ClientFit {
        final boolean fits, esteria;
        final String reason;
        ClientFit(boolean fits, String reason, boolean esteria) { this.fits = fits; this.reason = reason == null ? "" : reason; this.esteria = esteria; }
    }

    /** The linked folder's own client program, for a profile that plays with it: its name, or what is wrong, and the owner's word. */
    static final class OwnProgram {
        final String name, problem;
        final boolean allowed;
        OwnProgram(String name, String problem, boolean allowed) { this.name = name; this.problem = problem == null ? "" : problem; this.allowed = allowed; }
    }

    /**
     * {@code runningAction}: the session service's operation in progress, or null when idle.
     * {@code unrecordedFit}: the service's own check of a client linked or imported before fit records existed.
     */
    static SetupReadiness read(Context context, Path root, ServerProfile profile, ProfileRegistry.Profile named, String clientFiles, boolean building,
            boolean runtimeComplete, String runningAction, ClientFit unrecordedFit, OwnProgram own) {
        Step server, client, world, extras, ready;
        boolean deviceBuild = false, stopped = false;
        long interruptions = 0;
        String progress = "", kitId = "";
        int resume = 0;
        // 1. Server: the bundled one unless the profile uses a build from this device; some recipes only have builds.
        KitManifest kit = null;
        ServerRecipe recipe = null;
        String revision = "", problem = "", repository = "", commit = "";
        boolean bundled = false, noSource = false;
        try {
            recipe = profile.recipe();
            bundled = named == null ? recipe.bundled() : named.bundledServer();
            if (named != null) { repository = named.sourceRepository(); commit = named.sourceCommit(); }
            revision = profile.isStock() ? BuildConfig.SERVER_REVISION : named == null ? recipe.commit : ServerVersions.revision(named);
        } catch (IOException missing) { problem = missing.getMessage(); }
        // The build that was started or chosen last, whichever server it builds: Android may have stopped it.
        if (root != null) try {
            String last = BuildKits.remembered(context);
            kit = last == null ? recipe == null ? null : BuildKits.forRecipe(context, recipe) : BuildKits.find(context, root, last);
        } catch (IOException gone) { kit = null; }
        boolean packaged = profile.isStock() ? BuildConfig.SERVER_PROGRAMS_PACKAGED : BuildConfig.ESTERIA_PROFILE_PACKAGED;
        if (!profile.isStock() && recipe != null) {
            try { deviceBuild = root != null && ServerBuild.programsOverride(root, revision) != null; }
            catch (IOException invalid) { deviceBuild = false; problem = invalid.getMessage(); }
        }
        if (building) {
            BuildStatus status = BuildStatus.CURRENT;
            int percent = status.percent();
            server = new Step(State.RUNNING, "Building on this device · " + status.step + (percent >= 0 ? " " + percent + "%" : "")
                + (status.etaText().isEmpty() ? "" : " · " + status.etaText()) + (bundled && packaged ? ". The bundled server stays ready." : ""));
        } else if (recipe == null) {
            server = new Step(State.ATTENTION, problem);
        } else if (!packaged) {
            server = new Step(State.ATTENTION, "This build does not include what " + profile.label + " profiles need");
        } else if (deviceBuild) {
            boolean content = bundled || BuiltServerSetup.contentReady(root, recipe, revision);
            if (!content) noSource = !sourceStored(root, recipe, repository, commit);
            server = noSource ? new Step(State.TODO, "Built on this device (" + shortRevision(revision) + "). Its database files come from its source: get the source below.")
                : new Step(State.DONE, "Uses the server built on this device (" + shortRevision(revision) + ")");
        } else if (bundled) {
            server = new Step(State.DONE, "Uses the bundled server (" + shortRevision(revision) + ", built by CI)");
        } else if (!problem.isEmpty()) {
            server = new Step(State.ATTENTION, problem);
        } else if (commit.isEmpty()) {
            noSource = true;
            server = new Step(State.TODO, "Choose the source of this server first: its GitHub address, or an archive of it (below)");
        } else {
            noSource = !sourceStored(root, recipe, repository, commit);
            server = new Step(State.TODO, noSource ? "Not built yet: get the source of " + recipe.label + " (" + shortRevision(commit) + ") first, then build it on this device"
                : "Not built yet: its source is stored. Build " + recipe.label + " (" + shortRevision(commit) + ") on this device");
        }
        if (kit != null && root != null) {
            kitId = kit.kitId;
            // Read only: the build screen (or the next build) records the stop; this snapshot never writes.
            BuildJournal journal = ServerBuild.peekJournal(root, kit);
            boolean endedUnseen = journal.running && !building;
            interruptions = journal.interruptions + (endedUnseen ? 1 : 0);
            long acknowledged = context.getSharedPreferences(PREFERENCES, Context.MODE_PRIVATE).getLong(ACKNOWLEDGED + "." + kitId.substring(0, 16), 0);
            stopped = !building && (endedUnseen || "stopped by Android".equals(journal.result)) && interruptions > acknowledged;
            if (stopped) {
                progress = ServerBuild.lastProgress(root, kit);
                int max = ServerBuild.maxWorkers(context);
                resume = journal.lastAllowed > 0 ? Math.max(1, Math.min(max, journal.lastAllowed - 1)) : max;
                if (!building && !deviceBuild && server.state == State.DONE)
                    server = new Step(State.DONE, server.text + ". A build on this device was stopped by Android; it can resume.");
            }
        }
        // 2. Client (running while a folder is linked or a client imported).
        boolean clientWork = runningAction != null && (runningAction.endsWith(".IMPORT") || runningAction.endsWith(".LINK_CLIENT"));
        if (clientWork) client = new Step(State.RUNNING, runningAction.endsWith(".LINK_CLIENT") ? "Checking the linked folder…" : "Importing…");
        else switch (clientFiles == null ? "" : clientFiles) {
            case "linked folder": client = new Step(State.DONE, "Linked folder (read in place)"); break;
            case "imported": client = new Step(State.DONE, "Imported into the app"); break;
            case "no client yet": client = new Step(State.TODO, "No client yet: link a folder or import one"); break;
            case "client unreadable": client = new Step(State.ATTENTION, "The client cannot be read: is the SD card inserted?"); break;
            default: client = new Step(State.TODO, "Checking…");
        }
        // The server's own Windows client needs its program there, and the owner's word for exactly that program.
        boolean ask = false;
        if (own != null && client.done()) {
            if (!own.problem.isEmpty()) client = new Step(State.ATTENTION, own.problem);
            else if (!own.allowed) { ask = true; client = new Step(State.TODO, "Linked folder with its own " + own.name + ". Check and allow that program below; it then runs in the app"); }
            else client = new Step(State.DONE, "Linked folder; plays with its own " + own.name);
        }
        // The app's own client: the build that comes with the app, or a client package this profile chose.
        String clientBuild = "";
        if (recipe != null && !profile.isStock() && root != null && recipe.ownClient() && (named == null || !named.windowsClient())) {
            try {
                io.github.russianranger.esteria.core.clientpackage.ClientPackage chosen = io.github.russianranger.esteria.core.clientpackage.ClientPackageStore.chosen(root);
                clientBuild = chosen != null ? chosen.label() : io.github.russianranger.esteria.runtime.ClientRuntimeSetup.packagedFor(recipe)
                    ? "the app's own, " + shortRevision(recipe.standardLayout() ? BuildConfig.STANDARD_CLIENT_REVISION : BuildConfig.ESTERIA_CLIENT_REVISION) : "none here fits this server";
            } catch (IOException unusable) {
                clientBuild = "the chosen package cannot be used";
                if (client.done()) client = new Step(State.ATTENTION, unusable.getMessage());
            }
        }
        // 3. World: the last preparation's recorded result; Esteria also needs its map pack.
        String result = "", action = "", failure = "";
        if (root != null) {
            Path record = root.resolve("state/world-preparation-last.properties");
            if (Files.isRegularFile(record, LinkOption.NOFOLLOW_LINKS)) {
                Properties values = new Properties();
                try (InputStream input = Files.newInputStream(record)) {
                    values.load(input); result = values.getProperty("result", ""); action = values.getProperty("action", "");
                    failure = reason(values.getProperty("failure", ""));
                }
                catch (IOException | IllegalArgumentException unreadable) { result = "unreadable"; }
            }
        }
        // Does the client fit this profile's template? Recorded when it was linked or imported (since v6). Older
        // storage has no record: the service checks such a client once, and a stock preparation that failed on
        // it says so too.
        boolean misfit = false, esteria = false, recorded = false;
        String misfitReason = "";
        if (root != null && profile.isStock() && client.done()) {
            Path fit = root.resolve(SessionService.CLIENT_FIT);
            if (Files.isRegularFile(fit, LinkOption.NOFOLLOW_LINKS)) {
                Properties values = new Properties();
                try (InputStream input = Files.newInputStream(fit)) { values.load(input); } catch (IOException | IllegalArgumentException unreadable) { values.clear(); }
                recorded = profile.id.equals(values.getProperty("template")) && values.getProperty("fits") != null;
                if (recorded && "false".equals(values.getProperty("fits"))) {
                    misfit = true; misfitReason = values.getProperty("reason", ""); esteria = "true".equals(values.getProperty("esteria"));
                }
            }
            if (!recorded && unrecordedFit != null && !unrecordedFit.fits) {
                misfit = true; misfitReason = unrecordedFit.reason; esteria = unrecordedFit.esteria;
            }
            // Last resort, only without a record or a check: the failure may be an earlier client's.
            if (!recorded && unrecordedFit == null && "failed".equals(result)
                    && (failure.startsWith("This client does not fit") || failure.startsWith("Stock client preparation:"))) {
                misfit = true;
                misfitReason = failure.replaceFirst("^Stock client preparation: ", "").replaceFirst("^This client does not fit the Stock 3.3.5a template: ", "");
                int end = misfitReason.indexOf(". A Stock");
                if (end > 0) misfitReason = misfitReason.substring(0, end);
                esteria = failure.contains("Esteria client");
            }
            if (misfit) client = new Step(State.ATTENTION, "This client does not fit the Stock 3.3.5a template"
                + (misfitReason.isEmpty() ? "" : " (" + misfitReason + ")") + (esteria
                    ? ". It is the Esteria client: move it to an Esteria custom profile (below)."
                    : ". Link an unmodified 3.3.5a (build 12340) client, or move this one to a profile made from its own template."));
        }
        boolean maps = true, undo = false;
        String database = null;
        if (!profile.isStock() && root != null) {
            // World data from any source counts; before v12 only the map pack was asked for.
            try { maps = EsteriaServer.currentWorld(root) != null || EsteriaServer.currentMapPack(root) != null; } catch (IOException invalid) { maps = false; }
            try { undo = EsteriaServer.undoPending(root); database = EsteriaServer.databaseServerRevision(root); } catch (IOException invalid) { database = null; }
        }
        boolean preparing = runningAction != null && (runningAction.endsWith(".PREPARE_WORLD") || runningAction.endsWith(".ESTERIA_MAPS")
            || runningAction.endsWith(".START"));
        if (misfit && !preparing) {
            world = new Step(State.TODO, "Needs a client that fits this profile (step 2)");
        } else if (preparing) {
            world = new Step(State.RUNNING, runningAction.endsWith(".ESTERIA_MAPS") ? "Installing the maps…"
                : runningAction.endsWith(".START") ? "Verifying at game start…" : "Preparing…");
        } else if (!client.done()) {
            world = new Step(State.TODO, "Needs the client first (step 2)");
        } else if ("review-required".equals(result)) {
            world = new Step(State.ATTENTION, "Review the imported UI changes on the Play page, then prepare again");
        } else if ("running".equals(result) && runningAction == null) {
            world = new Step(State.ATTENTION, "The last preparation did not finish: prepare again");
        } else if (undo) {
            world = new Step(State.ATTENTION, "The last server update or restore was interrupted. Prepare (or a game start) puts the database back and tries again");
        } else if (database != null && !revision.isEmpty() && !database.equals(revision)) {
            // Not a blocker: the start does it. The step says what will happen.
            world = new Step(maps ? State.DONE : State.TODO, "The server was updated (" + shortRevision(database) + " → " + shortRevision(revision)
                + "). The next start or Prepare updates the database; your characters are backed up first");
        } else if ("complete".equals(result) && maps) {
            world = new Step(State.DONE, action.endsWith("START") ? "Prepared and verified at the last game start" : "Prepared and verified");
        } else if ("complete".equals(result)) {
            world = new Step(State.TODO, "Prepared; the server still needs maps (below)");
        } else if ("failed".equals(result) || "unreadable".equals(result)) {
            world = new Step(State.ATTENTION, "The last preparation failed" + (failure.isEmpty() ? "" : ": " + failure)
                + ". Prepare again once it is fixed (Tools → Export support bundle has the details).");
        } else if (result.startsWith("paused")) {
            world = new Step(State.ATTENTION, "The last preparation paused: prepare again to continue where it stopped");
        } else {
            world = new Step(State.TODO, maps ? "Not prepared yet" : "Not prepared yet; the server also needs maps");
        }
        // 4. Extras: optional choices, checked once reviewed.
        boolean reviewed = context.getSharedPreferences(PREFERENCES, Context.MODE_PRIVATE).getBoolean(EXTRAS_REVIEWED, false);
        extras = new Step(reviewed ? State.DONE : State.OPTIONAL, reviewed ? "Reviewed" : "Optional: nothing here is required to play");
        // 5. Ready to Play.
        boolean all = runtimeComplete && server.done() && client.done() && world.done();
        String missing = !runtimeComplete ? "This installation has an incomplete runtime profile"
            : !server.done() ? "Waiting for step 1 · Server" : !client.done() ? "Waiting for step 2 · Client"
            : !world.done() ? "Waiting for step 3 · World" : "";
        if (building && all) all = false;
        ready = new Step(all ? State.DONE : State.TODO, all ? "Ready to play" : building ? "Waiting for the server build to finish" : missing);
        return new SetupReadiness(new Step[]{server, client, world, extras, ready}, stopped, interruptions, progress, kitId, resume, deviceBuild,
            misfit, esteria, noSource, noSource && commit.isEmpty(), ask, clientBuild,
            root == null || profile.isStock() ? null : EsteriaServer.load(context, root));
    }

    /** The person answered the "Android stopped the build" prompt for this stop. */
    static void acknowledge(Context context, String kitId, long interruptions) {
        context.getSharedPreferences(PREFERENCES, Context.MODE_PRIVATE).edit().putLong(ACKNOWLEDGED + "." + kitId.substring(0, 16), interruptions).apply();
    }

    private static boolean sourceStored(Path root, ServerRecipe recipe, String repository, String commit) {
        try { return root != null && !commit.isEmpty() && BuiltServerSetup.storedSource(root, recipe, repository, commit) != null; }
        catch (IOException unreadable) { return false; }
    }

    static void markExtrasReviewed(Context context, boolean reviewed) {
        context.getSharedPreferences(PREFERENCES, Context.MODE_PRIVATE).edit().putBoolean(EXTRAS_REVIEWED, reviewed).apply();
    }

    /** The message of a recorded failure ("\nfailure=java.io.IOException: message\n at …" → "message"), at most 240 characters. */
    private static String reason(String failure) {
        return io.github.russianranger.esteria.core.diagnostics.RecordedFailure.message(failure, 240);
    }

    private static String shortRevision(String revision) {
        return revision != null && revision.matches("[0-9a-f]{40}") ? revision.substring(0, 7) : "unpinned";
    }
}
