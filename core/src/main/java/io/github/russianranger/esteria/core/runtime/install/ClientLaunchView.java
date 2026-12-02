package io.github.russianranger.esteria.core.runtime.install;

import io.github.russianranger.esteria.core.importer.ImportedClientView;
import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.channels.FileChannel;
import java.nio.file.*;
import java.nio.file.attribute.BasicFileAttributes;
import java.security.MessageDigest;
import java.util.*;

/** Mutable executable view; absolute symbolic links are guest paths and must never be followed on the host.
 * Call only while the client is stopped. PRoot bindings are conventions, not a same-UID security boundary.
 */
public final class ClientLaunchView {
    private static final String OWNER="esteria-client-launch-v1\n", STATE_OWNER="esteria-client-state-v1\n";
    private static final int MAX_ENTRIES=8192, MAX_DEPTH=32;
    private static final String[] BINARIES={"WowClient64.exe","XvidDecoder.dll"};
    private static final String[] STATE={"WTF","Cache","Logs","Screenshots"};
    /** Client471 loads RunOnce*.wtf after Config.wtf and before OpenArchives. */
    public static final String LOCALE_INPUT="RunOnce~EsteriaLocale.wtf";
    private static final String LOCALE_OWNER="// Esteria managed startup locale v1\n";
    private static final List<String> CLIENT_LOCALES=Arrays.asList("deDE","enGB","enUS","esES","frFR","koKR","zhCN","zhTW","enCN","enTW","esMX","ruRU");
    private static final String LOCAL_REALM="SET realmList \"127.0.0.1:3724\"\nSET realmListbn \"\"\nSET portal \"\"\nSET serverAlert \"\"\n";
    private static final Set<String> LOCALES=new HashSet<>(Arrays.asList("enus","engb","kokr","frfr","dede","zhcn","zhtw","eses","esmx","ruru"));
    private final Path work, launches, stages, state;
    private final boolean sync;

    /**
     * AddOn folders this app carries for a profile (the Esteria profile's ConsolePort and its
     * controller setup), installed as an immutable runtime generation that the game process binds
     * at {@link #GUEST}. Each folder is linked whole into Interface/AddOns. A linked client
     * folder's own AddOns win: a bundled folder stays out when the folder has an AddOn of its
     * family, which is its own name, or any ConsolePort module for ConsolePort's modules (they
     * belong together, so a user's own ConsolePort is never mixed with the bundled one).
     */
    public static final class BundledAddOns {
        public static final String GUEST="/esteria-addons";
        public final Path root;
        public final List<String> folders;
        public final String label;
        public BundledAddOns(Path root,Collection<String> folders,String label)throws IOException {
            this.root=existingDirectory(root);
            RuntimeFiles.require(folders!=null&&!folders.isEmpty()&&folders.size()<=32&&label!=null&&!label.isEmpty()&&label.length()<=160,
                "Invalid bundled AddOn set");
            Set<String> folded=new HashSet<>();List<String> names=new ArrayList<>();
            for(String name:folders) {
                RuntimeFiles.require(name!=null&&name.matches("[A-Za-z0-9_]{1,64}")&&folded.add(name.toLowerCase(Locale.ROOT))&&
                    !name.toLowerCase(Locale.ROOT).startsWith("blizzard"),"Invalid bundled AddOn name");
                Path folder=this.root.resolve(name);existingDirectory(folder);RuntimeFiles.plain(folder.resolve(name+".toc"));
                names.add(name);
            }
            this.folders=Collections.unmodifiableList(names);this.label=label;
        }
        static String family(String name) {
            String folded=name.toLowerCase(Locale.ROOT);
            return folded.startsWith("consoleport")?"consoleport":folded;
        }
    }

    public static final class Plan {
        public final String clientGeneration, importedGeneration, generation;
        public final List<String> deferredLooseTrees;
        private final Path clientRoot, importedRoot;
        private final ClientUiStore.Selection ui;
        private final Map<String,RuntimePackagePlan.RequiredFile> binaries=new TreeMap<>();
        private final SortedMap<String,String> links=new TreeMap<>();
        private final SortedSet<String> directories=new TreeSet<>(), configuration=new TreeSet<>();
        public Plan(Path clientRoot, RuntimePackagePlan client, Path importedRoot, String importedGeneration) throws IOException {
            this(clientRoot,client,importedRoot,importedGeneration,null);
        }
        public Plan(Path clientRoot, RuntimePackagePlan client, Path importedRoot, String importedGeneration,ClientUiStore.Selection ui) throws IOException {
            this(clientRoot,client,importedRoot,importedGeneration,ui,false);
        }
        /** The stock client finds signed UI in its MPQs. A loose Interface directory
         * may remain in the immutable import without entering the launch view. */
        public static Plan stock(Path clientRoot, RuntimePackagePlan client, Path importedRoot,
                                 String importedGeneration) throws IOException {
            return new Plan(clientRoot,client,importedRoot,importedGeneration,null,true,false,null);
        }
        /**
         * {@link #stock} that also loads a linked folder's loose AddOns: each AddOn folder under
         * Interface/AddOns is linked whole, except Blizzard's ({@link io.github.russianranger.esteria.core.importer.LinkedClient#addOnEntry}).
         * The UI itself still comes from the MPQs. An imported copy keeps its AddOns out of the view.
         */
        public static Plan withLooseAddOns(Path clientRoot, RuntimePackagePlan client, Path importedRoot,
                                           String importedGeneration) throws IOException {
            return new Plan(clientRoot,client,importedRoot,importedGeneration,null,true,true,null);
        }
        /** {@link #withLooseAddOns} that also links the app's own AddOns for this profile ({@link BundledAddOns}). */
        public static Plan withLooseAddOns(Path clientRoot, RuntimePackagePlan client, Path importedRoot,
                                           String importedGeneration, BundledAddOns bundled) throws IOException {
            return new Plan(clientRoot,client,importedRoot,importedGeneration,null,true,true,bundled);
        }
        /** Whether this view links a linked folder's loose AddOns, which the game then binds too. */
        public final boolean looseAddOns;
        /** The bundled AddOn generation the game binds at {@link BundledAddOns#GUEST}; null when the view links none of it. */
        public final Path bundledAddOns;
        /** The bundled AddOn folders this view links (others were left to the linked folder's own). */
        public final List<String> bundledFolders;
        /** Whether the view links a ConsolePort AddOn, bundled or the linked folder's own. */
        public final boolean consolePort;
        private Plan(Path clientRoot, RuntimePackagePlan client, Path importedRoot, String importedGeneration,
                     ClientUiStore.Selection ui, boolean stockArchiveUi) throws IOException {
            this(clientRoot,client,importedRoot,importedGeneration,ui,stockArchiveUi,false,null);
        }
        private Plan(Path clientRoot, RuntimePackagePlan client, Path importedRoot, String importedGeneration,
                     ClientUiStore.Selection ui, boolean stockArchiveUi, boolean addOns, BundledAddOns bundled) throws IOException {
            this.ui=ui;
            this.clientRoot=existingDirectory(clientRoot);this.importedRoot=existingDirectory(importedRoot);
            // A linked client's files stay in its folder; list them there, filtered to its selection.
            // Guest paths below are where PRoot binds those same files over the generation's mount points.
            ImportedClientView view=ImportedClientView.of(this.importedRoot);
            if(view.isLinked()) {
                RuntimeFiles.require(ui==null,"A linked client folder supports the stock profile; import the client to use a custom UI");
                // The view links only Data, Fonts and root catalogs, so only those are checked.
                view.requireLaunchAvailable(null);
            }
            Path listed=view.isLinked()?existingDirectory(view.root):this.importedRoot;
            RuntimeFiles.require(client.packageId.equals("client-arm64"),"Expected reconstructed ARM64 client provider");
            RuntimeFiles.hashPin(importedGeneration);this.importedGeneration=importedGeneration;clientGeneration=client.generation;
            for(String name:BINARIES) {
                RuntimePackagePlan.RequiredFile pin=client.required.get("bin/"+name);
                RuntimeFiles.require(pin!=null&&pin.peMachine==0xaa64&&pin.elfMachine==0&&pin.bytes>=88,"Missing ARM64 client companion pin");
                binaries.put(name,pin);RuntimeFiles.plain(this.clientRoot.resolve("bin/"+name));
            }
            Map<String,Path> rootEntries=new TreeMap<>();
            try(DirectoryStream<Path> entries=Files.newDirectoryStream(listed)) {
                int count=0;
                for(Path path:entries) {
                    if(!view.visible(path.getFileName().toString()))continue;
                    RuntimeFiles.require(++count<=MAX_ENTRIES,"Imported root inventory exceeds launch-view bound");
                    String name=path.getFileName().toString();safeRelative(name);
                    BasicFileAttributes attributes=Files.readAttributes(path,BasicFileAttributes.class,LinkOption.NOFOLLOW_LINKS);
                    RuntimeFiles.require(!attributes.isSymbolicLink()&&(attributes.isDirectory()||attributes.isRegularFile()),"Imported root contains a link or special file");
                    RuntimeFiles.require(rootEntries.put(name.toLowerCase(Locale.ROOT),path)==null,"Imported root has case-colliding paths");
                }
            }
            List<String> deferred=new ArrayList<>();
            if(rootEntries.containsKey("interface")) {
                existingDirectory(rootEntries.get("interface"));
                if(ui==null && !stockArchiveUi)deferred.add("Interface");
            }
            deferredLooseTrees=Collections.unmodifiableList(new ArrayList<>(deferred));
            Set<String> folded=new HashSet<>();final int[] count={0};
            for(String tree:Arrays.asList("Data","Fonts")) {
            Path sourceTree=rootEntries.get(tree.toLowerCase(Locale.ROOT));
            if(tree.equals("Fonts")&&sourceTree==null)continue;
            Path data=existingDirectory(sourceTree);directories.add(tree);
            if(view.isLinked()){linkedTree(view.linked,tree,folded,count);continue;}
            Files.walkFileTree(data,EnumSet.noneOf(FileVisitOption.class),MAX_DEPTH,new SimpleFileVisitor<Path>() {
                private String checked(Path path,BasicFileAttributes attrs)throws IOException {
                    if(path.equals(data))return tree;
                    RuntimeFiles.require(++count[0]<=MAX_ENTRIES,"Imported data inventory exceeds launch-view bound");
                    String relative=data.relativize(path).toString();safeRelative(relative);
                    String name=tree+"/"+relative;
                    RuntimeFiles.require(folded.add(name.toLowerCase(Locale.ROOT)),"Imported data has case-colliding paths");
                    RuntimeFiles.require(!attrs.isSymbolicLink()&&(attrs.isDirectory()||attrs.isRegularFile()),"Imported data contains a link or special file");
                    return name;
                }
                public FileVisitResult preVisitDirectory(Path path,BasicFileAttributes attrs)throws IOException {
                    if(!visible(path))return FileVisitResult.SKIP_SUBTREE;
                    String name=checked(path,attrs);directories.add(name);return FileVisitResult.CONTINUE;
                }
                private boolean visible(Path path) {
                    if(path.equals(data))return true;
                    return view.visible(data.getFileName()+"/"+data.relativize(path).toString().replace('\\','/'));
                }
                public FileVisitResult visitFile(Path path,BasicFileAttributes attrs)throws IOException {
                    if(!visible(path))return FileVisitResult.CONTINUE;
                    String name=checked(path,attrs);
                    RuntimeFiles.require(attrs.isRegularFile(),"Imported data depth exceeds launch-view bound");
                    if(!tree.equals("Data")||!realmFile(path.getFileName().toString()))links.put(name,"/esteria-data/"+data.getFileName()+"/"+data.relativize(path));
                    return FileVisitResult.CONTINUE;
                }
            });
            }
            configuration.add("realmlist.wtf");configuration.add("realmlistbn.wtf");
            for(String directory:directories) {
                String[] parts=directory.split("/");
                if(parts.length==2&&parts[0].equals("Data")&&LOCALES.contains(parts[1].toLowerCase(Locale.ROOT))) {
                    configuration.add(directory+"/realmlist.wtf");configuration.add(directory+"/realmlistbn.wtf");
                }
            }
            looseAddOns=addOns&&view.isLinked()&&rootEntries.containsKey("interface")&&linkedAddOns(view.linked,folded);
            List<String> bundledLinked=new ArrayList<>();
            if(bundled!=null) {
                RuntimeFiles.require(addOns&&ui==null,"Bundled AddOns join a view that links loose AddOns");
                Set<String> own=new HashSet<>();
                if(looseAddOns)for(String folder:view.linked.addOnFolders())own.add(BundledAddOns.family(folder.substring(folder.lastIndexOf('/')+1)));
                for(String name:bundled.folders) {
                    if(own.contains(BundledAddOns.family(name)))continue;
                    String viewName="Interface/AddOns/"+name;safeRelative(viewName);
                    if(directories.add("Interface"))RuntimeFiles.require(folded.add("interface"),"Imported data has case-colliding paths");
                    if(directories.add("Interface/AddOns"))RuntimeFiles.require(folded.add("interface/addons"),"Imported data has case-colliding paths");
                    RuntimeFiles.require(links.size()<MAX_ENTRIES&&folded.add(viewName.toLowerCase(Locale.ROOT)),"Bundled AddOn collides with the client's own");
                    links.put(viewName,BundledAddOns.GUEST+"/"+name);
                    bundledLinked.add(name);
                }
            }
            bundledAddOns=bundledLinked.isEmpty()?null:bundled.root;
            bundledFolders=Collections.unmodifiableList(bundledLinked);
            consolePort=links.keySet().stream().anyMatch(name->name.equalsIgnoreCase("Interface/AddOns/ConsolePort"));
            for(Path path:rootEntries.values()) {
                String name=path.getFileName().toString();
                if(name.matches("(?i)Esteria[A-Za-z0-9_.-]*\\.bin")) {
                    RuntimeFiles.plain(path);
                    RuntimeFiles.require(folded.add(name.toLowerCase(Locale.ROOT)),"Imported catalog case collision");
                    links.put(name,"/esteria-data/"+name);
                }
            }
            for(String name:STATE)links.put(name,"/work/client-state/"+name);
            if(ui!=null) {
                ui.verifySource(this.importedRoot,importedGeneration,RuntimeWork.NEVER_CANCELLED);
                links.put("Interface",ui.guestPath());
            }
            // The reconstructed desktop I/O still uses MAX_PATH buffers. Include
            // the full fixed guest/Windows executable directory in this bound.
            for(Collection<String> paths:Arrays.asList(directories,links.keySet(),configuration))
                for(String name:paths)RuntimeFiles.require(80+name.length()<260,"Launch view exceeds Windows MAX_PATH");
            StringBuilder id=new StringBuilder(OWNER).append(clientGeneration).append('\n').append(importedGeneration).append('\n').append(LOCAL_REALM);
            for(String directory:directories)id.append("d\t").append(directory).append('\n');
            for(Map.Entry<String,String> link:links.entrySet())id.append("l\t").append(link.getKey()).append('\t').append(link.getValue()).append('\n');
            generation=RuntimeFiles.hashText(id.toString());
            int addOnCount=looseAddOns?view.linked.addOnFolders().size():0;
            String bundledSummary=bundled==null?"":bundledLinked.isEmpty()?"; bundled "+bundled.label+" left out for the folder's own":
                "; bundled "+bundled.label+" linked ("+bundledLinked.size()+(bundledLinked.size()==1?" folder)":" folders)")
                +(bundledLinked.size()<bundled.folders.size()?", the rest left out for the folder's own":"");
            layoutSummary=!view.isLinked()?null:view.linked.launchSummary()
                +(looseAddOns?"; "+addOnCount+(addOnCount==1?" AddOn folder":" AddOn folders")+" linked whole":"")+bundledSummary;
        }
        /**
         * Links each loose AddOn folder of a linked client into Interface/AddOns, a folder of the view's
         * own, so the client finds them as it does on Windows. The client moves loose Blizzard AddOns
         * aside at every start; those, and anything else in Interface, stay out. Returns whether any
         * AddOn was linked.
         */
        private boolean linkedAddOns(io.github.russianranger.esteria.core.importer.LinkedClient linked,Set<String> folded)throws IOException {
            boolean any=false;
            for(String folder:linked.addOnFolders()) {
                String name=folder.substring(folder.lastIndexOf('/')+1),viewName="Interface/AddOns/"+name;
                safeRelative(viewName);
                if(directories.add("Interface"))RuntimeFiles.require(folded.add("interface"),"Imported data has case-colliding paths");
                if(directories.add("Interface/AddOns"))RuntimeFiles.require(folded.add("interface/addons"),"Imported data has case-colliding paths");
                RuntimeFiles.require(links.size()<MAX_ENTRIES,"Linked client launch view exceeds its bound");
                RuntimeFiles.require(folded.add(viewName.toLowerCase(Locale.ROOT)),"Linked client AddOns have case-colliding names");
                links.put(viewName,"/esteria-data/"+folder);
                any=true;
            }
            return any;
        }
        /** How a linked folder's view is laid out ({@link io.github.russianranger.esteria.core.importer.LinkedClient#launchSummary}), for the launcher log; null for an import. */
        public final String layoutSummary;
        /**
         * A linked folder's tree, laid out by {@link io.github.russianranger.esteria.core.importer.LinkedClient#launchEntry}
         * from its checked selection, without walking the folder (each lookup on shared storage costs
         * milliseconds, and a custom client holds tens of thousands of files). The files in the tree,
         * in Data's locale folders and in Fonts are linked one by one, so the view keeps its own realm
         * lists; deeper folders are linked whole and read as they are in the folder.
         */
        private void linkedTree(io.github.russianranger.esteria.core.importer.LinkedClient linked,String tree,
                                Set<String> folded,int[] count)throws IOException {
            for(String name:linked.fileNames()) {
                int slash=name.indexOf('/');
                if(slash<0||!name.substring(0,slash).equalsIgnoreCase(tree))continue;
                String entry=io.github.russianranger.esteria.core.importer.LinkedClient.launchEntry(name);
                if(entry==null)continue;
                String relative=entry.substring(slash+1),viewName=tree+"/"+relative;
                if(links.containsKey(viewName))continue;
                if(entry.equals(name)&&tree.equals("Data")&&realmFile(relative.substring(relative.lastIndexOf('/')+1)))continue;
                safeRelative(relative);
                int parent=relative.lastIndexOf('/');
                if(parent>0&&directories.add(tree+"/"+relative.substring(0,parent))) {
                    RuntimeFiles.require(++count[0]<=MAX_ENTRIES,"Linked client launch view exceeds its bound");
                    RuntimeFiles.require(folded.add((tree+"/"+relative.substring(0,parent)).toLowerCase(Locale.ROOT)),"Imported data has case-colliding paths");
                }
                RuntimeFiles.require(++count[0]<=MAX_ENTRIES,"Linked client launch view exceeds its bound");
                RuntimeFiles.require(folded.add(viewName.toLowerCase(Locale.ROOT)),"Imported data has case-colliding paths");
                // The game binds the folder's own Data and Fonts whole at /esteria-data (ProotLaunch.linkedLaunchMounts).
                links.put(viewName,"/esteria-data/"+entry);
            }
        }
        public String guestDirectory(){return "/work/launch/"+generation;}
        public String windowsExecutable(){return "Z:"+guestDirectory().replace('/','\\')+"\\WowClient64.exe";}
        public void requireSupportedLooseContent()throws IOException {
            RuntimeFiles.require(deferredLooseTrees.isEmpty(),"Loose Interface content requires a preserving writable-copy policy before gameplay launch");
        }
        public List<String> arguments()throws IOException {
            requireSupportedLooseContent();
            if(ui!=null)ui.verifySource(importedRoot,importedGeneration,RuntimeWork.NEVER_CANCELLED);
            return Collections.unmodifiableList(Arrays.asList("-datadir","Z:"+guestDirectory().replace('/','\\'),"-vulkan"));
        }
        public Map<String,String> environment(){return Collections.singletonMap("GX_VULKAN_SHADERS","Z:\\esteria-shaders");}
    }
    public static final class Result {
        public final Path directory;public final String generation;public final int reusedExecutables;public final boolean alreadyPrepared,directorySyncSupported;
        Result(Path directory,String generation,int reused,boolean prepared,boolean sync){this.directory=directory;this.generation=generation;reusedExecutables=reused;alreadyPrepared=prepared;directorySyncSupported=sync;}
    }
    public ClientLaunchView(Path work)throws IOException {
        this.work=existingDirectory(work);
        launches=ownedDirectory(work.resolve("launch"),OWNER);stages=ownedDirectory(work.resolve("launch-staging"),OWNER);
        state=ownedDirectory(work.resolve("client-state"),STATE_OWNER);
        for(String name:STATE)RuntimeFiles.directory(state.resolve(name));
        sync=RuntimeFiles.sync(launches)&&RuntimeFiles.sync(stages)&&RuntimeFiles.sync(state);
    }
    public Result prepare(Plan plan,RuntimeWork.Progress progress,RuntimeWork.Cancellation cancellation)throws IOException {
        RuntimeFiles.require(!overlap(work,plan.clientRoot)&&!overlap(work,plan.importedRoot)&&!overlap(plan.clientRoot,plan.importedRoot),"Client providers/imported data must be separate from mutable work");
        try(RuntimeFiles.Lock ignored=RuntimeFiles.lock(launches)) {
            RuntimeWork.check(cancellation);validateState();
            if(plan.ui!=null)plan.ui.verify(work,plan.importedRoot,plan.importedGeneration,cancellation);
            Path target=launches.resolve(plan.generation),stage=stages.resolve(plan.generation);
            if(Files.exists(target,LinkOption.NOFOLLOW_LINKS)) {validateView(target,plan,cancellation);return new Result(target,plan.generation,2,true,sync);}
            stage=ownedDirectory(stage,OWNER+plan.generation+"\n");
            int reused=0;
            for(String name:BINARIES) {
                RuntimeWork.check(cancellation);Path copied=stage.resolve(name);
                if(Files.exists(copied,LinkOption.NOFOLLOW_LINKS)) {verifyPe(copied,plan.binaries.get(name),name,cancellation);reused++;}
                else copyPe(plan.clientRoot.resolve("bin/"+name),copied,plan.binaries.get(name),name,progress,cancellation);
            }
            for(String name:plan.directories)RuntimeFiles.directory(stage.resolve(name));
            for(Map.Entry<String,String> link:plan.links.entrySet()) {
                RuntimeWork.check(cancellation);Path destination=stage.resolve(link.getKey());RuntimeFiles.directory(destination.getParent());
                Path guest=Paths.get(link.getValue());
                if(Files.exists(destination,LinkOption.NOFOLLOW_LINKS))requireLink(destination,guest);
                else Files.createSymbolicLink(destination,guest);
            }
            for(String name:plan.configuration) {
                Path config=stage.resolve(name);
                if(Files.exists(config,LinkOption.NOFOLLOW_LINKS))RuntimeFiles.require(RuntimeFiles.smallText(config,1024).equals(LOCAL_REALM),"Owned local realm configuration changed; preserved");
                else RuntimeFiles.atomicText(config,LOCAL_REALM,sync);
            }
            validateView(stage,plan,cancellation);RuntimeWork.check(cancellation);
            RuntimeFiles.require(!Files.exists(target,LinkOption.NOFOLLOW_LINKS),"Launch generation appeared concurrently");
            if(sync)syncTreeDirectories(stage);
            Files.move(stage,target,StandardCopyOption.ATOMIC_MOVE);
            RuntimeFiles.require(!sync||(RuntimeFiles.sync(launches)&&RuntimeFiles.sync(stages)),"Launch publication directory sync failed");
            progress.update("client-view-prepared",plan.generation,2,2);
            return new Result(target,plan.generation,reused,false,sync);
        }
    }
    /** Publish only our fixed companion while the caller retains the stopped
     * client/import leases. The selected effective locale is supplied by the
     * completed shader/data result, never guessed from Config.wtf. */
    public List<String> argumentsForLocale(Plan plan,String effectiveLocale,RuntimeWork.Cancellation cancellation)throws IOException {
        return argumentsForLocale(plan,effectiveLocale,cancellation,"stock-3.3.5a");
    }
    public List<String> argumentsForLocale(Plan plan,String effectiveLocale,RuntimeWork.Cancellation cancellation,String contentProfile)throws IOException {
        return argumentsForLocale(plan,effectiveLocale,cancellation,contentProfile,0);
    }
    /** A zero rate leaves the caller's existing game settings in control. */
    public List<String> argumentsForLocale(Plan plan,String effectiveLocale,RuntimeWork.Cancellation cancellation,String contentProfile,int frameCap)throws IOException {
        RuntimeFiles.require(frameCap==0 || frameCap==24 || frameCap==30 || frameCap==60,"Unsupported client frame cap");
        RuntimeFiles.require("stock-3.3.5a".equals(contentProfile)||"esteria-custom".equals(contentProfile),"Unknown client content profile");
        RuntimeFiles.require(plan!=null&&CLIENT_LOCALES.contains(effectiveLocale),"Prepared effective client locale is invalid");
        List<String> arguments=plan.arguments();
        String archive="Data/"+effectiveLocale+"/locale-"+effectiveLocale+".MPQ";
        RuntimeFiles.require(plan.links.keySet().stream().anyMatch(name->name.equalsIgnoreCase(archive)),
            "Prepared effective locale is absent from the client view");
        try(RuntimeFiles.Lock ignored=RuntimeFiles.lock(launches)) {
            RuntimeWork.check(cancellation);validateState();
            Path launch=existingDirectory(launches.resolve(plan.generation));
            RuntimeFiles.require(RuntimeFiles.smallText(launch.resolve(".owner"),256).equals(OWNER+plan.generation+"\n"),
                "Prepared launch ownership changed; startup settings preserved");
            Path wtf=existingDirectory(state.resolve("WTF")),target=wtf.resolve(LOCALE_INPUT);
            String order=LOCALE_INPUT.toUpperCase(Locale.ROOT);int count=0;
            try(DirectoryStream<Path> children=Files.newDirectoryStream(wtf)) {
                for(Path child:children) {
                    RuntimeFiles.require(++count<=MAX_ENTRIES,"Client startup settings inventory exceeds its bound");
                    String name=child.getFileName().toString(),folded=name.toLowerCase(Locale.ROOT);
                    if(!folded.startsWith("runonce")||!folded.endsWith(".wtf"))continue;
                    RuntimeFiles.plain(child);
                    if(name.equals(LOCALE_INPUT))continue;
                    RuntimeFiles.require(!name.equalsIgnoreCase(LOCALE_INPUT),"Case-colliding managed startup settings preserved");
                    // SStrSortUTF8I uses uppercase ASCII sort values, with
                    // original-case tie breaking. Refuse unsupported Unicode
                    // ordering and any later input rather than parse its CVars.
                    for(int i=0;i<name.length();i++)RuntimeFiles.require(name.charAt(i)>=32&&name.charAt(i)<127,
                        "Additional startup settings have unsupported ordering; existing files preserved");
                    RuntimeFiles.require(name.toUpperCase(Locale.ROOT).compareTo(order)<0,
                        "Later startup settings could override the prepared locale; existing files preserved");
                }
            }
            if("stock-3.3.5a".equals(contentProfile))StockVulkanStartup.requireCompatible(launch,wtf,cancellation);
            String next=localeInput(effectiveLocale,frameCap);
            if(Files.exists(target,LinkOption.NOFOLLOW_LINKS)) {
                privateRegular(target);String previous=RuntimeFiles.smallText(target,256);
                boolean owned=false;
                for(String locale:CLIENT_LOCALES)for(int cap:new int[]{0,24,30,60})
                    if(previous.equals(localeInput(locale,cap)))owned=true;
                RuntimeFiles.require(owned,"Changed managed startup settings preserved");
                if(previous.equals(next))return arguments;
            }
            RuntimeWork.check(cancellation);
            RuntimeFiles.atomicText(target,next,sync);
            return arguments;
        }
    }
    private static String localeInput(String locale,int frameCap){
        String localeLine=LOCALE_OWNER+"SET locale \""+locale+"\"\n";
        return frameCap==0 ? localeLine : localeLine+"SET maxFPS \""+frameCap+"\"\nSET maxFPSBk \"15\"\n";
    }
    private void validateState()throws IOException {
        RuntimeFiles.require(RuntimeFiles.smallText(state.resolve(".owner"),128).equals(STATE_OWNER),"Client state ownership changed");
        for(String name:STATE)existingDirectory(state.resolve(name));
    }
    private static void validateView(Path view,Plan plan,RuntimeWork.Cancellation cancellation)throws IOException {
        existingDirectory(view);RuntimeFiles.require(RuntimeFiles.smallText(view.resolve(".owner"),256).equals(OWNER+plan.generation+"\n"),"Launch view ownership differs");
        RuntimeFiles.require(!Files.exists(view.resolve("EsteriaOff.txt"),LinkOption.NOFOLLOW_LINKS),"EsteriaOff.txt is not allowed in the managed launch view");
        for(String name:BINARIES)verifyPe(view.resolve(name),plan.binaries.get(name),name,cancellation);
        for(String name:plan.directories)existingDirectory(view.resolve(name));
        for(Map.Entry<String,String> link:plan.links.entrySet())requireLink(view.resolve(link.getKey()),Paths.get(link.getValue()));
        for(String name:plan.configuration)RuntimeFiles.require(RuntimeFiles.smallText(view.resolve(name),1024).equals(LOCAL_REALM),"Local realm configuration changed; preserved");
        final int[] count={0};final Set<String> folded=new HashSet<>();
        Files.walkFileTree(view,EnumSet.noneOf(FileVisitOption.class),MAX_DEPTH+4,new SimpleFileVisitor<Path>() {
            public FileVisitResult preVisitDirectory(Path path,BasicFileAttributes attributes)throws IOException {
                RuntimeWork.check(cancellation);RuntimeFiles.require(++count[0]<=MAX_ENTRIES+128,"Launch view inventory exceeds bound");
                RuntimeFiles.require(folded.add(view.relativize(path).toString().toLowerCase(Locale.ROOT)),"Case-colliding launch view paths");return FileVisitResult.CONTINUE;
            }
            public FileVisitResult visitFile(Path path,BasicFileAttributes attributes)throws IOException {
                RuntimeWork.check(cancellation);RuntimeFiles.require(++count[0]<=MAX_ENTRIES+128,"Launch view inventory exceeds bound");
                String relative=view.relativize(path).toString();
                RuntimeFiles.require(folded.add(relative.toLowerCase(Locale.ROOT)),"Case-colliding launch view paths");
                RuntimeFiles.require(!realmFile(path.getFileName().toString())||plan.configuration.contains(relative),"Unmanaged realm configuration in launch view");
                RuntimeFiles.require(!relative.equalsIgnoreCase("EsteriaOff.txt")&&!relative.endsWith(".partial"),"Unexpected disabled-feature marker or incomplete copy in view");
                if(attributes.isSymbolicLink())RuntimeFiles.require(plan.links.containsKey(relative),"Unexpected host link in launch view");
                else RuntimeFiles.require(attributes.isRegularFile(),"Unexpected launch view file type");
                return FileVisitResult.CONTINUE;
            }
        });
    }
    private static void copyPe(Path source,Path output,RuntimePackagePlan.RequiredFile pin,String name,RuntimeWork.Progress progress,RuntimeWork.Cancellation cancellation)throws IOException {
        RuntimeFiles.plain(source);RuntimeFiles.require(Files.size(source)==pin.bytes,"Client source size differs");
        Path partial=output.resolveSibling("."+name+".partial");
        if(Files.exists(partial,LinkOption.NOFOLLOW_LINKS))privateRegular(partial);
        long resume=Files.exists(partial,LinkOption.NOFOLLOW_LINKS)?Files.size(partial):0;
        RuntimeFiles.require(resume<=pin.bytes,"Owned executable partial is oversized; preserved");
        MessageDigest hash=RuntimeFiles.digest();byte[] buffer=new byte[RuntimeFiles.BUFFER],old=new byte[RuntimeFiles.BUFFER];long total=0;
        try(InputStream input=Files.newInputStream(source,LinkOption.NOFOLLOW_LINKS);
            FileChannel saved=FileChannel.open(partial,StandardOpenOption.CREATE,StandardOpenOption.READ,StandardOpenOption.WRITE,LinkOption.NOFOLLOW_LINKS)) {
            RuntimeFiles.privateMode(partial,false,false);
            for(int amount;(amount=input.read(buffer))!=-1;) {
                RuntimeWork.check(cancellation);RuntimeFiles.require(total+amount<=pin.bytes,"Client source grew");hash.update(buffer,0,amount);
                int prefix=(int)Math.min(amount,Math.max(0,resume-total));
                if(prefix>0) {
                    ByteBuffer prior=ByteBuffer.wrap(old,0,prefix);while(prior.hasRemaining())RuntimeFiles.require(saved.read(prior)>0,"Client partial was truncated");
                    for(int i=0;i<prefix;i++)RuntimeFiles.require(old[i]==buffer[i],"Client partial differs; preserved");
                }
                ByteBuffer remainder=ByteBuffer.wrap(buffer,prefix,amount-prefix);while(remainder.hasRemaining())saved.write(remainder);
                total+=amount;progress.update("client-view-copy",name,total,pin.bytes);
            }
            RuntimeFiles.require(total==pin.bytes&&RuntimeFiles.hex(hash.digest()).equals(pin.sha256),"Client source hash differs");saved.force(true);
        }
        verifyPe(partial,pin,name,cancellation);Files.move(partial,output,StandardCopyOption.ATOMIC_MOVE);
    }
    private static void verifyPe(Path file,RuntimePackagePlan.RequiredFile pin,String name,RuntimeWork.Cancellation cancellation)throws IOException {
        privateRegular(file);RuntimeFiles.require(RuntimeFiles.hashFile(file,pin.bytes,cancellation).equals(pin.sha256),"Copied client executable hash differs");
        try(FileChannel channel=FileChannel.open(file,StandardOpenOption.READ,LinkOption.NOFOLLOW_LINKS)) {
            ByteBuffer dos=ByteBuffer.allocate(64).order(ByteOrder.LITTLE_ENDIAN);while(dos.hasRemaining())RuntimeFiles.require(channel.read(dos)>0,"Truncated DOS header");
            RuntimeFiles.require(dos.getShort(0)==0x5a4d,"Missing PE DOS signature");long offset=Integer.toUnsignedLong(dos.getInt(60));
            RuntimeFiles.require(offset>=64&&offset<=pin.bytes-26,"Invalid PE header position");channel.position(offset);
            ByteBuffer pe=ByteBuffer.allocate(26).order(ByteOrder.LITTLE_ENDIAN);while(pe.hasRemaining())RuntimeFiles.require(channel.read(pe)>0,"Truncated PE header");
            int flags=Short.toUnsignedInt(pe.getShort(22));
            RuntimeFiles.require(pe.getInt(0)==0x4550&&Short.toUnsignedInt(pe.getShort(4))==0xaa64&&Short.toUnsignedInt(pe.getShort(24))==0x20b&&
                (flags&2)!=0&&((flags&0x2000)!=0)==name.endsWith(".dll"),"Client companion PE architecture/type differs");
        }
    }
    private static void privateRegular(Path path)throws IOException {
        RuntimeFiles.plain(path);
        try{RuntimeFiles.require(((Number)Files.getAttribute(path,"unix:nlink",LinkOption.NOFOLLOW_LINKS)).longValue()==1,"Shared client file rejected");}
        catch(UnsupportedOperationException unsupported){/* Android may not expose unix:nlink; private copies are never linked by this class. */}
    }
    private static Path ownedDirectory(Path path,String owner)throws IOException {
        Path dir=RuntimeFiles.directory(path),marker=dir.resolve(".owner");
        if(Files.exists(marker,LinkOption.NOFOLLOW_LINKS))RuntimeFiles.require(RuntimeFiles.smallText(marker,256).equals(owner),"Directory ownership differs; preserved");
        else {
            try(DirectoryStream<Path> members=Files.newDirectoryStream(dir)){RuntimeFiles.require(!members.iterator().hasNext(),"Unowned launch/state directory preserved");}
            RuntimeFiles.atomicText(marker,owner,RuntimeFiles.sync(dir));
        }
        return dir;
    }
    private static Path existingDirectory(Path path)throws IOException {
        RuntimeFiles.require(path!=null&&path.isAbsolute()&&path.normalize().equals(path)&&Files.isDirectory(path,LinkOption.NOFOLLOW_LINKS)&&path.toRealPath().equals(path),"Expected canonical existing client directory");return path;
    }
    private static void requireLink(Path path,Path target)throws IOException {
        RuntimeFiles.require(Files.isSymbolicLink(path)&&Files.readSymbolicLink(path).equals(target),"Managed guest link changed; preserved");
    }
    private static boolean overlap(Path a,Path b){return a.startsWith(b)||b.startsWith(a);}
    private static boolean realmFile(String name){return name.equalsIgnoreCase("realmlist.wtf")||name.equalsIgnoreCase("realmlistbn.wtf");}
    private static void safeRelative(String path)throws IOException {
        RuntimeFiles.require(path.length()<=240,"Imported path exceeds client Windows path bound");
        for(String part:path.split("/",-1)) {
            RuntimeFiles.require(!part.isEmpty()&&!part.equals(".")&&!part.equals("..")&&!part.endsWith(".")&&!part.endsWith(" ")&&part.matches("[A-Za-z0-9_. ()@+-]+"),"Unsupported imported Windows filename");
            String base=part.split("\\.",2)[0].toUpperCase(Locale.ROOT);
            RuntimeFiles.require(!base.matches("CON|PRN|AUX|NUL|COM[1-9]|LPT[1-9]"),"Reserved Windows filename in imported data");
        }
    }
    private static void syncTreeDirectories(Path root)throws IOException {
        Files.walkFileTree(root,new SimpleFileVisitor<Path>() {
            public FileVisitResult postVisitDirectory(Path path,IOException error)throws IOException {
                if(error!=null)throw error;RuntimeFiles.require(RuntimeFiles.sync(path),"Launch directory sync failed");return FileVisitResult.CONTINUE;
            }
        });
    }
}
