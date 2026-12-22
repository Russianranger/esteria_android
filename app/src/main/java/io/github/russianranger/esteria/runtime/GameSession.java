package io.github.russianranger.esteria.runtime;

import android.content.Context;
import android.os.Looper;
import android.system.ErrnoException;
import android.system.Os;
import android.system.OsConstants;
import android.system.StructStat;
import io.github.russianranger.esteria.core.diagnostics.ClientGraphicsSettings;
import io.github.russianranger.esteria.core.runtime.ExclusiveFileLease;
import io.github.russianranger.esteria.core.runtime.ServiceOperationGuard;
import io.github.russianranger.esteria.core.runtime.StockWinePrefix;
import io.github.russianranger.esteria.core.runtime.install.LocalAccountHandoff;
import io.github.russianranger.esteria.core.runtime.install.RuntimeWork;
import io.github.russianranger.esteria.core.runtime.process.OwnedProcess;
import io.github.russianranger.esteria.presentation.ClientPresentationSession;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.util.Arrays;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import org.json.JSONException;
import org.json.JSONObject;

/** Retains the matched local database, auth/world, presentation and rebuilt
 * client. Starting this owner is not proof of login, world entry, saving, bots,
 * audio, rendering, Android execution or gameplay qualification. */
public final class GameSession {
    private static final ConcurrentHashMap<Path,Handle> OWNERS=new ConcurrentHashMap<>();
    private GameSession(){ }
    public enum State { ALLOCATED,STARTING,CLIENT_STARTED,STOPPING,FAILED,CLOSED }
    /** Callbacks may originate on a retained worker, never contain guest logs or credentials. */
    public interface Events extends ClientPresentationSession.Events {
        /** Central lifecycle owner schedules close; this callback never claims a save. */
        default void clientExited(int exitCode,boolean forced){failed("game-client-exited");}
    }
    public static Handle begin(Context context,Path root,LocalWorldSetup.Result setup,ClientRuntimeSetup client,
            GuestBridgeSetup bridges,TurnipSetup turnip,Events events)throws IOException {
        background();
        if(context==null||root==null||setup==null||client==null||bridges==null||
                !root.equals(context.getFilesDir().getCanonicalFile().toPath())||!root.equals(setup.applicationRoot))
            throw new IOException("Typed completed local setup and private canonical application storage required");
        client.requireWineArchive(setup.wine.archiveSha256());bridges.requireWineArchive(setup.wine.archiveSha256());
        if(turnip!=null){turnip.requireWineArchive(setup.wine.archiveSha256());if(turnip.current()==null)throw new IOException("Prepare the selected Turnip provider first");}
        Path wineRoot=setup.wine.current();
        if(client.current()==null||bridges.current()==null||wineRoot==null)
            throw new IOException("Prepare the matching reconstructed client, Wine and presentation providers first");
        client.requirePreparedShaders(setup.shaders);
        if(OWNERS.containsKey(root))throw new IOException("Previous game session ownership remains retained");
        Leases leases=claim(root);
        try {
            leases.requireLaunchablePrefix(wineRoot,setup.wine.archiveSha256());
            setup.data.requireUnchanged();
            Handle owner=new Handle(context.getApplicationContext(),root,setup,client,bridges,turnip,events,leases);
            if(OWNERS.putIfAbsent(root,owner)!=null)throw new IOException("Previous game session ownership remains retained");
            return owner;
        }catch(IOException|RuntimeException error){try{leases.close();}catch(IOException cleanup){error.addSuppressed(cleanup);}throw error;}
    }
    /** What an Esteria session runs: the shared Wine, its shader tools and prepared shaders, its server
     * runtime and profile, and the world data generation published for its servers. */
    public static final class EsteriaSetup {
        final RuntimeSetup wine;
        final ShaderToolsSetup shaderTools;
        final ShaderSetup.Result shaders;
        final ServerRuntimeSetup server;
        final ServerPackage profile;
        final Path world;
        /** The app's controller AddOns (ConsolePort and its setup) for the view; null when the build has none. */
        final io.github.russianranger.esteria.core.runtime.install.ClientLaunchView.BundledAddOns addOns;
        /** The bottom-screen companion's port and token for the client; empty when the companion is off. */
        final java.util.Map<String,String> companion;
        /** The server's own Windows client, when the profile plays with it instead of this app's; else null. */
        final WindowsClientSetup.Launch windows;
        /** A session that plays with the server's own Windows client: no shaders, no companion. */
        public EsteriaSetup(RuntimeSetup wine,ServerRuntimeSetup server,ServerPackage profile,Path world,WindowsClientSetup.Launch windows) {
            this.wine=wine;this.server=server;this.profile=profile;this.world=world;this.windows=windows;
            this.shaderTools=null;this.shaders=null;this.addOns=windows.addOns;this.companion=java.util.Map.of();
        }
        public EsteriaSetup(RuntimeSetup wine,ShaderToolsSetup shaderTools,ShaderSetup.Result shaders,ServerRuntimeSetup server,
                ServerPackage profile,Path world) {
            this(wine,shaderTools,shaders,server,profile,world,null);
        }
        public EsteriaSetup(RuntimeSetup wine,ShaderToolsSetup shaderTools,ShaderSetup.Result shaders,ServerRuntimeSetup server,
                ServerPackage profile,Path world,io.github.russianranger.esteria.core.runtime.install.ClientLaunchView.BundledAddOns addOns) {
            this(wine,shaderTools,shaders,server,profile,world,addOns,java.util.Map.of());
        }
        /** companion: the bottom-screen companion's endpoint for the client (empty when it is off). */
        public EsteriaSetup(RuntimeSetup wine,ShaderToolsSetup shaderTools,ShaderSetup.Result shaders,ServerRuntimeSetup server,
                ServerPackage profile,Path world,io.github.russianranger.esteria.core.runtime.install.ClientLaunchView.BundledAddOns addOns,
                java.util.Map<String,String> companion) {
            this.wine=wine;this.shaderTools=shaderTools;this.shaders=shaders;this.server=server;this.profile=profile;this.world=world;
            this.addOns=addOns;this.companion=companion==null?java.util.Map.of():java.util.Map.copyOf(companion);this.windows=null;
        }
        /** The world pointer and database receipt the session was set up with are still current. */
        void requireUnchanged(Path root)throws IOException {
            Path current=EsteriaServer.currentWorld(root);
            if(current==null||!current.equals(world))throw new IOException("The world data changed after setup; start again");
            if(!EsteriaServer.databasePrepared(root)||EsteriaServer.undoPending(root))throw new IOException("The server's database is not prepared");
        }
    }
    /** The Esteria profile's session: its database, authserver and worldserver, and its own client. */
    public static Handle beginEsteria(Context context,Path root,EsteriaSetup setup,ClientRuntimeSetup client,
            GuestBridgeSetup bridges,TurnipSetup turnip,Events events)throws IOException {
        background();
        if(context==null||root==null||setup==null||client==null||bridges==null||setup.world==null||!client.esteria()||
                !setup.shaderTools.esteria()||!root.equals(context.getFilesDir().getCanonicalFile().toPath()))
            throw new IOException("Typed Esteria setup and private canonical application storage required");
        client.requireWineArchive(setup.wine.archiveSha256());bridges.requireWineArchive(setup.wine.archiveSha256());
        setup.shaderTools.requireWineArchive(setup.wine.archiveSha256());
        if(turnip!=null){turnip.requireWineArchive(setup.wine.archiveSha256());if(turnip.current()==null)throw new IOException("Prepare the selected Turnip provider first");}
        Path wineRoot=setup.wine.current();
        if(client.current()==null||bridges.current()==null||wineRoot==null)
            throw new IOException("Prepare the Esteria client, Wine and presentation providers first");
        client.requirePreparedShaders(setup.shaders);
        if(OWNERS.containsKey(root))throw new IOException("Previous game session ownership remains retained");
        Leases leases=claim(root);
        try {
            leases.requireLaunchablePrefix(wineRoot,setup.wine.archiveSha256());
            setup.requireUnchanged(root);
            Handle owner=new Handle(context.getApplicationContext(),root,null,client,bridges,turnip,events,leases,setup);
            if(OWNERS.putIfAbsent(root,owner)!=null)throw new IOException("Previous game session ownership remains retained");
            return owner;
        }catch(IOException|RuntimeException error){try{leases.close();}catch(IOException cleanup){error.addSuppressed(cleanup);}throw error;}
    }
    /** A recipe profile's session with the server's own Windows client: the same servers, another client process. */
    public static Handle beginWindows(Context context,Path root,EsteriaSetup setup,GuestBridgeSetup bridges,TurnipSetup turnip,Events events)throws IOException {
        background();
        if(context==null||root==null||setup==null||setup.windows==null||bridges==null||setup.world==null||
                !root.equals(context.getFilesDir().getCanonicalFile().toPath()))
            throw new IOException("Typed Windows client setup and private canonical application storage required");
        bridges.requireWineArchive(setup.wine.archiveSha256());
        if(turnip!=null){turnip.requireWineArchive(setup.wine.archiveSha256());if(turnip.current()==null)throw new IOException("Prepare the selected Turnip provider first");}
        if(bridges.current()==null||setup.wine.current()==null)throw new IOException("Prepare Wine and the presentation providers first");
        if(OWNERS.containsKey(root))throw new IOException("Previous game session ownership remains retained");
        Leases leases=claim(root);
        try {
            setup.requireUnchanged(root);
            Handle owner=new Handle(context.getApplicationContext(),root,null,null,bridges,turnip,events,leases,setup);
            if(OWNERS.putIfAbsent(root,owner)!=null)throw new IOException("Previous game session ownership remains retained");
            return owner;
        }catch(IOException|RuntimeException error){try{leases.close();}catch(IOException cleanup){error.addSuppressed(cleanup);}throw error;}
    }
    /** The Wine prefix for Windows clients, made (or found complete) before a session; nothing of the client runs. */
    public static void prepareWindowsClient(Context context,Path root,WindowsClientSetup.Launch launch,TurnipSetup turnip,
            RuntimeWork.Progress progress,RuntimeWork.Cancellation cancelled)throws IOException {
        background();
        try(ClientLaunchSetup.Lease lease=ClientLaunchSetup.claim(root)) {
            if(WindowsClientSetup.prefixPrepared(lease.work,launch))return;
            ClientPresentationSession display=ClientPresentationSession.begin(context,ClientPresentationSession.Prepared.inspect(context,lease.work),null);
            IOException failure=null;
            try{display.prepareWindowsClient(lease.workLease(),launch,turnip,progress,cancelled);}
            catch(IOException|RuntimeException error){failure=error instanceof IOException?(IOException)error:new IOException("Windows client preparation failed",error);}
            try{display.close(Duration.ofSeconds(20));}
            catch(IOException cleanup){if(failure==null)failure=cleanup;else failure.addSuppressed(cleanup);}
            if(failure!=null)throw failure;
            WindowsClientSetup.recordPrefix(lease.work,launch);
        }
    }
    /** Known cleanup only; never steals an allocated/running caller's session. */
    public static void retryPendingCleanup(Context context,Path root,Duration timeout)throws IOException {
        background();if(!root.equals(context.getFilesDir().getCanonicalFile().toPath()))throw new IOException("Private canonical game storage required");
        Handle owner=OWNERS.get(root);if(owner==null)return;
        if(owner.state!=State.FAILED&&!owner.operations.isStopRequested())throw new IOException("Game session remains with its active caller");
        owner.close(timeout);
    }
    /** LocalServerSession retains its cancellation predicate. Link it to the
     * outer startup only, then irreversibly detach before a client may launch.
     * Synchronization drains in-flight checks; an observed cancellation is
     * latched so even a transient caller signal cannot be lost at handoff. */
    static final class StartupCancellation implements RuntimeWork.Cancellation {
        private final RuntimeWork.Cancellation startup;
        private boolean armed=true,observed;
        StartupCancellation(RuntimeWork.Cancellation startup){this.startup=startup;}
        @Override public synchronized boolean isCancelled(){
            if(!armed)return false;
            if(startup.isCancelled())observed=true;
            return observed;
        }
        synchronized void handOff()throws RuntimeWork.CancelledException {
            armed=false;if(observed)throw new RuntimeWork.CancelledException();
        }
    }
    static final class Leases implements AutoCloseable {
        final ClientLaunchSetup.Lease client;
        private final ExclusiveFileLease imported;
        private boolean closed;
        private Leases(ClientLaunchSetup.Lease client,ExclusiveFileLease imported){this.client=client;this.imported=imported;}
        void requireLaunchablePrefix(Path wineRoot,String archive)throws IOException {
            if (!"stock-3.3.5a".equals(io.github.russianranger.esteria.BuildConfig.CONTENT_PROFILE)) return;
            if (wineRoot==null) return;
            StockWinePrefix prefix=StockWinePrefix.inspect(client.work,wineRoot,archive);
            if (prefix.requiresRepair()) {
                String reason=prefix.status()==StockWinePrefix.Status.RESUME
                        ? "Wine has a previous client prefix repair to verify"
                        : "Wine's previous first-use installation was interrupted before Vulkan setup completed";
                throw new LocalWorldSetup.PreparationRequired(LocalWorldSetup.Component.CLIENT_RUNTIME,new IOException(reason));
            }
        }
        @Override public void close()throws IOException {
            if(closed)return;client.close();imported.close();closed=true;
        }
    }
    static Leases claim(Path root)throws IOException {
        Path game=root.resolve("game");
        if(!Files.isDirectory(game,LinkOption.NOFOLLOW_LINKS)||!game.equals(game.toRealPath()))throw new IOException("Canonical imported game store required");
        Path path=game.resolve("import.lock");
        if(Files.exists(path,LinkOption.NOFOLLOW_LINKS)&&!Files.isRegularFile(path,LinkOption.NOFOLLOW_LINKS))throw new IOException("Invalid import ownership file");
        ExclusiveFileLease imported=ExclusiveFileLease.acquire(path,"Import or local setup already owns game data");
        try {
            Files.setPosixFilePermissions(path,PosixFilePermissions.fromString("rw-------"));
            return new Leases(ClientLaunchSetup.claim(root),imported);
        }catch(IOException|RuntimeException|Error error){try{imported.close();}catch(IOException close){error.addSuppressed(close);}throw error;}
    }

    public static final class Handle implements AutoCloseable {
        private final Context context;
        private final Path root;
        private final LocalWorldSetup.Result setup;
        private final ClientRuntimeSetup client;
        // Keep provider identities strongly reachable throughout native cleanup.
        private final GuestBridgeSetup bridges;
        private final TurnipSetup turnip;
        private final Events events;
        private final Leases leases;
        /** Null for the stock profile's session. */
        private final EsteriaSetup esteria;
        private final ServiceOperationGuard operations=new ServiceOperationGuard();
        private final AtomicBoolean forceRequested=new AtomicBoolean();
        private volatile State state=State.ALLOCATED;
        private volatile IOException failure;
        private volatile boolean needsForce,recovery,clientExitAcknowledged,handoffRecovery;
        private volatile OwnedProcess process;
        private volatile ServerDatabaseService.Handle database;
        private volatile LocalServerSession.Handle servers;
        private volatile EsteriaServer.Session esteriaServers;
        private volatile ClientPresentationSession presentation;
        private GameRendererObservation rendererObservation;
        private String selectedVulkanAdapter;
        private volatile Path clientWork;
        private volatile boolean consolePort;
        private volatile java.util.Map<String,String> graphicsSettings=java.util.Map.of();
        private LocalAccountHandoff handoff;
        private Thread monitor;
        private Handle(Context context,Path root,LocalWorldSetup.Result setup,ClientRuntimeSetup client,
                GuestBridgeSetup bridges,TurnipSetup turnip,Events events,Leases leases) {
            this(context,root,setup,client,bridges,turnip,events,leases,null);
        }
        private Handle(Context context,Path root,LocalWorldSetup.Result setup,ClientRuntimeSetup client,
                GuestBridgeSetup bridges,TurnipSetup turnip,Events events,Leases leases,EsteriaSetup esteria) {
            this.context=context;this.root=root;this.setup=setup;this.client=client;this.bridges=bridges;this.turnip=turnip;this.events=events;this.leases=leases;
            this.esteria=esteria;
        }
        private String wineArchiveSha256(){return esteria!=null?esteria.wine.archiveSha256():setup.wine.archiveSha256();}
        private boolean servicesReady() {
            if(esteria!=null){EsteriaServer.Session session=esteriaServers;return session!=null&&session.isReady();}
            LocalServerSession.Handle session=servers;return session!=null&&session.isReady();
        }
        public State state(){return state;}
        public IOException failure(){return failure;}
        public boolean isClientAlive(){OwnedProcess child=process;return child!=null&&child.isAlive();}
        public boolean needsForceStop(){return needsForce&&isClientAlive();}
        public boolean wasForced(){OwnedProcess child=process;return child!=null&&child.wasForced();}
        public boolean recoveryRequired(){return recovery;}
        /** Why a recipe profile's servers ended by themselves or did not start; null while they run, after a stop
         * that was asked for, and for the stock profile. */
        public EsteriaServer.Failure serverFailure(){
            EsteriaServer.Session session=esteriaServers;if(session==null)return null;
            try{session.poll(null);}catch(IOException unreadable){/* What was read before stands. */}
            String said=session.failure();
            return said==null||said.startsWith("stopped-without-saving")?null:session.ended(session.wasReady()?"The server stopped while you played":"The server did not start");
        }
        /** False when a recipe profile's servers ended after a stop without having saved everything, or had to be terminated. */
        public boolean savedAtEnd(){EsteriaServer.Session session=esteriaServers;return session==null||session.isAlive()||!session.wasForced()&&session.saved();}
        /** Android ended the client: neither the game's own end nor a forced stop. 137 is a shell's word for SIGKILL. */
        public boolean clientKilled(){
            OwnedProcess child=process;
            return child!=null&&!child.isAlive()&&!child.wasForced()&&!forceRequested.get()&&child.exitCode()==137;
        }
        /** A foreign/changed handoff is preserved after native dependencies stop;
         * this needs support/manual recovery, not another native force request. */
        public boolean handoffRecoveryRequired(){return handoffRecovery;}
        /** Process exit acknowledgment alone does not establish character saving. */
        public boolean clientExitAcknowledged(){return clientExitAcknowledged;}
        public ClientPresentationSession presentation(){return presentation;}
        /** Whether the running client's view links a ConsolePort AddOn (bundled or the client folder's own). */
        public boolean consolePort(){return consolePort;}
        public String selectedVulkanAdapter(){return selectedVulkanAdapter;}
        /** Allowlisted render-cost CVars the client saved at exit; empty until confirmed cleanup. */
        public java.util.Map<String,String> graphicsSettings(){return graphicsSettings;}
        /** Read-only fixed log selection survives known cleanup; no credential
         * record, database engine-private output or configuration is selected. */
        public java.util.Map<String,Path> diagnosticLogs() {
            java.util.Map<String,Path> result=new java.util.TreeMap<>();
            ServerDatabaseService.Handle db=database;LocalServerSession.Handle server=servers;ClientPresentationSession display=presentation;
            if(db!=null)db.diagnosticLogs().forEach((name,path)->result.put("game.database."+name+".log",path));
            if(server!=null)server.diagnosticLogs().forEach((name,path)->result.put("game.server."+name,path));
            EsteriaServer.Session esteriaServer=esteriaServers;
            if(esteriaServer!=null)esteriaServer.diagnosticLogs().forEach((name,path)->result.put("game.server.esteria."+name+".log",path));
            if(display!=null)display.diagnosticLogs().forEach((name,path)->result.put("game.presentation."+name,path));
            // The Direct3D layer's own log (the device, its features and the client's display modes), which is named after
            // the program, and the runner's report at the end: what the client said about a crash, its connection and its sound.
            if(esteria!=null&&esteria.windows!=null) {
                java.nio.file.Path logs=leases.client.work.resolve("windows-client/logs");
                String program=esteria.windows.client.name().replaceFirst("(?i)\\.exe$","");
                if(program.matches("[A-Za-z0-9_.-]{1,64}"))result.put("game.windowsClient.d3d9.log",logs.resolve(program+"_d3d9.log"));
                result.put("game.windowsClient.report.log",logs.resolve("client-report.log"));
            }
            return java.util.Collections.unmodifiableMap(result);
        }
        /** Observed native wrapper groups only. PRoot guest tracees can detach;
         * these observations never establish combined game/server/bot memory. */
        public java.util.Map<String,io.github.russianranger.esteria.core.runtime.process.ProcessUsageSnapshot> usage() {
            java.util.Map<String,io.github.russianranger.esteria.core.runtime.process.ProcessUsageSnapshot> result=new java.util.TreeMap<>();
            OwnedProcess child=process;if(child!=null)result.put("client-wrapper",child.usage());
            ServerDatabaseService.Handle db=database;if(db!=null)result.put("database-wrapper",db.usage());
            LocalServerSession.Handle server=servers;
            if(server!=null){var observed=server.usage();if(observed!=null)result.put("auth-world-wrapper",observed);}
            EsteriaServer.Session esteriaServer=esteriaServers;
            if(esteriaServer!=null){var observed=esteriaServer.usage();if(observed!=null)result.put("auth-world-wrapper",observed);}
            return java.util.Collections.unmodifiableMap(result);
        }
        /** Explicit user policy only, admitted after a graceful timeout/failure.
         * close() performs the actual bounded force/reap; this flag never saves. */
        public void requestForceStop()throws IOException {
            if(!needsForceStop())throw new IOException("Force stop is available only after unsuccessful graceful client shutdown");
            recovery=true;forceRequested.set(true);
        }
        public void start(RuntimeWork.Progress progress,RuntimeWork.Cancellation cancellation)throws IOException {
            background();operations.run(()->{
                if(state!=State.ALLOCATED)throw new IOException("Game startup is single-use; retain and close this owner");
                state=State.STARTING;RuntimeWork.Progress updates=progress==null?RuntimeWork.NONE:progress;
                RuntimeWork.Cancellation stop=()->operations.isStopRequested()||(cancellation!=null&&cancellation.isCancelled());
                try {
                    if(esteria!=null){startEsteria(updates,stop);return null;}
                    check(stop);leases.client.require(root);setup.data.requireUnchanged();
                    var current=ServerInstallationSetup.completed(context,root,setup.server,setup.programs,setup.content);
                    if(!current.proofSha256.equals(setup.installation.proofSha256)||
                            !current.setupReceiptSha256.equals(setup.installation.setupReceiptSha256)||
                            !current.directoryFor(root).equals(setup.installation.directoryFor(root)))
                        throw new IOException("Promoted database selection changed after local setup");
                    check(stop);updates.update("game-database-starting","",0,-1);
                    // The existing engine boots in its own owned process while the
                    // client-side checks below run; readiness is still awaited before
                    // any server use, and close() stops it after any failure.
                    database=ServerDatabaseService.startActive(context,root,setup.server,setup.installation);
                    long databaseDeadline=System.nanoTime()+TimeUnit.MINUTES.toNanos(3);
                    ShaderSetup.Result shaders=ShaderSetup.requireCurrent(context,root,setup.wine,setup.shaderTools,setup.shaders,updates,stop);
                    ClientLaunchSetup.Prepared view=ClientLaunchSetup.prepareUnderOwnedLease(context,root,client,leases.client,updates,stop);
                    if(view==null||!view.plan.importedGeneration.equals(shaders.importGeneration))throw new IOException("Current client data and shaders differ; prepare local setup again");
                    check(stop);updates.update("game-database-starting","",0,-1);
                    try{ServerDatabaseService.awaitReady(database,databaseDeadline,stop);}
                    catch(InterruptedException error){Thread.currentThread().interrupt();throw new IOException("Database startup interrupted; owner retained",error);}
                    check(stop);servers=LocalServerSession.begin(context,root,setup.server,setup.programs,setup.content,setup.installation,database,setup.data,code->notifyFailure(code),leases.imported);
                    StartupCancellation serverStartup=new StartupCancellation(stop);
                    // The display needs neither server, so it starts while the servers do.
                    // This owner joins it before returning or failing; close() then
                    // finds every started component. The client still waits for both.
                    PresentationStart display=new PresentationStart(view.work);
                    Thread displayOwner=new Thread(display,"esteria-presentation-start");displayOwner.setDaemon(true);displayOwner.start();
                    try{servers.start(updates,serverStartup);serverStartup.handOff();}
                    finally{display.join(displayOwner);}
                    display.rethrow();check(stop);
                    if(!servers.isReady()||!database.isAlive())throw new IOException("Owned local services exited before client startup");
                    ServerInstallationSetup.completed(context,root,setup.server,setup.programs,setup.content);
                    handoff=localLogin(root,setup,client,view,database.instanceUuid());
                    check(stop);setup.data.requireUnchanged();
                    rendererObservation=GameRendererObservation.beforeStart(view.work);
                    clientWork=view.work;
                    process=presentation.startClient(client,view,shaders,turnip);
                    state=State.CLIENT_STARTED;updates.update("client-started-not-gameplay-qualified","",0,-1);
                    monitor=new Thread(this::monitor,"esteria-game-session-owner");monitor.setDaemon(true);monitor.start();return null;
                }catch(IOException|RuntimeException error){remember(error instanceof IOException?(IOException)error:new IOException("Game session startup failed"));state=State.FAILED;throw error;}
            });
        }
        /** The stock sequence with the Esteria services: its database, its two servers, its account. */
        private void startEsteria(RuntimeWork.Progress updates,RuntimeWork.Cancellation stop)throws IOException {
            check(stop);leases.client.require(root);esteria.requireUnchanged(root);
            updates.update("game-database-starting","",0,-1);
            database=ServerDatabaseService.start(context,root,esteria.server);
            long databaseDeadline=System.nanoTime()+TimeUnit.MINUTES.toNanos(3);
            if(esteria.windows!=null){startWindows(updates,stop,databaseDeadline);return;}
            ShaderSetup.Result shaders=ShaderSetup.requireCurrent(context,root,esteria.wine,esteria.shaderTools,esteria.shaders,updates,stop);
            // Esteria's own UI includes AddOns kept loose in the client folder, as on Windows, and the
            // app's controller AddOns (ConsolePort and its setup) join them.
            ClientLaunchSetup.Prepared view=ClientLaunchSetup.prepareUnderOwnedLease(context,root,client,leases.client,true,esteria.addOns,updates,stop);
            if(view==null||!view.plan.importedGeneration.equals(shaders.importGeneration))
                throw new IOException("Current client data and shaders differ; prepare the Esteria client again");
            consolePort=view.plan.consolePort;
            startServices(view.work,updates,stop,databaseDeadline);
            handoff=esteriaLogin(view,database.instanceUuid());
            check(stop);esteria.requireUnchanged(root);
            rendererObservation=GameRendererObservation.beforeStart(view.work);
            clientWork=view.work;
            process=presentation.startClient(client,view,shaders,turnip,esteria.companion);
            state=State.CLIENT_STARTED;updates.update("client-started-not-gameplay-qualified","",0,-1);
            monitor=new Thread(this::monitor,"esteria-game-session-owner");monitor.setDaemon(true);monitor.start();
        }
        /** The same services, then the server's own Windows client in place of this app's. */
        private void startWindows(RuntimeWork.Progress updates,RuntimeWork.Cancellation stop,long databaseDeadline)throws IOException {
            startServices(leases.client.work,updates,stop,databaseDeadline);
            String account;
            try(OwnedLogin login=ownedLogin(database.instanceUuid())){account=new String(login.username);}
            check(stop);esteria.requireUnchanged(root);
            consolePort=esteria.addOns!=null;
            process=presentation.startWindowsClient(esteria.windows,turnip,account,esteriaServers.realmName());
            state=State.CLIENT_STARTED;updates.update("client-started-not-gameplay-qualified","",0,-1);
            monitor=new Thread(this::monitor,"esteria-game-session-owner");monitor.setDaemon(true);monitor.start();
        }
        /** Whether this session plays with the server's own Windows client, whose login the player does. */
        public boolean windowsClient(){return esteria!=null&&esteria.windows!=null;}
        /** Why a Windows client ended early, in its runner's words; empty otherwise. */
        public String windowsClientFailure(){ClientPresentationSession display=presentation;return !windowsClient()||display==null?"":display.windowsClientFailure();}
        public boolean windowsClientCrashed(){ClientPresentationSession display=presentation;return windowsClient()&&display!=null&&display.windowsClientCrashed();}
        /**
         * Esc, by the player's own tap: it ends the films a Windows client plays at its first start. A controller set up
         * for ConsolePort, which works only in the world, has no button for it there.
         */
        public void skipFilm()throws IOException {
            background();
            if(!windowsClient()||state!=State.CLIENT_STARTED||!isClientAlive())throw new IOException("The game's own client is not running");
            presentation.input().keySequence(new int[]{0xff1b,0xff1b},new boolean[]{true,false});
        }
        /**
         * The player's request on a Windows client's login screen: types this profile's password and Enter into the
         * field that has the cursor (the account name is already filled in). The password goes only to the private display.
         */
        public void typeLogin()throws IOException {
            background();
            if(!windowsClient()||state!=State.CLIENT_STARTED||!isClientAlive())throw new IOException("The game's own client is not running");
            try(OwnedLogin login=ownedLogin(database.instanceUuid())) {
                int erase=24,count=erase+login.password.length+1;
                int[] keys=new int[count*2];boolean[] down=new boolean[count*2];
                for(int index=0;index<count;index++) {
                    // Base-level keys: the client reads the password without regard to case.
                    int key=index<erase?0xff08:index==count-1?0xff0d:Character.toLowerCase(login.password[index-erase]);
                    keys[index*2]=keys[index*2+1]=key;down[index*2]=true;
                }
                try{presentation.input().keySequence(keys,down);}finally{Arrays.fill(keys,0);}
            }
        }
        /** Database ready, both servers and the display started; every failure is thrown here. */
        private void startServices(Path work,RuntimeWork.Progress updates,RuntimeWork.Cancellation stop,long databaseDeadline)throws IOException {
            check(stop);updates.update("game-database-starting","",0,-1);
            try{ServerDatabaseService.awaitReady(database,databaseDeadline,stop);}
            catch(InterruptedException error){Thread.currentThread().interrupt();throw new IOException("Database startup interrupted; owner retained",error);}
            check(stop);updates.update("server-session-starting","",0,-1);
            esteriaServers=EsteriaServer.startServers(context,root,esteria.server,esteria.profile,esteria.world);
            StartupCancellation serverStartup=new StartupCancellation(stop);
            PresentationStart display=new PresentationStart(work);
            Thread displayOwner=new Thread(display,"esteria-presentation-start");displayOwner.setDaemon(true);displayOwner.start();
            try {
                esteriaServers.awaitReady((phase,path,completed,total)->updates.update("server-session-esteria",phase,completed,total),
                        serverStartup,TimeUnit.MINUTES.toNanos(20));
                serverStartup.handOff();
            } finally {display.join(displayOwner);}
            display.rethrow();check(stop);
            if(!esteriaServers.isReady()||!database.isAlive())throw new IOException("Owned local services exited before client startup");
        }
        /** The account the Esteria database setup created (runtime/esteria_server.py, the shared account helper). */
        private LocalAccountHandoff esteriaLogin(ClientLaunchSetup.Prepared view,String uuid)throws IOException {
            try(OwnedLogin login=ownedLogin(uuid)){return client.prepareLocalLogin(view.plan,view.view,login.username,login.password);}
        }
        /** The app's own account for this profile's database, erased when closed. */
        private final class OwnedLogin implements AutoCloseable {
            final char[] username,password;
            OwnedLogin(char[] username,char[] password){this.username=username;this.password=password;}
            @Override public void close(){Arrays.fill(username,'\0');Arrays.fill(password,'\0');}
        }
        private OwnedLogin ownedLogin(String uuid)throws IOException {
            Path state=EsteriaServer.work(root).resolve("state"),journal=state.resolve("accounts/local-player.json");
            byte[] raw=null;
            try {
                JSONObject prepared=new JSONObject(new String(read(state.resolve("esteria-database.json"),1<<20),StandardCharsets.UTF_8));
                String revision=esteria.profile.serverRevision();
                if(!uuid.equals(prepared.getString("mysqlUuid"))||!revision.equals(prepared.getString("serverRevision")))
                    throw new IOException("The database differs from the one this server's setup prepared");
                raw=read(journal,8192);
                StructStat metadata=Os.lstat(journal.toString());
                if(!OsConstants.S_ISREG(metadata.st_mode)||metadata.st_uid!=android.os.Process.myUid()||metadata.st_nlink!=1||(metadata.st_mode&0777)!=0600)
                    throw new IOException("Owned account journal must be an unshared private regular file");
                JSONObject intent=new JSONObject(new String(raw,StandardCharsets.UTF_8));
                Set<String> fields=new java.util.HashSet<>();intent.keys().forEachRemaining(fields::add);
                if(!fields.equals(Set.of("formatVersion","serverRevision","mysqlUuid","mysqlVersion","phase","accountId","realmId","expansion","username","password","saltHex","verifierHex"))||
                        !Integer.valueOf(1).equals(intent.get("formatVersion"))||!"ready".equals(intent.get("phase"))||!uuid.equals(intent.get("mysqlUuid"))||
                        !esteria.server.expectedMysqlVersion().equals(intent.get("mysqlVersion"))||!Integer.valueOf(1).equals(intent.get("realmId"))||!Integer.valueOf(2).equals(intent.get("expansion"))||
                        !revision.equals(intent.get("serverRevision"))||intent.getLong("accountId")<=0||intent.getLong("accountId")>=1L<<32||
                        !intent.getString("username").matches("EST[0-9A-F]{14}")||!intent.getString("password").matches("[ABCDEFGHJKLMNPQRSTUVWXYZ23456789]{16}")||
                        !intent.getString("saltHex").matches("[0-9a-f]{64}")||!intent.getString("verifierHex").matches("[0-9a-f]{64}"))
                    throw new IOException("Owned account journal is not ready for this server's database");
                return new OwnedLogin(intent.getString("username").toCharArray(),intent.getString("password").toCharArray());
            }catch(JSONException|ErrnoException error){throw new IOException("Invalid private owned account journal; preserved");}
            finally{if(raw!=null)Arrays.fill(raw,(byte)0);}
        }
        /** Display startup on its own thread while the servers start; failures return to start(). */
        private final class PresentationStart implements Runnable {
            private final Path work;
            private volatile Throwable failure;
            PresentationStart(Path work){this.work=work;}
            @Override public void run() {
                try {
                    // Presentation inspect recreates providers from the exact APK metadata;
                    // source compatibility above still binds the retained setup Wine.
                    ClientPresentationSession.Prepared display=ClientPresentationSession.Prepared.inspect(context,work);
                    if(!display.wineArchiveSha256.equals(wineArchiveSha256())||!display.bridgeArchiveSha256.equals(bridges.archiveSha256()))
                        throw new IOException("Presentation provider selection changed after local setup");
                    presentation=ClientPresentationSession.begin(context,display,new ClientPresentationSession.Events(){
                        public void frameSize(int width,int height){if(events!=null)events.frameSize(width,height);}
                        public void failed(String code){notifyFailure(code);}
                    });
                    presentation.start();
                }catch(Throwable error){failure=error;}
            }
            /** Wait without a deadline: presentation startup has its own bounded waits. */
            void join(Thread owner)throws IOException {
                boolean interrupted=false;
                while(owner.isAlive())try{owner.join();}catch(InterruptedException again){interrupted=true;}
                if(interrupted){Thread.currentThread().interrupt();throw new IOException("Game startup interrupted; owner retained");}
            }
            void rethrow()throws IOException {
                Throwable error=failure;
                if(error==null)return;
                if(error instanceof IOException)throw (IOException)error;
                if(error instanceof RuntimeException)throw (RuntimeException)error;
                if(error instanceof Error)throw (Error)error;
                throw new IOException("Presentation startup failed",error);
            }
        }
        private void monitor() {
            try {
                while(!operations.isStopRequested()) {
                    if(process==null)return;
                    if(!process.isAlive()){if(events!=null)events.clientExited(process.exitCode(),process.wasForced());return;}
                    if(process.failure()!=null){recovery=true;notifyFailure("game-client-owner-failed");return;}
                    if(database==null||!database.isAlive()||!servicesReady()||presentation==null||!presentation.isReady()) {
                        recovery=true;notifyFailure("game-session-dependency-failed");return;
                    }
                    Thread.sleep(100);
                }
            }catch(InterruptedException error){if(!operations.isStopRequested())notifyFailure("game-session-monitor-interrupted");}
        }
        private void notifyFailure(String code){remember(new IOException(code));if(events!=null)events.failed(code);}
        private synchronized void remember(IOException error){if(failure==null)failure=error;else if(failure!=error&&failure.getSuppressed().length<15)failure.addSuppressed(error);}
        @Override public void close()throws IOException {close(Duration.ofSeconds(30));}
        /** No automatic force after Alt+F4. A live client keeps all lower
         * services, handoff and display bindings, import/view leases and owner.
         * Explicit requestForceStop permits actual kill/reap and marks recovery. */
        public void close(Duration timeout)throws IOException {
            background();if(timeout==null||timeout.isNegative()||timeout.compareTo(Duration.ofSeconds(30))>0)throw new IllegalArgumentException("Game close timeout must be zero to30seconds");
            try(ServiceOperationGuard.StopPermit permit=operations.stopWithin(timeout)) {
                if(state==State.CLOSED){if(failure!=null)throw failure;return;}
                state=State.STOPPING;
                if(monitor!=null&&monitor!=Thread.currentThread()) {
                    monitor.interrupt();try{monitor.join(Math.min(1000,Math.max(1,permit.remaining().toMillis())));}
                    catch(InterruptedException error){Thread.currentThread().interrupt();throw retained("Game monitor close interrupted",error);}
                    if(monitor.isAlive())throw retained("Game monitor remains active",null);
                }
                stopClient(permit);
                IOException error=null;
                if(handoff!=null)try{handoff.close();handoff=null;}catch(IOException issue){error=issue;recovery=true;handoffRecovery=true;}
                if(presentation!=null)try{presentation.close(permit.remaining());}catch(IOException issue){error=add(error,issue);recovery=true;}
                if(presentation!=null&&!presentation.isClosed())throw retained("Presentation cleanup remains active",error);
                if(servers!=null&&servers.state()!=LocalServerSession.State.CLOSED) {
                    if(permit.remaining().compareTo(Duration.ofSeconds(10))<0)
                        throw retained("World/auth shutdown needs a fresh close budget; live services and database retained",error);
                    try{servers.close(permit.remaining());}catch(IOException issue){error=add(error,issue);recovery=true;}
                }
                if(servers!=null&&servers.state()!=LocalServerSession.State.CLOSED)throw retained("Local server cleanup remains active",error);
                EsteriaServer.Session esteriaServer=esteriaServers;
                if(esteriaServer!=null&&esteriaServer.isAlive()) {
                    if(permit.remaining().compareTo(Duration.ofSeconds(10))<0)
                        throw retained("World/auth shutdown needs a fresh close budget; live services and database retained",error);
                    // The servers save and stop on request; the owner forces them only after the budget.
                    try{esteriaServer.stop(permit.remaining());}catch(IOException issue){error=add(error,issue);recovery=true;}
                    if(!esteriaServer.isAlive()&&esteriaServer.wasForced()){recovery=true;error=add(error,new IOException("The servers did not stop on request and were terminated"));}
                    else if(!esteriaServer.isAlive()&&!esteriaServer.saved()){recovery=true;error=add(error,new IOException("The world server ended before it had saved everything; the last minutes of play may be missing"));}
                }
                if(esteriaServer!=null&&esteriaServer.isAlive())throw retained("Local server cleanup remains active",error);
                if(database!=null&&database.isAlive()&&permit.remaining().compareTo(Duration.ofSeconds(5))<0)
                    throw retained("Database shutdown needs a fresh close budget; owned engine retained",error);
                if(database!=null)try{database.stop(permit.remaining());}catch(IOException issue){error=add(error,issue);recovery=true;}
                if(database!=null&&database.isAlive())throw retained("Database cleanup remains active",error);
                // With all native dependencies confirmed dead, preserve a
                // foreign/changed file and its explicit diagnostic, but release
                // playing/import ownership so support/import remains possible.
                // The strict CREATE_NEW handoff writer rejects reuse of this
                // same view until the preserved file is explicitly recovered.
                if(handoff!=null){handoffRecovery=true;handoff=null;}
                if(process!=null && rendererObservation!=null) selectedVulkanAdapter=rendererObservation.afterExit();
                if(process!=null && clientWork!=null) graphicsSettings=savedGraphicsSettings(clientWork);
                leases.close();state=State.CLOSED;OWNERS.remove(root,this);
                if(error!=null)remember(error);
                if(failure!=null)throw failure;
            }
        }
        private void stopClient(ServiceOperationGuard.StopPermit permit)throws IOException {
            OwnedProcess child=process;boolean closedWhenAsked=false;
            if(child!=null&&child.isAlive()) {
                if(forceRequested.get()) {
                    recovery=true;
                    try{child.stop(Duration.ZERO);}catch(IOException error){if(child.isAlive())throw retained("Forced client cleanup remains active",error);remember(error);}
                } else {
                    try{if(presentation==null)throw new IOException("Client close input is unavailable");presentation.requestClientClose();}
                    catch(IOException error){needsForce=true;throw retained("Normal client close request failed; client and dependencies retained",error);}
                    long deadline=System.nanoTime()+permit.remaining().toNanos();
                    while(child.isAlive()&&System.nanoTime()<deadline)try{Thread.sleep(Math.min(50,Math.max(1,TimeUnit.NANOSECONDS.toMillis(deadline-System.nanoTime()))));}
                        catch(InterruptedException error){Thread.currentThread().interrupt();needsForce=true;throw retained("Client graceful shutdown interrupted",error);}
                    if(child.isAlive()){needsForce=true;throw retained("Client did not acknowledge normal shutdown; explicit force stop or another close attempt is required",null);}
                    closedWhenAsked=true;
                }
            }
            if(child!=null) {
                if(child.isAlive()){needsForce=true;throw retained("Client cleanup remains active",null);}
                // Servers' own clients end with whatever number their libraries leave: one that closed when asked, without a crash report, is fine.
                boolean normal=child.exitCode()==0||closedWhenAsked&&windowsClient()&&child.exitCode()!=137&&!windowsClientCrashed();
                clientExitAcknowledged=normal&&!child.wasForced()&&child.failure()==null&&!forceRequested.get();
                if(!clientExitAcknowledged){recovery=true;remember(new IOException("Client did not exit normally; recovery is required"));}
                needsForce=false;
            }
        }
        private IOException retained(String text,Throwable cause){IOException error=new IOException(text,cause);remember(error);return error;}
        private static IOException add(IOException first,IOException next){if(first==null)return next;if(first!=next&&first.getSuppressed().length<15)first.addSuppressed(next);return first;}
        /** Diagnostics only: never let a changed or linked settings directory affect cleanup. */
        private static java.util.Map<String,String> savedGraphicsSettings(Path work){
            try {
                Path wtf=work.resolve("client-state/WTF");
                if(!wtf.toRealPath().equals(wtf))return java.util.Map.of();
                return java.util.Collections.unmodifiableMap(ClientGraphicsSettings.read(wtf.resolve("Config.wtf")));
            }catch(IOException|RuntimeException unavailable){return java.util.Map.of();}
        }
    }
    private static LocalAccountHandoff localLogin(Path root,LocalWorldSetup.Result setup,ClientRuntimeSetup client,
            ClientLaunchSetup.Prepared view,String uuid)throws IOException {
        Path state=setup.installation.directoryFor(root).resolve("state"),journal=state.resolve("accounts/local-player.json");
        byte[] raw=null;char[] username=null,password=null;
        try {
            byte[] setupBytes=read(state.resolve("server-setup-complete.json"),128<<10);
            if(!hash(setupBytes).equals(setup.installation.setupReceiptSha256))throw new IOException("Promoted account proof changed before local login");
            JSONObject complete=new JSONObject(new String(setupBytes,StandardCharsets.UTF_8));
            raw=read(journal,8192);JSONObject pin=complete.getJSONObject("localAccountJournal");
            if(pin.getLong("bytes")!=raw.length||!pin.getString("sha256").equals(hash(raw)))throw new IOException("Owned account journal differs from promoted setup proof");
            StructStat metadata=Os.lstat(journal.toString());
            if(!OsConstants.S_ISREG(metadata.st_mode)||metadata.st_uid!=android.os.Process.myUid()||metadata.st_nlink!=1||(metadata.st_mode&0777)!=0600)
                throw new IOException("Owned account journal must be an unshared private regular file");
            JSONObject intent=new JSONObject(new String(raw,StandardCharsets.UTF_8));
            Set<String> fields=new java.util.HashSet<>();intent.keys().forEachRemaining(fields::add);
            if(!fields.equals(Set.of("formatVersion","serverRevision","mysqlUuid","mysqlVersion","phase","accountId","realmId","expansion","username","password","saltHex","verifierHex"))||
                    !Integer.valueOf(1).equals(intent.get("formatVersion"))||!"ready".equals(intent.get("phase"))||!uuid.equals(intent.get("mysqlUuid"))||
                    !setup.server.expectedMysqlVersion().equals(intent.get("mysqlVersion"))||!Integer.valueOf(1).equals(intent.get("realmId"))||!Integer.valueOf(2).equals(intent.get("expansion"))||
                    !setup.content.serverSource().getString("commit").equals(intent.get("serverRevision"))||intent.getLong("accountId")<=0||intent.getLong("accountId")>=1L<<32||
                    !intent.getString("username").matches("EST[0-9A-F]{14}")||!intent.getString("password").matches("[ABCDEFGHJKLMNPQRSTUVWXYZ23456789]{16}")||
                    !intent.getString("saltHex").matches("[0-9a-f]{64}")||!intent.getString("verifierHex").matches("[0-9a-f]{64}"))
                throw new IOException("Owned account journal is not ready for this exact database/source");
            username=intent.getString("username").toCharArray();password=intent.getString("password").toCharArray();
            return client.prepareLocalLogin(view.plan,view.view,username,password);
        }catch(JSONException|ErrnoException error){throw new IOException("Invalid private owned account journal; preserved");}
        finally{if(raw!=null)Arrays.fill(raw,(byte)0);if(username!=null)Arrays.fill(username,'\0');if(password!=null)Arrays.fill(password,'\0');}
    }
    private static byte[] read(Path path,int maximum)throws IOException {
        if(!Files.isRegularFile(path,LinkOption.NOFOLLOW_LINKS)||!path.equals(path.toRealPath())||Files.size(path)>maximum)throw new IOException("Private game-session metadata is missing or exceeds its bound");
        try(var input=Files.newInputStream(path,LinkOption.NOFOLLOW_LINKS);var output=new ByteArrayOutputStream()) {
            byte[] buffer=new byte[4096];for(int count;(count=input.read(buffer))!=-1;){if(output.size()+count>maximum)throw new IOException("Private game-session metadata grew beyond its bound");output.write(buffer,0,count);}return output.toByteArray();
        }
    }
    private static String hash(byte[] bytes)throws IOException {
        try{StringBuilder value=new StringBuilder(64);for(byte item:MessageDigest.getInstance("SHA-256").digest(bytes))value.append(String.format(java.util.Locale.ROOT,"%02x",item&255));return value.toString();}
        catch(NoSuchAlgorithmException impossible){throw new IOException("SHA-256 unavailable",impossible);}
    }
    private static void check(RuntimeWork.Cancellation stop)throws RuntimeWork.CancelledException {if(stop.isCancelled()||Thread.currentThread().isInterrupted())throw new RuntimeWork.CancelledException();}
    private static void background(){if(Looper.myLooper()==Looper.getMainLooper())throw new IllegalStateException("Game session lifecycle must run off the UI thread");}
}
