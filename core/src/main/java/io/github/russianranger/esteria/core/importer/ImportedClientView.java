package io.github.russianranger.esteria.core.importer;

import java.io.IOException;
import java.nio.file.Path;

/**
 * Where Java code reads an imported client generation. For an ordinary import this is
 * the generation's own {@code data} directory and every path is visible. For a
 * {@link LinkedClient} it is the linked folder, filtered to the files that generation
 * selected; the generation's {@code data} directory then holds only mount points and
 * must not be read directly.
 */
public final class ImportedClientView {
    public final Path data, root;
    public final LinkedClient linked;

    private ImportedClientView(Path data, Path root, LinkedClient linked) { this.data = data; this.root = root; this.linked = linked; }

    public static ImportedClientView of(Path data) throws IOException {
        LinkedClient linked = LinkedClient.forData(data);
        return new ImportedClientView(data, linked == null ? data : linked.root, linked);
    }

    public boolean isLinked() { return linked != null; }

    /** Relative to the client root with '/' separators, in the folder's own capitalization. */
    public boolean visible(String relative) { return linked == null || linked.visible(relative); }

    /** The server data package this generation supplies, as seen through its selection. */
    public ContentPackageLayout.ServerManifest serverManifest() throws IOException {
        if (linked == null) return ContentPackageLayout.inspectServerManifest(data);
        // A stock selection never keeps the custom namespace; report only what the view exposes.
        if (!linked.visible(ContentPackageLayout.SERVER_DIRECTORY)) return null;
        return ContentPackageLayout.inspectServerManifest(linked.root);
    }

    /** Fast availability check for a linked folder; ordinary imports need none. */
    public void requireAvailable(GameDataImporter.Cancellation cancellation) throws IOException {
        if (linked != null) linked.verifyAvailable(cancellation);
    }

    /**
     * The check for what a game launch and the archive readers depend on ({@link LinkedClient#verifyLaunchAvailable}):
     * Data's own files, its locale folders, folder archives, Fonts and root catalogs; deeper loose folders only exist.
     */
    public void requireLaunchAvailable(GameDataImporter.Cancellation cancellation) throws IOException {
        if (linked != null) linked.verifyLaunchAvailable(cancellation);
    }
}
