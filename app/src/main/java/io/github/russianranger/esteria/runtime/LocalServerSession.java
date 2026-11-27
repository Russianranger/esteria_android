package io.github.russianranger.esteria.runtime;

import android.content.Context;
import android.os.Looper;
import io.github.russianranger.esteria.core.runtime.ExclusiveFileLease;
import io.github.russianranger.esteria.core.runtime.ServiceOperationGuard;
import io.github.russianranger.esteria.core.runtime.ServerStartupTiming;
import io.github.russianranger.esteria.core.runtime.install.FreshServerInstallations;
import io.github.russianranger.esteria.core.runtime.install.RuntimePackagePlan;
import io.github.russianranger.esteria.core.runtime.install.PreparedDataCachePin;
import io.github.russianranger.esteria.core.runtime.install.RuntimeWork;
import io.github.russianranger.esteria.core.runtime.install.PreparationSpeed;
import io.github.russianranger.esteria.core.runtime.install.RuntimeReadPolicy;
import io.github.russianranger.esteria.core.runtime.process.OwnedProcess;
import io.github.russianranger.esteria.core.runtime.process.ProotLaunch;
import io.github.russianranger.esteria.core.runtime.process.WorldConsoleShutdown;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.Duration;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import org.json.JSONException;
import org.json.JSONObject;

/** Retained auth/world owner over an already live promoted database. No launcher
 * action uses this adapter. Readiness proves local owned listeners/protocol/CLI,
 * never world entry, character/bot persistence, Android or gameplay qualification. */
public final class LocalServerSession {
    static final Set<String> HELPERS=Set.of("server_session.py","prepared_data_cache.py","server_session_process.py",
        "android_server_schema_setup.py","mysql_bootstrap.py","mysql_service.py","server_content.py",
        "server_schema_setup.py","server_schema_baseline.py","server_schema_adaptations.py","server_update_setup.py",
        "server_updater.py","server_playerbots_setup.py","owned_process_group.py","server_config.py",
        "provision_local_realm.py","provision_local_account.py","server-data-reader.sha256","server_data_generation.py","server_data_preflight.py",
        "shader_generation.py","extractor_order.py","world_io.py","world_config_overrides.py","server/appearance-schema-v1.sql","server/appearance-schema.lock.json",
        "local-server.json","world-config-policy.json");
    private static final ConcurrentHashMap<Path,Handle> OWNERS=new ConcurrentHashMap<>();
    private LocalServerSession(){ }
    public enum State { ALLOCATED,STARTING,READY,STOPPING,FAILED,CLOSED }
    /** Called on the retained worker, never with guest logs or credentials. */
    public interface Events { void failed(String code); }
    public static final class Result {
        public final String mysqlUuid,configurationGeneration;
        public final Path privateLogs;
        private Result(JSONObject receipt,Path logs)throws JSONException {
            mysqlUuid=receipt.getString("mysqlUuid");configurationGeneration=receipt.getString("configGeneration");privateLogs=logs;
        }
    }
    /** Allocate before native launch. The typed installation and data binding
     * cannot be replaced with caller-authored qualification booleans. */
    public static Handle begin(Context context,Path root,ServerRuntimeSetup runtime,ServerProgramsSetup programs,
            ServerContentSetup content,FreshServerInstallations.Active active,ServerDatabaseService.Handle database,
            ServerDataBinding data,Events events)throws IOException {
        return begin(context,root,runtime,programs,content,active,database,data,events,null);
    }
    static Handle begin(Context context,Path root,ServerRuntimeSetup runtime,ServerProgramsSetup programs,
            ServerContentSetup content,FreshServerInstallations.Active active,ServerDatabaseService.Handle database,
            ServerDataBinding data,Events events,ExclusiveFileLease imported)throws IOException {
        background();
        if(imported!=null&&!imported.owns(root.resolve("game/import.lock")))throw new IOException("Current imported data owner required");
        if(!root.equals(context.getFilesDir().getCanonicalFile().toPath())||active==null||database==null||data==null)
            throw new IOException("Owned promoted installation, data binding and database required");
        FreshServerInstallations.Active current=ServerInstallationSetup.completed(context,root,runtime,programs,content);
        Path work=active.directoryFor(root);
        if(!current.proofSha256.equals(active.proofSha256)||!current.directoryFor(root).equals(work)||
                !database.privateWorkDirectory().equals(work)||!active.mysqlUuid.equals(database.instanceUuid())||!database.isAlive())
            throw new IOException("Promoted installation and live database identities differ");
        if(!active.runtimeArchiveSha256.equals(runtime.packagePlan().archiveSha256))
            throw new IOException("Prepared pinned server providers required");
        programs.requireServerRuntimeArchive(runtime.packagePlan().archiveSha256);
        content.requireServerRuntimeArchive(runtime.packagePlan().archiveSha256);data.requireUnchanged();
        if(!data.directory.startsWith(root)||data.directory.equals(root)||!data.directory.equals(data.directory.toRealPath()))
            throw new IOException("Private canonical prepared data required");
        requireSeparateDataDirectory(data.directory,work,runtime,programs,content);
        Path lockPath=work.resolve(".android-local-server-session.lock");
        if(Files.exists(lockPath,LinkOption.NOFOLLOW_LINKS)&&!Files.isRegularFile(lockPath,LinkOption.NOFOLLOW_LINKS))
            throw new IOException("Invalid server session lock");
        ExclusiveFileLease lease=ExclusiveFileLease.acquire(lockPath,"Local server session is already owned");
        try {
            Files.setPosixFilePermissions(lockPath,PosixFilePermissions.fromString("rw-------"));
            Handle owner=new Handle(context.getApplicationContext(),root,work,runtime,programs,content,active,database,data,events,lease);
            ServerSettingsStore.rememberWork(context.getApplicationContext(),work);
            owner.imported=imported;
            if(OWNERS.putIfAbsent(work,owner)!=null)throw new IOException("Previous local server ownership remains retained");
            return owner;
        }catch(IOException|RuntimeException|Error error){try{lease.close();}catch(IOException close){error.addSuppressed(close);}throw error;}
    }
    /** Seal the private prepared-data integrity index right after world preparation.
     * The first session then admits world data by its stat comparison instead of
     * reading every prepared byte again. It is the same dedicated sealer, trial,
     * import ownership and private anchor that a session uses; nothing about the
     * receipt, generation or later per-session comparison changes. Returns false
     * when the index is already current or this volume cannot qualify for it; the
     * first session then performs its normal full verification. */
    public static boolean sealPreparedDataIndex(Context context,LocalWorldSetup.Result setup,
            RuntimeWork.Progress progress,RuntimeWork.Cancellation cancellation)throws IOException {
        background();
        Path root=setup.applicationRoot;ServerDataBinding data=setup.data;FreshServerInstallations.Active active=setup.installation;
        if(!root.equals(context.getFilesDir().getCanonicalFile().toPath())||active==null||data==null)
            throw new IOException("Owned promoted installation and prepared data required");
        RuntimeWork.Cancellation stop=cancellation==null?RuntimeWork.NEVER_CANCELLED:cancellation;
        FreshServerInstallations.Active current=ServerInstallationSetup.completed(context,root,setup.server,setup.programs,setup.content);
        Path work=active.directoryFor(root);
        if(!current.proofSha256.equals(active.proofSha256)||!current.directoryFor(root).equals(work))
            throw new IOException("Promoted installation changed before the integrity index");
        data.requireUnchanged();
        if(!data.directory.startsWith(root)||data.directory.equals(root)||!data.directory.equals(data.directory.toRealPath()))
            throw new IOException("Private canonical prepared data required");
        requireSeparateDataDirectory(data.directory,work,setup.server,setup.programs,setup.content);
        Path sessionLock=work.resolve(".android-local-server-session.lock");
        if(Files.exists(sessionLock,LinkOption.NOFOLLOW_LINKS)&&!Files.isRegularFile(sessionLock,LinkOption.NOFOLLOW_LINKS))
            throw new IOException("Invalid server session lock");
        Path game=root.resolve("game");
        if(!Files.isDirectory(game,LinkOption.NOFOLLOW_LINKS)||!game.equals(game.toRealPath()))throw new IOException("Canonical imported game store required");
        try(ExclusiveFileLease session=ExclusiveFileLease.acquire(sessionLock,"Local server session is already owned");
            ExclusiveFileLease imported=ExclusiveFileLease.acquire(game.resolve("import.lock"),"Import or local setup already owns game data")) {
            Files.setPosixFilePermissions(sessionLock,PosixFilePermissions.fromString("rw-------"));
            Files.setPosixFilePermissions(game.resolve("import.lock"),PosixFilePermissions.fromString("rw-------"));
            Path helpers=GuestHelperAssets.directory(work,"session-helpers");
            String helper=GuestHelperAssets.install(context,"server-session",helpers,HELPERS);
            PreparedDataCachePin.Selection selected;JSONObject receipt=data.receiptIdentity();
            try{
                selected=new PreparedDataCachePin.Selection(data.generation,receipt.getLong("bytes"),receipt.getString("sha256"),
                    data.dataRecipe(),data.installedDataReader(),identity(helpers.resolve(helper).resolve("prepared_data_cache.py"),131072).getString("sha256"));
            }catch(JSONException invalid){throw new IOException("Invalid data admission selection",invalid);}
            if(PreparedDataCachePin.read(root,selected)!=null)return false;
            String operation=UUID.randomUUID().toString().replace("-","");
            Path guestSession=directory(GuestHelperAssets.directory(work,"server-sessions").resolve(operation));
            Path scratch=null;OwnedProcess sealer=null;
            try {
                try {
                    privateFile(guestSession.resolve("selection.json"),(new JSONObject().put("formatVersion",1)
                        .put("scope","android-owned-prepared-data-index-selection").put("dataInputs",data.inputs())
                        .put("dataReceipt",receipt).toString()+"\n").getBytes(StandardCharsets.UTF_8));
                }catch(JSONException error){throw new IOException("Cannot bind prepared data selection",error);}
                scratch=directory(GuestHelperAssets.directory(root,"server-data-work/server-data/cache-candidates").resolve(operation));
                Path outer=directory(GuestHelperAssets.directory(root,"state/server-admission-cache-operations").resolve(operation));
                PreparationSpeed speed;
                try{speed=PreparationSpeed.fromId(context.getSharedPreferences("preparation",Context.MODE_PRIVATE)
                    .getString("speed",PreparationSpeed.DEFAULT.id));}catch(IllegalArgumentException invalid){speed=PreparationSpeed.DEFAULT;}
                try(ExclusiveFileLease owner=ExclusiveFileLease.acquire(scratch.resolve("owner.lock"),"Data admission already owned")) {
                    if(progress!=null)progress.update("server-data-integrity-index","",0,data.payloadBytes);
                    sealer=ProotProcess.start(context,setup.server.installer(),setup.server.packagePlan(),work,outer,
                        List.of("/usr/bin/python3","-B","-s","-E","/work/session-helpers/"+helper+"/prepared_data_cache.py",operation,selected.generation,
                            selected.receiptSha256,selected.installedReader,selected.helperGeneration),
                        RuntimeReadPolicy.preparationEnvironment(java.util.Map.of(PreparationSpeed.ENVIRONMENT_KEY,speed.id)),
                        List.of(new ProotLaunch.Mount(data.directory,"/esteria-data"),new ProotLaunch.Mount(scratch,"/esteria-data-admission")),null);
                    Path meter=guestSession.resolve("cache-seal-io.json");long reported=-1,nextPoll=System.nanoTime();
                    try {
                        while(sealer.isAlive()) {
                            if(stop.isCancelled())throw new RuntimeWork.CancelledException();
                            long now=System.nanoTime();
                            if(now-nextPoll>=0){
                                nextPoll=now+TimeUnit.SECONDS.toNanos(1);
                                long read=sealedBytes(meter,operation,receipt.optString("sha256"));
                                if(read>reported&&progress!=null){reported=read;progress.update("server-data-integrity-index","",Math.min(read,data.payloadBytes),data.payloadBytes);}
                            }
                            try{Thread.sleep(100);}catch(InterruptedException error){Thread.currentThread().interrupt();throw new RuntimeWork.CancelledException();}
                        }
                    }finally{
                        boolean interrupted=Thread.interrupted();
                        while(sealer.isAlive())try{sealer.stop(Duration.ofSeconds(5));}catch(IOException retry){if(sealer.isAlive())try{Thread.sleep(100);}catch(InterruptedException again){interrupted=true;}}
                        if(interrupted)Thread.currentThread().interrupt();
                    }
                    data.requireUnchanged();
                    if(sealer.exitCode()==65)throw new IOException("Prepared world data differs from its receipt; repair world data");
                    if(sealer.exitCode()==78)throw new IOException(Handle.lastCacheReason(sealer.logPaths().get("stderr")));
                    PreparedDataCachePin pin=PreparedDataCachePin.fromCompletedSealer(root,selected,operation,imported,sealer);
                    pin.publishForLater(root,operation);
                    if(PreparedDataCachePin.read(root,selected)==null)throw new IOException("Private integrity index publication unavailable");
                    return true;
                }
            } finally {
                for(String name:List.of("selection.json","cache-seal-io.json"))Files.deleteIfExists(guestSession.resolve(name));
                try{Files.delete(guestSession);}catch(java.nio.file.DirectoryNotEmptyException retained){ }
                if(scratch!=null){
                    for(String name:List.of("cache.jsonl","stale","owner.lock"))Files.deleteIfExists(scratch.resolve(name));
                    try(var partials=Files.newDirectoryStream(scratch,".cache.jsonl-*")){
                        for(Path partial:partials)if(partial.getFileName().toString().matches("\\.cache\\.jsonl-[0-9a-f]{32}")&&
                                Files.isRegularFile(partial,LinkOption.NOFOLLOW_LINKS))Files.deleteIfExists(partial);
                    }
                    try{Files.delete(scratch);}catch(java.nio.file.DirectoryNotEmptyException retained){ }
                }
            }
        }
    }
    /** Advancing byte counter from this operation's own sealer meter; never integrity evidence. */
    private static long sealedBytes(Path meter,String operation,String receiptSha)throws IOException {
        if(!Files.isRegularFile(meter,LinkOption.NOFOLLOW_LINKS))return -1;
        try {
            JSONObject value=object(meter);
            if(!operation.equals(value.optString("operationId"))||!receiptSha.equals(value.optString("receiptSha256"))||
                    !"cache-seal".equals(value.optString("role")))return -1;
            long read=value.getLong("readBytes");return read<0?-1:read;
        }catch(JSONException|IOException unreadable){return -1;}
    }
    /** Resolve each source-pinned root once for this overlap check. Launch reselects providers for its actual mounts. */
    static void requireSeparateDataDirectory(Path data, Path work, ServerRuntimeSetup runtime,
            ServerProgramsSetup programs, ServerContentSetup content) throws IOException {
        Path serverRoot = runtime.current(), programsRoot = programs.current(), contentRoot = content.current();
        if (serverRoot == null || programsRoot == null || contentRoot == null)
            throw new IOException("Prepared pinned server providers required");
        for (Path other : List.of(work, serverRoot, programsRoot, contentRoot)) {
            if (data.startsWith(other) || other.startsWith(data))
                throw new IOException("Prepared data overlaps a live provider/workspace");
        }
    }
    public static final class Handle implements AutoCloseable {
        private final Context context;
        private final Path root,work;
        private final ServerRuntimeSetup runtime;
        private final ServerProgramsSetup programs;
        private final ServerContentSetup content;
        private final FreshServerInstallations.Active active;
        private final ServerDatabaseService.Handle database;
        private final ServerDataBinding data;
        private final Events events;
        private final ExclusiveFileLease lease;
        private ExclusiveFileLease imported;
        private final ServiceOperationGuard operations=new ServiceOperationGuard();
        private final AtomicBoolean stopping=new AtomicBoolean();
        private final CountDownLatch startup=new CountDownLatch(1),finished=new CountDownLatch(1);
        private volatile State state=State.ALLOCATED;
        private volatile OwnedProcess process;
        private volatile Thread worker;
        private volatile IOException failure;
        private volatile Result result;
        private volatile Path guestSession,logs;
        private final String operation=UUID.randomUUID().toString().replace("-","");
        private volatile ServerStartupTiming timing;
        private java.util.Map<String,String> admissionEnvironment=java.util.Map.of();
        private long nextReadPoll;
        private String selectedReceiptSha;
        private Handle(Context context,Path root,Path work,ServerRuntimeSetup runtime,ServerProgramsSetup programs,
                ServerContentSetup content,FreshServerInstallations.Active active,ServerDatabaseService.Handle database,
                ServerDataBinding data,Events events,ExclusiveFileLease lease) {
            this.context=context;this.root=root;this.work=work;this.runtime=runtime;this.programs=programs;this.content=content;
            this.active=active;this.database=database;this.data=data;this.events=events;this.lease=lease;
        }
        public State state(){return state;}
        public IOException failure(){return failure;}
        /** Fixed owned component logs; never private options/account/config. */
        public java.util.Map<String,Path> diagnosticLogs() {
            java.util.Map<String,Path> result=new java.util.TreeMap<>();Path wrapperLogs=logs;
            if(wrapperLogs!=null){result.put("helper.stdout.log",wrapperLogs.resolve("stdout.log"));
                result.put("helper.stderr.log",wrapperLogs.resolve("stderr.log"));}
            Path operation=guestSession;
            if(operation!=null){result.put("authserver.log",operation.resolve("authserver.log"));result.put("worldserver.log",operation.resolve("worldserver.log"));}
            return java.util.Collections.unmodifiableMap(result);
        }
        /** Null means the wrapper has not been allocated yet. */
        public io.github.russianranger.esteria.core.runtime.process.ProcessUsageSnapshot usage() {
            OwnedProcess child=process;
            return child==null?null:child.usage();
        }
        public boolean isReady(){return state==State.READY&&!stopping.get()&&process!=null&&process.isAlive()&&database.isAlive();}
        /** Keep this owner after every exception. The worker retains the same
         * database operation lease for the entire running auth/world session. */
        public Result start(RuntimeWork.Progress progress,RuntimeWork.Cancellation cancellation)throws IOException {
            background();return operations.run(()->{
                if(state!=State.ALLOCATED)throw new IOException("Local server startup is single-use");
                state=State.STARTING;
                PreparationSpeed speed;
                try{speed=PreparationSpeed.fromId(context.getSharedPreferences("preparation",Context.MODE_PRIVATE)
                    .getString("speed",PreparationSpeed.DEFAULT.id));}catch(IllegalArgumentException invalid){speed=PreparationSpeed.DEFAULT;}
                // Capture the caller's choice before crossing the retained worker boundary.
                admissionEnvironment=RuntimeReadPolicy.preparationEnvironment(java.util.Map.of(PreparationSpeed.ENVIRONMENT_KEY,speed.id));
                long selectedRate=PreparationSpeed.fromId(admissionEnvironment.get(PreparationSpeed.ENVIRONMENT_KEY)).bytesPerSecond;
                timing=new ServerStartupTiming(monotonicMillis(),operation,content.sourceLockSha256(),active.proofSha256,data.payloadBytes,selectedRate);
                worker=new Thread(()->run(progress,cancellation),"esteria-local-server-session");worker.setDaemon(true);worker.start();
                while(startup.getCount()!=0) {
                    if(stopping.get()||(cancellation!=null&&cancellation.isCancelled())){stopping.set(true);throw new RuntimeWork.CancelledException();}
                    if(timing.expired(monotonicMillis())){stopping.set(true);throw new IOException("Local server startup timed out; "+timing.diagnostic(monotonicMillis())+"; retained owner is stopping");}
                    try{startup.await(100,TimeUnit.MILLISECONDS);}catch(InterruptedException error){stopping.set(true);Thread.currentThread().interrupt();throw new IOException("Local server startup interrupted; owner retained",error);}
                }
                if(failure!=null)throw failure;
                if(result==null||!isReady())throw new IOException("Local server did not reach live owned readiness");
                return result;
            });
        }
        private void run(RuntimeWork.Progress progress,RuntimeWork.Cancellation cancellation) {
            try {
                database.withReadyLease(runtime.current(),(serviceOperation,version,uuid)->{
                    runGuest(serviceOperation,version,uuid,progress,cancellation);return null;
                });
            }catch(IOException|RuntimeException error){remember(error instanceof IOException?(IOException)error:new IOException("Local server owner failed",error));state=State.FAILED;}
            finally{startup.countDown();finished.countDown();}
            if(failure!=null&&events!=null)events.failed("local-server-session-failed");
        }
        private boolean stopRequested(RuntimeWork.Cancellation cancellation) {
            return stopping.get()||operations.isStopRequested()||database.schemaCancellationRequested()||
                (cancellation!=null&&cancellation.isCancelled());
        }
        private void runGuest(String serviceOperation,String version,String uuid,RuntimeWork.Progress progress,
                RuntimeWork.Cancellation cancellation)throws IOException {
            if(stopRequested(cancellation))throw new RuntimeWork.CancelledException();
            data.requireUnchanged();
            Path helpers=GuestHelperAssets.directory(work,"session-helpers");
            String helper=GuestHelperAssets.install(context,"server-session",helpers,HELPERS);
            guestSession=directory(GuestHelperAssets.directory(work,"server-sessions").resolve(operation));
            Path outer=directory(GuestHelperAssets.directory(root,"state/server-session-runtime-operations").resolve(operation));logs=outer.resolve("logs");
            JSONObject selected;
            try {
                selectedReceiptSha=data.receiptIdentity().getString("sha256");
                JSONObject profile=new JSONObject(new String(read(helpers.resolve(helper).resolve("local-server.json"),65536),StandardCharsets.UTF_8));
                JSONObject contentPin=identity(content.receiptPath(),16L<<20);
                if(!content.receiptSha256().equals(contentPin.getString("sha256")))throw new IOException("Prepared content receipt differs from APK selection");
                selected=new JSONObject().put("formatVersion",1).put("scope","android-owned-auth-world-selection")
                    .put("source",content.serverSource()).put("sourceLockSha256",content.sourceLockSha256())
                    .put("compiledModules",content.compiledModulesIdentity()).put("originalBuild",pin(programs.packagePlan(),"provenance/server-build.json"))
                    .put("contentReceipt",contentPin).put("profile",identity(helpers.resolve(helper).resolve("local-server.json"),65536))
                    .put("setupReceipt",new JSONObject().put("bytes",Files.size(work.resolve("state/server-setup-complete.json"))).put("sha256",active.setupReceiptSha256))
                    .put("activeProofSha256",active.proofSha256).put("dataInputs",data.inputs()).put("dataReceipt",data.receiptIdentity())
                    .put("programs",new JSONObject().put("authserver",pin(programs.packagePlan(),"bin/authserver")).put("worldserver",pin(programs.packagePlan(),"bin/worldserver")));
                // Reading the profile here also checks that an object, rather
                // than an arbitrary text payload, is selected by the APK pin.
                if(profile.length()==0)throw new IOException("Sealed local profile is empty");
                privateFile(guestSession.resolve("selection.json"),(selected.toString()+"\n").getBytes(StandardCharsets.UTF_8));
                privateFile(guestSession.resolve("content-receipt.json"),read(content.receiptPath(),16<<20));
                // The owner's server settings; the guest admits only keys of the active generation that Esteria does not manage.
                byte[] settings;
                try{settings=ServerSettingsStore.sessionDocument(context);}catch(IOException unreadable){settings=null;}
                if(settings!=null)privateFile(guestSession.resolve(ServerSettingsStore.DOCUMENT),settings);
            }catch(JSONException error){throw new IOException("Cannot bind local server selection",error);}
            if(stopRequested(cancellation))throw new RuntimeWork.CancelledException();
            if(progress!=null)progress.update("server-session-starting","",0,-1);
            var command=new java.util.ArrayList<>(List.of("/usr/bin/python3","-B","-s","-E","/work/session-helpers/"+helper+"/server_session.py",
                    "--expected-version",version,"--operation-id",operation,"--service-operation-id",serviceOperation,"--instance-uuid",uuid,
                    "--installed-data-reader",data.installedDataReader(),"--data-recipe",data.dataRecipe()));
            var mounts=new java.util.ArrayList<>(List.of(new ProotLaunch.Mount(programs.current(),ServerProgramsSetup.guestMount()),
                    new ProotLaunch.Mount(content.current(),ServerContentSetup.guestMount()),new ProotLaunch.Mount(data.directory,"/esteria-data")));
            PreparedDataCachePin pin=null;
            ExclusiveFileLease cacheOwner=null;
            Path scratch=null;
            try {
                if(imported!=null){
                    try {
                        scratch=directory(GuestHelperAssets.directory(root,"server-data-work/server-data/cache-candidates").resolve(operation));
                        cacheOwner=ExclusiveFileLease.acquire(scratch.resolve("owner.lock"),"Data admission already owned");
                        pin=cacheSelection(helper,helpers,scratch,progress,()->stopRequested(cancellation)||!database.isAlive());
                    }catch(RuntimeWork.CancelledException | InvalidPreparedData stopped){throw stopped;}
                    catch(IOException unavailable){
                        if(stopRequested(cancellation))throw new RuntimeWork.CancelledException();
                        if(progress!=null)progress.update("server-session-cache-full-verification",unavailable.getMessage(),0,-1);
                    }
                }
                if(pin!=null){
                    mounts.add(new ProotLaunch.Mount(scratch,"/esteria-data-admission"));
                    command.addAll(List.of("--cache-bytes",Long.toString(pin.bytes),"--cache-sha256",pin.sha256));
                }
                data.requireUnchanged();
                if(stopRequested(cancellation))throw new RuntimeWork.CancelledException();
                process=ProotProcess.startInteractive(context,runtime.installer(),runtime.packagePlan(),work,outer,
                    command,admissionEnvironment,mounts,new WorldConsoleShutdown());
                try {
                    while(process.isAlive()) {
                        pollStartup(progress);
                        if(stopRequested(cancellation)||!database.isAlive()) {
                            stopping.set(true);state=State.STOPPING;
                            try{process.stop(Duration.ofSeconds(30));}catch(IOException error){remember(error);if(process.isAlive())continue;}
                        }
                        Path ready=guestSession.resolve("ready.json");
                        if(result==null&&Files.exists(ready,LinkOption.NOFOLLOW_LINKS)&&!stopping.get()) {
                            if(timing.expired(monotonicMillis()))throw new IOException("Local server readiness arrived after deadline; "+timing.diagnostic(monotonicMillis()));
                            JSONObject receipt=object(ready);ready(receipt,selected,operation,serviceOperation,uuid,version);
                            try{result=new Result(receipt,logs);}catch(JSONException error){throw new IOException(error);}
                            state=State.READY;startup.countDown();
                            if(progress!=null)progress.update("server-session-owned-listeners-ready","",1,1);
                        }
                        try{Thread.sleep(100);}catch(InterruptedException error){stopping.set(true);Thread.currentThread().interrupt();throw new IOException("Server session monitor interrupted",error);}
                    }
                    startupStatus(progress);
                    if(process.failure()!=null||process.wasForced()||process.exitCode()!=0)
                        throw new IOException("Local auth/world helper did not exit cleanly; "+timing.diagnostic(monotonicMillis()),process.failure());
                    stopped(object(guestSession.resolve("stopped.json")),operation,serviceOperation,uuid,version,active.proofSha256);
                }finally {
                    // Do not return/release the database lease while native cleanup
                    // remains active. This retained worker is the retry mechanism.
                    boolean interrupted=Thread.interrupted();
                    while(process.isAlive())try{process.stop(Duration.ofSeconds(30));}
                        catch(IOException error){remember(error);if(process.isAlive())try{Thread.sleep(100);}catch(InterruptedException again){interrupted=true;}}
                    if(interrupted)Thread.currentThread().interrupt();
                }
            } finally {
                try {
                    if(pin!=null&&Files.isRegularFile(scratch.resolve("stale"),LinkOption.NOFOLLOW_LINKS))
                        pin.retireIfCurrent(root,imported);
                } finally {
                    if(cacheOwner!=null)cacheOwner.close();
                    if(scratch!=null){
                        for(String name:List.of("cache.jsonl","stale","owner.lock"))Files.deleteIfExists(scratch.resolve(name));
                        try(var partials=Files.newDirectoryStream(scratch,".cache.jsonl-*")){
                            for(Path partial:partials)if(partial.getFileName().toString().matches("\\.cache\\.jsonl-[0-9a-f]{32}")&&
                                    Files.isRegularFile(partial,LinkOption.NOFOLLOW_LINKS))Files.deleteIfExists(partial);
                        }
                        // Keep an interrupted unknown partial for bounded diagnostics.
                        try{Files.delete(scratch);}catch(java.nio.file.DirectoryNotEmptyException partial){ }
                    }
                }
            }
        }
        private PreparedDataCachePin cacheSelection(String helper,Path helpers,Path scratch,RuntimeWork.Progress progress,
                RuntimeWork.Cancellation cancellation)throws IOException {
            if(!imported.owns(root.resolve("game/import.lock")))throw new IOException("Data admission import owner changed");
            PreparedDataCachePin.Selection selected;
            try{
                JSONObject receipt=data.receiptIdentity();
                selected=new PreparedDataCachePin.Selection(data.generation,receipt.getLong("bytes"),receipt.getString("sha256"),
                    data.dataRecipe(),data.installedDataReader(),identity(helpers.resolve(helper).resolve("prepared_data_cache.py"),131072).getString("sha256"));
            }catch(JSONException invalid){throw new IOException("Invalid data admission selection",invalid);}
            PreparedDataCachePin pin=PreparedDataCachePin.read(root,selected);
            if(pin==null){
                Path outer=directory(GuestHelperAssets.directory(root,"state/server-admission-cache-operations").resolve(operation));
                if(progress!=null)progress.update("server-session-data-full-verification","Private integrity index missing",0,-1);
                process=ProotProcess.start(context,runtime.installer(),runtime.packagePlan(),work,outer,
                    List.of("/usr/bin/python3","-B","-s","-E","/work/session-helpers/"+helper+"/prepared_data_cache.py",operation,selected.generation,selected.receiptSha256,
                        selected.installedReader,selected.helperGeneration),
                    admissionEnvironment,List.of(new ProotLaunch.Mount(data.directory,"/esteria-data"),
                        new ProotLaunch.Mount(scratch,"/esteria-data-admission")),null);
                timing.sealing(true);
                try {
                    while(process.isAlive()){
                        readProgress(ServerStartupTiming.ReadStage.SEAL,progress);
                        if(cancellation.isCancelled())throw new RuntimeWork.CancelledException();
                        try{Thread.sleep(100);}catch(InterruptedException error){Thread.currentThread().interrupt();throw new RuntimeWork.CancelledException();}
                    }
                }finally{
                    boolean interrupted=Thread.interrupted();
                    while(process.isAlive())try{process.stop(Duration.ofSeconds(5));}catch(IOException error){remember(error);}
                    timing.sealing(false);
                    if(interrupted)Thread.currentThread().interrupt();
                }
                data.requireUnchanged();
                if(!process.isAlive()&&process.exitCode()==65)
                    throw new InvalidPreparedData("Prepared world data differs from its receipt; repair world data");
                if(!process.isAlive()&&process.exitCode()==78){
                    String reason=lastCacheReason(process.logPaths().get("stderr"));
                    throw new IOException(reason);
                }
                pin=PreparedDataCachePin.fromCompletedSealer(root,selected,operation,imported,process);
                try{pin.publishForLater(root,operation);}
                catch(IOException unavailable){
                    if(progress!=null)progress.update("server-session-data-verified-for-this-start","Private index publication unavailable",0,-1);
                }
                return pin;
            }
            pin.copyForGuest(root,operation);
            return pin;
        }
        private static final class InvalidPreparedData extends IOException {
            InvalidPreparedData(String message){super(message);}
        }
        private static String lastCacheReason(Path stderr)throws IOException {
            // Diagnostics are from the selected sealer only. Read its bounded tail.
            try(var channel=java.nio.channels.FileChannel.open(stderr,StandardOpenOption.READ,LinkOption.NOFOLLOW_LINKS)){
                long size=channel.size();channel.position(Math.max(0,size-256));
                var buf=java.nio.ByteBuffer.allocate(256);while(buf.hasRemaining()&&channel.read(buf)>0){ }
                String[] lines=new String(buf.array(),0,buf.position(),StandardCharsets.UTF_8).trim().split("\n");
                String line=lines[lines.length-1];
                return line.startsWith("Prepared data cache unavailable: ")&&line.length()<=192?line:"Prepared data cache trial failed";
            }
        }
        private void readProgress(ServerStartupTiming.ReadStage stage,RuntimeWork.Progress progress)throws IOException {
            long now=monotonicMillis();
            if(now<nextReadPoll)return;
            nextReadPoll=now+1000;
            Path meter=guestSession.resolve(stage.id+"-io.json");
            if(Files.exists(meter,LinkOption.NOFOLLOW_LINKS)&&
                    ServerStartupStatus.acceptRead(object(meter),timing,now,operation,selectedReceiptSha,stage)&&progress!=null)
                progress.update("server-session-startup-progress",timing.diagnostic(now),0,-1);
        }
        private void pollStartup(RuntimeWork.Progress progress)throws IOException {
            // Readiness completes this latch once. The native process still reports
            // liveness and gets one terminal status read when the loop ends.
            if(startup.getCount()==0)return;
            readProgress(ServerStartupTiming.ReadStage.AUDIT,progress);
            startupStatus(progress);
        }
        private void startupStatus(RuntimeWork.Progress progress)throws IOException {
            Path status=guestSession.resolve("startup-status.json");
            if(!Files.exists(status,LinkOption.NOFOLLOW_LINKS))return;
            JSONObject value=object(status);
            if(ServerStartupStatus.accept(value,timing,monotonicMillis())&&progress!=null)
                progress.update("server-session-startup-progress",timing.diagnostic(monotonicMillis()),0,-1);
        }
        private static long monotonicMillis(){return TimeUnit.NANOSECONDS.toMillis(System.nanoTime());}
        private synchronized void remember(IOException error){if(failure==null)failure=error;else if(failure!=error&&failure.getSuppressed().length<15)failure.addSuppressed(error);}
        @Override public void close()throws IOException {close(Duration.ofSeconds(30));}
        /** Deadline failure retains process, worker, operation lock, providers
         * and the worker's database lease. Retry this exact owner later. */
        public void close(Duration timeout)throws IOException {
            background();if(timeout==null||timeout.isNegative()||timeout.compareTo(Duration.ofSeconds(30))>0)
                throw new IllegalArgumentException("Session close timeout must be zero to30seconds");
            stopping.set(true);
            try(ServiceOperationGuard.StopPermit permit=operations.stopWithin(timeout)) {
                if(state==State.CLOSED){if(failure!=null)throw failure;return;}
                if(worker!=null)try{if(!finished.await(permit.remaining().toNanos(),TimeUnit.NANOSECONDS))throw new IOException("Local server cleanup remains active; database and session leases retained");}
                    catch(InterruptedException error){Thread.currentThread().interrupt();throw new IOException("Local server close interrupted; owner retained",error);}
                if(process!=null&&process.isAlive())throw new IOException("Local server native owner remains active; leases retained");
                lease.close();state=State.CLOSED;OWNERS.remove(work,this);
                if(failure!=null)throw failure;
            }
        }
    }
    private static void ready(JSONObject receipt,JSONObject selected,String operation,String serviceOperation,String uuid,String version)throws IOException {
        common(receipt,"owned-local-auth-world-session-not-gameplay-qualified",operation,serviceOperation,uuid,version);
        try {
            for(String flag:List.of("ownedAuthListenerVerified","ownedWorldListenerVerified","liveSqlAuthenticated","authChallengeProcessed","worldChallengeVerified","worldConsoleLoopVerified"))
                if(!Boolean.TRUE.equals(receipt.get(flag)))throw new IOException("Incomplete owned server readiness");
            if(!selected.get("activeProofSha256").equals(receipt.get("activeProofSha256"))||
                    !selected.get("sourceLockSha256").equals(receipt.get("sourceLockSha256"))||
                    !ServerDataBinding.canonical(selected.getJSONObject("contentReceipt")).equals(ServerDataBinding.canonical(receipt.getJSONObject("contentReceipt")))||
                    !ServerDataBinding.canonical(selected.getJSONObject("dataReceipt")).equals(ServerDataBinding.canonical(receipt.getJSONObject("dataReceipt")))||
                    !receipt.getString("configGeneration").matches("[0-9a-f]{64}"))throw new IOException("Owned server readiness selection differs");
        }catch(JSONException error){throw new IOException("Invalid server readiness receipt",error);}
    }
    private static void stopped(JSONObject receipt,String operation,String serviceOperation,String uuid,String version,String activeProof)throws IOException {
        common(receipt,"owned-local-auth-world-stopped",operation,serviceOperation,uuid,version);
        try {
            if(!activeProof.equals(receipt.get("activeProofSha256"))||!"command".equals(receipt.get("stopReason"))||!Boolean.TRUE.equals(receipt.get("ownedChildrenStopped"))||
                    !Boolean.TRUE.equals(receipt.get("worldConsoleShutdownAcknowledged"))||!Boolean.TRUE.equals(receipt.get("authSourceSignalShutdownAcknowledged"))||
                    !Boolean.FALSE.equals(receipt.get("databaseStopped"))||!Boolean.FALSE.equals(receipt.get("databaseRemoved"))||!receipt.isNull("failureType"))
                throw new IOException("Auth/world source shutdown was not acknowledged");
        }catch(JSONException error){throw new IOException("Invalid server stop receipt",error);}
    }
    private static void common(JSONObject receipt,String scope,String operation,String serviceOperation,String uuid,String version)throws IOException {
        try {
            Object format=receipt.get("formatVersion");
            if((!(format instanceof Integer)&&!(format instanceof Long))||((Number)format).longValue()!=1||!scope.equals(receipt.get("scope"))||!operation.equals(receipt.get("operationId"))||
                    !serviceOperation.equals(receipt.get("serviceOperationId"))||!uuid.equals(receipt.get("mysqlUuid"))||!version.equals(receipt.get("mysqlVersion")))
                throw new IOException("Server session identity differs");
            for(String flag:List.of("characterPersistenceQualified","botAiQualified","androidRuntimeQualified","gameplayQualified"))
                if(!Boolean.FALSE.equals(receipt.get(flag)))throw new IOException("Unqualified server session scope differs");
        }catch(JSONException error){throw new IOException("Invalid server session identity",error);}
    }
    private static JSONObject pin(RuntimePackagePlan plan,String name)throws IOException {var value=plan.required.get(name);if(value==null)throw new IOException("Pinned server component missing");try{return new JSONObject().put("bytes",value.bytes).put("sha256",value.sha256);}catch(JSONException error){throw new IOException(error);}}
    private static JSONObject identity(Path path,long maximum)throws IOException {try {byte[] bytes=read(path,(int)maximum);return new JSONObject().put("bytes",bytes.length).put("sha256",hex(java.security.MessageDigest.getInstance("SHA-256").digest(bytes)));}catch(JSONException|java.security.NoSuchAlgorithmException error){throw new IOException(error);}}
    private static String hex(byte[] bytes){StringBuilder out=new StringBuilder(64);for(byte value:bytes)out.append(String.format(java.util.Locale.ROOT,"%02x",value&255));return out.toString();}
    private static JSONObject object(Path path)throws IOException {try{return new JSONObject(new String(read(path,16384),StandardCharsets.UTF_8));}catch(JSONException error){throw new IOException("Invalid private server receipt",error);}}
    private static byte[] read(Path path,int maximum)throws IOException {if(!Files.isRegularFile(path,LinkOption.NOFOLLOW_LINKS)||!path.toRealPath().equals(path)||Files.size(path)>maximum)throw new IOException("Invalid/bounded private server metadata required");try(var input=Files.newInputStream(path,LinkOption.NOFOLLOW_LINKS);var out=new ByteArrayOutputStream()){byte[] block=new byte[8192];for(int count;(count=input.read(block))!=-1;){if(out.size()+count>maximum)throw new IOException("Server metadata grew beyond bound");out.write(block,0,count);}return out.toByteArray();}}
    private static void privateFile(Path path,byte[] bytes)throws IOException {try(var out=Files.newByteChannel(path,java.util.EnumSet.of(StandardOpenOption.CREATE_NEW,StandardOpenOption.WRITE),PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------")))){java.nio.ByteBuffer data=java.nio.ByteBuffer.wrap(bytes);while(data.hasRemaining())out.write(data);}}
    private static Path directory(Path path)throws IOException{return Files.createDirectory(path,PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------")));}
    private static void background(){if(Looper.myLooper()==Looper.getMainLooper())throw new IllegalStateException("Server session lifecycle must run off the UI thread");}
}
