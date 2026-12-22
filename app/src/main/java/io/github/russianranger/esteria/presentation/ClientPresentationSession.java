package io.github.russianranger.esteria.presentation;

import android.content.Context;
import android.os.Handler;
import android.os.Looper;
import android.system.ErrnoException;
import android.system.Os;
import android.system.OsConstants;
import android.system.StructStat;
import io.github.russianranger.esteria.core.presentation.InputSink;
import io.github.russianranger.esteria.core.presentation.X11SessionPlan;
import io.github.russianranger.esteria.core.runtime.ServiceOperationGuard;
import io.github.russianranger.esteria.core.runtime.ExclusiveFileLease;
import io.github.russianranger.esteria.core.runtime.StockWinePrefix;
import io.github.russianranger.esteria.core.runtime.install.ClientLaunchView;
import io.github.russianranger.esteria.core.runtime.install.LocalAccountHandoff;
import io.github.russianranger.esteria.core.runtime.install.RuntimeWork;
import io.github.russianranger.esteria.core.runtime.process.OwnedProcess;
import io.github.russianranger.esteria.core.runtime.process.ProotLaunch;
import io.github.russianranger.esteria.runtime.GuestBridgeSetup;
import io.github.russianranger.esteria.runtime.ClientLaunchSetup;
import io.github.russianranger.esteria.runtime.ClientRuntimeSetup;
import io.github.russianranger.esteria.runtime.ShaderSetup;
import io.github.russianranger.esteria.runtime.TurnipSetup;
import io.github.russianranger.esteria.runtime.ProotProcess;
import io.github.russianranger.esteria.runtime.RuntimeSetup;
import io.github.russianranger.esteria.runtime.WindowsClientSetup;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.concurrent.ConcurrentHashMap;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

/** Owns the local display/input/audio components, not a game process. Creating
 * this session establishes no Android rendering, audible-output, or gameplay
 * qualification. Full client activation must separately require the qualified
 * offline-capable client, complete data/shaders and local server readiness.
 */
public final class ClientPresentationSession implements AutoCloseable {
    public interface Events {
        void frameSize(int width,int height);
        void failed(String reason);
    }
    /** Constructed only from installed, matching providers; no arbitrary guest executable. */
    public static final class Prepared {
        private final RuntimeSetup runtime;
        private final GuestBridgeSetup bridges;
        private final Path runtimeRoot,bridgeRoot,work;
        public final String wineArchiveSha256,bridgeArchiveSha256,x11LockSha256;
        private Prepared(RuntimeSetup runtime,GuestBridgeSetup bridges,Path runtimeRoot,Path bridgeRoot,Path work,String lock) {
            this.runtime=runtime;this.bridges=bridges;this.runtimeRoot=runtimeRoot;this.bridgeRoot=bridgeRoot;this.work=work;
            wineArchiveSha256=runtime.archiveSha256();bridgeArchiveSha256=bridges.archiveSha256();x11LockSha256=lock;
        }
        /** Performs bounded verification off the UI thread; downloads nothing. */
        public static Prepared inspect(Context context,Path work)throws IOException {
            background();Context app=context.getApplicationContext();Path root=app.getFilesDir().getCanonicalFile().toPath();
            RuntimeSetup runtime=new RuntimeSetup(app,root);GuestBridgeSetup bridges=new GuestBridgeSetup(app,root);
            bridges.requireWineArchive(runtime.archiveSha256());
            Path runtimeRoot=runtime.current(),bridgeRoot=bridges.current();
            if(runtimeRoot==null||bridgeRoot==null)throw new IOException("Presentation runtime providers are not prepared");
            Path privateWork=BridgePaths.directory(app,work.toFile());
            String lock=PresentationRuntimeChecks.verify(app,runtimeRoot,runtime.archiveSha256());
            return new Prepared(runtime,bridges,runtimeRoot,bridgeRoot,privateWork,lock);
        }
    }
    // Also retain legacy start() failures: neither a caller exception nor GC may
    // discard a still-running guest and its IPC/provider identities.
    private static final Map<Path,ClientPresentationSession> OWNERS=new ConcurrentHashMap<>();
    // PRoot maps Wine's long relative socket name to tmp/proot-<pid>-XXXXXX.
    // Keep this ephemeral leaf short enough for that second sockaddr_un path.
    private static final String PREFIX_UPDATE_LEAF="u";
    private final Context context;
    private final Prepared prepared;
    private int frameCap;
    private final Events events;
    private final Handler main;
    private final Path ownershipKey;
    private final ServiceOperationGuard operations=new ServiceOperationGuard();
    private final Path session,endpoints,x11;
    private final int display;
    private final ProotLaunch.PresentationBindings bindings;
    private final List<OwnedProcess> children=new ArrayList<>();
    private final AtomicBoolean closing=new AtomicBoolean();
    private final AtomicReference<String> failure=new AtomicReference<>();
    private volatile OwnedProcess client;
    private OwnedProcess prefixUpdater;
    private boolean clientStartAttempted;
    private AudioBridge audio;
    private InputBridge input;
    private SurfaceBridge surface;
    private Thread monitor;
    private volatile boolean ready,closed,started;
    private volatile IOException closeFailure;

    private ClientPresentationSession(Context context,Prepared prepared,Events events,Path session,Path ownershipKey,int display,Handler main) {
        this.context=context;this.prepared=prepared;this.events=events;this.main=main;this.ownershipKey=ownershipKey;
        this.session=session;endpoints=session.resolve("io");x11=session.resolve("x11");this.display=display;
        bindings=new ProotLaunch.PresentationBindings(endpoints,x11);
    }
    /** Allocate/retain this owner before any Android bridge or guest starts.
     * Keep it across start() failures and retry close() until isClosed(). */
    public static ClientPresentationSession begin(Context context,Prepared prepared,Events events)throws IOException {
        background();if(prepared==null)throw new IOException("Verified presentation inputs required");
        Context app=context.getApplicationContext();
        Path privateRoot=app.getFilesDir().getCanonicalFile().toPath();
        if(!prepared.work.startsWith(privateRoot)||prepared.work.equals(privateRoot))throw new IOException("Private presentation work required");
        synchronized(OWNERS) {
            if(OWNERS.containsKey(prepared.work))throw new IOException("Presentation ownership remains active; close or retry its retained owner first");
            providersUnchanged(prepared);
            Path root=app.getFilesDir().getCanonicalFile().toPath(),sessions=root.resolve("s");
            if(!Files.exists(sessions,LinkOption.NOFOLLOW_LINKS))directory(sessions);
            BridgePaths.directory(app,sessions.toFile());
            SecureRandom random=new SecureRandom();byte[] token=new byte[8],cookie=new byte[16];random.nextBytes(token);random.nextBytes(cookie);
            StringBuilder name=new StringBuilder();for(byte value:token)name.append(String.format(java.util.Locale.ROOT,"%02x",value&255));
            Path session=directory(sessions.resolve(name.toString()));
            Path endpoints=directory(session.resolve("io"));directory(session.resolve("x11"));
            BridgePaths.endpoint(endpoints,"frame.sock",false);BridgePaths.endpoint(endpoints,"input.sock",false);BridgePaths.endpoint(endpoints,"audio.sock",false);
            int display=64+random.nextInt(16320);
            Path authority=endpoints.resolve("Xauthority");
            try(java.nio.channels.SeekableByteChannel out=Files.newByteChannel(authority,
                    java.util.EnumSet.of(StandardOpenOption.CREATE_NEW,StandardOpenOption.WRITE),
                    PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------")))) {
                java.nio.ByteBuffer bytes=java.nio.ByteBuffer.wrap(X11SessionPlan.authority(display,cookie));while(bytes.hasRemaining())out.write(bytes);
            }finally{java.util.Arrays.fill(cookie,(byte)0);}
            ClientPresentationSession owner=new ClientPresentationSession(app,prepared,events,session,prepared.work,display,new Handler(Looper.getMainLooper()));
            retain(owner);return owner;
        }
    }
    private static void retain(ClientPresentationSession owner)throws IOException {
        if(OWNERS.putIfAbsent(owner.ownershipKey,owner)!=null)throw new IOException("Presentation ownership is already retained");
    }
    private static void providersUnchanged(Prepared prepared)throws IOException {
        if(!prepared.runtimeRoot.equals(prepared.runtime.current())||!prepared.bridgeRoot.equals(prepared.bridges.current()))
            throw new IOException("Presentation providers changed after inspection");
    }
    /** Start using an owner the service already holds. No failed start releases
     * a live child or binding. Startup is single-use, including failed attempts. */
    public void start()throws IOException {
        background();operations.run(()->{
            if(started)throw new IOException("Presentation startup has already run");started=true;
            try{check();providersUnchanged(prepared);startComponents();return null;}
            catch(IOException|RuntimeException error){failure.compareAndSet(null,"presentation-startup-failed");throw error;}
        });
    }
    /** Compatibility convenience. Failed cleanup remains strongly retained and
     * excludes another start until retryPendingCleanup() confirms termination. */
    public static ClientPresentationSession start(Context context,Prepared prepared,Events events)throws IOException {
        ClientPresentationSession owner=begin(context,prepared,events);
        try{owner.start();return owner;}
        catch(IOException|RuntimeException error){try{owner.close();}catch(IOException cleanup){error.addSuppressed(cleanup);}throw error;}
    }
    /** Off main thread. Does not stop a successful active/prelaunch session. */
    public static void retryPendingCleanup(Context context,Prepared prepared)throws IOException {
        background();if(prepared==null)throw new IOException("Verified presentation inputs required");
        Path root=context.getFilesDir().getCanonicalFile().toPath();
        if(!prepared.work.startsWith(root)||prepared.work.equals(root))throw new IOException("Private presentation work required");
        ClientPresentationSession owner=OWNERS.get(prepared.work);if(owner==null)return;
        if(!owner.closing.get()&&owner.failure.get()==null)throw new IOException("Presentation session remains active; use its retained owner");
        owner.close(Duration.ofSeconds(2));
    }
    private void startComponents()throws IOException {
        frameCap=context.getSharedPreferences("game-display",Context.MODE_PRIVATE).getInt("frameCap",30);
        if(frameCap!=24 && frameCap!=30 && frameCap!=60)frameCap=30;
        audio=AudioBridge.start(context,endpoints.toFile(),code->{if(code.endsWith("failed"))fail("presentation-audio-failed");});
        OwnedProcess server=launch("xserver",X11SessionPlan.server(display));
        await(server,()->x11Socket(),null,null);
        OwnedProcess frame=launch("frame",X11SessionPlan.frame(frameCap==60?60:30));
        await(frame,()->privateSocket("frame.sock"),session.resolve("frame/logs/stderr.log"),"ESTERIA_X11_FRAME_READY protocol=full-v1 capture=XGetImage");
        OwnedProcess keys=launch("input",X11SessionPlan.input());
        await(keys,()->privateSocket("input.sock"),session.resolve("input/logs/stderr.log"),"ESTERIA_X11_INPUT_READY protocol=1");
        surface=new SurfaceBridge(context,endpoints.toFile(),new SurfaceBridge.Events(){
            public void frameSize(int width,int height){if(!closing.get()&&events!=null)events.frameSize(width,height);}
            public void failed(String reason){fail("presentation-frame-failed");}
        }, frameCap);
        input=InputBridge.connect(context,endpoints.toFile(),new InputBridge.Events(){
            public void failed(String code){fail("presentation-input-failed");}
            public void inputApplied(){surface.inputApplied();}
        });
        check();ready=true;
        monitor=new Thread(()->{
            try {
                while(!closing.get()) {
                    if(failure.get()!=null){scheduleCleanup();return;}
                    for(OwnedProcess child:children)if(!child.isAlive()) {fail("presentation-guest-exited");return;}
                    Thread.sleep(100);
                }
            }catch(InterruptedException interrupted){if(!closing.get())fail("presentation-monitor-interrupted");}
        },"esteria-presentation-owner");monitor.setDaemon(true);monitor.start();
    }
    private OwnedProcess launch(String name,List<String> command)throws IOException {
        check();Path process=directory(session.resolve(name));
        OwnedProcess child=ProotProcess.startPresentation(context,prepared.runtime.installer(),prepared.runtime.packagePlan(),
                prepared.work,process,command,prepared.runtime.wineEnvironment(X11SessionPlan.environment(display)),
                List.of(new ProotLaunch.Mount(prepared.bridgeRoot,GuestBridgeSetup.guestMount())),bindings);
        children.add(child);return child;
    }
    /** Repair only an inspected stock prefix under its existing client-work lease.
     * Wine gets a private authenticated X server. No game, frame or audio consumer is started. */
    public void updateStockWinePrefix(ExclusiveFileLease lease,RuntimeWork.Progress progress,
            RuntimeWork.Cancellation cancelled)throws IOException {
        background();
        operations.run(()->{
            check();
            if(started || !"stock-3.3.5a".equals(io.github.russianranger.esteria.BuildConfig.CONTENT_PROFILE))
                throw new IOException("Wine prefix repair requires a fresh stock presentation owner");
            started=true;
            providersUnchanged(prepared);
            StockWinePrefix prefix=StockWinePrefix.inspect(prepared.work,prepared.runtimeRoot,prepared.wineArchiveSha256);
            if(!prefix.requiresRepair() || !lease.owns(prepared.work.resolve(".client-launch-setup.lock")))
                throw new IOException("The selected stock Wine prefix and its retained work lease are required");
            checkCancellation(cancelled);
            long startedAt=System.nanoTime();
            long deadline=startedAt+Duration.ofSeconds(180).toNanos();
            progress.update("client-prefix-display","",0,-1);
            OwnedProcess server=launch("xserver",X11SessionPlan.server(display));
            await(server,()->{checkCancellation(cancelled);return x11Socket();},null,null);
            providersUnchanged(prepared);
            checkCancellation(cancelled);
            prefix.beginRepair(lease);
            progress.update("client-prefix-wineboot","",0,-1);
            Map<String,String> environment=clientEnvironment(X11SessionPlan.environment(display),Map.of(),
                    io.github.russianranger.esteria.BuildConfig.CONTENT_PROFILE,true);
            Path process=directory(session.resolve(PREFIX_UPDATE_LEAF));
            prefixUpdater=ProotProcess.startPresentation(context,prepared.runtime.installer(),prepared.runtime.packagePlan(),
                    prepared.work,process,List.of("/bin/sh","-c","/opt/wine/bin/wine 'C:\\windows\\system32\\wineboot.exe' -u && : > /session/prefix-update-finished && exec /opt/wine/bin/wineserver -w"),
                    prepared.runtime.wineEnvironment(environment),
                    List.of(new ProotLaunch.Mount(prepared.bridgeRoot,GuestBridgeSetup.guestMount())),bindings);
            Path finished=endpoints.resolve("prefix-update-finished");
            Path stderr=process.resolve("logs/stderr.log");
            boolean waitingForServices=false;
            while(prefixUpdater.isAlive()) {
                checkCancellation(cancelled);
                if(!server.isAlive())throw new IOException("Private display exited during Wine prefix repair");
                if(!waitingForServices && Files.isRegularFile(finished,LinkOption.NOFOLLOW_LINKS)) {
                    waitingForServices=true;
                    progress.update("client-prefix-services","",0,-1);
                }
                if(System.nanoTime()>=deadline)throw prefixUpdateFailure(prefixUpdater,stderr,waitingForServices,startedAt,true);
                try{Thread.sleep(100);}
                catch(InterruptedException error){Thread.currentThread().interrupt();throw new IOException("Wine prefix repair interrupted",error);}
            }
            if(prefixUpdater.wasForced() || prefixUpdater.exitCode()!=0 || prefixUpdater.failure()!=null)
                throw prefixUpdateFailure(prefixUpdater,stderr,
                        waitingForServices || Files.isRegularFile(finished,LinkOption.NOFOLLOW_LINKS),startedAt,false);
            checkCancellation(cancelled);
            return null;
        });
    }
    private static IOException prefixUpdateFailure(OwnedProcess child,Path stderr,boolean services,long startedAt,boolean timeout) {
        long elapsed=Duration.ofNanos(System.nanoTime()-startedAt).toMillis();
        String status=child.isAlive()?"still running":"exit "+child.exitCode();
        String message=(services?"Wine service shutdown":"Wine prefix update")+(timeout?" timed out":" failed")
                +" after "+elapsed+" ms ("+(services?"wineserver -w":"wineboot.exe -u")+", "+status
                +(child.wasForced()?", forced":"")+(child.failure()!=null?", process owner error":"")+")";
        // Support exports the exception. Only fixed diagnostic terms may leave the
        // private working directory, never shell arguments, paths, or Wine output.
        try {
            if(Files.isRegularFile(stderr,LinkOption.NOFOLLOW_LINKS) && stderr.equals(stderr.toRealPath())) {
                try(java.nio.channels.SeekableByteChannel file=Files.newByteChannel(stderr,
                        StandardOpenOption.READ,LinkOption.NOFOLLOW_LINKS)) {
                    long size=file.size();
                    java.nio.ByteBuffer tail=java.nio.ByteBuffer.allocate((int)Math.min(8192L,size));
                    file.position(size-tail.remaining());
                    while(tail.hasRemaining() && file.read(tail)>0) { }
                    tail.flip();
                    String output=StandardCharsets.UTF_8.decode(tail).toString().toLowerCase(java.util.Locale.ROOT);
                    List<String> reasons=new ArrayList<>();
                    for (String term:List.of("wineserver: bind: invalid argument","could not load kernel32.dll",
                            "c0000135","bad exe format",
                            "error while loading shared libraries","failed to open","not owned by you",
                            "could not connect to wineserver","permission denied","operation not permitted",
                            "no such file or directory","not found","file name too long","cannot create")) {
                        if(output.contains(term))reasons.add(term);
                        if(reasons.size()==3)break;
                    }
                    if(!reasons.isEmpty())message+=". "+String.join(", ",reasons);
                }
            }
        } catch(IOException ignored) { /* The owned exit and elapsed time remain available. */ }
        return new IOException(message,child.failure());
    }
    private static void checkCancellation(RuntimeWork.Cancellation cancelled)throws IOException {
        if(cancelled.isCancelled())throw new RuntimeWork.CancelledException();
    }
    /** Fixed reconstructed-client launch only. This owner retains the client
     * before returning; no failed caller may discard its presentation bindings.
     * The higher session owner establishes local services/account first. */
    public OwnedProcess startClient(ClientRuntimeSetup provider,ClientLaunchSetup.Prepared view,ShaderSetup.Result shaders,
            TurnipSetup turnip)throws IOException {
        return startClient(provider,view,shaders,turnip,true,Map.of());
    }
    /** As above, with the bottom-screen companion's endpoint for the Esteria client (CompanionLink.environment()). */
    public OwnedProcess startClient(ClientRuntimeSetup provider,ClientLaunchSetup.Prepared view,ShaderSetup.Result shaders,
            TurnipSetup turnip,Map<String,String> companion)throws IOException {
        return startClient(provider,view,shaders,turnip,true,companion);
    }
    /** Internal asset-backed title investigation. This deliberately supplies no
     * local-login request/account handoff and requires no database or world.
     * A running process or X11 frame is not evidence of CommonMain/title success.
     * The caller must retain the import/view leases until confirmed cleanup. */
    public OwnedProcess startClientTitle(ClientRuntimeSetup provider,ClientLaunchSetup.Prepared view,ShaderSetup.Result shaders,
            TurnipSetup turnip)throws IOException {
        return startClient(provider,view,shaders,turnip,false,Map.of());
    }
    private OwnedProcess startClient(ClientRuntimeSetup provider,ClientLaunchSetup.Prepared view,ShaderSetup.Result shaders,
            TurnipSetup turnip,boolean localLogin,Map<String,String> companion)throws IOException {
        background();return operations.run(()->{
            check();if(!ready||clientStartAttempted)throw new IOException("Client presentation launch is unavailable or already attempted");
            clientStartAttempted=true;providersUnchanged(prepared);
            provider.requireWineArchive(prepared.runtime.archiveSha256());
            if(view==null||shaders==null||provider.current()==null||!prepared.work.equals(view.work)||
                    !provider.generation().equals(view.plan.clientGeneration)||!view.plan.generation.equals(view.view.generation)||
                    !view.plan.importedGeneration.equals(shaders.importGeneration))
                throw new IOException("Current matched reconstructed client, view and shaders required");
            provider.requirePreparedShaders(shaders);
            List<String> command=new ArrayList<>();command.add("/opt/wine/bin/wine");command.add(view.plan.windowsExecutable());
            command.addAll(new ClientLaunchView(view.work).argumentsForLocale(view.plan,shaders.locale,RuntimeWork.NEVER_CANCELLED,io.github.russianranger.esteria.BuildConfig.CONTENT_PROFILE,frameCap));
            command.addAll(clientModeArguments(provider.localLoginArguments(),view.view.directory,localLogin));
            Map<String,String> environment=clientEnvironment(wineEnvironment(),view.plan.environment(),
                    io.github.russianranger.esteria.BuildConfig.CONTENT_PROFILE,localLogin);
            if(provider.esteria())environment.putAll(ESTERIA_CLIENT_DIAGNOSTICS);
            if(companion!=null&&!companion.isEmpty()) {
                if(!provider.esteria()||!localLogin)throw new IOException("The companion link is for the Esteria client's game only");
                environment.putAll(companionEnvironment(companion));
            }
            List<ProotLaunch.Mount> mounts=clientMounts(view.importedData,view.plan.looseAddOns,view.plan.bundledAddOns,shaders.shaders,prepared.bridgeRoot);
            if(turnip!=null) {
                turnip.requireWineArchive(prepared.runtime.archiveSha256());Path driver=turnip.current();
                if(driver==null)throw new IOException("Selected Turnip generation is not prepared");
                mounts.add(new ProotLaunch.Mount(driver,TurnipSetup.guestMount()));
                environment.putAll(turnip.selectedEnvironment(prepared.runtime.archiveSha256()));
            }
            Path process=directory(session.resolve("client"));
            client=ProotProcess.startPresentation(context,prepared.runtime.installer(),prepared.runtime.packagePlan(),
                prepared.work,process,command,prepared.runtime.wineEnvironment(environment),mounts,bindings);
            return client;
        });
    }
    /**
     * A server's own Windows client, by its runner (runtime/windows_client.py), as this owner's client process.
     * The runner ends when the client does, with 0 when the client closed normally, and ends one that crashed.
     * {@code account} is the name filled in on the login screen and {@code realm} the server's realm, chosen without
     * asking; the password is typed by the player's own action, never passed here.
     */
    public OwnedProcess startWindowsClient(WindowsClientSetup.Launch launch,TurnipSetup turnip,String account,String realm)throws IOException {
        background();return operations.run(()->{
            check();if(!ready||clientStartAttempted)throw new IOException("Client presentation launch is unavailable or already attempted");
            clientStartAttempted=true;providersUnchanged(prepared);
            client=windowsRunner(launch,turnip,account,realm,directory(session.resolve("client")),false);
            return client;
        });
    }
    /**
     * Sets up the Wine prefix a Windows client runs in, on a private display of its own, under the caller's
     * client-work lease; nothing of the client runs. The runner starts over whatever an interruption left.
     */
    public void prepareWindowsClient(ExclusiveFileLease lease,WindowsClientSetup.Launch launch,TurnipSetup turnip,
            RuntimeWork.Progress progress,RuntimeWork.Cancellation cancelled)throws IOException {
        background();
        operations.run(()->{
            check();
            if(started)throw new IOException("Windows client preparation requires a fresh presentation owner");
            started=true;providersUnchanged(prepared);
            if(!lease.owns(prepared.work.resolve(".client-launch-setup.lock")))throw new IOException("The retained client work lease is required");
            checkCancellation(cancelled);
            progress.update("windows-client-display","",0,-1);
            OwnedProcess server=launch("xserver",X11SessionPlan.server(display));
            await(server,()->{checkCancellation(cancelled);return x11Socket();},null,null);
            progress.update("windows-client-prefix","",0,-1);
            Path process=directory(session.resolve(PREFIX_UPDATE_LEAF));
            long startedAt=System.nanoTime(),deadline=startedAt+Duration.ofMinutes(20).toNanos();
            prefixUpdater=windowsRunner(launch,turnip,"","",process,true);
            while(prefixUpdater.isAlive()) {
                checkCancellation(cancelled);
                if(!server.isAlive())throw new IOException("The private display ended while Windows was being set up for the client");
                if(System.nanoTime()>=deadline)throw new IOException("Setting up Windows for the client took longer than 20 minutes");
                try{Thread.sleep(200);}
                catch(InterruptedException error){Thread.currentThread().interrupt();throw new IOException("Windows client preparation interrupted",error);}
            }
            if(prefixUpdater.wasForced()||prefixUpdater.exitCode()!=0||prefixUpdater.failure()!=null)
                throw new IOException("Windows could not be set up for this client: "+runnerFailure(process.resolve("logs/stdout.log"),prefixUpdater.exitCode()),prefixUpdater.failure());
            return null;
        });
    }
    private OwnedProcess windowsRunner(WindowsClientSetup.Launch launch,TurnipSetup turnip,String account,String realm,Path process,boolean prepareOnly)throws IOException {
        List<String> command=new ArrayList<>(List.of("/usr/bin/python3","-B","-s","-E",
            io.github.russianranger.esteria.core.windowsclient.WindowsClientFolder.GUEST_HELPERS+"/windows_client.py"));
        command.addAll(launch.client.arguments(launch.digest,account,realm,launch.locale,X11SessionPlan.GEOMETRY,frameCap,
            launch.addOns==null?null:ClientLaunchView.BundledAddOns.GUEST,launch.addOns==null?List.of():launch.addOns.folders));
        if(prepareOnly)command.add("--prepare-only");
        List<ProotLaunch.Mount> mounts=new ArrayList<>();
        mounts.add(new ProotLaunch.Mount(launch.helpers,io.github.russianranger.esteria.core.windowsclient.WindowsClientFolder.GUEST_HELPERS));
        mounts.add(new ProotLaunch.Mount(launch.layers,io.github.russianranger.esteria.core.windowsclient.WindowsClientFolder.GUEST_LAYERS));
        mounts.add(new ProotLaunch.Mount(prepared.bridgeRoot,GuestBridgeSetup.guestMount()));
        if(launch.addOns!=null)mounts.add(new ProotLaunch.Mount(launch.addOns.root,ClientLaunchView.BundledAddOns.GUEST));
        mounts.add(ProotLaunch.Mount.clientFolder(launch.client.folder));
        Map<String,String> environment=new java.util.TreeMap<>(X11SessionPlan.environment(display));
        if(turnip!=null) {
            turnip.requireWineArchive(prepared.runtime.archiveSha256());Path driver=turnip.current();
            if(driver==null)throw new IOException("Selected Turnip generation is not prepared");
            mounts.add(new ProotLaunch.Mount(driver,TurnipSetup.guestMount()));
            environment.putAll(turnip.selectedEnvironment(prepared.runtime.archiveSha256()));
        }
        return ProotProcess.startPresentation(context,prepared.runtime.installer(),prepared.runtime.packagePlan(),
            prepared.work,process,command,prepared.runtime.wineEnvironment(environment),mounts,bindings);
    }
    /** The runner's own last word (it names files inside the client folder, never where that is). */
    private static String runnerFailure(Path stdout,int exitCode) {
        try {
            if(Files.isRegularFile(stdout,LinkOption.NOFOLLOW_LINKS)&&Files.size(stdout)<=1<<20) {
                List<String> lines=Files.readAllLines(stdout,StandardCharsets.UTF_8);
                for(int index=lines.size()-1;index>=0;index--)if(lines.get(index).startsWith("{")) {
                    org.json.JSONObject event=new org.json.JSONObject(lines.get(index));
                    if("failed".equals(event.optString("event")))return event.optString("detail","unknown reason");
                }
            }
        }catch(IOException|org.json.JSONException|java.io.UncheckedIOException unreadable){/* The exit code remains. */}
        return "exit "+exitCode;
    }
    /** Why the Windows client's runner ended early; empty when it has nothing to say. */
    public String windowsClientFailure() {
        OwnedProcess child=client;
        return child==null||child.isAlive()||child.exitCode()==0?"":runnerFailure(session.resolve("client/logs/stdout.log"),child.exitCode());
    }
    /** Whether the Windows client wrote a crash report, by its runner's words. */
    public boolean windowsClientCrashed(){return windowsClientFailure().startsWith("it crashed");}
    public int frameCap(){return frameCap;}
    public Map<String,String> presentationFacts(){return surface == null ? Map.of() : surface.presentationFacts();}
    /** The Esteria client's stall watch and interface load trace (wowdecomp_esteria Tools/WowClient/stall_watch.cpp):
     * after 15 s without progress on its main thread it writes Logs/WowClient_stall.log (where it is, native and
     * Lua stacks); a Lua script that keeps it busy for 60 s is stopped with a Lua error so the interface goes on
     * loading; Logs/UILoad.log records each interface stage, add-on and file as it loads. Both logs are in the
     * support bundle. The stock client ignores these variables. */
    static final Map<String,String> ESTERIA_CLIENT_DIAGNOSTICS=Map.of(
            "WOWCLIENT_STALL_WATCH","15","WOWCLIENT_STALL_ABORT","60","WOWCLIENT_UI_TRACE","1");
    /** Exactly the companion's port and token, as CompanionWire writes them; nothing else enters the client this way. */
    static Map<String,String> companionEnvironment(Map<String,String> companion)throws IOException {
        try {
            String port=companion.get(io.github.russianranger.esteria.core.companion.CompanionWire.PORT_VARIABLE);
            String token=companion.get(io.github.russianranger.esteria.core.companion.CompanionWire.TOKEN_VARIABLE);
            Map<String,String> checked=io.github.russianranger.esteria.core.companion.CompanionWire.environment(
                    port==null?0:Integer.parseInt(port),token);
            if(!checked.equals(companion))throw new IOException("Unexpected companion environment");
            return checked;
        }catch(IllegalArgumentException invalid){throw new IOException("Invalid companion environment",invalid);}
    }
    private static Map<String,String> clientEnvironment(Map<String,String> presentation,Map<String,String> view,
            String contentProfile,boolean localLogin) {
        Map<String,String> environment=new java.util.TreeMap<>(presentation);
        environment.putAll(view);
        // The stock PE and its codec are native. With mscoree enabled, first-use
        // wineboot waits for the interactive Mono installer on our private display.
        if ("stock-3.3.5a".equals(contentProfile))
            environment.merge("WINEDLLOVERRIDES","mscoree=",(current,extra)->current+";"+extra);
        if (!localLogin) environment.put("WINEDEBUG","+file");
        return environment;
    }
    private static List<String> clientModeArguments(List<String> validatedLocalArguments,Path view,boolean localLogin)throws IOException {
        if(!validatedLocalArguments.equals(List.of("--local-offline","--local-login")))
            throw new IOException("Selected client launch capability differs");
        if(localLogin)return validatedLocalArguments;
        if(Files.exists(view.resolve(LocalAccountHandoff.FILENAME),LinkOption.NOFOLLOW_LINKS))
            throw new IOException("Title investigation refuses a retained local-login handoff; existing record preserved");
        return List.of("--local-offline");
    }
    /** The Wine process itself opens the selected ALSA configuration/plugin.
     * Bind the verified bridge generation for it as well as the X11 helpers;
     * a bind in another PRoot process is not visible to this client. */
    private static List<ProotLaunch.Mount> clientMounts(Path importedData,boolean looseAddOns,Path bundledAddOns,Path shaders,Path bridgeRoot)throws IOException {
        List<ProotLaunch.Mount> mounts=new ArrayList<>();
        mounts.add(new ProotLaunch.Mount(importedData,"/esteria-data"));
        // A linked client folder's Data and Fonts (and Interface, when the view links its AddOns) are
        // bound over their empty mount points; the launch view decides what the client sees. This
        // also refuses to start when the card or folder is missing or a linked archive has changed.
        mounts.addAll(ProotLaunch.linkedLaunchMounts(importedData,"/esteria-data",looseAddOns));
        // The app's own AddOns for this profile (ConsolePort and its setup), when the view links them.
        if(bundledAddOns!=null)
            mounts.add(new ProotLaunch.Mount(bundledAddOns,io.github.russianranger.esteria.core.runtime.install.ClientLaunchView.BundledAddOns.GUEST));
        mounts.add(new ProotLaunch.Mount(shaders,"/esteria-shaders"));
        mounts.add(new ProotLaunch.Mount(bridgeRoot,GuestBridgeSetup.guestMount()));
        return mounts;
    }
    /** Source471 maps Alt+F4 through WM_CLOSE to normal engine shutdown. Queue
     * acceptance alone is not a close/save acknowledgment; the caller awaits
     * the exact owned client process. Keep input/display/audio alive meanwhile. */
    public void requestClientClose()throws IOException {
        background();if(closed||input==null)throw new IOException("Client close input is unavailable; live dependencies retained");
        sendClientClose(input);
    }
    private static void sendClientClose(InputSink sink)throws IOException {
        sink.releaseAll();sink.keySequence(new int[]{0xffe9,0xffc1,0xffc1,0xffe9},new boolean[]{true,true,false,false});
    }
    @FunctionalInterface private interface Readiness { boolean check()throws IOException; }
    private void await(OwnedProcess child,Readiness readiness,Path log,String marker)throws IOException {
        long deadline=System.nanoTime()+java.util.concurrent.TimeUnit.SECONDS.toNanos(20);
        while(System.nanoTime()<deadline) {
            check();if(!child.isAlive())throw new IOException("Presentation guest exited before readiness");
            if(readiness.check()&&(marker==null||marker(log,marker)))return;
            try{Thread.sleep(40);}catch(InterruptedException interrupted){Thread.currentThread().interrupt();throw new IOException("Presentation startup interrupted",interrupted);}
        }
        throw new IOException("Presentation component readiness timed out");
    }
    private boolean x11Socket()throws IOException {
        try {StructStat stat=Os.lstat(x11.resolve("X"+display).toString());
            if(!OsConstants.S_ISSOCK(stat.st_mode)||stat.st_uid!=android.os.Process.myUid())throw new IOException("X11 socket ownership differs");return true;
        }catch(ErrnoException error){if(error.errno==OsConstants.ENOENT)return false;throw new IOException("Cannot inspect X11 socket",error);}
    }
    private boolean privateSocket(String name)throws IOException {
        if(!Files.exists(endpoints.resolve(name),LinkOption.NOFOLLOW_LINKS))return false;
        BridgePaths.endpoint(endpoints,name,true);return true;
    }
    private static boolean marker(Path path,String line)throws IOException {
        if(!Files.exists(path,LinkOption.NOFOLLOW_LINKS))return false;
        if(Files.isSymbolicLink(path)||!Files.isRegularFile(path,LinkOption.NOFOLLOW_LINKS)||Files.size(path)>65536)
            throw new IOException("Presentation readiness log exceeds bounds");
        byte[] bytes;
        try(java.io.InputStream in=Files.newInputStream(path)){
            java.io.ByteArrayOutputStream out=new java.io.ByteArrayOutputStream();byte[] buffer=new byte[4096];int count;
            while((count=in.read(buffer))!=-1){if(out.size()+count>65536)throw new IOException("Presentation readiness log grew beyond bounds");out.write(buffer,0,count);}bytes=out.toByteArray();
        }
        if(bytes.length>65536)throw new IOException("Presentation readiness log grew beyond bounds");
        return ("\n"+new String(bytes,StandardCharsets.UTF_8)).contains("\n"+line+"\n");
    }
    private void check()throws IOException {if(closing.get()||operations.isStopRequested()||failure.get()!=null)throw new IOException("Presentation session is unavailable");}
    private void fail(String reason) {
        if(closing.get()||!failure.compareAndSet(null,reason))return;
        if(events!=null)main.post(()->events.failed(reason));
        // Starting thread owns rollback until ready. Afterwards this dedicated
        // cleanup thread can join all producers without blocking Android's UI.
        if(ready)scheduleCleanup();
    }
    private void scheduleCleanup(){
        Thread cleanup=new Thread(()->{try{close();}catch(IOException ignored){/* retained in closeFailure */}},"esteria-presentation-cleanup");
        cleanup.setDaemon(true);cleanup.start();
    }
    public InputSink input()throws IOException {check();if(!ready)throw new IOException("Input is not ready");return input;}
    /** The guest helper's accepted events by kind (counts only), for the session's input summary; also after closing. */
    public String inputApplied(){InputBridge bridge=input;return bridge==null?"no transport":bridge.appliedSummary();}
    /** Fixed display/audio settings plus this runtime's required Wine adaptation. */
    public Map<String,String> wineEnvironment()throws IOException {
        check();if(!ready)throw new IOException("Presentation session is not ready");
        return prepared.runtime.wineEnvironment(X11SessionPlan.environment(display));
    }
    public SurfaceBridge surface()throws IOException {check();if(!ready)throw new IOException("Display is not ready");return surface;}
    /** GameInputView also clears its own controller state on lifecycle pause. */
    public void pauseInput()throws IOException {
        try{if(input!=null)input.releaseAll();}
        finally{if(surface!=null)surface.detach();if(audio!=null)audio.setSuspended(true);}
    }
    public void resumeInput()throws IOException {check();if(audio!=null)audio.setSuspended(false);}
    public boolean isReady(){return ready&&!closing.get()&&failure.get()==null;}
    /** Component-only metrics; does not imply pixels/audio/gameplay were observed. */
    public long[] diagnostics(){return new long[]{ready?1:0,closed?1:0,children.size(),failure.get()==null?0:1};}
    public IOException cleanupFailure(){return closeFailure;}
    /** Fixed component output paths only. Xauthority, IPC, account handoff,
     * prefix and game data never enter support-log selection. */
    public Map<String,Path> diagnosticLogs() {
        Map<String,Path> result=new java.util.TreeMap<>();
        for(String component:List.of("xserver","frame","input","client"))
            for(String stream:List.of("stdout","stderr"))result.put(component+"."+stream+".log",session.resolve(component+"/logs/"+stream+".log"));
        return java.util.Collections.unmodifiableMap(result);
    }
    public boolean isClosed(){return closed;}
    @Override public void close()throws IOException {close(Duration.ofSeconds(20));}
    /** Bounded safe-boundary wait; each owned native cleanup has its existing
     * seven-second reap budget. Failure preserves this owner for another close. */
    public void close(Duration timeout)throws IOException {
        background();if(timeout==null||timeout.isNegative()||timeout.compareTo(Duration.ofSeconds(30))>0)
            throw new IllegalArgumentException("Shutdown timeout must be zero to 30 seconds");
        boolean firstClose=!closing.getAndSet(true);ready=false;
        try(ServiceOperationGuard.StopPermit ignored=operations.stopWithin(timeout)) {
            if(closed){if(closeFailure!=null)throw closeFailure;return;}
            if(client!=null&&client.isAlive())throw new IOException("Client still owns presentation bindings; stop and reap it before presentation cleanup");
            IOException error=null;boolean stopped=true;
            // Keep Xauthority and the display available until the exact updater and
            // its PRoot tracees have terminated, including cancellation and timeout.
            if(prefixUpdater!=null && prefixUpdater.isAlive()) {
                prefixUpdater.terminateAuxiliary();
                if(prefixUpdater.isAlive())throw new IOException("Wine prefix update cleanup is still owned");
            }
            if(monitor!=null&&monitor!=Thread.currentThread()) {
                monitor.interrupt();try{monitor.join(2000);if(monitor.isAlive()){stopped=false;error=add(error,new IOException("Presentation monitor remains alive"));}}
                catch(InterruptedException interrupted){Thread.currentThread().interrupt();stopped=false;error=add(error,new IOException("Presentation close interrupted",interrupted));}
            }
            // Input EOF releases held XTest states before any guest is stopped.
            if(input!=null)try{input.close();}catch(IOException failure){stopped=false;error=add(error,failure);}
            if(surface!=null)try{surface.close();}catch(IOException failure){stopped=false;error=add(error,failure);}
            for(int i=children.size()-1;i>=0;i--) {
                OwnedProcess child=children.get(i);
                if(firstClose&&!child.isAlive())error=add(error,new IOException("Presentation guest exited before requested shutdown"));
                try{child.terminateAuxiliary();}catch(IOException failure){error=add(error,failure);}
                if(child.isAlive())stopped=false;
            }
            // Retain audio, authority and every binding while any guest still
            // owns them. A timeout is not final cleanup and must be retryable.
            if(stopped) {
                if(audio!=null)try{audio.close();}catch(IOException failure){stopped=false;error=add(error,failure);}
                if(stopped)try{Files.deleteIfExists(endpoints.resolve("Xauthority"));}catch(IOException failure){stopped=false;error=add(error,failure);}
            }
            closeFailure=add(closeFailure,error);
            if(stopped){closed=true;OWNERS.remove(ownershipKey,this);}
            if(closeFailure!=null)throw closeFailure;
        }
    }
    private static IOException add(IOException first,IOException next){if(next==null)return first;if(first==null)return next;if(first!=next)first.addSuppressed(next);return first;}
    private static Path directory(Path path)throws IOException{return Files.createDirectory(path,PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------")));}
    private static void background(){if(Looper.myLooper()==Looper.getMainLooper())throw new IllegalStateException("Presentation lifecycle work must run off the UI thread");}
}
