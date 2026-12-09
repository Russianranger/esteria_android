package io.github.russianranger.esteria;

import android.annotation.TargetApi;
import android.content.Context;
import android.content.Intent;
import android.net.Uri;
import android.os.Build;
import android.os.Environment;
import android.os.storage.StorageManager;
import android.os.storage.StorageVolume;
import android.provider.DocumentsContract;
import android.provider.Settings;
import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.Paths;

/**
 * Maps a folder chosen in the system folder picker to its real path on this device's shared
 * storage or an SD card, so the client can be read where it is instead of being copied into app
 * storage. This needs Android 11 or newer and "All files access" for Esteria. Esteria only reads
 * the folder; nothing is written to it.
 */
final class LinkedClientFolders {
    /** The system provider for internal shared storage, SD cards and USB drives. */
    static final String EXTERNAL_STORAGE = "com.android.externalstorage.documents";

    /** A readable folder on a mounted storage volume. */
    static final class Location {
        final Path folder, volumeRoot; final String volume;
        Location(Path folder, Path volumeRoot, String volume) { this.folder = folder; this.volumeRoot = volumeRoot; this.volume = volume; }
    }

    private LinkedClientFolders() { }

    static boolean supported() { return Build.VERSION.SDK_INT >= Build.VERSION_CODES.R; }

    static boolean hasAccess() { return supported() && externalStorageManager(); }

    @TargetApi(Build.VERSION_CODES.R)
    private static boolean externalStorageManager() { return Environment.isExternalStorageManager(); }

    /** Esteria's own All files access page; {@link #anyAccessSettings()} is the fallback list. */
    @TargetApi(Build.VERSION_CODES.R)
    static Intent accessSettings(Context context) {
        return new Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION, Uri.parse("package:" + context.getPackageName()));
    }

    @TargetApi(Build.VERSION_CODES.R)
    static Intent anyAccessSettings() { return new Intent(Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION); }

    static Location resolve(Context context, Uri tree) throws IOException {
        if (!supported()) throw new IOException("Linking a client folder needs Android 11 or newer. Import the client instead.");
        if (!hasAccess()) throw new IOException("Allow All files access for " + BuildConfig.APP_NAME + ", then link the folder again. Nothing was changed.");
        if (tree == null || !EXTERNAL_STORAGE.equals(tree.getAuthority()) || !DocumentsContract.isTreeUri(tree))
            throw new IOException("Choose the folder from this device's storage or SD card in the picker. Folders from other apps or cloud storage can only be imported.");
        String id = DocumentsContract.getTreeDocumentId(tree);
        int colon = id == null ? -1 : id.indexOf(':');
        if (colon <= 0) throw new IOException("The location of that folder is not recognized. Import the client instead.");
        return locate(context, id.substring(0, colon), id.substring(colon + 1));
    }

    @TargetApi(Build.VERSION_CODES.R)
    private static Location locate(Context context, String volumeId, String relative) throws IOException {
        StorageManager storage = context.getSystemService(StorageManager.class);
        if (storage == null) throw new IOException("Android storage is unavailable right now. Try again.");
        // "home" is the Documents folder of internal shared storage.
        boolean home = "home".equals(volumeId), primary = home || "primary".equals(volumeId);
        for (StorageVolume volume : storage.getStorageVolumes()) {
            if (primary ? !volume.isPrimary() : !volumeId.equalsIgnoreCase(volume.getUuid())) continue;
            String name = volume.getDescription(context);
            String label = name == null || name.trim().isEmpty() ? (volume.isRemovable() ? "SD card" : "Internal storage") : name.trim();
            File directory = volume.getDirectory();
            String state = volume.getState();
            if (directory == null || !(Environment.MEDIA_MOUNTED.equals(state) || Environment.MEDIA_MOUNTED_READ_ONLY.equals(state)))
                throw new IOException(label + " is not available. Insert it, then link the folder again.");
            try {
                Path volumeRoot = directory.toPath().toRealPath();
                Path base = home ? volumeRoot.resolve(Environment.DIRECTORY_DOCUMENTS) : volumeRoot;
                Path folder = (relative.isEmpty() ? base : base.resolve(relative)).toRealPath();
                if (!folder.startsWith(volumeRoot) || !Files.isDirectory(folder, LinkOption.NOFOLLOW_LINKS) || !Files.isReadable(folder))
                    throw new IOException(BuildConfig.APP_NAME + " cannot read that folder on " + label + ". Check All files access, then try again.");
                return new Location(folder, volumeRoot, label);
            } catch (InvalidPathException invalid) {
                throw new IOException("That folder's name cannot be read as a path. Import the client instead.", invalid);
            }
        }
        throw new IOException("The storage that holds that folder is not available. Insert the SD card, then link the folder again.");
    }

    /** True when {@code path} lies on the storage volume a media broadcast names, for example file:///storage/1234-5678. */
    static boolean onVolume(Path path, Uri volume) {
        if (path == null || volume == null || !"file".equals(volume.getScheme()) || volume.getPath() == null) return false;
        try { return path.startsWith(Paths.get(volume.getPath()).normalize()); }
        catch (InvalidPathException invalid) { return false; }
    }
}
