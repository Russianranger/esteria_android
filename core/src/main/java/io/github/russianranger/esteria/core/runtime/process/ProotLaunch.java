package io.github.russianranger.esteria.core.runtime.process;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.Collections;
import java.util.HashSet;
import java.util.Set;
import io.github.russianranger.esteria.core.importer.LinkedClient;

/** Explicit PRoot argv; callers provide verified payloads and private directories.
 * PRoot is a compatibility layer, not a security or network sandbox.
 */
public final class ProotLaunch {
    private ProotLaunch() { }
    /** Immutable provider/data location by convention, not an enforced read-only mount.
     * PRoot cannot make same-UID application files into a security boundary.
     */
    public static final class Mount {
        public final Path source;
        public final String destination;
        /** A linked-client file or folder bound over its mount point below a provider mount. */
        public final boolean linked;
        private Mount(Path source, String destination, boolean linked) { this.source = source; this.destination = destination; this.linked = linked; }
        /** Use {@link ProotLaunch#linkedMounts}; destinations stay below a provider's /esteria-data mount. */
        public static Mount linked(Path source, String destination) {
            if (source == null || destination == null || !source.isAbsolute() || !source.normalize().equals(source) ||
                    source.toString().indexOf(':') >= 0 || !destination.startsWith("/esteria-data/") || destination.length() > 4096 ||
                    destination.indexOf('\\') >= 0 || destination.indexOf(':') >= 0 || destination.endsWith("!"))
                throw new IllegalArgumentException("Unsupported linked client mount");
            for (String part : destination.substring(1).split("/", -1))
                if (part.isEmpty() || part.equals(".") || part.equals("..")) throw new IllegalArgumentException("Unsupported linked client mount");
            return new Mount(source, destination, true);
        }
        /**
         * A linked client folder as a whole, for the server's own Windows client: its runner reads it and starts the
         * client in a view of links elsewhere. The folder must be the canonical one that was linked.
         */
        public static Mount clientFolder(Path source) {
            if (source == null || !source.isAbsolute() || !source.normalize().equals(source) || source.toString().indexOf(':') >= 0)
                throw new IllegalArgumentException("Unsupported linked client folder");
            return new Mount(source, CLIENT_FOLDER, true);
        }
        /** The server data folder the owner chose (a downloads folder, an SD card), read in place while its files are copied. */
        public static Mount dataFolder(Path source) {
            if (source == null || !source.isAbsolute() || !source.normalize().equals(source) || source.toString().indexOf(':') >= 0)
                throw new IllegalArgumentException("Unsupported data folder");
            return new Mount(source, DATA_FOLDER, true);
        }
        public Mount(Path source, String destination) {
            this.linked = false;
            if (source == null || destination == null || !Arrays.asList("/esteria-client", "/esteria-data",
                    "/esteria-data-admission", "/esteria-content", "/esteria-server", "/esteria-server-programs", "/esteria-server-content", "/esteria-server-extractors", "/esteria-bridges", "/esteria-shaders", "/esteria-shader-tools", "/esteria-stock-client", "/esteria-shader-repair", "/esteria-turnip",
                    "/esteria-world", "/esteria-terrain", "/esteria-navigation", "/esteria-addons", "/azm-kit", "/azm-vault", "/azm-content", "/azm-toolchain", "/azm-ccache",
                    io.github.russianranger.esteria.core.windowsclient.WindowsClientFolder.GUEST_HELPERS,
                    io.github.russianranger.esteria.core.windowsclient.WindowsClientFolder.GUEST_LAYERS).contains(destination))
                throw new IllegalArgumentException("Unsupported runtime provider mount");
            this.source = source; this.destination = destination;
        }
    }
    /** Where Linux describes its processors; every Android app may read it. */
    static final String PROCESSOR_LAYOUT = "/sys/devices/system/cpu";
    private static final String DATA_FOLDER = "/esteria-terrain";
    private static final String CLIENT_FOLDER = io.github.russianranger.esteria.core.windowsclient.WindowsClientFolder.GUEST_FOLDER;
    /** At most this many linked-client binds in one process, beside the eight provider mounts. */
    public static final int MAX_LINKED_MOUNTS = io.github.russianranger.esteria.core.importer.LinkedClient.MAX_BINDS;
    /**
     * Binds a linked client's selected files over the mount points in its generation's
     * data directory, after a fast availability check. Empty for an ordinary import.
     * {@code guestData} is where that data directory appears in the guest.
     */
    public static List<Mount> linkedMounts(Path data, String guestData) throws IOException {
        LinkedClient linked = LinkedClient.forData(data);
        if (linked == null) return Collections.emptyList();
        linked.verifyAvailable(null);
        return linkedBinds(linked, guestData);
    }
    /**
     * The same binds without the availability check, for a plan that may only check a receipt; the
     * caller checks the folder before a process that reads it starts.
     */
    public static List<Mount> linkedMountsUnchecked(Path data, String guestData) throws IOException {
        LinkedClient linked = LinkedClient.forData(data);
        return linked == null ? Collections.emptyList() : linkedBinds(linked, guestData);
    }
    private static List<Mount> linkedBinds(LinkedClient linked, String guestData) throws IOException {
        return mounts(linked, linked.binds(), guestData);
    }
    private static List<Mount> mounts(LinkedClient linked, List<LinkedClient.Bind> binds, String guestData) throws IOException {
        List<Mount> mounts = new ArrayList<>();
        for (LinkedClient.Bind bind : binds) mounts.add(Mount.linked(linked.host(bind.path), guestData + "/" + bind.path));
        return mounts;
    }
    /**
     * The binds for a helper that reads only the client's archives (Data, Fonts and root Esteria
     * catalogs; {@link LinkedClient#archiveBinds}), such as shader translation and map extraction,
     * after the launch check of exactly those ({@link LinkedClient#verifyLaunchAvailable}). The rest
     * of the folder is neither bound nor checked. Owner Thor report at v50 (8ea32ab): a file outside
     * Data, removed from the linked folder since it was linked, stopped shader translation for a new
     * client, because the translator bound every linked path and PRoot cannot bind a missing one.
     */
    public static List<Mount> linkedArchiveMounts(Path data, String guestData) throws IOException {
        LinkedClient linked = LinkedClient.forData(data);
        if (linked == null) return Collections.emptyList();
        linked.verifyLaunchAvailable(null);
        return mounts(linked, linked.archiveBinds(), guestData);
    }
    /**
     * {@link #linkedArchiveMounts} without the check, for a plan that may only check a receipt; the
     * caller checks the folder (verifyLaunchAvailable) before a process that reads it starts.
     */
    public static List<Mount> linkedArchiveMountsUnchecked(Path data, String guestData) throws IOException {
        LinkedClient linked = LinkedClient.forData(data);
        return linked == null ? Collections.emptyList() : mounts(linked, linked.archiveBinds(), guestData);
    }
    /**
     * Binds for the game process. The client reads its files only through its launch view, which
     * links the selected files in Data, Data's locale folders and Fonts one by one and deeper
     * folders whole ({@link LinkedClient#launchEntry}), so this binds Data, Fonts and any root
     * Esteria catalogs whole: a few arguments however the linked folder is laid out, and few PRoot
     * bindings to translate during play. Helpers, which list and verify the selection itself, use
     * the exact {@link #linkedMounts}.
     */
    public static List<Mount> linkedLaunchMounts(Path data, String guestData) throws IOException {
        return linkedLaunchMounts(data, guestData, false);
    }
    /**
     * {@link #linkedLaunchMounts(Path, String)} for a launch view that also links the folder's loose
     * AddOn folders ({@link LinkedClient#addOnEntry}): the folder's Interface is bound too, while it
     * is there. The view links only AddOn folders out of it, so the client cannot reach anything else
     * there; an AddOn removed since the link shows as missing in the client's AddOn list.
     */
    public static List<Mount> linkedLaunchMounts(Path data, String guestData, boolean addOns) throws IOException {
        LinkedClient linked = LinkedClient.forData(data);
        if (linked == null) return Collections.emptyList();
        linked.verifyLaunchAvailable(null);
        List<Mount> mounts = new ArrayList<>();
        for (String entry : linked.launchEntries()) mounts.add(Mount.linked(linked.host(entry), guestData + "/" + entry));
        if (mounts.isEmpty()) throw new IOException("The linked client folder has no Data folder to launch");
        if (addOns && !linked.addOnFolders().isEmpty()) {
            String folder = linked.addOnFolders().first(), top = folder.substring(0, folder.indexOf('/'));
            Path host = linked.host(top);
            if (Files.isDirectory(host, LinkOption.NOFOLLOW_LINKS)) mounts.add(Mount.linked(host, guestData + "/" + top));
        }
        return mounts;
    }
    /** Mutable private IPC only; each process still has separate /tmp and logs. */
    public static final class PresentationBindings {
        public final Path endpoints, x11;
        public PresentationBindings(Path endpoints, Path x11) {
            if (endpoints == null || x11 == null) throw new IllegalArgumentException("Presentation IPC directories required");
            this.endpoints=endpoints; this.x11=x11;
        }
    }
    public static OwnedProcess.Specification create(Path tracer,Path loader,Path rootfs,Path work,
            Path temporary,Path logs,List<String> guestCommand,Map<String,String> guestEnvironment) throws IOException {
        return create(tracer,loader,rootfs,work,temporary,logs,guestCommand,guestEnvironment,Collections.emptyList());
    }
    public static OwnedProcess.Specification create(Path tracer,Path loader,Path rootfs,Path work,
            Path temporary,Path logs,List<String> guestCommand,Map<String,String> guestEnvironment,List<Mount> mounts) throws IOException {
        return create(tracer,loader,rootfs,work,temporary,logs,guestCommand,guestEnvironment,mounts,null);
    }
    public static OwnedProcess.Specification create(Path tracer,Path loader,Path rootfs,Path work,
            Path temporary,Path logs,List<String> guestCommand,Map<String,String> guestEnvironment,List<Mount> mounts,
            PresentationBindings presentation) throws IOException {
        return create(tracer,loader,rootfs,work,temporary,logs,guestCommand,guestEnvironment,mounts,presentation,true);
    }
    /** Pinned UO acceleration patch prints this once per tracer when seccomp filtering engaged. */
    public static final String SECCOMP_REPORT="TRASC_PROOT_REPORT";
    public static final String SECCOMP_OBSERVED="TRASC PRoot: seccomp acceleration observed";
    /**
     * @param seccompAcceleration lets PRoot install its seccomp filter so only path, socket,
     * process and IPC syscalls it translates stop in the tracer; futex, read/write, poll and
     * sleeps run untraced. PRoot itself falls back to full tracing if the filter cannot be
     * installed. False sets PROOT_NO_SECCOMP=1, the previous behavior.
     */
    public static OwnedProcess.Specification create(Path tracer,Path loader,Path rootfs,Path work,
            Path temporary,Path logs,List<String> guestCommand,Map<String,String> guestEnvironment,List<Mount> mounts,
            PresentationBindings presentation,boolean seccompAcceleration) throws IOException {
        for (Path path : Arrays.asList(rootfs,work,temporary,logs)) directory(path);
        for (Path path : Arrays.asList(tracer,loader)) {
            if (!path.isAbsolute() || Files.isSymbolicLink(path) || !Files.isRegularFile(path,LinkOption.NOFOLLOW_LINKS) || !Files.isExecutable(path))
                throw new IOException("Missing installed PRoot executable");
        }
        if (guestCommand.isEmpty() || !guestCommand.get(0).startsWith("/")) throw new IOException("Absolute guest executable required");
        List<Path> baseDirectories=Arrays.asList(rootfs,work,temporary,logs);
        for (int i=0;i<baseDirectories.size();i++) for (int j=i+1;j<baseDirectories.size();j++)
            if (overlap(baseDirectories.get(i),baseDirectories.get(j)))
                throw new IOException("Runtime, persistent work, temporary files and logs must be separate");
        List<String> args=new ArrayList<>(Arrays.asList("--kill-on-exit","--sysvipc","-0","-r",rootfs.toString(),
            "-b","/dev","-b","/proc","-b",work+":/work","-b",temporary+":/tmp"));
        if (mounts == null) throw new IOException("Too many runtime provider mounts");
        List<Mount> providers=new ArrayList<>(), linkedViews=new ArrayList<>();
        for (Mount mount : mounts) { if (mount == null) throw new IOException("Duplicate runtime provider mount"); (mount.linked ? linkedViews : providers).add(mount); }
        if (providers.size() > 8) throw new IOException("Too many runtime provider mounts");
        if (linkedViews.size() > MAX_LINKED_MOUNTS) throw new IOException("Too many linked client mounts");
        Set<String> destinations=new HashSet<>();
        List<Path> sources=new ArrayList<>();
        for (Mount mount : providers) {
            if (mount == null || !destinations.add(mount.destination)) throw new IOException("Duplicate runtime provider mount");
            directory(mount.source);
            for (Path other : Arrays.asList(rootfs,work,temporary,logs))
                if (overlap(mount.source,other)) throw new IOException("Provider mount overlaps runtime or mutable process state");
            for (Path other : sources)
                if (overlap(mount.source,other)) throw new IOException("Provider mounts overlap");
            sources.add(mount.source);
            // Pinned PRoot binding.c interprets terminal ! as no dereference of
            // the guest destination. Never redirect a provider via a guest link.
            args.add("-b"); args.add(mount.source+":"+mount.destination+"!");
        }
        // Windows programs for x86 are translated, and the translator asks Wine for the processor's layout before
        // anything else. Wine reads it here; without it every such program ends at its start with an exhausted
        // stack (Android 13 ARM64, run 50962750033). The app's own guests do without the folder, as before.
        if (destinations.contains(io.github.russianranger.esteria.core.windowsclient.WindowsClientFolder.GUEST_HELPERS)) {
            args.add("-b"); args.add(PROCESSOR_LAYOUT);
        }
        // PRoot substitutes nested bindings deterministically: the most specific guest path wins.
        for (Mount mount : linkedViews) {
            if (!destinations.add(mount.destination)) throw new IOException("Duplicate linked client mount");
            boolean underProvider=mount.destination.equals(CLIENT_FOLDER)||mount.destination.equals(DATA_FOLDER);
            for (Mount provider : providers) if (mount.destination.startsWith(provider.destination+"/")) underProvider=true;
            if (!underProvider) throw new IOException("Linked client mount requires its data mount");
            linkedSource(mount.source, mount.destination);
            for (Path other : Arrays.asList(rootfs,work,temporary,logs))
                if (overlap(mount.source,other)) throw new IOException("Linked client mount overlaps runtime or mutable process state");
            for (Path other : sources)
                if (overlap(mount.source,other)) throw new IOException("Linked client mount overlaps a runtime provider");
            args.add("-b"); args.add(mount.source+":"+mount.destination+"!");
        }
        if (presentation != null) {
            List<Path> ipc=Arrays.asList(presentation.endpoints,presentation.x11);
            for (Path path : ipc) {
                directory(path);
                for (Path other : baseDirectories) if (overlap(path,other))
                    throw new IOException("Presentation IPC overlaps runtime or process state");
                for (Path other : sources) if (overlap(path,other))
                    throw new IOException("Presentation IPC overlaps immutable providers");
            }
            if (overlap(ipc.get(0),ipc.get(1))) throw new IOException("Presentation IPC directories overlap");
            args.add("-b"); args.add(presentation.endpoints+":/session!");
            args.add("-b"); args.add(presentation.x11+":/tmp/.X11-unix!");
        }
        args.addAll(Arrays.asList("-w","/work","/usr/bin/env","-i"));
        Map<String,String> guest=new TreeMap<>();
        guest.put("PATH","/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin");
        guest.put("HOME","/work/home"); guest.put("USER","root"); guest.put("LANG","C.UTF-8"); guest.put("TMPDIR","/tmp");
        for (Map.Entry<String,String> item : guestEnvironment.entrySet()) {
            if (!item.getKey().matches("[A-Za-z_][A-Za-z0-9_]*") || item.getKey().startsWith("PROOT_"))
                throw new IOException("Invalid guest environment key");
            guest.put(item.getKey(),item.getValue());
        }
        for (Map.Entry<String,String> item : guest.entrySet()) args.add(item.getKey()+"="+item.getValue());
        args.addAll(guestCommand);
        Map<String,String> host=new TreeMap<>();
        host.put("PROOT_LOADER",loader.toString()); host.put("PROOT_TMP_DIR",temporary.toString());
        if (seccompAcceleration) host.put(SECCOMP_REPORT,"1");
        else host.put("PROOT_NO_SECCOMP","1");
        host.put("PATH","/system/bin");
        return new OwnedProcess.Specification(tracer,args,host,
            work,logs.resolve("stdout.log"),logs.resolve("stderr.log"));
    }
    private static boolean overlap(Path first,Path second) { return first.startsWith(second) || second.startsWith(first); }
    /**
     * A linked bind's source must still be the file or folder that was linked. The message names the
     * path inside the client folder (from the guest destination), never the folder's own location,
     * which stays out of logs and support bundles.
     */
    private static void linkedSource(Path path, String destination) throws IOException {
        boolean usable;
        try {
            usable = path.isAbsolute() && path.normalize().equals(path) && path.toString().indexOf(':') < 0 && !Files.isSymbolicLink(path)
                && (Files.isDirectory(path, LinkOption.NOFOLLOW_LINKS) || Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS))
                && path.toRealPath().equals(path);
        } catch (IOException missing) {
            usable = false;
        }
        if (!usable) {
            int data = destination.indexOf("/data/");
            String inside = data >= 0 ? destination.substring(data + 6) : destination.substring(destination.lastIndexOf('/') + 1);
            throw new IOException("The linked client folder changed since it was linked: " + inside
                + " is missing or was replaced. Restore it, or link the folder again in Setup");
        }
    }
    private static void directory(Path path) throws IOException {
        if (!path.isAbsolute() || !path.normalize().equals(path) || path.toString().indexOf(':')>=0 ||
                Files.isSymbolicLink(path) || !Files.isDirectory(path,LinkOption.NOFOLLOW_LINKS) || !path.toRealPath().equals(path))
            throw new IOException("Process directories must be existing canonical directories");
    }
}
