package io.github.russianranger.esteria;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.app.ActivityManager;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.pm.ServiceInfo;
import android.net.Uri;
import android.os.Binder;
import android.os.Build;
import android.os.IBinder;
import android.os.Debug;
import android.os.PowerManager;
import android.os.Handler;
import android.os.Looper;
import android.annotation.SuppressLint;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Properties;
import java.util.UUID;
import java.util.Iterator;
import org.json.JSONObject;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;
import io.github.russianranger.esteria.core.diagnostics.SupportBundle;
import io.github.russianranger.esteria.core.diagnostics.SupportLogSelection;
import io.github.russianranger.esteria.core.runtime.process.ProcessUsageSnapshot;
import io.github.russianranger.esteria.core.importer.GameDataImporter;
import io.github.russianranger.esteria.core.importer.ImportedClientView;
import io.github.russianranger.esteria.core.importer.LinkedClient;
import io.github.russianranger.esteria.core.importer.StockClientCompatibility;
import io.github.russianranger.esteria.core.content.ContentProfile;
import io.github.russianranger.esteria.core.importer.ContentPackageLayout;
import io.github.russianranger.esteria.core.runtime.install.RuntimeInstaller;
import io.github.russianranger.esteria.core.runtime.install.RuntimeWork;
import io.github.russianranger.esteria.core.runtime.install.RuntimeReadPolicy;
import io.github.russianranger.esteria.core.runtime.install.PreparationSpeed;
import io.github.russianranger.esteria.core.runtime.install.RuntimeStorageMaintenance;
import io.github.russianranger.esteria.runtime.StockWinePrefixRepair;
import io.github.russianranger.esteria.runtime.RuntimeSetup;
import io.github.russianranger.esteria.runtime.ServerRuntimeSetup;
import io.github.russianranger.esteria.runtime.ServerProgramsSetup;
import io.github.russianranger.esteria.runtime.ServerExtractorsSetup;
import io.github.russianranger.esteria.runtime.ServerContentSetup;
import io.github.russianranger.esteria.runtime.ServerInstallationSetup;
import io.github.russianranger.esteria.runtime.GuestBridgeSetup;
import io.github.russianranger.esteria.runtime.ProotProcess;
import io.github.russianranger.esteria.runtime.ClientRuntimeSetup;
import io.github.russianranger.esteria.runtime.ClientLaunchSetup;
import io.github.russianranger.esteria.runtime.ControllerAddOnsSetup;
import io.github.russianranger.esteria.companion.CompanionHub;
import io.github.russianranger.esteria.core.companion.CompanionLink;
import io.github.russianranger.esteria.runtime.EsteriaProfileSetup;
import io.github.russianranger.esteria.runtime.EsteriaServer;
import io.github.russianranger.esteria.core.diagnostics.FailureCauses;
import io.github.russianranger.esteria.core.server.ServerLoad;
import io.github.russianranger.esteria.runtime.BuiltServerSetup;
import io.github.russianranger.esteria.runtime.ServerVersions;
import io.github.russianranger.esteria.runtime.CharacterBackups;
import io.github.russianranger.esteria.runtime.ServerPackage;
import io.github.russianranger.esteria.runtime.ServerRecipes;
import io.github.russianranger.esteria.runtime.ServerDatabaseService;
import io.github.russianranger.esteria.runtime.ShaderToolsSetup;
import io.github.russianranger.esteria.runtime.ShaderSetup;
import io.github.russianranger.esteria.runtime.TurnipSetup;
import io.github.russianranger.esteria.runtime.TurnipReadinessProbe;
import io.github.russianranger.esteria.runtime.ServerDataToolsSetup;
import io.github.russianranger.esteria.runtime.LocalServerSession;
import io.github.russianranger.esteria.runtime.LocalWorldSetup;
import io.github.russianranger.esteria.runtime.StockClientSetup;
import io.github.russianranger.esteria.runtime.GameSession;
import io.github.russianranger.esteria.runtime.SessionThermalDiagnostics;
import io.github.russianranger.esteria.presentation.GamePresentationPanel;
import java.time.Duration;

/** Foreground owner of large import jobs. Runtime launch remains gated until qualified binaries exist. */
public final class SessionService extends Service {
    static final String IMPORT = "io.github.russianranger.esteria.IMPORT";
    /** Reads a client folder in place (for example on an SD card) instead of copying it. */
    static final String LINK_CLIENT = "io.github.russianranger.esteria.LINK_CLIENT";
    static final String CANCEL = "io.github.russianranger.esteria.CANCEL";
    static final String EXPORT = "io.github.russianranger.esteria.EXPORT";
    static final String START = "io.github.russianranger.esteria.START";
    static final String PREPARE_RUNTIME = "io.github.russianranger.esteria.PREPARE_RUNTIME";
    static final String PREPARE_SERVER_RUNTIME = "io.github.russianranger.esteria.PREPARE_SERVER_RUNTIME";
    static final String PREPARE_WORLD = "io.github.russianranger.esteria.PREPARE_WORLD";
    static final String REPAIR_COMPONENT = "repairComponent";
    static final String WORLD_LOCALE = "worldLocale";
    static final String SCAN_STORAGE = "io.github.russianranger.esteria.SCAN_STORAGE";
    static final String TRIM_STORAGE = "io.github.russianranger.esteria.TRIM_STORAGE";
    static final String FORCE_STOP = "io.github.russianranger.esteria.FORCE_STOP";
    static final String ACCEPT_UI = "io.github.russianranger.esteria.ACCEPT_UI";
    static final String KEEP_UI = "io.github.russianranger.esteria.KEEP_UI";
    static final String SWITCH_PROFILE = "io.github.russianranger.esteria.SWITCH_PROFILE";
    /** Named profiles (AzeRRothMulti): create from a template, rename, remove an empty one, export or import a template file. */
    static final String CREATE_PROFILE = "io.github.russianranger.esteria.CREATE_PROFILE";
    static final String RENAME_PROFILE = "io.github.russianranger.esteria.RENAME_PROFILE";
    static final String REMOVE_PROFILE = "io.github.russianranger.esteria.REMOVE_PROFILE";
    static final String EXPORT_PROFILE_TEMPLATE = "io.github.russianranger.esteria.EXPORT_PROFILE_TEMPLATE";
    static final String IMPORT_PROFILE_TEMPLATE = "io.github.russianranger.esteria.IMPORT_PROFILE_TEMPLATE";
    /** The active profile's client goes to another profile (PROFILE_ID) that has none, which then becomes active. */
    static final String MOVE_CLIENT = "io.github.russianranger.esteria.MOVE_CLIENT";
    static final String PROFILE_NAME = "profileName";
    static final String PROFILE_FAMILY = "profileFamily";
    static final String ESTERIA_MAPS = "io.github.russianranger.esteria.ESTERIA_MAPS";
    static final String ESTERIA_SERVER_TEST = "io.github.russianranger.esteria.ESTERIA_SERVER_TEST";
    /** On-device server builds (AzeRRothMulti): import or export a build kit, build, or start a build over. */
    static final String BUILD_KIT_IMPORT = "io.github.russianranger.esteria.BUILD_KIT_IMPORT";
    static final String BUILD_KIT_EXPORT = "io.github.russianranger.esteria.BUILD_KIT_EXPORT";
    static final String BUILD_SERVER = "io.github.russianranger.esteria.BUILD_SERVER";
    static final String BUILD_RESET = "io.github.russianranger.esteria.BUILD_RESET";
    static final String BUILD_DEPLOY = "io.github.russianranger.esteria.BUILD_DEPLOY";
    static final String BUILD_USE_BUNDLED = "io.github.russianranger.esteria.BUILD_USE_BUNDLED";
    static final String BUILD_MEASURE = "io.github.russianranger.esteria.BUILD_MEASURE";
    /** Back to the version of the server the profile ran before, while its database can still go there. */
    static final String BUILD_GO_BACK = "io.github.russianranger.esteria.BUILD_GO_BACK";
    /** BUILD_SERVER without a kit: the version of the active profile's server to build from its stored source. */
    static final String SOURCE_REPOSITORY = "sourceRepository", SOURCE_COMMIT = "sourceCommit";
    /** BUILD_SERVER: the active profile uses the build as soon as it is finished. */
    static final String USE_WHEN_BUILT = "useWhenBuilt";
    /** The source of a profile that has no server yet (SOURCE_REPOSITORY, SOURCE_COMMIT). */
    static final String CHOOSE_SOURCE = "io.github.russianranger.esteria.CHOOSE_SOURCE";
    /** Fetch the downloads a kit's source declares and no imported kit carries (KIT_ID), each checked against the declared hash. */
    static final String BUILD_DOWNLOADS = "io.github.russianranger.esteria.BUILD_DOWNLOADS";
    /** Options → Server sources (Phase 3): store a chosen source archive in the vault; re-hash every stored source. */
    static final String SOURCE_IMPORT = "io.github.russianranger.esteria.SOURCE_IMPORT";
    static final String SOURCE_VERIFY = "io.github.russianranger.esteria.SOURCE_VERIFY";
    /** A GitHub source plan (JSON, SourcePlan): download its archives; keep it waiting for imports; forget it. */
    static final String SOURCE_GITHUB = "io.github.russianranger.esteria.SOURCE_GITHUB";
    static final String SOURCE_PLAN_SAVE = "io.github.russianranger.esteria.SOURCE_PLAN_SAVE";
    static final String SOURCE_PLAN_REMOVE = "io.github.russianranger.esteria.SOURCE_PLAN_REMOVE";
    static final String SOURCE_PLAN = "sourcePlan";
    /** Several plans at once: a server and the modules its recipe adds from repositories of their own. */
    static final String SOURCE_PLANS = "sourcePlans";
    /** Accounts and characters (Options → Backups): make, restore, export, import or delete one backup. */
    static final String BACKUP_NOW = "io.github.russianranger.esteria.BACKUP_NOW";
    static final String BACKUP_RESTORE = "io.github.russianranger.esteria.BACKUP_RESTORE";
    static final String BACKUP_EXPORT = "io.github.russianranger.esteria.BACKUP_EXPORT";
    static final String BACKUP_IMPORT = "io.github.russianranger.esteria.BACKUP_IMPORT";
    static final String BACKUP_DELETE = "io.github.russianranger.esteria.BACKUP_DELETE";
    static final String BACKUP_ID = "backupId";
    /** Server recipes (Options → Server recipes): import a recipe file, or forget an imported one. */
    static final String RECIPE_IMPORT = "io.github.russianranger.esteria.RECIPE_IMPORT";
    static final String RECIPE_REMOVE = "io.github.russianranger.esteria.RECIPE_REMOVE";
    static final String RECIPE_ID = "recipeId";
    /** Which client the active profile plays with (CLIENT_KIND: a kind its recipe offers). */
    static final String CHOOSE_CLIENT = "io.github.russianranger.esteria.CHOOSE_CLIENT";
    /** The owner allows the linked folder's own client program; its digest, as shown, comes along. */
    static final String ALLOW_CLIENT = "io.github.russianranger.esteria.ALLOW_CLIENT", CLIENT_DIGEST = "clientDigest";
    static final String CLIENT_KIND = "clientKind";
    /** Builds of this app's own client that came as a ZIP: store one, play with it (or with the app's own, without an id), remove one. */
    static final String CLIENT_PACKAGE_IMPORT = "io.github.russianranger.esteria.CLIENT_PACKAGE_IMPORT";
    static final String CLIENT_PACKAGE_USE = "io.github.russianranger.esteria.CLIENT_PACKAGE_USE";
    static final String CLIENT_PACKAGE_REMOVE = "io.github.russianranger.esteria.CLIENT_PACKAGE_REMOVE";
    /** The package's SHA-256, as it was shown when its owner allowed it. */
    static final String CLIENT_PACKAGE = "clientPackage";
    /** How much of the device the active profile's servers may take (LOAD_LEVEL: a level, or ServerLoad.AUTOMATIC). */
    static final String SERVER_LOAD = "io.github.russianranger.esteria.SERVER_LOAD", LOAD_LEVEL = "loadLevel";
    static final String KIT_ID = "kitId";
    static final String PROFILE_ID = "profileId";
    static final String MAP_SOURCE = "mapSource";
    static final String UI_REVIEW_DIGEST = "uiReviewDigest";
    private static final String CHANNEL = "esteria-session";
    private static final int NOTIFICATION = 1001, BUILD_RESULT_NOTIFICATION = 1002;
    /** A finished or failed server build or measurement: heard and seen even when the screen is off. */
    private static final String RESULT_CHANNEL = "azm-build-results";
    final class LocalBinder extends Binder { SessionService service() { return SessionService.this; } }
    private final IBinder binder = new LocalBinder();
    private final ExecutorService worker = Executors.newSingleThreadExecutor();
    private final ExecutorService supportWorker = Executors.newSingleThreadExecutor();
    private final AtomicBoolean exporting = new AtomicBoolean();
    private final AtomicBoolean cancelled = new AtomicBoolean();
    private final AtomicBoolean busy = new AtomicBoolean();
    private final Handler main = new Handler(Looper.getMainLooper());
    private boolean destroyed;
    private int latestStartId;
    private volatile String status = "Open Setup to import your build 12340 client folder or ZIP.";
    private volatile String supportStatus="";
    private volatile String storageStatus="No storage scan has run. The client in use, saves and resumable world work are retained.";
    private volatile boolean storageCanTrim;
    private volatile String operationIdForLog="none";
    private volatile long operationBeganNanos;
    private String lastLoggedPreparationPhase="";
    private static final java.util.Set<String> RUNTIME_FILE_PHASES=new java.util.HashSet<>(java.util.Arrays.asList("extract-runtime","verify-runtime","runtime-file-prepared"));
    private final java.util.Set<String> loggedRuntimeFilePhases=java.util.Collections.synchronizedSet(new java.util.HashSet<>());
    private volatile SafTreeSource activeFolderSource;
    private volatile ImportDiagnostics lastImport;
    private volatile ImportIoController activeImportIo;
    private volatile ImportIoController activePreparationIo;
    private volatile WorldPreparationDiagnostics lastPreparation;
    private volatile String supportLogRecoveryReason="";
    private volatile int supportLogRejected;
    private volatile int lastMemoryTrimLevel = -1;
    private volatile long lastMemoryTrimAt;
    // Ephemeral decisions are never restored as approval after service/process recreation.
    private volatile ClientLaunchSetup.UiReview pendingUiReview;
    // The worker retains this handle across every failure until all setup
    // children and their data/import leases have confirmed cleanup.
    private volatile LocalWorldSetup.Handle worldSetup;
    private volatile StockClientSetup.Handle stockSetup;
    private volatile LocalWorldSetup.Result preparedWorld;
    private volatile TurnipReadinessProbe.Handle graphicsProbe;
    private volatile Map<String,String> graphicsProbeFacts=Map.of("turnip.probe.result","not-attempted");
    private volatile String activeAction;
    private volatile GameSession.Handle game;
    private volatile io.github.russianranger.esteria.core.profile.ProfileStore profiles;
    private volatile io.github.russianranger.esteria.core.profile.ServerProfile activeProfile=
        io.github.russianranger.esteria.core.profile.ServerProfile.STOCK;
    /** The active named profile (slot, name); activeProfile is its server template. */
    private volatile io.github.russianranger.esteria.core.profile.ProfileRegistry.Profile activeNamed;
    private volatile String profileStatus="";
    private volatile GamePresentationPanel.SessionEvents gameEvents;
    private volatile boolean lastRecoveryRequired,lastClientExitAcknowledged;
    // Bounded fixed-path metadata survives service recreation and APK updates.
    // No log content, account, configuration or environment is persisted here.
    private final Map<String,Path> selectedLogs=new LinkedHashMap<>();
    private String selectedLogsEncoded="";
    private PowerManager.WakeLock operationWake;
    private long wakeRenewAfter;
    private final Runnable wakeHeartbeat=new Runnable(){public void run(){
        if(busy.get()){keepAwake();main.postDelayed(this,60*1000L);}
    }};
    private Path root;
    // Real folder of the current linked client, or null for an imported copy. Kept for the
    // media receiver so an SD card removal never needs a disk read on the main thread.
    private volatile Path linkedClientRoot;
    // How the active profile's client files are present, for the launcher's realm line.
    private volatile String clientFiles="";
    private final BroadcastReceiver mediaRemoval = new BroadcastReceiver() {
        @Override public void onReceive(Context context, Intent intent) { linkedStorageRemoved(intent); }
    };
    private boolean mediaReceiverRegistered;
    String status() {
        ImportIoController io = activeImportIo == null ? activePreparationIo : activeImportIo;
        String current = io == null ? status : status + "\n" + io.statusHint();
        String support=supportStatus;return support.isEmpty()?current:current+"\n"+support;
    }
    boolean busy() { return busy.get(); }
    io.github.russianranger.esteria.core.profile.ServerProfile activeProfile() { return activeProfile; }
    io.github.russianranger.esteria.core.profile.ProfileRegistry.Profile activeNamedProfile() { return activeNamed; }
    /** The named profiles as stored (the service adopted older storage when it started). */
    java.util.List<io.github.russianranger.esteria.core.profile.ProfileRegistry.Profile> namedProfiles() {
        io.github.russianranger.esteria.core.profile.ProfileStore store=profiles;
        if(store==null)return java.util.Collections.emptyList();
        try{return store.registry().list();}catch(IOException unreadable){return java.util.Collections.emptyList();}
    }
    /**
     * True when an inactive profile has a client of its own (parked), so another cannot be given to it. The empty
     * client store a profile parks when it was active without a client (folders only) is not one.
     */
    boolean profileHasClient(String slot) {
        io.github.russianranger.esteria.core.profile.ProfileStore store=profiles;
        try{return store!=null&&store.parkedHasFiles(slot,"game");}catch(IOException unreadable){return true;}
    }
    /** True when the profile keeps files (its live state while active, its parked folder otherwise). */
    boolean profileHasFiles(String slot) {
        io.github.russianranger.esteria.core.profile.ProfileStore store=profiles;
        try{return store!=null&&store.hasFiles(slot);}catch(IOException unreadable){return true;}
    }
    /** "linked folder", "imported" or "no client yet" for the active profile; empty before storage is read. */
    String clientFiles() { return clientFiles; }
    String profileStatus() { return profileStatus; }
    boolean profileSwitchAvailable(){return !busy.get()&&!exporting.get()&&game==null&&worldSetup==null&&stockSetup==null&&graphicsProbe==null;}
    boolean supportExportAvailable(){return !exporting.get()&&!(busy.get()&&(EXPORT.equals(activeAction)||isStorageAction(activeAction)||isProfileMove(activeAction)));}
    String storageStatus(){return storageStatus;}
    boolean storageMaintenanceAvailable(){return !busy.get()&&!exporting.get()&&game==null&&worldSetup==null&&stockSetup==null&&graphicsProbe==null;}
    boolean storageTrimAvailable(){return storageMaintenanceAvailable()&&storageCanTrim;}
    ClientLaunchSetup.UiReview uiReview() { return pendingUiReview; }
    GameSession.Handle game() { return game; }
    GamePresentationPanel.SessionEvents presentationEvents() { return gameEvents; }
    boolean forceStopAvailable() { GameSession.Handle owner=game;return owner!=null&&owner.needsForceStop(); }
    @Override public IBinder onBind(Intent intent) { return binder; }
    @Override public void onCreate() {
        super.onCreate();
        try {
            root = getFilesDir().getCanonicalFile().toPath();
            // Finish an interrupted profile switch before anything reads or creates profile state.
            profiles=new io.github.russianranger.esteria.core.profile.ProfileStore(root);
            activeNamed=profiles.activeProfile();
            activeProfile=activeNamed.template();
            settleServerVersion();
            ContentProfile.select(activeProfile.id);
            Files.createDirectories(root.resolve("state/logs"));
            lastImport = new ImportDiagnostics(root.resolve("state/import-last.properties"));
            lastPreparation = new WorldPreparationDiagnostics(root.resolve("state/world-preparation-last.properties"));
            storageStatus=getSharedPreferences("storage-maintenance",MODE_PRIVATE).getString("summary",storageStatus);
            try {
                String saved=getSharedPreferences("session",MODE_PRIVATE).getString("ownedSupportLogs","");
                SupportLogSelection.Recovery recovery=SupportLogSelection.recoverPreference(root,saved);
                selectedLogs.putAll(recovery.logs);selectedLogsEncoded=SupportLogSelection.encode(root,recovery.logs);
                recordLogRecovery(recovery);
                if(!saved.equals(SupportLogSelection.encodePreference(root,recovery.logs)))persistLogSelection(recovery.logs);
            }catch(IOException|RuntimeException invalid){log("Retained support-log selection is invalid; private files were excluded");}
            Path currentClient;
            if (getSharedPreferences("session", MODE_PRIVATE).getBoolean("interrupted", false)) {
                String action = getSharedPreferences("session", MODE_PRIVATE).getString("operationAction", "");
                status = START.equals(action)||ESTERIA_SERVER_TEST.equals(action)?interruptedSession(getSharedPreferences("session", MODE_PRIVATE).getLong("operationBegan",0))
                        :isRuntimeSetup(action) ? setupPaused(action, true)
                        : "Previous operation was interrupted. Select the same folder or archive to resume where source metadata permits. Existing game data remains active.";
            }
            else if ((currentClient = new GameDataImporter(root.resolve("game")).resolveCurrent()) != null)
                status = LinkedClient.forData(currentClient) != null ? "Client folder linked in place. Start your local realm, or open Setup for preparation."
                        : "Client imported. Start your local realm, or open Setup for preparation.";
            refreshLinkedClient();
            lastRecoveryRequired=getSharedPreferences("session",MODE_PRIVATE).getBoolean("lastRecoveryRequired",false);
            lastClientExitAcknowledged=getSharedPreferences("session",MODE_PRIVATE).getBoolean("lastClientExitAcknowledged",false);
        } catch (IOException e) { status = "Storage unavailable: " + e.getMessage(); }
        NotificationManager manager = getSystemService(NotificationManager.class);
        manager.createNotificationChannel(new NotificationChannel(CHANNEL, "Local game and imports", NotificationManager.IMPORTANCE_LOW));
        NotificationChannel results=new NotificationChannel(RESULT_CHANNEL,"Server build results",NotificationManager.IMPORTANCE_HIGH);
        results.setDescription("When a server build or worker measurement finishes or stops");
        manager.createNotificationChannel(results);
        PowerManager power=getSystemService(PowerManager.class);
        if(power!=null){operationWake=power.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK,BuildConfig.APPLICATION_ID+":local-operation");operationWake.setReferenceCounted(false);}
        registerMediaRemoval();
    }
    /** System media broadcasts; a removed card stops work that reads a linked client folder. */
    private void registerMediaRemoval() {
        IntentFilter filter=new IntentFilter();
        filter.addAction(Intent.ACTION_MEDIA_EJECT);filter.addAction(Intent.ACTION_MEDIA_UNMOUNTED);
        filter.addAction(Intent.ACTION_MEDIA_BAD_REMOVAL);filter.addAction(Intent.ACTION_MEDIA_REMOVED);
        filter.addDataScheme("file");
        if(Build.VERSION.SDK_INT>=33)registerReceiver(mediaRemoval,filter,Context.RECEIVER_NOT_EXPORTED);
        else registerReceiver(mediaRemoval,filter);
        mediaReceiverRegistered=true;
    }
    private void linkedStorageRemoved(Intent intent) {
        Path linked=linkedClientRoot;
        if(linked==null||!LinkedClientFolders.onVolume(linked,intent.getData()))return;
        String action=activeAction;
        log("Linked client storage removed action="+intent.getAction()+" busy="+busy.get()+" activeAction="+action);
        // Only work that reads the client stops; exports and storage checks finish normally.
        if(busy.get()&&(LINK_CLIENT.equals(action)||START.equals(action)||PREPARE_WORLD.equals(action))) {
            log("Operation cancellation requested id="+operationIdForLog+" reason=linked-storage-removed action="+activeAction);
            requestCancellation();
            status="The storage that holds your linked client folder was removed. Stopping at a safe point; your saves are kept. Insert it again before you continue.";
        } else status="The storage that holds your linked client folder was removed. Insert it again before you start or prepare.";
    }
    /** Re-reads the current client generation; returns it (null when nothing is imported or linked). */
    private Path refreshLinkedClient() {
        try {
            Path current=new GameDataImporter(root.resolve("game")).resolveCurrent();
            LinkedClient linked=current==null?null:LinkedClient.forData(current);
            linkedClientRoot=linked==null?null:linked.root;
            clientFiles=current==null?"no client yet":linked!=null?"linked folder":"imported";
            return current;
        } catch(IOException|RuntimeException unreadable) {
            linkedClientRoot=null;clientFiles="client unreadable";
            log("Current client record unreadable: "+unreadable.getMessage());return null;
        }
    }
    @SuppressLint("ApplySharedPref") // The recovery marker must be durable before touching imported data.
    @Override public int onStartCommand(Intent intent, int flags, int startId) {
        latestStartId = startId;
        if (intent == null) { stopSelf(startId); return START_NOT_STICKY; }
        if(FORCE_STOP.equals(intent.getAction())) {
            GameSession.Handle owner=game;
            if(owner!=null)try{owner.requestForceStop();status="Force stop requested. The session will require recovery checks.";}
                catch(IOException error){status=error.getMessage();}
            return START_NOT_STICKY;
        }
        if (CANCEL.equals(intent.getAction())) {
            if (busy.get()) { log("Operation cancellation requested id="+operationIdForLog+" reason=user-stop action="+activeAction);requestCancellation(); status = "Stopping at a safe point…"; }
            else stopSelf(startId);
            return START_NOT_STICKY;
        }
        // A repeated startForegroundService call still requires a foreground response.
        foreground("Preparing "+BuildConfig.APP_NAME,busy.get()?activeAction:intent.getAction());
        if(EXPORT.equals(intent.getAction())&&busy.get()) {
            if(isStorageAction(activeAction)){supportStatus="Storage maintenance is active; export support after it finishes.";return START_NOT_STICKY;}
            if(isProfileMove(activeAction)){supportStatus="Profiles are switching; export support once that finishes.";return START_NOT_STICKY;}
            if(!EXPORT.equals(activeAction)&&exporting.compareAndSet(false,true))supportWorker.execute(()->{
                try{exportBundle(intent.getData());}catch(Exception error){supportStatus="Support export failed: "+error.getMessage();log(supportStatus);}
                finally{exporting.set(false);}
            });
            return START_NOT_STICKY;
        }
        if (!busy.compareAndSet(false, true)) {log("Operation ignored while busy id="+operationIdForLog+" active="+activeAction+" requested="+intent.getAction());return START_NOT_STICKY;}
        activeAction=intent.getAction();
        if(!EXPORT.equals(activeAction))supportStatus="";
        cancelled.set(false);
        keepAwake();
        main.removeCallbacks(wakeHeartbeat);main.postDelayed(wakeHeartbeat,60*1000L);
        String operationId = UUID.randomUUID().toString();
        operationIdForLog=operationId;operationBeganNanos=System.nanoTime();lastLoggedPreparationPhase="";loggedRuntimeFilePhases.clear();
        log("Operation began id="+operationId+" action="+activeAction);
        getSharedPreferences("session", MODE_PRIVATE).edit().putString("operation", operationId)
                .putString("operationAction", intent.getAction()).putLong("operationBegan", System.currentTimeMillis()).putBoolean("interrupted", true).commit();
        boolean buildAction=BUILD_SERVER.equals(activeAction)||BUILD_MEASURE.equals(activeAction);
        if(buildAction){main.removeCallbacks(buildNotification);main.postDelayed(buildNotification,3000);}
        worker.execute(() -> {
            boolean fatalFailure = false, succeeded = false;
            try {
                if (root == null) throw new IOException("App storage is unavailable");
                refreshLinkedClient();
                try { runOperation(intent); succeeded = true; } finally { refreshLinkedClient(); }
            } catch (ClientLaunchSetup.ReviewRequired review) {
                pendingUiReview=review.review;
                status="Review the imported UI changes below. Your current UI and saved variables are retained.";
                log("UI review pending digest="+review.review.digest+" currentChanges="+review.review.currentChanges
                        +" candidateChanges="+review.review.candidateChanges+" conflicts="+review.review.conflicts);
            } catch (RuntimeWork.MemoryPressureException e) {
                status=e.getMessage();log(status);
            } catch (WorldPreparationDiagnostics.MemoryPause e) {
                status=e.getMessage();log(status);
            } catch (RuntimeWork.CancelledException e) {
                status = setupPaused(intent.getAction(), false);
                log("Runtime setup paused");
            } catch (GameDataImporter.ImportCancelledException e) {
                boolean importing=IMPORT.equals(intent.getAction())||LINK_CLIENT.equals(intent.getAction());
                status = e instanceof GameDataImporter.ImportMemoryPressureException ? (importing ? e.getMessage() : "World preparation paused because Android memory is low. Completed work and saves are retained; retry after memory recovers.")
                        : LINK_CLIENT.equals(intent.getAction()) ? "Folder check paused. Link the same folder again to continue; files already checked are not read again and existing game data is unchanged."
                        : IMPORT.equals(intent.getAction()) ? "Import paused. Select the same folder or archive to resume where source metadata permits; existing game data is unchanged." : setupPaused(intent.getAction(),false);
                log("Import paused");
            } catch (Exception e) {
                if(EXPORT.equals(intent.getAction()))supportStatus="";
                String plain=cancelled.get()&&!(e instanceof SessionEnded)?null:plainReason(e);
                status = plain!=null ? plain : START.equals(intent.getAction())?(lastRecoveryRequired?"The local session stopped with recovery checks required. Export the support bundle for details."
                        :"Local startup or shutdown did not complete normally: "+e.getMessage()+". Export the support bundle for details.")
                        :cancelled.get() ? "Operation cancelled. Existing game data remains active."
                        : e instanceof LinkedClient.Unavailable ? e.getMessage()
                        : e.getClass().getSimpleName() + ": " + e.getMessage();
                log(status + ImportDiagnostics.failure(e));
            } catch (Error fatal) {
                // An uncaught Java OOM is not orderly completion; keep recovery state.
                fatalFailure = true;
                throw fatal;
            } finally {
                if(buildAction){main.removeCallbacks(buildNotification);buildFinished(BUILD_MEASURE.equals(intent.getAction()),succeeded,cancelled.get());}
                readinessAt=0;
                log("Operation worker finished id="+operationId+" action="+intent.getAction()+" cancelled="+cancelled.get()
                    +" fatal="+fatalFailure+" elapsedSeconds="+java.util.concurrent.TimeUnit.NANOSECONDS.toSeconds(System.nanoTime()-operationBeganNanos));
                // Serialize completion with onStartCommand. Publishing idle before stopSelf
                // could otherwise cancel a newly queued import. A replaced service instance
                // may own a newer recovery marker; never clear that instance's operation.
                final boolean retainRecoveryMarker = fatalFailure;
                main.post(new Runnable(){public void run(){
                    if(exporting.get()){main.postDelayed(this,200);return;}
                    if (!retainRecoveryMarker && operationId.equals(getSharedPreferences("session", MODE_PRIVATE).getString("operation", "")))
                        getSharedPreferences("session", MODE_PRIVATE).edit().putBoolean("interrupted", false).commit();
                    if (!destroyed) { stopForeground(STOP_FOREGROUND_REMOVE); stopSelf(latestStartId); }
                    main.removeCallbacks(wakeHeartbeat);releaseWake();
                    busy.set(false);
                }});
            }
        });
        return START_NOT_STICKY;
    }
    /** A session that ended by itself, in words for its owner; the exception's cause keeps the rest for the log. */
    private static final class SessionEnded extends IOException {
        SessionEnded(String message,Throwable cause){super(message,cause);}
    }
    /** What a failure says when its message is already meant for the owner; null for every other. */
    private static String plainReason(Throwable error) {
        return error instanceof SessionEnded||error instanceof EsteriaServer.Failure||error instanceof EsteriaServer.Undone
            ||error instanceof io.github.russianranger.esteria.serverbuild.ServerBuild.Failed?error.getMessage():null;
    }
    /** The status after Android ended the app during a session: when it was for memory, the servers get a lighter load, once. */
    private String interruptedSession(long began) {
        String checked="The next start checks the database and files first; export a support bundle if it fails.";
        if(activeProfile.isStock()||activeProfile.missing())return "The previous local session was interrupted. "+checked;
        long at=ProcessExitDiagnostics.memoryKillSince(this,began);
        if(at<=0)return "The previous local session was interrupted. "+checked;
        String what="Android closed "+BuildConfig.APP_NAME+" during play because memory ran short";
        return what+"; the last minutes of play may be missing. "+(at>EsteriaServer.load(this,root).judged?lighterLoad(what,at)+" ":"")+checked;
    }
    /** After Android ended something for memory: the next start asks for less, unless its owner chose the load. One sentence. */
    private String lighterLoad(String reason,long at) {
        try {
            long memory=EsteriaServer.deviceMemory(this);
            boolean possible=EsteriaServer.loadMatters(root),lower=ServerLoad.lighter(root,memory,reason,at,possible);
            ServerLoad now=ServerLoad.read(root,memory);
            log("Server load after a memory stop lowered="+lower+" possible="+possible+" level="+now.level()+" automatic="+now.automatic()+" steps="+now.steps());
            if(lower)return "The next start gives the server a lighter load: "+ServerLoad.label(now.level())+" ("+ServerLoad.meaning(now.level())+"). Options → Server load changes it.";
            return !possible?"This server has no computer players, wandering bots or auctions to turn down; close other apps before you start."
                :now.automatic()?"The server already has the least load; close other apps before you start."
                :"You chose the server load "+ServerLoad.label(now.level())+" yourself; a lighter one asks for less memory (Options → Server load).";
        } catch(IOException unwritable) {
            log("Server load not changed: "+unwritable.getMessage());
            return "Close other apps, or choose a lighter server load (Options → Server load).";
        }
    }
    /** Why a recipe profile's session ended by itself, in words for its owner; null when nothing known is to say. */
    private String sessionEnding(GameSession.Handle owner) {
        if(activeProfile.isStock())return null;
        EsteriaServer.Failure server=owner.serverFailure();
        if(server!=null)return serverEnding(server);
        if(!owner.savedAtEnd())return "The world server did not finish saving before it ended; the last minutes of play may be missing. Export the support bundle (Tools) for the details.";
        if(owner.clientKilled()) {
            String what="Android ended the game, as it does when memory runs short";
            return what+". "+lighterLoad(what,System.currentTimeMillis());
        }
        if(owner.windowsClient()&&!owner.clientExitAcknowledged()) {
            String why=owner.windowsClientFailure();
            if(!why.isEmpty())return "The server's own client ended early: "+why+". The server saved and stopped normally. "
                +(owner.windowsClientCrashed()?"The client's own report is in the support bundle (Tools).":"The support bundle (Tools) has the details.");
        }
        return null;
    }
    private String serverEnding(EsteriaServer.Failure server) {
        if(server.cause==null)return server.getMessage()+". Export the support bundle (Tools) for the details.";
        if(!FailureCauses.MEMORY.equals(server.cause.id))return server.getMessage();
        return server.cause.text+". "+lighterLoad(server.cause.text,System.currentTimeMillis());
    }
    private void chooseServerLoad(int level) throws IOException {
        if(activeProfile.isStock())throw new IOException("Only a server profile has a server load");
        long memory=EsteriaServer.deviceMemory(this);
        ServerLoad.choose(root,level,memory);
        ServerLoad now=ServerLoad.read(root,memory);
        refreshReadiness();
        log("Server load chosen level="+(level==ServerLoad.AUTOMATIC?"automatic":Integer.toString(level))+" now="+now.level());
        status="Server load: "+(now.automatic()?"automatic, now ":"")+ServerLoad.label(now.level())+" ("+ServerLoad.meaning(now.level())+"). It applies from the next start.";
    }
    private void runOperation(Intent intent)throws Exception {
        namesChanged=true;
        String action=intent.getAction();
        if(!isRuntimeSetup(action)){dispatchOperation(intent);return;}
        runPreparation(action,()->dispatchOperation(intent));
    }
    /** App-side verification read limit while a session starts; see runPreparation. */
    static final long SESSION_START_BYTES_PER_SECOND=512L<<20;
    private interface PreparationOperation {void run()throws Exception;}
    private void runPreparation(String action,PreparationOperation operation)throws Exception {
        if(activePreparationIo!=null){operation.run();return;}
        WorldPreparationDiagnostics diagnostics=new WorldPreparationDiagnostics(root.resolve("state/world-preparation-last.properties"));
        diagnostics.begin(action);lastPreparation=diagnostics;
        ImportIoController io=null;
        try{
            PreparationSpeed speed=preparationSpeed();
            // Session start re-verifies bounded, already prepared providers while the
            // player waits; it reads at the session limit. Android memory pressure
            // still slows it to 2 MiB/s or pauses it, and guest helpers keep the
            // selected speed. Long imports and preparation keep the selected limit.
            boolean sessionStart=START.equals(action);
            long appBytesPerSecond=sessionStart?Math.max(speed.bytesPerSecond,SESSION_START_BYTES_PER_SECOND):speed.bytesPerSecond;
            ImportIoController installed=new ImportIoController(this,diagnostics,sessionStart?"Session start":"Preparation",speed,appBytesPerSecond);io=installed;activePreparationIo=installed;
            log("Preparation policy id="+operationIdForLog+" speed="+speed.id+" bytesPerSecond="+appBytesPerSecond
                +" guestBytesPerSecond="+speed.bytesPerSecond+" nativeWorkers=1");
            try(RuntimeReadPolicy.Scope scope=RuntimeReadPolicy.install((path,offset,count)->installed.readObserved(path,offset,count,cancelled::get),speed)){operation.run();}
            diagnostics.finish("complete",null);
        }catch(ClientLaunchSetup.ReviewRequired review){diagnostics.finish("review-required",null);throw review;}
        catch(Exception failure){
            diagnostics.failed(failure);Map<String,String> observed=diagnostics.facts();
            log("Preparation stopped id="+operationIdForLog+" result="+observed.get("preparation.last.result")
                +" phase="+observed.get("preparation.last.phase")+" availableBytes="+observed.get("preparation.last.ioMemoryAvailableBytes")
                +" pressure="+observed.get("preparation.last.ioPressureLevel")+" trim="+observed.get("preparation.last.ioTrimLevel")
                +" trimAt="+observed.get("preparation.last.ioTrimAtEpochMs")+" heapUsed="+observed.get("preparation.last.javaHeapUsedBytes"));
            throw failure;
        }
        finally{if(io!=null)io.recordFinal();activePreparationIo=null;}
    }
    private void dispatchOperation(Intent intent)throws Exception {
                if (IMPORT.equals(intent.getAction())) importData(intent);
                else if (LINK_CLIENT.equals(intent.getAction())) linkClient(intent);
                else if (EXPORT.equals(intent.getAction())) exportBundle(intent.getData());
                else if (START.equals(intent.getAction())&&!activeProfile.isStock()) startEsteriaGame(intent.getStringExtra(WORLD_LOCALE));
                else if (START.equals(intent.getAction())) startLocalGame(intent.getStringExtra(WORLD_LOCALE));
                else if (PREPARE_WORLD.equals(intent.getAction())&&!activeProfile.isStock()) prepareEsteria(intent.getStringExtra(WORLD_LOCALE));
                else if (PREPARE_RUNTIME.equals(intent.getAction())) prepareRuntime();
                else if (PREPARE_SERVER_RUNTIME.equals(intent.getAction())) prepareServerRuntime();
                else if (PREPARE_WORLD.equals(intent.getAction())) {
                    String locale=intent.getStringExtra(WORLD_LOCALE);
                    String repair=intent.getStringExtra(REPAIR_COMPONENT);
                    if(repair==null){
                        inspectStockClient(locale,true);
                        prepareStockRuntime(locale);prepareServerRuntime();prepareWorld(locale);
                    } else {
                        LocalWorldSetup.Component selected;
                        try{selected=LocalWorldSetup.Component.valueOf(repair);}
                        catch(IllegalArgumentException invalid){throw new IOException("Choose a named local component to repair",invalid);}
                        if(selected==LocalWorldSetup.Component.CLIENT_RUNTIME) {
                            if(StockWinePrefixRepair.runIfRequired(
                                    this,root,this::preparationProgress,cancelled::get)) {
                                status="Wine prefix repaired and verified.";
                                log("Owned stock Wine prefix repair completed");
                            } else {inspectStockClient(locale,true);prepareStockRuntime(locale);}
                        }
                        else if(selected==LocalWorldSetup.Component.SERVER_RUNTIME)prepareServerRuntime();
                        else worldOperation(locale,selected,false);
                    }
                }
                else if (SCAN_STORAGE.equals(intent.getAction())) maintainStorage(false);
                else if (TRIM_STORAGE.equals(intent.getAction())) maintainStorage(true);
                else if (ACCEPT_UI.equals(intent.getAction())) acceptUiReview(intent.getStringExtra(UI_REVIEW_DIGEST));
                else if (KEEP_UI.equals(intent.getAction())) keepCurrentUi(intent.getStringExtra(UI_REVIEW_DIGEST));
                else if (SWITCH_PROFILE.equals(intent.getAction())) switchProfile(intent.getStringExtra(PROFILE_ID));
                else if (CREATE_PROFILE.equals(intent.getAction())) createProfile(intent.getStringExtra(PROFILE_NAME),intent.getStringExtra(PROFILE_FAMILY));
                else if (RENAME_PROFILE.equals(intent.getAction())) renameProfile(intent.getStringExtra(PROFILE_ID),intent.getStringExtra(PROFILE_NAME));
                else if (REMOVE_PROFILE.equals(intent.getAction())) removeProfile(intent.getStringExtra(PROFILE_ID));
                else if (EXPORT_PROFILE_TEMPLATE.equals(intent.getAction())) exportProfileTemplate(intent.getStringExtra(PROFILE_ID),intent.getData());
                else if (IMPORT_PROFILE_TEMPLATE.equals(intent.getAction())) importProfileTemplate(intent.getData(),intent.getStringExtra(PROFILE_NAME));
                else if (MOVE_CLIENT.equals(intent.getAction())) moveClient(intent.getStringExtra(PROFILE_ID));
                else if (ESTERIA_MAPS.equals(intent.getAction())) installEsteriaMaps(intent.getStringExtra(MAP_SOURCE),intent.getData(),intent.getStringExtra(WORLD_LOCALE));
                else if (ESTERIA_SERVER_TEST.equals(intent.getAction())) testEsteriaServers();
                else if (BUILD_KIT_IMPORT.equals(intent.getAction())) importBuildKit(intent.getStringExtra(KIT_ID),intent.getData());
                else if (BUILD_KIT_EXPORT.equals(intent.getAction())) exportBuildKit(intent.getStringExtra(KIT_ID),intent.getData());
                else if (BUILD_SERVER.equals(intent.getAction())) buildServer(intent.getStringExtra(KIT_ID),intent.getStringExtra(SOURCE_REPOSITORY),
                    intent.getStringExtra(SOURCE_COMMIT),intent.getBooleanExtra(USE_WHEN_BUILT,false));
                else if (BUILD_GO_BACK.equals(intent.getAction())) goBack();
                else if (BUILD_DOWNLOADS.equals(intent.getAction())) fetchDeclaredDownloads(intent.getStringExtra(KIT_ID));
                else if (CHOOSE_SOURCE.equals(intent.getAction())) chooseSource(intent.getStringExtra(SOURCE_REPOSITORY),intent.getStringExtra(SOURCE_COMMIT));
                else if (BUILD_RESET.equals(intent.getAction())) resetBuild(intent.getStringExtra(KIT_ID));
                else if (BUILD_DEPLOY.equals(intent.getAction())) deployBuild(intent.getStringExtra(KIT_ID));
                else if (BUILD_USE_BUNDLED.equals(intent.getAction())) useBundledServer();
                else if (BUILD_MEASURE.equals(intent.getAction())) measureWorkers(intent.getStringExtra(KIT_ID));
                else if (SOURCE_IMPORT.equals(intent.getAction())) importSource(intent.getData());
                else if (SOURCE_VERIFY.equals(intent.getAction())) verifySources();
                else if (SOURCE_GITHUB.equals(intent.getAction())) downloadSources(intent);
                else if (SOURCE_PLAN_SAVE.equals(intent.getAction())) saveSourcePlans(intent.getStringArrayExtra(SOURCE_PLANS));
                else if (SOURCE_PLAN_REMOVE.equals(intent.getAction())) removeSourcePlan(intent.getStringExtra(SOURCE_PLAN));
                else if (BACKUP_NOW.equals(intent.getAction())) backUpNow();
                else if (BACKUP_RESTORE.equals(intent.getAction())) restoreBackup(intent.getStringExtra(BACKUP_ID));
                else if (BACKUP_EXPORT.equals(intent.getAction())) exportBackup(intent.getStringExtra(BACKUP_ID),intent.getData());
                else if (BACKUP_IMPORT.equals(intent.getAction())) importBackup(intent.getData());
                else if (BACKUP_DELETE.equals(intent.getAction())) deleteBackup(intent.getStringExtra(BACKUP_ID));
                else if (RECIPE_IMPORT.equals(intent.getAction())) importRecipe(intent.getData());
                else if (RECIPE_REMOVE.equals(intent.getAction())) removeRecipe(intent.getStringExtra(RECIPE_ID));
                else if (CHOOSE_CLIENT.equals(intent.getAction())) chooseClient(intent.getStringExtra(CLIENT_KIND));
                else if (ALLOW_CLIENT.equals(intent.getAction())) allowClient(intent.getStringExtra(CLIENT_DIGEST));
                else if (CLIENT_PACKAGE_IMPORT.equals(intent.getAction())) importClientPackage(intent.getData());
                else if (CLIENT_PACKAGE_USE.equals(intent.getAction())) useClientPackage(intent.getStringExtra(CLIENT_PACKAGE));
                else if (CLIENT_PACKAGE_REMOVE.equals(intent.getAction())) removeClientPackage(intent.getStringExtra(CLIENT_PACKAGE));
                else if (SERVER_LOAD.equals(intent.getAction())) chooseServerLoad(intent.getIntExtra(LOAD_LEVEL,ServerLoad.AUTOMATIC));
                else throw new IOException("Unknown operation");
    }
    private void preparationProgress(String phase,String path,long completed,long total){
        WorldPreparationDiagnostics diagnostics=lastPreparation;
        if(diagnostics!=null){diagnostics.phase(phase,path);diagnostics.memory();}
        LocalWorldSetup.Handle owner=worldSetup;
        if(owner!=null){rememberLogs(owner.diagnosticLogs());if(diagnostics!=null)owner.diagnosticUsage().forEach(diagnostics::child);}
        ImportIoController io=activePreparationIo;
        if(io!=null&&io.pressureLevel()>=2){if(diagnostics!=null)diagnostics.checkpoint();throw new WorldPreparationDiagnostics.MemoryPause();}
        // Per-file runtime phases alternate for every runtime file; the first of each is enough
        // and keeps the bounded log tail for what happens next.
        if(!phase.equals(lastLoggedPreparationPhase)&&(!RUNTIME_FILE_PHASES.contains(phase)||loggedRuntimeFilePhases.add(phase))){
            lastLoggedPreparationPhase=phase;
            log("Preparation phase id="+operationIdForLog+" phase="+phase+" elapsedSeconds="
                +java.util.concurrent.TimeUnit.NANOSECONDS.toSeconds(System.nanoTime()-operationBeganNanos));
        }
        String label=preparationLabel(phase);
        status=label+"…"+(path==null||path.isEmpty()?"":"\n"+path);
    }
    private PreparationSpeed preparationSpeed(){
        try{return PreparationSpeed.fromId(getSharedPreferences("preparation",MODE_PRIVATE).getString("speed",PreparationSpeed.DEFAULT.id));}
        catch(IllegalArgumentException invalid){return PreparationSpeed.DEFAULT;}
    }
    private static String preparationLabel(String phase){
        if(phase.equals("client-prefix-preserved"))return "Existing Wine prefix preserved. Checking runtime providers";
        if(phase.equals("client-prefix-display"))return "Starting private display for Wine repair";
        if(phase.equals("client-prefix-wineboot"))return "Repairing Wine system files";
        if(phase.equals("client-prefix-services"))return "Waiting for Wine services to finish";
        if(phase.equals("client-prefix-verify"))return "Checking the repaired Wine prefix";
        if(phase.equals("server-data-integrity-index"))return "World data · sealing the private integrity index so the first start skips a full re-read";
        if(phase.startsWith("server-data")){
            if(phase.contains("resumed-reviewed-v8-work")||phase.contains("resumed-reviewed-v9-work")||phase.contains("migrated-reviewed-v9-generation"))return "Continuing compatible work from the previous version";
            if(phase.contains("output-hashing")||phase.contains("output-verifying")||phase.contains("format-preflight"))return "World data · checking generated files";
            if(phase.contains("final-assembly"))return "World data · assembling validated output";
            if(phase.contains("reused-"))return "Reusing completed world data · "+phase.substring(phase.indexOf("reused-")+7).replace('-',' ');
            if(phase.contains("mmaps")||phase.contains("navigation"))return "World data · navigation meshes";
            if(phase.contains("vmap4_assembler")||phase.contains("assembled-collision"))return "World data · assembling collision models";
            if(phase.contains("vmap4_extractor")||phase.contains("raw-collision"))return "World data · extracting collision models";
            if(phase.contains("map_extractor")||phase.contains("maps-dbc-cameras"))return "World data · maps, DBC and cameras";
            if(phase.contains("hash")||phase.contains("provider"))return "World data · checking source files";
            if(phase.contains("format"))return "World data · checking generated files";
            return "World data · "+phase.substring("server-data".length()).replaceFirst("^-","").replace('-',' ');
        }
        return phase.startsWith("shader")?"Preparing graphics data":"Preparing local components";
    }
    private static String storageSize(long bytes){
        if(bytes<1024)return bytes+" bytes";
        return String.format(java.util.Locale.ROOT,bytes>=(1L<<30)?"%.1f GiB":"%.1f MiB",bytes/(double)(bytes>=(1L<<30)?1L<<30:1L<<20));
    }
    private static boolean isStorageAction(String action){return SCAN_STORAGE.equals(action)||TRIM_STORAGE.equals(action);}
    /**
     * Operations that rename profile folders. Nothing else may read the profile's paths meanwhile: a reader that
     * creates a missing folder (the client store, say) between parking and restoring would stop the switch.
     */
    private static boolean isProfileMove(String action){return SWITCH_PROFILE.equals(action)||MOVE_CLIENT.equals(action);}
    private void requireMaintenanceIdle()throws IOException {
        if(!isStorageAction(activeAction)||game!=null||worldSetup!=null||stockSetup!=null||graphicsProbe!=null||exporting.get())
            throw new IOException("Stop the local game or preparation and allow cleanup to finish before storage maintenance");
    }
    private Map<String,String> expectedRuntimeGenerations()throws IOException {
        Map<String,String> expected=new LinkedHashMap<>();
        expected.put("wine-arm64",new RuntimeSetup(this,root).generation());
        if(BuildConfig.SERVER_RUNTIME_PACKAGED)expected.put("server-arm64",new ServerRuntimeSetup(this,root).generation());
        if(BuildConfig.SERVER_PROGRAMS_PACKAGED)expected.put("server-programs-arm64",new ServerProgramsSetup(this,root).generation());
        if(BuildConfig.SERVER_CONTENT_PACKAGED)expected.put("server-content-arm64",new ServerContentSetup(this,root).generation());
        if(BuildConfig.SERVER_EXTRACTORS_PACKAGED)expected.put("server-extractors-arm64",new ServerExtractorsSetup(this,root).generation());
        if(BuildConfig.SERVER_DATA_TOOLS_PACKAGED)expected.put("server-data-tools-arm64",new ServerDataToolsSetup(this,root).packagePlan().generation);
        if(BuildConfig.GUEST_BRIDGES_PACKAGED)expected.put("guest-bridges-arm64",new GuestBridgeSetup(this,root).generation());
        if(BuildConfig.CLIENT_RUNTIME_PACKAGED)expected.put("client-arm64",new ClientRuntimeSetup(this,root).generation());
        if(BuildConfig.SHADER_TOOLS_PACKAGED)expected.put("shader-tools-arm64",new ShaderToolsSetup(this,root).generation());
        if(BuildConfig.TURNIP_PACKAGED)expected.put("turnip-arm64",new TurnipSetup(this,root).generation());
        return expected;
    }
    private void maintainStorage(boolean trim)throws IOException {
        requireMaintenanceIdle();storageCanTrim=false;
        status=trim?"Removing obsolete runtime files…":"Checking reclaimable runtime storage…";
        Map<String,String> expected=expectedRuntimeGenerations();
        RuntimeStorageMaintenance.Report report=trim
            ?RuntimeStorageMaintenance.trim(root,expected,this::requireMaintenanceIdle,cancelled::get,(phase,path,completed,total)->{
                keepAwake();status="Removing obsolete runtime files…\n"+mib(completed)+" MiB removed";
            })
            :RuntimeStorageMaintenance.scan(root,expected,this::requireMaintenanceIdle,cancelled::get);
        // Earlier client copies: an import replaced by a linked folder, a newer import, or the
        // unselected source of a stock selection. The client in use and its overlay bases stay.
        if(trim)status="Removing unused client copies…";
        GameDataImporter clients=new GameDataImporter(root.resolve("game"));
        GameDataImporter.Unused copies=trim?clients.removeUnusedGenerations(cancelled::get):clients.unusedGenerations(cancelled::get);
        refreshLinkedClient();
        storageCanTrim=!trim&&(report.reclaimableBytes>0||!copies.generations.isEmpty());
        storageStatus=trim?"Removed "+storageSize(report.removedBytes)+" of obsolete runtime files and "+storageSize(copies.reclaimableBytes)
                +" from "+copies.generations.size()+" unused client "+(copies.generations.size()==1?"copy.":"copies.")
            :"Reclaimable runtime files: "+storageSize(report.reclaimableBytes)+". Unused client copies: "+copies.generations.size()
                +" ("+storageSize(copies.reclaimableBytes)+"). Select Trim obsolete files to remove them.";
        storageStatus+=" The client in use (imported or linked), its folder, saves, current runtime and resumable imports and world work are retained."
            +" A removed client copy can be imported again. Sizes count file bytes; allocated space may differ.";
        getSharedPreferences("storage-maintenance",MODE_PRIVATE).edit().putString("summary",storageStatus).apply();
        status=trim?"Storage cleanup finished.":"Storage check finished.";
        log("Storage maintenance id="+operationIdForLog+" trim="+trim+" reclaimableBytes="+report.reclaimableBytes
            +" removedBytes="+report.removedBytes+" obsoleteGenerations="+report.obsoleteGenerations+" cachedArchives="+report.cachedArchives
            +" unknownItemsPreserved="+report.unknownItemsPreserved+" removedItems="+report.removedItems
            +" unusedClientCopies="+copies.generations.size()+" unusedClientBytes="+copies.reclaimableBytes);
    }
    private void importData(Intent intent) throws Exception {
        Uri uri = intent.getData();
        if (uri == null) throw new IOException("No source selected");
        GameDataImporter.ImportKind kind = intent.getBooleanExtra("overlay", false)
                ? GameDataImporter.ImportKind.CONTENT_OVERLAY : GameDataImporter.ImportKind.BASE_CLIENT;
        boolean folder = intent.getBooleanExtra("folder", false);
        ImportDiagnostics diagnostics = new ImportDiagnostics(root.resolve("state/import-last.properties"));
        lastImport = diagnostics;
        diagnostics.begin(folder ? "folder" : "zip", kind.name(), uri.getAuthority(), uri.toString(),
                folder ? "folder display name pending cancellable inventory" : "ZIP document; client root pending inspection");
        log("Import started " + diagnostics.context());
        pendingUiReview=null;
        try {
        ImportIoController io = new ImportIoController(this, diagnostics);
        activeImportIo = io;
        GameDataImporter importer = new GameDataImporter(root.resolve("game"), io.governor());
        GameDataImporter.Result result;
        if (folder) {
            status = "Reading selected folder…";
            diagnostics.phase("folder-enumeration", "not-yet-detected", "");
            try (SafTreeSource source = new SafTreeSource(getContentResolver(), uri, cancelled, (files, directories, reliableTimes) -> {
                    SafTreeSource current = activeFolderSource;
                    if (current != null && current.selectedRootName() != null) diagnostics.selectedRoot(current.selectedRootName());
                    diagnostics.memory();
                    status = "Reading folder: " + files + " files, " + directories + " folders"
                            + (reliableTimes ? "" : "\nThis provider omits modification times; interrupted imports must start a new copy."); }, io.governor(), io)) {
                activeFolderSource = source;
                result = importer.importSource(source, kind, importListener(diagnostics, source), cancelled::get);
            } finally { activeFolderSource = null; }
        } else {
            diagnostics.phase("zip-document-copy", "not-yet-detected", "");
            Path archive = UriStager.stage(getContentResolver(), uri, root.resolve("imports"), cancelled,
                    (copied, total) -> { diagnostics.memory(); status = "Copying archive: " + mib(copied) + (total >= 0 ? " / " + mib(total) : "") + " MiB"; }, io.governor(), io);
            result = importer.importZip(archive, kind, importListener(diagnostics, null), cancelled::get);
            // Delete only the temporary ZIP after the importer has published a complete generation.
            Files.deleteIfExists(archive);
        }
        diagnostics.phase("stock-compatibility");
        StockClientCompatibility.Report imported = inspectStockClient(getSharedPreferences("world",MODE_PRIVATE).getString("locale","enUS"),false);
        recordClientFit(activeProfile.isStock() ? imported : null);
        status = "Import complete: " + result.copiedFiles + " copied, " + result.reusedFiles + " resumed.\n"
            + (activeProfile.isStock() && !imported.fits() ? clientMisfitText(imported) + "\n\n" : "") + imported.toText();
        diagnostics.finish("complete", null);
        log("Import complete generation=" + result.generation + " copied=" + result.copiedFiles + " reused=" + result.reusedFiles);
        } catch (GameDataImporter.ImportCancelledException paused) {
            diagnostics.finish(paused instanceof GameDataImporter.ImportMemoryPressureException ? "paused-memory" : "paused", paused);
            log("Import paused " + diagnostics.context()); throw paused;
        } catch (Exception failure) {
            diagnostics.finish("failed", failure); log("Import failed " + diagnostics.context()); throw failure;
        } finally {
            ImportIoController io = activeImportIo;
            if (io != null) io.recordFinal();
            activeImportIo = null;
        }
    }
    /**
     * Links a client folder in place: every file is read once to verify and fingerprint it, nothing
     * is copied and nothing is written to the folder. The previous client stays current until the
     * check completes; an interrupted check resumes without re-reading files already checked.
     */
    private void linkClient(Intent intent) throws Exception {
        Uri uri = intent.getData();
        if (uri == null) throw new IOException("No folder selected");
        ImportDiagnostics diagnostics = new ImportDiagnostics(root.resolve("state/import-last.properties"));
        lastImport = diagnostics;
        diagnostics.begin("linked-folder", GameDataImporter.ImportKind.BASE_CLIENT.name(), uri.getAuthority(), uri.toString(),
                "linked folder; client root pending inspection");
        log("Client folder link started " + diagnostics.context());
        pendingUiReview=null;
        try {
            LinkedClientFolders.Location location = LinkedClientFolders.resolve(this, uri);
            diagnostics.selectedRoot("linked folder on " + location.volume);
            // A link copies nothing, so it reads at the selected preparation speed (Fast: 64 MiB/s, about
            // 19 minutes for a 70 GB client) instead of the 8 MiB/s copy pace; memory pressure still slows or pauses it.
            ImportIoController io = new ImportIoController(this, diagnostics, "Client folder check", preparationSpeed().bytesPerSecond);
            activeImportIo = io;
            GameDataImporter importer = new GameDataImporter(root.resolve("game"), io.governor());
            status = "Checking the client folder on " + location.volume + "…\nNothing is copied. Each file is read once to verify it.";
            GameDataImporter.Result result = importer.linkFolder(location.folder, location.volume,
                    progressListener(diagnostics, null, "Checking"), cancelled::get);
            refreshLinkedClient();
            diagnostics.phase("stock-compatibility");
            String content;
            if(!activeProfile.isStock()){ content="This is the "+activeProfile.label+" profile's client; the stock content check does not apply."; recordClientFit(null); }
            else {
                // The link is complete either way; the stock check describes it and Setup's step 2 says whether it fits.
                try {
                    StockClientCompatibility.Report report=inspectStockClient(getSharedPreferences("world",MODE_PRIVATE).getString("locale","enUS"),false);
                    recordClientFit(report);
                    content=(report.fits()?"":clientMisfitText(report)+"\n\n")+report.toText();
                }
                catch(IOException unreadable){ content="Stock content check could not complete: "+unreadable.getMessage(); }
            }
            status = "Client folder linked on " + location.volume + ": " + result.reusedFiles + " files checked in place, nothing copied."
                + "\nKeep the card inserted while you prepare and play.\n" + content;
            diagnostics.finish("complete", null);
            log("Client folder linked generation=" + result.generation + " files=" + result.reusedFiles + " volume=" + location.volume);
        } catch (GameDataImporter.ImportCancelledException paused) {
            diagnostics.finish(paused instanceof GameDataImporter.ImportMemoryPressureException ? "paused-memory" : "paused", paused);
            log("Client folder link paused " + diagnostics.context()); throw paused;
        } catch (Exception failure) {
            diagnostics.finish("failed", failure); log("Client folder link failed " + diagnostics.context()); throw failure;
        } finally {
            ImportIoController io = activeImportIo;
            if (io != null) io.recordFinal();
            activeImportIo = null;
        }
    }
    private GameDataImporter.ProgressListener importListener(ImportDiagnostics diagnostics, SafTreeSource source) {
        return progressListener(diagnostics, source, "Importing");
    }
    private GameDataImporter.ProgressListener progressListener(ImportDiagnostics diagnostics, SafTreeSource source, String verb) {
        return new GameDataImporter.ProgressListener() {
            private long reportedAt;
            @Override public void onProgress(String path, long bytes, long total, int count, int files) {
                diagnostics.memory();
                long now = System.nanoTime();
                if (count != files && now - reportedAt < 200_000_000L) return;
                reportedAt = now;
                status = importProgress(verb, path, bytes, total, count, files)
                    + (source == null || source.hasReliableFileTimes() ? "" : "\nResume is unavailable for this source because some files have no modification time.");
            }
            @Override public void onDiagnostic(String phase, String detectedRoot, String path) {
                if (source != null && source.selectedRootName() != null) diagnostics.selectedRoot(source.selectedRootName());
                diagnostics.phase(phase, detectedRoot, path);
            }
            @Override public void onNote(String phase, String note) {
                log("Client " + verb.toLowerCase(java.util.Locale.ROOT) + " note phase=" + phase + ": " + note);
                // The layout summary outlives the log, which keeps only its recent tail in a bundle.
                if (phase.equals("link-summary")) rememberClientLayout(note);
            }
        };
    }
    private static final int CLIENT_LAYOUT_BYTES = 8192;
    private void rememberClientLayout(String summary) {
        try {
            Path state = Files.createDirectories(root.resolve("state")), partial = state.resolve(".client-layout.txt.partial");
            byte[] bytes = summary.getBytes(StandardCharsets.UTF_8);
            Files.write(partial, java.util.Arrays.copyOf(bytes, Math.min(bytes.length, CLIENT_LAYOUT_BYTES)));
            Files.move(partial, state.resolve("client-layout.txt"), java.nio.file.StandardCopyOption.REPLACE_EXISTING, java.nio.file.StandardCopyOption.ATOMIC_MOVE);
        } catch (IOException | RuntimeException unavailable) { log("Client layout summary not kept: " + unavailable.getMessage()); }
    }
    private String clientLayout() {
        try {
            Path summary = root.resolve("state/client-layout.txt");
            if (!Files.isRegularFile(summary, java.nio.file.LinkOption.NOFOLLOW_LINKS) || Files.size(summary) > CLIENT_LAYOUT_BYTES) return null;
            return new String(Files.readAllBytes(summary), StandardCharsets.UTF_8);
        } catch (IOException unavailable) { return null; }
    }
    private void startLocalGame(String locale) throws Exception {
        clearSelectedLogs("game.");
        Path currentClient=new GameDataImporter(root.resolve("game")).resolveCurrent();
        if (currentClient == null) throw new IOException("Import a build 12340 client first");
        // Before any server starts: a linked folder must be present and unchanged.
        ImportedClientView.of(currentClient).requireAvailable(cancelled::get);
        if(!BuildConfig.PROOT_PACKAGED||!BuildConfig.CLIENT_RUNTIME_PACKAGED||!BuildConfig.GUEST_BRIDGES_PACKAGED||
                !BuildConfig.TURNIP_PACKAGED||!BuildConfig.SERVER_RUNTIME_PACKAGED||!BuildConfig.SERVER_PROGRAMS_PACKAGED||
                !BuildConfig.SERVER_CONTENT_PACKAGED||!BuildConfig.SERVER_DATA_TOOLS_PACKAGED||!BuildConfig.SHADER_TOOLS_PACKAGED)
            throw new IOException("This build does not include the complete local game profile");
        if(locale==null)locale=getSharedPreferences("world",MODE_PRIVATE).getString("locale",null);
        if(locale==null)throw new IOException("Select the imported client language before starting");
        String selectedLocale=locale;
        runPreparation(START,()->{selectPreparedWorld(selectedLocale);});
        if(cancelled.get())throw new RuntimeWork.CancelledException();
        LocalWorldSetup.Result setup=preparedWorld;
        if(setup==null)throw new IOException("Local world setup did not complete");
        GameSession.Handle owner=GameSession.begin(this,root,setup,new ClientRuntimeSetup(this,root),new GuestBridgeSetup(this,root),
            new TurnipSetup(this,root),sessionEvents());
        playGame(owner);
    }
    /** The presentation relay and the session callbacks both profiles' sessions report to. */
    private GameSession.Events sessionEvents() {
        GamePresentationPanel.SessionEvents relay=new GamePresentationPanel.SessionEvents(code->{
            cancelled.set(true);status="A local session component stopped. Export the support bundle after shutdown.";log("Game component failure="+code);
        });
        gameEvents=relay;
        return new GameSession.Events(){
            public void frameSize(int width,int height){relay.frameSize(width,height);}
            public void failed(String code){relay.failed(code);}
            public void clientExited(int exitCode,boolean forced){cancelled.set(true);log("Client process exited code="+exitCode+" forced="+forced+" saveQualified=false");}
        };
    }
    /** Starts a game owner, keeps it while the client runs, and closes it; shared by both profiles. */
    private void playGame(GameSession.Handle owner) throws Exception {
        // A record still marked live belongs to a session that never reached cleanup (for example a
        // low-memory kill); keep it as the interrupted session before this one starts writing.
        android.content.SharedPreferences sessionRecord=getSharedPreferences("session",MODE_PRIVATE);
        String unfinished=sessionRecord.getString("liveSessionMemory",null);
        if(unfinished!=null)sessionRecord.edit().putString("interruptedSessionMemory",unfinished).remove("liveSessionMemory").commit();
        SessionThermalDiagnostics thermal = new SessionThermalDiagnostics(this);
        // Server startup has its own sampler, so the client window keeps its own 3 s early readings.
        SessionThermalDiagnostics startupMemory = new SessionThermalDiagnostics(this);
        Map<String,String> windowFacts = new LinkedHashMap<>();
        game=owner;gameSessionActive=true;lastRecoveryRequired=false;lastClientExitAcknowledged=false;
        Throwable operationFailure=null;
        // Four memory readings a second for the whole session, kept if the app is killed before it ends
        // (v47 and v48 were killed for low memory with 5.5 and 9 GiB available at the last regular reading).
        io.github.russianranger.esteria.runtime.SessionMemoryFlight flight=io.github.russianranger.esteria.runtime.SessionMemoryFlight.begin(this);
        try {
            // A new owner rechecks actual payload integrity; keep reads paced,
            // cancellable and observed without extending the scope into play.
            // Memory is read every 3 s while the database and servers start and written
            // synchronously, so a low-memory kill before the client starts still leaves a reading.
            java.util.concurrent.ScheduledExecutorService startupWatch=java.util.concurrent.Executors.newSingleThreadScheduledExecutor(task->{
                Thread thread=new Thread(task,"esteria-startup-memory");thread.setDaemon(true);return thread;});
            startupWatch.scheduleWithFixedDelay(()->{
                try{if(startupMemory.sampleIfDue())persistLiveMemory(startupMemory,"startup");}
                catch(RuntimeException unavailable){/* Diagnostics never affect the session. */}
            },0,3,java.util.concurrent.TimeUnit.SECONDS);
            try {
                runPreparation(START,()->{owner.start((phase,path,completed,total)->{
                    keepAwake();rememberLogs(owner.diagnosticLogs());preparationProgress(phase,path,completed,total);
                    boolean layout=phase.equals("client-view-layout");
                    status=(phase.startsWith("shaders-session")?"Verifying prepared shaders…":phase.contains("database")?"Starting the local database…":phase.startsWith("server")?"Starting local services…"
                        :owner.windowsClient()?"Starting the server's own client…":"Starting the reconstructed client…")
                        +(path==null||path.isEmpty()||layout?"":"\n"+path);
                    if(phase.startsWith("server-session")&&path!=null&&!path.isEmpty())log("Local services "+path);
                    if(layout&&path!=null&&!path.isEmpty())log("Client launch view: "+path);
                },cancelled::get);});
            } finally {
                startupWatch.shutdownNow();
                try{startupWatch.awaitTermination(5,java.util.concurrent.TimeUnit.SECONDS);}
                catch(InterruptedException interrupted){Thread.currentThread().interrupt();}
            }
            rememberLogs(owner.diagnosticLogs());
            if(flight!=null)flight.stage("client");
            status="Local client started. Displayed login and world state have not been automatically verified.";
            if (owner.state()==GameSession.State.CLIENT_STARTED && !cancelled.get()) {
                if(thermal.sampleIfDue())persistLiveMemory(thermal,"client");
                collectWrapperUsage(windowFacts, "game.usage.clientStart.", owner);
            }
            while(!cancelled.get()&&owner.state()==GameSession.State.CLIENT_STARTED&&owner.isClientAlive()) {
                if(thermal.sampleIfDue())persistLiveMemory(thermal,"client");
                else if(thermal.sampleIfMemoryFalling())persistLiveMemory(thermal,"client-memory-falling");
                keepAwake();try{Thread.sleep(100);}catch(InterruptedException error){Thread.currentThread().interrupt();throw new IOException("Session worker interrupted",error);}
            }
        }catch(IOException|RuntimeException error){operationFailure=error;throw error;}
        finally {
            if(flight!=null)flight.stage("closing");
            thermal.sampleAtClientStop();
            // A reading as the client loop ends (the client exited, a component failed or the app
            // asked to stop): an interrupted record still at stage "client" then means a kill while
            // the client ran or exited, "client-stopped" one while the session closed (v47 was killed
            // 8 s after its last client reading, which showed 5.5 GiB available).
            persistLiveMemory(thermal,"client-stopped");
            if (!windowFacts.isEmpty()) collectWrapperUsage(windowFacts, "game.usage.beforeCleanup.", owner);
            windowFacts.putAll(thermal.facts());
            rememberLogs(owner.diagnosticLogs());
            // Without a client window, the closed record keeps the server startup readings.
            Map<String,String> sessionDetail=thermal.detail().isEmpty()?startupMemory.detail():thermal.detail();
            IOException cleanup;
            // The session has ended once its owner closed: its memory ring is no longer needed.
            try{cleanup=closeGame(owner,windowFacts,sessionDetail);}
            finally{if(flight!=null)flight.finish();}
            lastRecoveryRequired=owner.recoveryRequired();lastClientExitAcknowledged=owner.clientExitAcknowledged();
            // An owner keeps its start failure and close() reports it again: that exception is
            // already on its way out and cannot suppress itself (v37 replaced the real error so).
            if(cleanup!=null&&cleanup!=operationFailure&&operationFailure!=null)operationFailure.addSuppressed(cleanup);
            Throwable failed=operationFailure!=null?operationFailure:cleanup;
            // Servers or a game that ended by themselves say why, in place of what noticed it.
            String ending=failed instanceof RuntimeWork.CancelledException?null:sessionEnding(owner);
            if(ending!=null)throw new SessionEnded(ending,failed);
            if(cleanup!=null&&operationFailure==null)throw cleanup;
        }
        status=lastRecoveryRequired?"Session stopped. Recovery checks are required before the next launch.":"Local session stopped.";
    }
    private StockClientCompatibility.Report inspectStockClient(String locale,boolean required)throws IOException {
        Path imported=new GameDataImporter(root.resolve("game")).resolveCurrent();
        if(imported==null)throw new IOException("Import your complete ChromieCraft 3.3.5a client folder or ZIP first");
        ImportedClientView view=ImportedClientView.of(imported);view.requireAvailable(cancelled::get);
        StockClientCompatibility.Report report=StockClientCompatibility.inspect(view.root,locale==null?"enUS":locale,view::visible);
        log("Content profile="+ContentProfile.ID+"\n"+report.toText());
        if(required)report.requirePreparationInputs();
        return report;
    }
    /**
     * Memory readings written synchronously after each sample, so a killed session still leaves them.
     * The stage is startup (database, servers and client launch) or client (the client running).
     */
    private void persistLiveMemory(SessionThermalDiagnostics thermal,String stage) {
        try {
            Map<String,String> memory=new LinkedHashMap<>();
            thermal.detail().forEach((key,value)->{
                if(SessionThermalDiagnostics.memoryFact(key)||key.equals("samples")||key.equals("elapsedMs"))memory.put(key,value);
            });
            if(memory.isEmpty())return;
            memory.put("versionCode",Integer.toString(BuildConfig.VERSION_CODE));
            memory.put("stage",stage);
            memory.put("sampledAtEpochMs",Long.toString(System.currentTimeMillis()));
            String text=new JSONObject(memory).toString();
            if(text.length()<=8192)getSharedPreferences("session",MODE_PRIVATE).edit().putString("liveSessionMemory",text).commit();
        } catch(RuntimeException unavailable) {
            // Diagnostics never affect the session.
        }
    }
    private IOException closeGame(GameSession.Handle owner,Map<String,String> windowFacts,Map<String,String> thermalDetail) {
        IOException failure=null;boolean interrupted=Thread.interrupted();
        while(owner.state()!=GameSession.State.CLOSED) {
            keepAwake();
            rememberLogs(owner.diagnosticLogs());
            try{owner.close(Duration.ofSeconds(30));}
            catch(IOException error){if(failure==null)failure=error;else if(error!=failure&&failure.getSuppressed().length<15)failure.addSuppressed(error);}
            catch(RuntimeException error){IOException wrapped=new IOException("Game cleanup failed; ownership retained",error);if(failure==null)failure=wrapped;else if(failure.getSuppressed().length<15)failure.addSuppressed(wrapped);}
            if(owner.state()!=GameSession.State.CLOSED) {
                status=owner.needsForceStop()?"The client has not closed. You can wait, or choose Force stop; unsaved client state may be lost."
                    :"Stopping the local session. Its files remain in use until cleanup finishes…";
                try{Thread.sleep(250);}catch(InterruptedException ignored){interrupted=true;}
            }
        }
        rememberLogs(owner.diagnosticLogs());
        log("Game owner closed clientExitAcknowledged="+owner.clientExitAcknowledged()+" recoveryRequired="+owner.recoveryRequired()
            +" forced="+owner.wasForced()+" handoffRecoveryRequired="+owner.handoffRecoveryRequired()+" saveQualified=false");
        android.content.SharedPreferences.Editor session=getSharedPreferences("session",MODE_PRIVATE).edit()
            .putBoolean("lastRecoveryRequired",owner.recoveryRequired())
            .putBoolean("lastClientExitAcknowledged",owner.clientExitAcknowledged());
        // The next-start cap may already have changed. Keep observations from this
        // owner alongside its cleanup outcome, even after service/process recreation.
        session.remove("lastSessionObservations");
        try {
            Map<String,String> last=new LinkedHashMap<>(windowFacts);
            last.put("versionCode",Integer.toString(BuildConfig.VERSION_CODE));
            last.put("operationId",operationIdForLog);
            last.put("closedAtEpochMs",Long.toString(System.currentTimeMillis()));
            last.put("clientExitAcknowledged",Boolean.toString(owner.clientExitAcknowledged()));
            last.put("forced",Boolean.toString(owner.wasForced()));
            if(owner.selectedVulkanAdapter()!=null)last.put("game.vulkan.selectedAdapter",owner.selectedVulkanAdapter());
            last.put("recoveryRequired",Boolean.toString(owner.recoveryRequired()));
            if(owner.presentation()!=null && owner.presentation().frameCap()>0) {
                last.put("frameCap",Integer.toString(owner.presentation().frameCap()));
                last.putAll(owner.presentation().presentationFacts());
            }
            String observed=new JSONObject(last).toString();
            if(observed.length()<=8192)session.putString("lastSessionObservations",observed);
            else log("Closed session observations exceeded the support field bound");
        } catch(RuntimeException unavailable) {
            log("Closed session observations unavailable: "+unavailable.getClass().getSimpleName());
        }
        // Heat detail has its own bounded field so it can never displace the observations above.
        session.remove("lastSessionThermal");
        session.remove("lastSessionMemory");
        session.remove("liveSessionMemory");
        try {
            Map<String,String> heat=new LinkedHashMap<>(), memory=new LinkedHashMap<>();
            thermalDetail.forEach((key,value)->(SessionThermalDiagnostics.memoryFact(key)?memory:heat).put(key,value));
            if(!memory.isEmpty()) {
                String held=new JSONObject(memory).toString();
                if(held.length()<=8192)session.putString("lastSessionMemory",held);
                else log("Closed session memory detail exceeded the support field bound");
            }
            android.content.SharedPreferences display=getSharedPreferences("game-display",MODE_PRIVATE);
            heat.put("sustainedPerformance.requested",Boolean.toString(display.getBoolean("sustainedPerformance",true)));
            heat.put("sustainedPerformance.applied",Boolean.toString(display.getBoolean("sustainedApplied",false)));
            heat.put("display.preferredModeHz",display.getString("preferredModeHz","none"));
            heat.put("display.surfaceFrameRateHint",display.getString("surfaceFrameRateHint","none"));
            heat.put("controller.layout",display.getString("controllerLayoutApplied","classic"));
            heat.put("controller.consolePortLinked",Boolean.toString(owner.consolePort()));
            owner.graphicsSettings().forEach((name,value)->heat.put("graphics."+name,value));
            String observed=new JSONObject(heat).toString();
            if(observed.length()<=8192)session.putString("lastSessionThermal",observed);
            else log("Closed session heat detail exceeded the support field bound");
        } catch(RuntimeException unavailable) {
            log("Closed session heat detail unavailable: "+unavailable.getClass().getSimpleName());
        }
        if(!session.commit())log("Closed session diagnostics could not be persisted");
        game=null;gameSessionActive=false;if(interrupted)Thread.currentThread().interrupt();return failure;
    }
    private void prepareRuntime() throws IOException { prepareRuntime(true); }
    private void prepareStockRuntime(String locale)throws IOException {
        preparationProgress("world-client-runtime","",0,-1);
        prepareRuntime(false);
        preparationProgress("world-stock-selection","",0,-1);
        StockClientSetup.Handle owner=StockClientSetup.begin(this,root,new RuntimeSetup(this,root),new ShaderToolsSetup(this,root),locale);
        stockSetup=owner;Throwable operationFailure=null;
        try {
            owner.prepare((phase,path,completed,total)->{
                keepAwake();rememberLogs(owner.diagnosticLogs());
                preparationProgress(phase,path,completed,total);
                if(lastPreparation!=null&&owner.processAlive())lastPreparation.child("stock",owner.usage());
                status="Checking and selecting stock client content…"+(path==null||path.isEmpty()?"":"\n"+path);
            },cancelled::get);
            log("Stock client selection completed contentProfile="+ContentProfile.ID+" gameplayQualified=false");
        }catch(IOException|RuntimeException error){operationFailure=error;throw error;}
        finally {
            IOException cleanup=null;boolean interrupted=Thread.interrupted();
            while(owner.state()!=StockClientSetup.State.CLOSED) {
                keepAwake();rememberLogs(owner.diagnosticLogs());
                try{owner.close(Duration.ofSeconds(30));}
                catch(IOException error){if(cleanup==null)cleanup=error;else if(cleanup!=error&&cleanup.getSuppressed().length<15)cleanup.addSuppressed(error);}
                if(owner.state()!=StockClientSetup.State.CLOSED) {
                    status="Stopping the stock content check safely…";
                    try{Thread.sleep(250);}catch(InterruptedException ignored){interrupted=true;}
                }
            }
            rememberLogs(owner.diagnosticLogs());stockSetup=null;
            if(interrupted)Thread.currentThread().interrupt();
            if(cleanup!=null&&cleanup!=operationFailure){if(operationFailure!=null)operationFailure.addSuppressed(cleanup);else throw cleanup;}
        }
        inspectStockClient(locale,true);
        prepareClientView(new ClientRuntimeSetup(this,root),null);
    }
    private void prepareRuntime(boolean prepareView) throws IOException {
        pendingUiReview=null;
        status = "Preparing client runtime…";
        RuntimeSetup setup = new RuntimeSetup(this, root);
        GuestBridgeSetup bridges = BuildConfig.GUEST_BRIDGES_PACKAGED ? new GuestBridgeSetup(this, root) : null;
        if (bridges != null) bridges.requireWineArchive(setup.archiveSha256());
        ClientRuntimeSetup client = BuildConfig.CLIENT_RUNTIME_PACKAGED ? new ClientRuntimeSetup(this, root) : null;
        if (client != null) client.requireWineArchive(setup.archiveSha256());
        ShaderToolsSetup shaders = BuildConfig.SHADER_TOOLS_PACKAGED ? new ShaderToolsSetup(this, root) : null;
        if (shaders != null) shaders.requireWineArchive(setup.archiveSha256());
        TurnipSetup graphics = BuildConfig.TURNIP_PACKAGED ? new TurnipSetup(this,root) : null;
        if (graphics != null) graphics.requireWineArchive(setup.archiveSha256());
        final long[] lastUpdate = {0};
        RuntimeInstaller.Result result = setup.prepare((phase, path, completed, total) -> {
            keepAwake();
            long now = android.os.SystemClock.elapsedRealtime();
            if (now - lastUpdate[0] >= 250 || completed == total) {
                lastUpdate[0] = now;
                status = runtimePhase(phase) + "\n" + mib(completed)
                        + (total >= 0 ? " / " + mib(total) : "") + " MiB"
                        + (path == null || path.isEmpty() ? "" : "\n" + path);
            }
        }, cancelled::get);
        status = "Client runtime files are prepared. Local services and gameplay are still under development.";
        log("Runtime prepared generation=" + result.generation + " reusedFiles=" + result.reusedFiles
                + " copiedBytes=" + result.copiedBytes + " hardLinkCopies=" + result.hardLinkCopies
                + " hardLinkCopyBytes=" + result.hardLinkCopyBytes + " directorySyncSupported=" + result.directorySyncSupported
                + " gameRuntimeQualified=false");
        if (bridges != null) {
            status = "Preparing display, input and audio support…";
            RuntimeInstaller.Result support = bridges.prepare((phase, path, completed, total) -> {
                keepAwake();
                long now = android.os.SystemClock.elapsedRealtime();
                if (now - lastUpdate[0] >= 250 || completed == total) {
                    lastUpdate[0] = now;
                    status = "Preparing display, input and audio support…\n" + mib(completed)
                            + (total >= 0 ? " / " + mib(total) : "") + " MiB";
                }
            }, cancelled::get);
            log("Guest bridges prepared generation=" + support.generation + " reusedFiles=" + support.reusedFiles
                    + " copiedBytes=" + support.copiedBytes + " archiveSha256=" + bridges.archiveSha256()
                    + " gameRuntimeQualified=false");
        }
        if (shaders != null) {
            status = "Preparing offline shader tools…";
            RuntimeInstaller.Result installed = shaders.prepare((phase, path, completed, total) -> {
                keepAwake();
                long now = android.os.SystemClock.elapsedRealtime();
                if (now - lastUpdate[0] >= 250 || completed == total) {
                    lastUpdate[0] = now;
                    status = "Preparing offline shader tools…\n" + mib(completed)
                            + (total >= 0 ? " / " + mib(total) : "") + " MiB";
                }
            }, cancelled::get);
            log("Shader tools prepared generation=" + installed.generation + " revision=" + shaders.revision()
                    + " reusedFiles=" + installed.reusedFiles + " copiedBytes=" + installed.copiedBytes
                    + " archiveSha256=" + shaders.archiveSha256() + " gameAssetShadersQualified=false");
        }
        if (graphics != null) {
            status="Preparing graphics support…";
            RuntimeInstaller.Result installed=graphics.prepare((phase,path,completed,total)->
                status="Preparing graphics support…\n"+mib(completed)+(total>=0?" / "+mib(total):"")+" MiB",cancelled::get);
            log("Graphics provider prepared generation="+installed.generation+" archiveSha256="+graphics.archiveSha256()
                +" hardwareQualified=false");
        }
        if (client != null) {
            status = "Preparing reconstructed client files…";
            RuntimeInstaller.Result installed = client.prepare((phase, path, completed, total) -> {
                keepAwake();
                long now = android.os.SystemClock.elapsedRealtime();
                if (now - lastUpdate[0] >= 250 || completed == total) {
                    lastUpdate[0] = now;
                    status = "Preparing reconstructed client files…\n" + mib(completed)
                            + (total >= 0 ? " / " + mib(total) : "") + " MiB";
                }
            }, cancelled::get);
            log("Reconstructed client prepared generation=" + installed.generation + " revision=" + client.sourceRevision()
                    + " build=" + client.buildId() + " reusedFiles=" + installed.reusedFiles
                    + " copiedBytes=" + installed.copiedBytes + " gameRuntimeQualified=false");
            if(prepareView)prepareClientView(client,null);
        }
        status = "Client runtime files are prepared. Local services and gameplay are still under development.";
    }
    /** All setup operations share the service worker; START remains gated, so the client is stopped.
     * A future gameplay adapter must hold the stopped-session guard across this complete call.
     */
    private void prepareClientView(ClientRuntimeSetup client,String acceptedDigest) throws IOException {
        status="Preparing persistent client settings and launch files…";
        final long[] lastUpdate={0};
        ClientLaunchSetup.Prepared prepared=ClientLaunchSetup.prepare(this,root,client,acceptedDigest,(phase,path,completed,total)-> {
            long now=android.os.SystemClock.elapsedRealtime();
            if(now-lastUpdate[0]>=250||completed==total) {
                lastUpdate[0]=now;
                status="client-ui-assessing".equals(phase) ? "Checking changes in writable UI files…"
                        : "Preparing persistent client settings and launch files…";
            }
        },cancelled::get);
        if(prepared!=null)log("Client view prepared generation="+prepared.view.generation+" reusedExecutables="
                +prepared.view.reusedExecutables+" gameRuntimeQualified=false");
        pendingUiReview=null;
    }
    private ClientLaunchSetup.UiReview requireDisplayedReview(String digest) throws IOException {
        ClientLaunchSetup.UiReview pending=pendingUiReview;
        if(digest==null||pending==null||!pending.digest.equals(digest))
            throw new IOException("The UI review is no longer current. Prepare client runtime to get a new report.");
        return pending;
    }
    private void acceptUiReview(String digest) throws IOException {
        requireDisplayedReview(digest);
        if(!BuildConfig.CLIENT_RUNTIME_PACKAGED)throw new IOException("This build has no packaged reconstructed client");
        pendingUiReview=null;
        // This path uses already prepared binaries; it does not redownload or rescan the Wine archive.
        prepareClientView(new ClientRuntimeSetup(this,root),digest);
        status="Imported UI version selected. Previous UI files and saved variables are retained. Gameplay remains under development.";
        log("Reviewed UI version selected; previous generations retained; gameRuntimeQualified=false");
    }
    private void keepCurrentUi(String digest) throws IOException {
        requireDisplayedReview(digest);
        pendingUiReview=null;
        status="Current UI retained. The newly imported content is not ready to launch with that UI. Choose Prepare client runtime to review again.";
        log("UI review dismissed; existing UI pointer preserved");
    }
    /** Parks this profile's private state and restores the other's; nothing is copied or deleted. */
    private void switchProfile(String slot) throws IOException {
        io.github.russianranger.esteria.core.profile.ProfileRegistry.Profile target=profiles.registry().get(slot);
        io.github.russianranger.esteria.core.profile.ProfileRegistry.Profile from=activeNamed;
        if(from!=null&&target.slot.equals(from.slot)){status=target.name+" is already the active profile.";return;}
        // A profile whose recipe is gone still opens (Options → Server recipes brings the recipe back).
        if(!target.template().missing())requireTemplate(target.template());
        android.content.SharedPreferences session=getSharedPreferences("session",MODE_PRIVATE);
        if(session.getBoolean("lastRecoveryRequired",false))
            throw new IOException("The last local session needs its recovery checks first. Start the current profile once, then switch.");
        status="Switching to "+target.name+"…";
        // The outgoing profile's own choices (its client language) are kept in its state and parked with it.
        saveProfilePreferences();
        // busy is held by this operation; the guard rechecks every other owner.
        profiles.activate(target.slot,()->{
            if(game!=null||worldSetup!=null||stockSetup!=null||graphicsProbe!=null||exporting.get())
                throw new IOException("Stop the game, preparation and support export before switching profiles");
        });
        activeNamed=target;activeProfile=target.template();settleServerVersion();ContentProfile.select(activeProfile.id);
        restoreProfilePreferences();
        Files.createDirectories(root.resolve("state/logs"));
        lastImport=new ImportDiagnostics(root.resolve("state/import-last.properties"));
        lastPreparation=new WorldPreparationDiagnostics(root.resolve("state/world-preparation-last.properties"));
        preparedWorld=null;pendingUiReview=null;
        session.edit().remove("lastSessionMemory").remove("lastSessionThermal").remove("lastSessionObservations")
            .remove("liveSessionMemory").remove("interruptedSessionMemory").putBoolean("lastClientExitAcknowledged",false).commit();
        String fromSlot=from==null?"?":from.slot;
        log("Profile switched from="+fromSlot+" to="+target.slot+" template="+activeProfile.id+" parked="+profiles.parked(fromSlot.equals("?")?target.slot:fromSlot));
        Path current=refreshLinkedClient();
        status=target.name+" is active ("+activeProfile.label+")."+(from==null?"":" "+from.name+" is kept as it was and returns when you switch back.")+
            (current==null?" This profile has no client yet: open Setup to link or import one.":"");
        profileStatus=status;
    }
    /** The profile's own choices, kept in its state so they park and return with it: the client language. */
    private static final String PROFILE_PREFERENCES="state/profile-preferences.properties";
    private void saveProfilePreferences() throws IOException {
        java.util.Properties values=new java.util.Properties();
        String locale=getSharedPreferences("world",MODE_PRIVATE).getString("locale",null);
        if(locale!=null&&locale.matches("[a-z]{2}[A-Z]{2}"))values.setProperty("world.locale",locale);
        Path file=root.resolve(PROFILE_PREFERENCES);
        Files.createDirectories(file.getParent());
        Path temporary=file.resolveSibling("profile-preferences.properties.new");
        try(java.io.OutputStream output=Files.newOutputStream(temporary)){values.store(output,"AzeRRothMulti profile choices");}
        Files.move(temporary,file,java.nio.file.StandardCopyOption.REPLACE_EXISTING,java.nio.file.StandardCopyOption.ATOMIC_MOVE);
    }
    private void restoreProfilePreferences() {
        java.util.Properties values=new java.util.Properties();
        Path file=root.resolve(PROFILE_PREFERENCES);
        if(Files.isRegularFile(file,java.nio.file.LinkOption.NOFOLLOW_LINKS)) {
            try(java.io.InputStream input=Files.newInputStream(file)){values.load(input);}
            catch(IOException|IllegalArgumentException unreadable){values.clear();}
        }
        String locale=values.getProperty("world.locale");
        android.content.SharedPreferences.Editor world=getSharedPreferences("world",MODE_PRIVATE).edit();
        if(locale!=null&&locale.matches("[a-z]{2}[A-Z]{2}"))world.putString("locale",locale);else world.remove("locale");
        world.commit();
    }
    private void createProfile(String name,String family) throws IOException {
        io.github.russianranger.esteria.core.profile.ServerProfile template=io.github.russianranger.esteria.core.profile.ServerProfile.byId(family);
        requireTemplate(template);
        io.github.russianranger.esteria.core.profile.ProfileRegistry.Profile created=profiles.create(name,template.id,
            io.github.russianranger.esteria.core.profile.ProfileRegistry.defaultClient(template));
        namesChanged=true;
        log("Profile created slot="+created.slot+" template="+created.family);
        status=created.name+" was created from the "+template.label+" template. Switch to it to set it up; it starts with its own empty client, database and settings.";
        profileStatus=status;
    }
    private void renameProfile(String slot,String name) throws IOException {
        io.github.russianranger.esteria.core.profile.ProfileRegistry.Profile renamed=profiles.rename(slot,name);
        if(activeNamed!=null&&activeNamed.slot.equals(slot))activeNamed=renamed;
        namesChanged=true;
        log("Profile renamed slot="+slot);
        status="The profile is now called "+renamed.name+".";
        profileStatus=status;
    }
    private void removeProfile(String slot) throws IOException {
        String name=profiles.registry().get(slot).name;
        profiles.remove(slot,()->{
            if(game!=null||worldSetup!=null||stockSetup!=null||graphicsProbe!=null||exporting.get())
                throw new IOException("Stop the game, preparation and support export first");
        });
        log("Profile removed slot="+slot);
        status=name+" was removed; it kept no files.";
        profileStatus=status;
    }
    /** Whether the client fits this profile's template, kept in its state for Setup's step 2 (it parks with the profile). */
    static final String CLIENT_FIT="state/client-fit.properties";
    private void recordClientFit(StockClientCompatibility.Report report) {
        java.util.Properties values=new java.util.Properties();
        values.setProperty("template",activeProfile.id);
        values.setProperty("fits",Boolean.toString(report==null||report.fits()));
        if(report!=null&&!report.fits()){
            String reason=report.errors.get(0);
            values.setProperty("reason",reason.length()>300?reason.substring(0,300):reason);
            values.setProperty("esteria",Boolean.toString(report.looksLikeEsteria()));
        }
        try {
            Path file=root.resolve(CLIENT_FIT);
            Files.createDirectories(file.getParent());
            Path temporary=file.resolveSibling("client-fit.properties.new");
            try(java.io.OutputStream output=Files.newOutputStream(temporary)){values.store(output,"Whether the client fits this profile's template");}
            Files.move(temporary,file,java.nio.file.StandardCopyOption.REPLACE_EXISTING,java.nio.file.StandardCopyOption.ATOMIC_MOVE);
        } catch(IOException unwritable){ log("Client fit not recorded: "+unwritable.getClass().getSimpleName()); }
        readinessAt=0;
    }
    /**
     * The source vault for support bundles: each object's hash, size, family, commit and the kinds of its origins
     * (GitHub repositories are public and named; an imported file's name stays out).
     */
    private void sourceFacts(Map<String,String> facts) {
        try {
            if(root==null||!Files.isDirectory(root.resolve("vault"),java.nio.file.LinkOption.NOFOLLOW_LINKS)){facts.put("sources.count","0");return;}
            java.util.List<io.github.russianranger.esteria.core.source.SourceVault.Entry> entries=sourceVault().entries();
            long bytes=0;int n=0;
            for(io.github.russianranger.esteria.core.source.SourceVault.Entry entry:entries) {
                bytes+=entry.bytes;
                if(++n>32)continue;
                StringBuilder origins=new StringBuilder();
                for(io.github.russianranger.esteria.core.source.SourceVault.Origin origin:entry.origins)
                    origins.append(origins.length()==0?"":",").append("github".equals(origin.kind)
                        ?origin.repo.replace("https://github.com/","github:")+"@"+origin.commit.substring(0,12):origin.kind);
                facts.put("sources."+n,entry.sha256.substring(0,16)+" bytes="+entry.bytes+" family="+(entry.family.isEmpty()?"none":entry.family)
                    +" commit="+(entry.commit.isEmpty()?"none":entry.commit)+" origins="+origins);
            }
            facts.put("sources.count",String.valueOf(entries.size()));
            facts.put("sources.bytes",String.valueOf(bytes));
            io.github.russianranger.esteria.core.source.SourceVault vault=sourceVault();
            StringBuilder sets=new StringBuilder(), plans=new StringBuilder();
            for(io.github.russianranger.esteria.core.source.SourceSet set:vault.sets())
                sets.append(sets.length()==0?"":"; ").append(set.label()).append(" submodules=").append(set.parts.size());
            for(io.github.russianranger.esteria.core.source.SourcePlan plan:vault.plans())
                plans.append(plans.length()==0?"":"; ").append(plan.label()).append(" missing=").append(vault.missing(plan).size());
            facts.put("sources.sets",sets.length()==0?"none":sets.toString());
            facts.put("sources.waiting",plans.length()==0?"none":plans.toString());
        } catch(IOException|RuntimeException unreadable) { facts.put("sources.error",unreadable.getClass().getSimpleName()); }
    }
    /** The active profile's fit record for support bundles, or what the readiness worker found without one. */
    private String clientFitFact() {
        Path file=root==null?null:root.resolve(CLIENT_FIT);
        if(file!=null&&Files.isRegularFile(file,java.nio.file.LinkOption.NOFOLLOW_LINKS)) {
            java.util.Properties values=new java.util.Properties();
            try(java.io.InputStream input=Files.newInputStream(file)){values.load(input);}
            catch(IOException|IllegalArgumentException unreadable){return "record unreadable";}
            return "template="+values.getProperty("template","?")+" fits="+values.getProperty("fits","?")
                +" esteria="+values.getProperty("esteria","false")+" reason="+values.getProperty("reason","");
        }
        SetupReadiness.ClientFit found=unrecordedFit;
        return found==null?"no record":"no record; checked: fits="+found.fits+" esteria="+found.esteria+" reason="+found.reason;
    }
    private String clientMisfitText(StockClientCompatibility.Report report) {
        return "This client does not fit the "+activeProfile.label+" template ("+report.errors.get(0)+"). "
            +(report.looksLikeEsteria()?"It is the Esteria client: Setup → step 2 can move it to an Esteria custom profile."
                :"A Stock 3.3.5a profile needs an unmodified 3.3.5a (build 12340) client.");
    }
    /** The client linked to the wrong profile goes to one made from the right template, which becomes active. */
    private void moveClient(String slot) throws IOException {
        io.github.russianranger.esteria.core.profile.ProfileRegistry.Profile target=profiles.registry().get(slot);
        if(activeNamed!=null&&activeNamed.slot.equals(slot))throw new IOException(target.name+" is already the active profile");
        // A profile whose recipe is gone still opens (Options → Server recipes brings the recipe back).
        if(!target.template().missing())requireTemplate(target.template());
        String from=activeNamed==null?"the active profile":activeNamed.name;
        // The switch that follows refuses this too; checked first, so a refused switch never leaves the client behind.
        if(getSharedPreferences("session",MODE_PRIVATE).getBoolean("lastRecoveryRequired",false))
            throw new IOException("The last local session needs its recovery checks first. Start the current profile once, then move the client.");
        profiles.moveToProfile("game",target.slot,()->{
            if(game!=null||worldSetup!=null||stockSetup!=null||graphicsProbe!=null||exporting.get())
                throw new IOException("Stop the game, preparation and support export first");
        });
        log("Client moved from="+(activeNamed==null?"?":activeNamed.slot)+" to="+target.slot);
        // This profile no longer has the client its fit record describes.
        Files.deleteIfExists(root.resolve(CLIENT_FIT));
        switchProfile(target.slot);
        if(activeProfile.isStock()) {
            try{recordClientFit(inspectStockClient(getSharedPreferences("world",MODE_PRIVATE).getString("locale","enUS"),false));}
            catch(IOException unreadable){log("Client fit not checked after the move: "+unreadable.getClass().getSimpleName());}
        } else recordClientFit(null);
        status="The client moved from "+from+" to "+target.name+", which is now active. Continue with step 3 (World).";
        profileStatus=status;
    }
    /** The profile's public settings as a small JSON file (the same format as Trasc's world templates). */
    private void exportProfileTemplate(String slot,android.net.Uri uri) throws IOException {
        if(uri==null)throw new IOException("Choose where to save the profile template");
        io.github.russianranger.esteria.core.profile.ProfileRegistry.Profile profile=profiles.registry().get(slot);
        byte[] bytes=io.github.russianranger.esteria.core.profile.ProfileRegistry.templateJson(profile).getBytes(java.nio.charset.StandardCharsets.UTF_8);
        try(java.io.OutputStream output=getContentResolver().openOutputStream(uri,"wt")){
            if(output==null)throw new IOException("Cannot write the profile template there");
            output.write(bytes);
        }
        status="Saved the template of "+profile.name+" (its name, template and client; no files or passwords).";
        profileStatus=status;
    }
    private void importProfileTemplate(android.net.Uri uri,String name) throws IOException {
        if(uri==null)throw new IOException("Choose a profile template file");
        io.github.russianranger.esteria.core.profile.ProfileRegistry.Template template;
        try(java.io.InputStream input=getContentResolver().openInputStream(uri)){
            template=io.github.russianranger.esteria.core.profile.ProfileRegistry.readTemplate(input);
        }
        String chosen=name!=null&&!name.trim().isEmpty()?name.trim():template.name;
        createProfile(chosen,template.family);
    }
    /** What a recipe profile runs and what its data was prepared for: identities, revisions and counts only. */
    private void serverFacts(io.github.russianranger.esteria.core.profile.ServerProfile profile,
            io.github.russianranger.esteria.core.profile.ProfileRegistry.Profile named,Map<String,String> facts) {
        try {
            facts.put("server.recipe",profile.id+(profile.missing()?" (missing)":ServerRecipes.isShipped(this,profile.id)?" (shipped)":" (imported)"));
            facts.put("server.client",named==null?"unknown":named.client);
            facts.put("client.ownBuild",profile.missing()?"unknown":!ClientRuntimeSetup.packagedFor(profile.recipe())?"none for this server's layout"
                :profile.recipe().standardLayout()?"standard "+BuildConfig.STANDARD_CLIENT_REVISION:"esteria "+BuildConfig.ESTERIA_CLIENT_REVISION);
            try {
                io.github.russianranger.esteria.core.clientpackage.ClientPackage chosen=io.github.russianranger.esteria.core.clientpackage.ClientPackageStore.chosen(root);
                facts.put("client.package",chosen==null?"none":chosen.id+" "+chosen.label());
                facts.put("client.packages",String.valueOf(new io.github.russianranger.esteria.core.clientpackage.ClientPackageStore(root).list().size()));
            } catch(IOException unusable){facts.put("client.package","unusable: "+unusable.getMessage());}
            if(named!=null&&named.windowsClient()) {
                // The program's digest, never its folder; the prefix is the Wine setup it runs in.
                SetupReadiness.OwnProgram own=ownProgram();
                io.github.russianranger.esteria.core.windowsclient.WindowsClientFolder.Allowed allowed=
                    io.github.russianranger.esteria.core.windowsclient.WindowsClientFolder.allowed(root.resolve("state"));
                facts.put("client.windows.program",own==null?"no client":!own.problem.isEmpty()?"unusable":own.allowed?"allowed":"not allowed yet");
                facts.put("client.windows.allowedSha256",allowed.none()?"none":allowed.sha256);
                facts.put("client.windows.prefixPrepared",String.valueOf(io.github.russianranger.esteria.runtime.WindowsClientSetup.prefixRecorded(root)));
                facts.put("client.windows.layers",BuildConfig.WINDOWS_CLIENT_PACKAGED?BuildConfig.WINDOWS_CLIENT_LAYERS_SHA256:"not packaged");
            }
            facts.put("server.databaseRevision",String.valueOf(EsteriaServer.databaseServerRevision(root)));
            facts.put("server.undoPending",String.valueOf(EsteriaServer.undoPending(root)));
            java.util.List<CharacterBackups.Backup> backups=new CharacterBackups(root).list();
            StringBuilder kept=new StringBuilder();
            for(CharacterBackups.Backup backup:backups)if(kept.length()<600)kept.append(kept.length()==0?"":" ").append(backup.id).append(':').append(backup.reason)
                .append(':').append(backup.serverRevision,0,8).append(':').append(backup.characterCount).append("chars");
            facts.put("server.backups",backups.size()+(kept.length()==0?"":" "+kept));
            ServerPackage server=serverPackage();
            facts.put("server.revision",server.serverRevision());
            facts.put("server.prepared",String.valueOf(server.prepared()));
            facts.put("server.updateNeeded",String.valueOf(EsteriaServer.updateNeeded(root,server)));
            facts.put("server.worldRefreshNeeded",String.valueOf(EsteriaServer.worldRefreshNeeded(root,server)));
            ServerLoad load=EsteriaServer.load(this,root);
            facts.put("server.load",load.level()+" "+ServerLoad.label(load.level())+(load.automatic()?" (automatic, lowered "+load.steps()+" times)":" (chosen)"));
            if(!load.reason.isEmpty())facts.put("server.loadLowered",load.at+" "+load.reason);
        } catch(IOException|RuntimeException unavailable){facts.put("server.problem",String.valueOf(unavailable.getMessage()));}
    }
    private static void requireTemplate(io.github.russianranger.esteria.core.profile.ServerProfile template) throws IOException {
        ServerVersions.requireTemplate(template);
    }
    private ServerVersions versions() { return new ServerVersions(this,root,profiles.registry()); }
    /** The server the active profile runs: the bundle in the APK, or a build from this device. */
    private ServerPackage serverPackage() throws IOException { return versions().server(activeNamed); }
    /** The active profile names the version its programs are (see {@link ServerVersions#settle}). */
    private void settleServerVersion() {
        try {
            String before=activeNamed.ref;
            activeNamed=versions().settle(activeNamed);
            if(!before.equals(activeNamed.ref))log("Profile follows its programs slot="+activeNamed.slot+" source="+(activeNamed.ref.isEmpty()?"the app's":activeNamed.ref));
        } catch(IOException|RuntimeException unreadable){log("Server version record not settled: "+unreadable.getMessage());}
    }
    /** The server side of a recipe profile: programs and content, the database at this server's version, configuration. */
    private void prepareEsteria(String locale) throws IOException {
        ServerPackage server=serverPackage();
        String label=server.recipe().label;
        prepareServerRuntime(false);
        ServerRuntimeSetup runtime=new ServerRuntimeSetup(this,root);
        status="Installing the "+label+" server's programs, content and the map tools…";
        try{server.prepare(this::preparationProgress,cancelled::get);}
        catch(EsteriaServer.Failure failed){rememberEsteriaLogs(failed.session);throw failed;}
        String moved=bringServerForward(server,runtime);
        EsteriaServer.Outcome database;
        if(moved.isEmpty())status="Setting up the "+label+" database. The first time, the server's own updater applies every update; this can take a while…";
        try{database=EsteriaServer.prepareDatabase(this,root,runtime,server,this::preparationProgress,cancelled::get);}
        catch(EsteriaServer.Failure failed){rememberEsteriaLogs(failed.session);throw failed;}
        rememberEsteriaLogs(database.logs);
        log("Server database ready recipe="+server.recipe().id+" "+databaseFacts(database.result));
        EsteriaServer.configure(this,root,runtime,server,java.util.Collections.emptyMap(),this::preparationProgress,cancelled::get);
        Path world=EsteriaServer.currentWorld(root);
        String prepared=label+" server prepared: programs, content, database"+updates(database.result)+" and configuration."
            +leftOut(database.result)+moved;
        // The client side too, once this profile has a client: its runtime, translator and shaders, fully checked.
        String client="";
        if(!activeNamed.windowsClient()&&!ClientRuntimeSetup.available(root,server.recipe())) client="";
        else if(new GameDataImporter(root.resolve("game")).resolveCurrent()!=null) {
            String chosen=locale!=null?locale:getSharedPreferences("world",MODE_PRIVATE).getString("locale","enUS");
            SetupReadiness.OwnProgram own=ownProgram();
            client=" "+(own!=null&&!own.problem.isEmpty()?"The client: "+own.problem+".":own!=null&&!own.allowed
                ?"Then check and allow the folder's client program (step 2) and prepare again for its side.":prepareClient(chosen));
        } else client=" Link the "+label+" client to prepare its side.";
        status=prepared+client+(world==null?" Next: Maps → install maps into the server.":" Maps are installed; Start local game launches "+label+".");
    }
    /** The client the profile plays with, prepared ahead of the first start; one sentence for the status. */
    private String prepareClient(String locale) throws IOException {
        if(activeNamed.windowsClient()) {
            prepareWindowsClient(locale);
            return "The folder's own Windows client is ready to start; you log in yourself (gear → Log in).";
        }
        ShaderSetup.Result shaders=prepareEsteriaClient(locale,true);
        String leftOut=esteriaShadersLeftOut(shaders);
        return "Client prepared with "+shaders.outputFiles+" shader files ("+shaders.locale+")"
            +(leftOut.isEmpty()?".":"; left out, as the log lists: "+leftOut+".");
    }
    /** " (3,811 updates)": what the server's updater applied to its databases, in all. */
    private static String updates(JSONObject record) {
        JSONObject applied=record.optJSONObject("appliedUpdates");
        if(applied==null)return "";
        long all=0;
        for(java.util.Iterator<String> names=applied.keys();names.hasNext();)all+=applied.optLong(names.next());
        return " ("+String.format(java.util.Locale.ROOT,"%,d",all)+" updates)";
    }
    /** What a database record may say in the log: counts and revisions, never the account. */
    private static String databaseFacts(JSONObject record) {
        return "revision="+record.optString("serverRevision")+" updates="+record.optJSONObject("appliedUpdates")+" account="+record.optString("account")
            +" realm="+record.optString("realm")+" importSeconds="+record.optDouble("dbimportSeconds",0)+" operation="+record.optString("operation","prepared")
            +" outOfOrder="+record.optJSONArray("updatesOutOfOrder")+" leftOut="+record.optJSONArray("updatesLeftOut");
    }
    /** One sentence when some of the server's optional content did not fit its own database; "" otherwise. */
    private static String leftOut(JSONObject record) {
        org.json.JSONArray files=record.optJSONArray("updatesLeftOut");
        if(files==null||files.length()==0)return "";
        java.util.TreeSet<String> modules=new java.util.TreeSet<>();
        for(int index=0;index<files.length();index++) {
            JSONObject row=files.optJSONObject(index);String[] parts=row==null?new String[0]:row.optString("file").split("/");
            if(parts.length>1)modules.add(parts[1]);
        }
        return " "+(files.length()==1?"One database file":files.length()+" database files")+" of "+String.join(", ",modules)
            +" did not fit the server's own data and "+(files.length()==1?"was":"were")+" left out; the server runs without that content (the log names it).";
    }
    /**
     * The profile's server is another version than its database or world data were prepared for (an app
     * update brought it, or a newer build is used here): characters are backed up, the database is
     * updated behind an undo copy, and the installed terrain gets the new version's DBC tables. An update
     * that Android interrupted earlier is undone first. Returns a sentence for the status, or "".
     */
    private String bringServerForward(ServerPackage server,ServerRuntimeSetup runtime) throws IOException {
        String label=server.recipe().label,done="";
        boolean undo=EsteriaServer.undoPending(root),update=EsteriaServer.updateNeeded(root,server);
        if(undo) {
            status="The last server update or restore was interrupted. Putting the database back as it was…";
            log("Interrupted database step found; undoing it first");
            EsteriaServer.undo(this,root,runtime,server,this::preparationProgress);
        }
        if(update||undo&&EsteriaServer.updateNeeded(root,server)) {
            String from=String.valueOf(EsteriaServer.databaseServerRevision(root));
            status="Updating the "+label+" database for the new server version. Your characters are backed up first…";
            log("Server update began recipe="+server.recipe().id+" from="+from+" to="+server.serverRevision());
            EsteriaServer.Outcome result;
            try{result=EsteriaServer.prepareDatabase(this,root,runtime,server,this::preparationProgress,cancelled::get);}
            catch(EsteriaServer.Undone undone){rememberEsteriaLogs(undone.session);log("Server update undone: "+undone.getMessage());throw undone;}
            rememberEsteriaLogs(result.logs);
            log("Server update finished "+databaseFacts(result.result)+" backup="+result.result.optString("backup"));
            done=leftOut(result.result);
            done+=" The database was updated from "+from.substring(0,Math.min(8,from.length()))+" to "+server.serverRevision().substring(0,8)
                +"; a backup of your characters from before is in Options → Backups.";
        }
        if(EsteriaServer.worldRefreshNeeded(root,server)) {
            status="Installing the new server version's data tables with your maps…";
            EsteriaServer.Outcome world;
            try{world=EsteriaServer.refreshWorld(this,root,runtime,server,this::preparationProgress,cancelled::get);}
            catch(EsteriaServer.Failure failed){rememberEsteriaLogs(failed.session);throw failed;}
            log("World data refreshed generation="+world.result.optString("generation")+" revision="+server.serverRevision());
        }
        return done;
    }
    private Path requireMaps(String label) throws IOException {
        Path world=EsteriaServer.currentWorld(root);
        if(world==null)throw new IOException("Install maps into the "+label+" server first (Setup → Maps).");
        return world;
    }
    /**
     * World data for a recipe profile: generated from its own client (custom maps included), taken from a
     * server data folder the owner has, or for a quick test the terrain of a stock profile's prepared
     * world or the official v20 Data.zip. The DBC tables come from where the recipe says.
     */
    private void installEsteriaMaps(String source,android.net.Uri archive,String locale) throws IOException {
        ServerPackage server=serverPackage();
        io.github.russianranger.esteria.core.profile.ServerRecipe recipe=server.recipe();
        if(!server.prepared())throw new IOException("Prepare the "+recipe.label+" server first (Setup → Prepare), then install maps.");
        ServerRuntimeSetup runtime=new ServerRuntimeSetup(this,root);
        String own=recipe.dbcSources.contains("snapshot")?"snapshot":null;
        if("client".equals(source)){generateEsteriaMaps(server,runtime,locale);return;}
        Path terrain=null,zip=null;String dbc=own;
        if("folder".equals(source)) {
            if(!recipe.terrainSources.contains("folder"))throw new IOException(recipe.label+" does not take its world data from a folder");
            if(archive==null)throw new IOException("Choose the server's data folder");
            terrain=dataFolder(archive);
            if(dbc==null)dbc="folder";
            status="Checking the data folder and copying it into the app…";
        } else if("stock".equals(source)) {
            terrain=EsteriaServer.parkedStockTerrain(root);
            if(terrain==null)throw new IOException("No Stock 3.3.5a profile has a prepared world on this device. Prepare one in a profile made from the Stock 3.3.5a template, or install maps from Data.zip.");
            if(dbc==null)throw new IOException(recipe.label+" reads its data tables from a client or a data folder; the stock world has none for it.");
            status="Copying terrain from the Stock 3.3.5a world (no download) and adding the server's DBC tables…";
        } else if("archive".equals(source)&&archive!=null) {
            if(dbc==null)dbc="official-v20";
            Path staging=EsteriaServer.terrainImport(root);
            zip=staging.resolve("Data.zip");
            Path partial=staging.resolve("Data.zip.partial");
            Files.deleteIfExists(partial);
            status="Reading the selected Data.zip into app storage…";
            try(java.io.InputStream input=getContentResolver().openInputStream(archive);java.io.OutputStream output=Files.newOutputStream(partial)) {
                if(input==null)throw new IOException("The selected file cannot be opened");
                byte[] block=new byte[1<<20];long copied=0;
                for(int count;(count=input.read(block))!=-1;) {
                    if(cancelled.get())throw new RuntimeWork.CancelledException();
                    output.write(block,0,count);copied+=count;
                    if((copied&((64L<<20)-1))<block.length)status="Reading the selected Data.zip… "+mib(copied)+" MiB";
                }
            }
            Files.move(partial,zip,java.nio.file.StandardCopyOption.REPLACE_EXISTING,java.nio.file.StandardCopyOption.ATOMIC_MOVE);
            status="Checking Data.zip and installing its terrain with the server's DBC tables…";
        } else throw new IOException("Choose a terrain source");
        try {
            EsteriaServer.Outcome world;
            try{world=EsteriaServer.composeWorld(this,root,runtime,server,terrain,zip,false,dbc,this::preparationProgress,cancelled::get);}
            catch(EsteriaServer.Failure failed){rememberEsteriaLogs(failed.session);throw failed;}
            rememberEsteriaLogs(world.logs);
            log("World data published source="+source+" generation="+world.result.optString("generation")+" terrainFiles="+world.result.optInt("terrainFiles")
                +" serverMapsWithoutTerrain="+world.result.optJSONArray("serverMapsWithoutTerrain"));
            status=("folder".equals(source)?"World data from your data folder installed: ":"Test maps installed: ")+world.result.optInt("terrainFiles")+" terrain files and the server's DBC tables. "
                +uncovered(world.result)+("folder".equals(source)?"":" For custom zones, generate maps from the "+recipe.label+" client.");
        } finally {
            if(zip!=null)Files.deleteIfExists(zip);
        }
    }
    /** The server data folder the owner picked, read in place: dbc, maps, vmaps and mmaps, themselves or one level down (Data/). */
    private Path dataFolder(android.net.Uri chosen) throws IOException {
        Path folder=LinkedClientFolders.resolve(this,chosen).folder;
        for(Path candidate:new Path[]{folder,child(folder,"data")}) {
            if(candidate==null)continue;
            boolean complete=true;
            for(String name:new String[]{"dbc","maps","vmaps","mmaps"})complete&=child(candidate,name)!=null;
            if(complete)return candidate;
        }
        throw new IOException("Choose the server's data folder: the one that holds the folders dbc, maps, vmaps and mmaps (and Cameras).");
    }
    private static Path child(Path folder,String name) throws IOException {
        try(java.nio.file.DirectoryStream<Path> entries=Files.newDirectoryStream(folder)) {
            for(Path entry:entries)if(entry.getFileName().toString().equalsIgnoreCase(name)&&Files.isDirectory(entry))return entry;
        }
        return null;
    }
    /** The profile's own map pack, then a world generation that links it (same storage, nothing copied). */
    private void generateEsteriaMaps(ServerPackage server,ServerRuntimeSetup runtime,String locale) throws IOException {
        String label=server.recipe().label;
        String chosen=locale!=null&&locale.matches("[a-z]{2}[A-Z]{2}")?locale:getSharedPreferences("world",MODE_PRIVATE).getString("locale","enUS");
        if(!BuildConfig.SERVER_DATA_TOOLS_PACKAGED)throw new IOException("This build has no map extractors");
        ServerDataToolsSetup dataTools=new ServerDataToolsSetup(this,root);
        if(dataTools.current()==null) {
            status="Installing the map extractors…";
            dataTools.prepare(runtime.archiveSha256(),(phase,path,completed,total)->
                status="Installing the map extractors…\n"+mib(completed)+(total>=0?" / "+mib(total):"")+" MiB",cancelled::get);
        }
        boolean stock=EsteriaServer.parkedStockGeneration(root)!=null;
        log("Map pack started recipe="+server.recipe().id+" locale="+chosen+" stockWorldAvailable="+stock+" threads=2");
        status="Generating maps from the "+label+" client"+(stock?"; maps that match your Stock 3.3.5a world copy its navigation":"")+"…";
        RuntimeWork.Progress progress=(phase,path,done,total)->{
            keepAwake();
            // Tile-by-tile navigation updates only refresh the status line; phases are logged.
            if(phase.startsWith("Navigation: map ")&&phase.contains(", tile ")){status="Generating maps…\n"+phase;return;}
            preparationProgress(phase,path,done,total);
        };
        EsteriaServer.Outcome pack;
        try{pack=EsteriaServer.generateMaps(this,root,runtime,server,dataTools,chosen,2,progress,cancelled::get);}
        catch(EsteriaServer.Failure failed){rememberEsteriaLogs(failed.session);throw failed;}
        rememberEsteriaLogs(pack.logs);
        int leftOut=pack.result.optInt("archivesLeftOut");
        if(leftOut>0)log("Map pack left out "+leftOut+" archives the map extractors cannot open: "+pack.result.optString("archivesLeftOutText"));
        JSONObject navigation=pack.result.optJSONObject("navigation");
        log("Map pack ready "+pack.result.optString("generation")+" files="+pack.result.optInt("files")
            +" bytes="+pack.result.optLong("bytes")+" seconds="+pack.result.optDouble("seconds")
            +" navigation="+(navigation==null?"{}":navigation.toString()));
        Path data=EsteriaServer.currentMapPack(root);
        if(data==null)throw new IOException("The generated map pack was not published");
        status="Installing the generated maps into the "+label+" server…";
        String dbc=server.recipe().dbcSources.contains("snapshot")?"snapshot":"client";
        EsteriaServer.Outcome world;
        try{world=EsteriaServer.composeWorld(this,root,runtime,server,data,null,true,dbc,progress,cancelled::get);}
        catch(EsteriaServer.Failure failed){rememberEsteriaLogs(failed.session);throw failed;}
        rememberEsteriaLogs(world.logs);
        log("World data published source=client generation="+world.result.optString("generation")+" terrainFiles="+world.result.optInt("terrainFiles")
            +" serverMapsWithoutTerrain="+world.result.optJSONArray("serverMapsWithoutTerrain"));
        int copied=navigation==null||navigation.optJSONArray("copied")==null?0:navigation.optJSONArray("copied").length();
        int built=navigation==null||navigation.optJSONArray("built")==null?0:navigation.optJSONArray("built").length();
        status="Maps generated from the "+label+" client and installed: "+world.result.optInt("terrainFiles")+" terrain files. Navigation: "
            +built+" maps built, "+copied+" copied from the Stock 3.3.5a world. "+uncovered(world.result)
            +(leftOut>0?" "+leftOut+" archives the map extractors cannot open were left out, as desktop extractors skip them; the log lists them.":"");
    }
    private static String uncovered(JSONObject world) {
        org.json.JSONArray missing=world.optJSONArray("serverMapsWithoutTerrain");
        if(missing==null)return "";
        StringBuilder list=new StringBuilder();
        for(int i=0;i<missing.length()&&i<40;i++)list.append(i==0?"":", ").append(missing.optInt(i));
        if(missing.length()>40)list.append(", …");
        return missing.length()+" of "+world.optInt("serverMaps")+" server maps have no terrain here"+(missing.length()==0?".":" ("+list+"); test and unused maps are among them.");
    }
    /** Starts the profile's authserver and worldserver once, waits until both listen, then stops them cleanly. */
    private void testEsteriaServers() throws IOException {
        ServerPackage server=serverPackage();
        String label=server.recipe().label;
        if(!EsteriaServer.databasePrepared(root)||!server.prepared())throw new IOException("Prepare the "+label+" server first (Setup → Prepare).");
        requireMaps(label);
        ServerRuntimeSetup runtime=new ServerRuntimeSetup(this,root);
        bringServerForward(server,runtime);
        Path world=requireMaps(label);
        status="Starting the "+label+" database…";
        ServerDatabaseService.Handle database=ServerDatabaseService.start(this,root,runtime);
        EsteriaServer.Session servers=null;long began=System.nanoTime();
        try {
            try{ServerDatabaseService.awaitReady(database,System.nanoTime()+java.util.concurrent.TimeUnit.MINUTES.toNanos(3),cancelled);}
            catch(InterruptedException error){Thread.currentThread().interrupt();throw new IOException("Interrupted",error);}
            status="Starting the "+label+" authserver and worldserver…";
            servers=EsteriaServer.startServers(this,root,runtime,server,world);
            rememberEsteriaLogs(servers.logsDirectory());
            try{servers.awaitReady((phase,path,done,total)->status=label+" servers: "+phase+"…",cancelled::get,java.util.concurrent.TimeUnit.MINUTES.toNanos(25));}
            catch(EsteriaServer.Failure failed){throw new SessionEnded(serverEnding(failed),failed);}
            long seconds=java.util.concurrent.TimeUnit.NANOSECONDS.toSeconds(System.nanoTime()-began);
            log("Servers ready recipe="+server.recipe().id+" seconds="+seconds);
            status=label+" servers started and listened on 3724 and 8085 after "+seconds+" s. Stopping them now; Start local game runs them with the client.";
        } finally {
            if(servers!=null)try{servers.stop(Duration.ofSeconds(30));}catch(IOException error){log("Server stop: "+error.getMessage());}
            database.stop(Duration.ofSeconds(30));
        }
    }
    // Backups of the accounts and characters (Options → Backups).
    private void backUpNow() throws IOException {
        ServerPackage server=serverPackage();
        status="Backing up accounts and characters…";
        EsteriaServer.Outcome backup;
        try{backup=EsteriaServer.backup(this,root,new ServerRuntimeSetup(this,root),server,this::preparationProgress,cancelled::get);}
        catch(EsteriaServer.Failure failed){rememberEsteriaLogs(failed.session);throw failed;}
        log("Backup made id="+backup.result.optString("id")+" characters="+backup.result.optInt("characterCount")+" bytes="+backup.result.optLong("bytes"));
        status="Backup made: "+backup.result.optInt("characterCount")+" characters on "+backup.result.optInt("accountCount")+" accounts, "
            +storageSize(backup.result.optLong("bytes"))+". Export it to keep a copy outside the app.";
    }
    private void restoreBackup(String id) throws IOException {
        ServerPackage server=serverPackage();
        CharacterBackups.Backup chosen=new CharacterBackups(root).get(id);
        ServerRuntimeSetup runtime=new ServerRuntimeSetup(this,root);
        bringServerForward(server,runtime);
        status="Restoring the backup. The characters you have now are backed up first…";
        EsteriaServer.Outcome restored;
        try{restored=EsteriaServer.restore(this,root,runtime,server,chosen.id,this::preparationProgress,cancelled::get);}
        catch(EsteriaServer.Undone undone){rememberEsteriaLogs(undone.session);throw undone;}
        rememberEsteriaLogs(restored.logs);
        log("Backup restored id="+chosen.id+" savedFirst="+restored.result.optString("savedFirst")+" characters="+restored.result.optInt("characterCount"));
        status="Backup restored: "+restored.result.optInt("characterCount")+" characters. The ones from before are a backup of their own now.";
    }
    private void exportBackup(String id,android.net.Uri destination) throws IOException {
        if(destination==null)throw new IOException("Choose where to save the backup");
        CharacterBackups backups=new CharacterBackups(root);
        status="Exporting the backup…";
        try(java.io.OutputStream output=getContentResolver().openOutputStream(destination,"wt")) {
            if(output==null)throw new IOException("The chosen file cannot be written");
            backups.export(id,output,cancelled::get);
        }
        log("Backup exported id="+id);
        status="Backup exported. Keep the file private: it holds this profile's accounts.";
    }
    private void importBackup(android.net.Uri source) throws IOException {
        if(source==null)throw new IOException("Choose a backup file");
        ServerPackage server=serverPackage();
        status="Checking the backup…";
        CharacterBackups.Backup added;
        try(java.io.InputStream input=getContentResolver().openInputStream(source)) {
            if(input==null)throw new IOException("The chosen file cannot be read");
            added=new CharacterBackups(root).add(input,server.recipe().id,cancelled::get);
        }
        log("Backup imported id="+added.id+" recipe="+added.recipe+" characters="+added.characterCount);
        status="Backup imported: "+added.characterCount+" characters. Restore brings them into this profile.";
    }
    private void deleteBackup(String id) throws IOException {
        new CharacterBackups(root).delete(id);
        log("Backup deleted id="+id);
        status="Backup deleted.";
    }
    // Server recipes (Options → Server recipes) and the client a profile plays with.
    private void importRecipe(android.net.Uri source) throws IOException {
        if(source==null)throw new IOException("Choose a server recipe file");
        io.github.russianranger.esteria.core.profile.ServerRecipe recipe;
        try(java.io.InputStream input=getContentResolver().openInputStream(source)){recipe=ServerRecipes.add(this,input);}
        reloadProfiles();
        log("Server recipe imported id="+recipe.id+" engine="+recipe.engine+" programs="+recipe.programsFrom+" kit="+(recipe.kit.isEmpty()?"none":recipe.kit));
        status="Server recipe imported: "+recipe.label+". Add a profile from it under Profiles → Add a profile.";
    }
    private void removeRecipe(String id) throws IOException {
        for(io.github.russianranger.esteria.core.profile.ProfileRegistry.Profile profile:profiles.registry().list())
            if(profile.family.equals(id))throw new IOException("The profile \""+profile.name+"\" uses this recipe; remove that profile first");
        ServerRecipes.remove(this,id);
        reloadProfiles();
        log("Server recipe removed id="+id);
        status="Server recipe removed.";
    }
    /** The active profile's template after the recipes changed (its recipe may be back, or newer). */
    private void reloadProfiles() throws IOException {
        activeNamed=profiles.activeProfile();activeProfile=activeNamed.template();settleServerVersion();
        refreshReadiness();
    }
    private void chooseClient(String kind) throws IOException {
        activeNamed=profiles.registry().chooseClient(activeNamed.slot,kind);
        refreshReadiness();
        log("Client kind chosen kind="+kind+" recipe="+activeProfile.id);
        status=activeNamed.windowsClient()?activeNamed.name+" now plays with the Windows client in its linked folder."
            :activeNamed.name+" now plays with this app's own client.";
    }
    /** Stores a client build that came as a ZIP; nothing plays with it until its owner allows it for a profile. */
    private void importClientPackage(android.net.Uri source)throws IOException {
        if(source==null)throw new IOException("Choose the client package ZIP");
        Path incoming=io.github.russianranger.esteria.serverbuild.BuildKits.incoming(root).resolve("client.zip");
        status="Copying the client package into app storage…";
        try {
            long copied=0;
            try(java.io.InputStream input=getContentResolver().openInputStream(source);OutputStream output=Files.newOutputStream(incoming)) {
                if(input==null)throw new IOException("The chosen file cannot be read");
                byte[] buffer=new byte[256*1024];
                for(int count;(count=input.read(buffer))!=-1;) {
                    if(cancelled.get())throw new RuntimeWork.CancelledException();
                    if((copied+=count)>1L<<30)throw new IOException("This ZIP is larger than a client package ever is");
                    output.write(buffer,0,count);
                }
            }
            status="Checking the client package…";
            io.github.russianranger.esteria.core.clientpackage.ClientPackage added=
                new io.github.russianranger.esteria.core.clientpackage.ClientPackageStore(root).add(incoming,cancelled::get);
            log("Client package stored id="+added.id+" profile="+added.profile+" revision="+added.clientRevision+" quests="+added.questLogSlots
                +" containers="+added.containerSlots+" ownTranslator="+added.ownTranslator);
            status=added.label()+" is stored. Choose it for a profile under Setup → step 2 → Client build.";
        } finally { Files.deleteIfExists(incoming); }
    }
    /** The active profile plays with a stored client package from now on, by its owner's word for exactly that one; without an id with the app's own. */
    private void useClientPackage(String id)throws IOException {
        io.github.russianranger.esteria.core.clientpackage.ClientPackageStore store=new io.github.russianranger.esteria.core.clientpackage.ClientPackageStore(root);
        io.github.russianranger.esteria.core.clientpackage.ClientPackage chosen=id==null||id.isEmpty()?null:store.get(id);
        io.github.russianranger.esteria.core.profile.ServerRecipe recipe=activeProfile.recipe();
        if(chosen!=null) {
            if(!chosen.fits(recipe.questLogSlots,recipe.containerSlots))throw new IOException(chosen.label()+" does not fit "+recipe.label+" ("+recipe.questLogSlots+" quests, bags of "+recipe.containerSlots+")");
            store.allow(chosen);
        }
        io.github.russianranger.esteria.core.clientpackage.ClientPackageStore.choose(root,chosen);
        try{ownClient();}
        catch(IOException unusable){io.github.russianranger.esteria.core.clientpackage.ClientPackageStore.choose(root,null);throw new IOException("This client cannot run in this app version: "+unusable.getMessage(),unusable);}
        refreshReadiness();
        log("Client build chosen id="+(chosen==null?"the app's":chosen.id));
        status=activeNamed.name+" now plays with "+(chosen==null?"the client that comes with the app":chosen.label())+". Prepare (Setup → step 3), or the next start, installs it and prepares its shaders.";
    }
    private void removeClientPackage(String id)throws IOException {
        io.github.russianranger.esteria.core.clientpackage.ClientPackageStore store=new io.github.russianranger.esteria.core.clientpackage.ClientPackageStore(root);
        io.github.russianranger.esteria.core.clientpackage.ClientPackage chosen=store.get(id);
        for(io.github.russianranger.esteria.core.profile.ProfileRegistry.Profile profile:profiles.registry().list()) {
            Path state=profile.slot.equals(activeNamed.slot)?root:root.resolve("profiles").resolve(profile.slot);
            Path choice=state.resolve(io.github.russianranger.esteria.core.clientpackage.ClientPackageStore.CHOICE);
            if(Files.isRegularFile(choice,java.nio.file.LinkOption.NOFOLLOW_LINKS)&&new String(Files.readAllBytes(choice),java.nio.charset.StandardCharsets.US_ASCII).trim().equals(id))
                throw new IOException(profile.name+" plays with this client. Choose another client build for it first.");
        }
        store.remove(chosen);
        log("Client package removed id="+id);
        status=chosen.label()+" was removed.";
    }
    /** Copies the chosen ZIP into app storage, then imports it file by file against the pinned kit it is (whichever this version pins). */
    private void importBuildKit(String kitId,android.net.Uri source)throws IOException {
        io.github.russianranger.esteria.core.serverbuild.KitManifest kit=kitId==null?null:io.github.russianranger.esteria.serverbuild.BuildKits.pinned(this,kitId);
        io.github.russianranger.esteria.core.serverbuild.KitStore store=io.github.russianranger.esteria.serverbuild.BuildKits.store(root);
        if(kit==null||store.installed(kit)==null) {
            if(source==null)throw new IOException("Choose the build kit ZIP");
            Path incoming=io.github.russianranger.esteria.serverbuild.BuildKits.incoming(root).resolve("kit.zip");
            status="Copying the build kit into app storage…";
            long copied=0;
            try(java.io.InputStream input=getContentResolver().openInputStream(source);OutputStream output=Files.newOutputStream(incoming)) {
                if(input==null)throw new IOException("The chosen file cannot be read");
                byte[] buffer=new byte[256*1024];
                for(int count;(count=input.read(buffer))!=-1;) {
                    if(cancelled.get())throw new RuntimeWork.CancelledException();
                    output.write(buffer,0,count);copied+=count;
                    if((copied&((16<<20)-1))<count)status="Copying the build kit into app storage… "+(copied>>20)+" MB";
                }
            }
            try {
                java.util.List<io.github.russianranger.esteria.core.serverbuild.KitManifest> pinned=io.github.russianranger.esteria.serverbuild.BuildKits.pinned(this);
                // The ZIP says which kit it is; the one the page asked for goes first, so an older layout of it still names what differs.
                try{kit=io.github.russianranger.esteria.core.serverbuild.KitStore.which(incoming,pinned);}
                catch(IOException other){if(kit==null)throw other;}
                log("Build kit copy bytes="+copied+" kit="+kit.kitId);
                store.importZip(incoming,kit,(phase,name,done,total)->status="Checking the build kit… "+(done>>20)+" of "+(total>>20)+" MB\n"+name,cancelled::get);
            } finally { Files.deleteIfExists(incoming); }
        }
        status="Installing the build environment…";
        io.github.russianranger.esteria.serverbuild.BuildKits.prepareEnvironment(root,kit,
            (phase,path,done,total)->status="Installing the build environment…"+(total>0?" "+(done>>20)+" of "+(total>>20)+" MB":""),cancelled::get);
        // Kits of earlier app versions that nothing uses any more are several hundred MB each.
        java.util.Set<String> pinned=new java.util.HashSet<>();
        for(io.github.russianranger.esteria.core.serverbuild.KitManifest each:io.github.russianranger.esteria.serverbuild.BuildKits.pinned(this))pinned.add(each.kitId);
        store.retainOnly(pinned);
        status=kit.toolchainOnly()?"Build tools ready. They build any AzerothCore server from its stored source (Setup → step 1 → Build the server on this device)."
            :"Build kit ready: "+kit.label+". Build the server from Setup → step 1 → Build the server on this device.";
        log("Build kit imported kit="+kit.kitId+" label="+kit.label+" toolchainOnly="+kit.toolchainOnly());
    }
    /** The source vault (AZERROTHMULTI.md, Phase 3): shared by every profile, never parked with one. */
    private io.github.russianranger.esteria.core.source.SourceVault sourceVault()throws IOException {
        if(root==null)throw new IOException("App storage is unavailable");
        return new io.github.russianranger.esteria.core.source.SourceVault(root.resolve("vault"));
    }
    /**
     * Stores a chosen source archive (ZIP or tar.gz) in the vault, untouched and named by its SHA-256, with the
     * family and commit read from its member names; only the file's name is kept as its origin.
     */
    private void importSource(android.net.Uri source)throws IOException {
        if(source==null)throw new IOException("Choose a source archive (ZIP or tar.gz)");
        String name="imported";long expected=-1;
        try(android.database.Cursor cursor=getContentResolver().query(source,new String[]{android.provider.OpenableColumns.DISPLAY_NAME,
                android.provider.OpenableColumns.SIZE},null,null,null)) {
            if(cursor!=null&&cursor.moveToFirst()) {
                if(!cursor.isNull(0))name=cursor.getString(0);
                if(!cursor.isNull(1))expected=cursor.getLong(1);
            }
        } catch(RuntimeException unavailable) { /* The name and size only label progress. */ }
        io.github.russianranger.esteria.core.source.SourceVault vault=sourceVault();
        int leftovers=vault.cleanIncoming();
        if(leftovers>0)log("Source vault removed "+leftovers+" interrupted incoming file(s)");
        final long total=expected;
        status="Storing the source…";
        io.github.russianranger.esteria.core.source.SourceVault.Entry entry;
        try(java.io.InputStream input=getContentResolver().openInputStream(source)) {
            if(input==null)throw new IOException("The chosen file cannot be read");
            java.io.InputStream counted=new java.io.FilterInputStream(new java.io.BufferedInputStream(input,1<<16)) {
                long copied;
                @Override public int read(byte[] buffer,int offset,int length)throws IOException {
                    int count=super.read(buffer,offset,length);
                    if(count>0) {
                        long before=copied;copied+=count;
                        if((before>>24)!=(copied>>24))status="Storing the source… "+(copied>>20)+(total>0?" of "+(total>>20):"")+" MB";
                    } else if(count<0) status="Reading what the archive holds…";
                    return count;
                }
            };
            entry=vault.add(counted,io.github.russianranger.esteria.core.source.SourceVault.MAX_OBJECT_BYTES,null,
                io.github.russianranger.esteria.core.source.SourceVault.Origin.imported(name),
                io.github.russianranger.esteria.core.source.SourceFamily::detect,cancelled::get);
        }
        String family=SourcesActivity.familyLabel(entry.family);
        status=(entry.origins.size()>1?"Already stored; this file was added as another origin. ":"Source stored. ")+family
            +(entry.commit.isEmpty()?", commit not recorded in the archive":", commit "+entry.commit.substring(0,12))
            +(entry.family.isEmpty()?". It is kept, but nothing can build it until a recipe for its family exists.":".")
            +completeSourcePlans(vault);
        // The file's name stays out of the log (support bundles carry it); kind, size, family and commit only.
        log("Source stored sha256="+entry.sha256.substring(0,12)+" bytes="+entry.bytes+" family="+(entry.family.isEmpty()?"none":entry.family)
            +" commit="+(entry.commit.isEmpty()?"none":entry.commit.substring(0,12))+" origins="+entry.origins.size()+" origin=import");
    }
    /** Turns every waiting plan whose archives have all arrived into a source set; a sentence for the status, or "". */
    private String completeSourcePlans(io.github.russianranger.esteria.core.source.SourceVault vault)throws IOException {
        StringBuilder done=new StringBuilder();
        for(io.github.russianranger.esteria.core.source.SourcePlan plan:vault.plans()) {
            io.github.russianranger.esteria.core.source.SourceSet set=vault.complete(plan,System.currentTimeMillis());
            if(set==null)continue;
            done.append(" ").append(set.label()).append(" is complete and ready to build.");
            log("Source set complete repo="+set.repo+" commit="+set.commit+" submodules="+set.parts.size()+" object="+set.object.substring(0,12));
        }
        return done.toString();
    }
    /** One plan, or the plans of a server and its modules, one after the other; each is complete or waits by itself. */
    private void downloadSources(Intent intent)throws IOException {
        String[] plans=intent.getStringArrayExtra(SOURCE_PLANS);
        if(plans==null){downloadSource(intent.getStringExtra(SOURCE_PLAN));return;}
        if(plans.length<1||plans.length>65)throw new IOException("No source was chosen");
        // All of them wait in the vault first, so an interruption loses none.
        for(String plan:plans)sourceVault().putPlan(io.github.russianranger.esteria.core.source.SourcePlan.read(plan));
        for(String plan:plans)downloadSource(plan);
        if(plans.length>1)status="Everything this version needs is stored: "+plans.length+" sources. Build it next.";
    }
    /**
     * The downloads a server's source declares by address and hash, for the ones no imported kit carries: stored in the
     * vault only when their bytes have the declared hash. The next build of that source takes them from there.
     */
    private void fetchDeclaredDownloads(String kitId)throws IOException {
        io.github.russianranger.esteria.core.serverbuild.KitManifest kit=io.github.russianranger.esteria.serverbuild.BuildKits.find(this,root,kitId);
        int fetched=0;
        for(String[] wanted:kit.fetchable()) {
            if(cancelled.get())throw new RuntimeWork.CancelledException();
            if(sourceVault().get(wanted[2])!=null)continue;
            status="Downloading "+wanted[0]+"…";
            java.net.HttpURLConnection connection=SourceDownloads.openDeclared(wanted[1]);
            try(java.io.InputStream input=connection.getInputStream()) {
                sourceVault().add(input,256L<<20,wanted[2],io.github.russianranger.esteria.core.source.SourceVault.Origin.download(wanted[1]),null,cancelled::get);
            } finally { connection.disconnect(); }
            fetched++;
            log("Declared download stored content="+wanted[0]+" sha256="+wanted[2].substring(0,12));
        }
        status=fetched==0?"Every download this source declares with a hash is already here.":"Stored "+fetched+(fetched==1?" download":" downloads")
            +" the source declares. Build it again; the build takes "+(fetched==1?"it":"them")+" from here.";
    }
    /** The source a profile without a server is built from. */
    private void chooseSource(String repo,String commit)throws IOException {
        activeNamed=versions().chooseSource(activeNamed,repo,commit);
        refreshReadiness();
        log("Server source chosen slot="+activeNamed.slot+" repo="+repo+" commit="+commit);
        status=activeNamed.name+" is built from "+(io.github.russianranger.esteria.core.source.GitHubSource.isImported(repo)?"the archive you imported, commit "
            :repo.replace("https://github.com/","")+" at ")+commit.substring(0,12)+". Next: build it (Setup → step 1).";
    }
    /** Downloads a plan's archives the vault does not hold yet, then records the set (the plan waits until then). */
    private void downloadSource(String planJson)throws IOException {
        if(planJson==null)throw new IOException("No source was chosen");
        io.github.russianranger.esteria.core.source.SourcePlan plan=io.github.russianranger.esteria.core.source.SourcePlan.read(planJson);
        io.github.russianranger.esteria.core.source.SourceVault vault=sourceVault();
        int leftovers=vault.cleanIncoming();
        if(leftovers>0)log("Source vault removed "+leftovers+" interrupted incoming file(s)");
        // The plan waits in the vault first: an interrupted download resumes with what is still missing, offline imports count too.
        vault.putPlan(plan);
        log("Source plan repo="+plan.repo+" commit="+plan.commit+(plan.resolvedFrom.isEmpty()?"":" resolvedFrom="+plan.resolvedFrom)
            +" submodules="+plan.submodules.size());
        java.util.List<io.github.russianranger.esteria.core.source.SourcePlan.Part> missing=vault.missing(plan);
        int index=0;
        for(io.github.russianranger.esteria.core.source.SourcePlan.Part part:missing) {
            if(cancelled.get())throw new RuntimeWork.CancelledException();
            downloadSourcePart(vault,part,++index,missing.size());
        }
        io.github.russianranger.esteria.core.source.SourceSet set=vault.complete(plan,System.currentTimeMillis());
        if(set==null)throw new IOException("Every archive was downloaded, but the source is still incomplete; check the stored sources");
        log("Source set complete repo="+set.repo+" commit="+set.commit+" submodules="+set.parts.size()+" object="+set.object.substring(0,12));
        io.github.russianranger.esteria.core.source.SourceVault.Entry top=vault.get(set.object);
        status=set.label()+" is stored and complete: "+SourcesActivity.familyLabel(top==null?"":top.family)
            +(set.parts.isEmpty()?"":", with "+set.parts.size()+(set.parts.size()==1?" submodule":" submodules"))+"."
            +(missing.isEmpty()?" Everything was already stored, so nothing was downloaded.":"")
            +(top!=null&&top.family.isEmpty()?" It is not a server this app recognises, so nothing builds it.":"");
    }
    private void downloadSourcePart(io.github.russianranger.esteria.core.source.SourceVault vault,
            io.github.russianranger.esteria.core.source.SourcePlan.Part part,int index,int count)throws IOException {
        String url=part.archiveUrl(), label=part.repo.replace("https://github.com/","")+(part.path.isEmpty()?"":" ("+part.path+")");
        status="Downloading "+label+" ("+index+" of "+count+")…";
        java.net.HttpURLConnection connection=SourceDownloads.open(url,null);
        final long length=connection.getContentLengthLong();
        io.github.russianranger.esteria.core.source.SourceVault.Entry entry;
        try(java.io.InputStream input=connection.getInputStream()) {
            java.io.InputStream counted=new java.io.FilterInputStream(new java.io.BufferedInputStream(input,1<<16)) {
                long copied;
                @Override public int read(byte[] buffer,int offset,int length2)throws IOException {
                    int got=super.read(buffer,offset,length2);
                    if(got>0) {
                        long before=copied;copied+=got;
                        if((before>>22)!=(copied>>22))status="Downloading "+label+" ("+index+" of "+count+")… "+(copied>>20)
                            +(length>0?" of "+(length>>20):"")+" MB";
                    } else if(got<0) status="Checking "+label+"…";
                    return got;
                }
            };
            // A GitHub archive must record its commit (git archive writes it); otherwise nothing is stored.
            entry=vault.add(counted,io.github.russianranger.esteria.core.source.SourceVault.MAX_OBJECT_BYTES,null,
                io.github.russianranger.esteria.core.source.SourceVault.Origin.github(part.repo,part.commit,part.path),path->{
                    io.github.russianranger.esteria.core.source.SourceFamily.Result found=io.github.russianranger.esteria.core.source.SourceFamily.detect(path);
                    if(found.commit==null)throw new IOException("GitHub's archive of "+label+" does not record its commit; nothing was stored");
                    return found;
                },cancelled::get);
        } finally { connection.disconnect(); }
        log("Source downloaded repo="+part.repo+" commit="+part.commit+" path="+(part.path.isEmpty()?"(top)":part.path)
            +" sha256="+entry.sha256.substring(0,12)+" bytes="+entry.bytes+" family="+(entry.family.isEmpty()?"none":entry.family));
    }
    /** Offline only: the plans wait in the vault until imported archives with their commits arrive. */
    private void saveSourcePlans(String[] plans)throws IOException {
        if(plans==null||plans.length<1||plans.length>65)throw new IOException("No source was chosen");
        io.github.russianranger.esteria.core.source.SourceVault vault=sourceVault();
        String label="";
        for(String planJson:plans) {
            io.github.russianranger.esteria.core.source.SourcePlan plan=io.github.russianranger.esteria.core.source.SourcePlan.read(planJson);
            vault.putPlan(plan);
            if(label.isEmpty())label=plan.label();
            log("Source plan kept for offline imports repo="+plan.repo+" commit="+plan.commit+" submodules="+plan.submodules.size());
        }
        String completed=completeSourcePlans(vault);
        status=completed.isEmpty()?label+(plans.length>1?" and "+(plans.length-1)+" more wait for their archives":" waits for its archives")+": import each one under Server sources.":completed.trim();
    }
    private void removeSourcePlan(String planJson)throws IOException {
        if(planJson==null)throw new IOException("No source was chosen");
        io.github.russianranger.esteria.core.source.SourcePlan plan=io.github.russianranger.esteria.core.source.SourcePlan.read(planJson);
        sourceVault().removePlan(plan);
        log("Source plan forgotten repo="+plan.repo+" commit="+plan.commit);
        status="Forgot "+plan.label()+". Archives already stored stay in the store.";
    }
    /** Hashes every stored source again; a source that changed is named, and stays out of builds. */
    private void verifySources()throws IOException {
        io.github.russianranger.esteria.core.source.SourceVault vault=sourceVault();
        java.util.List<io.github.russianranger.esteria.core.source.SourceVault.Entry> entries=vault.entries();
        if(entries.isEmpty()){status="No sources are stored yet.";return;}
        java.util.List<String> changed=new java.util.ArrayList<>();int done=0;
        for(io.github.russianranger.esteria.core.source.SourceVault.Entry entry:entries) {
            if(cancelled.get())throw new RuntimeWork.CancelledException();
            status="Checking stored sources… "+(++done)+" of "+entries.size()+" ("+(entry.bytes>>20)+" MB)";
            boolean same;
            try{same=vault.verify(entry.sha256);}catch(IOException unreadable){same=false;}
            if(!same)changed.add(entry.sha256.substring(0,12)+" ("+SourcesActivity.familyLabel(entry.family)+")");
        }
        status=changed.isEmpty()?"All "+entries.size()+" stored source"+(entries.size()==1?"":"s")+" match their SHA-256."
            :"Changed or unreadable: "+String.join(", ",changed)+". Nothing builds from "+(changed.size()==1?"it":"them")
                +"; import the archive again.";
        log("Source vault check sources="+entries.size()+" changed="+changed.size());
    }
    private void exportBuildKit(String kitId,android.net.Uri destination)throws IOException {
        io.github.russianranger.esteria.core.serverbuild.KitManifest kit=io.github.russianranger.esteria.serverbuild.BuildKits.pinned(this,kitId);
        if(destination==null)throw new IOException("Choose where to save the build kit");
        try(OutputStream output=getContentResolver().openOutputStream(destination,"w")) {
            if(output==null)throw new IOException("The chosen file cannot be written");
            io.github.russianranger.esteria.serverbuild.BuildKits.store(root).exportZip(kit,output,
                (phase,name,done,total)->status="Saving the build kit… "+(done>>20)+" of "+(total>>20)+" MB",cancelled::get);
        }
        status="Build kit saved: "+kit.label+". Import that ZIP to restore it without a download.";
        log("Build kit exported kit="+kit.kitId);
    }
    /** Builds a kit's server; without a kit, the active profile's server at a commit, from a kit made of its stored source. */
    private void buildServer(String kitId,String repo,String commit,boolean use)throws IOException {
        io.github.russianranger.esteria.core.serverbuild.KitManifest kit;
        if(commit!=null) {
            io.github.russianranger.esteria.serverbuild.BuildStatus build=io.github.russianranger.esteria.serverbuild.BuildStatus.CURRENT;
            build.preparing(activeProfile.label+" "+commit.substring(0,8),"Making the build files from the stored source");
            try {
                prepareServerRuntime(false);
                status="Making the build files from the stored source…";
                kit=versions().makeKit(activeNamed,repo,commit,this::preparationProgress,cancelled::get);
            } catch(IOException|RuntimeException failed){build.notStarted(failed.getMessage());throw failed;}
            log("Build kit made kit="+kit.kitId+" revision="+kit.serverRevision+" repositories="+kit.repositories.size()+" layout="+kit.sourceFacts
                +" missingDownloads="+kit.missingDownloads);
        } else kit=io.github.russianranger.esteria.serverbuild.BuildKits.find(this,root,kitId);
        io.github.russianranger.esteria.serverbuild.BuildKits.remember(this,kit.kitId);
        log("Server build began kit="+kit.kitId+" label="+kit.label+" maxWorkers="+io.github.russianranger.esteria.serverbuild.ServerBuild.maxWorkers(this)
            +" cores="+io.github.russianranger.esteria.serverbuild.ServerBuild.cores());
        io.github.russianranger.esteria.serverbuild.ServerBuild.Result result=io.github.russianranger.esteria.serverbuild.ServerBuild.run(this,root,kit,
            (phase,line,done,total)->status="Building "+kit.label+"…\n"+line,cancelled::get);
        status=result.summary;
        log("Server build finished kit="+kit.kitId+" receipt="+result.receipt.getFileName()+" summary="+result.summary);
        if(use) {
            String built=result.summary;
            try{deployBuild(kit.kitId);status=built+". "+status;}
            catch(IOException refused){status=built+". It is not used yet: "+refused.getMessage();log("Build not used: "+refused.getMessage());}
        }
    }
    private void resetBuild(String kitId)throws IOException {
        io.github.russianranger.esteria.core.serverbuild.KitManifest kit=io.github.russianranger.esteria.serverbuild.BuildKits.find(this,root,kitId);
        status="Removing the build folder…";
        io.github.russianranger.esteria.serverbuild.ServerBuild.startOver(root,kit);
        status="The next build of "+kit.label+" starts from the pristine source.";
        log("Server build folder removed kit="+kit.kitId);
    }
    /** The active profile runs the finished build from now on; the version it ran until now stays beside it. */
    private void deployBuild(String kitId)throws IOException {
        io.github.russianranger.esteria.core.serverbuild.KitManifest kit=io.github.russianranger.esteria.serverbuild.BuildKits.find(this,root,kitId);
        String database=EsteriaServer.databaseServerRevision(root);
        activeNamed=versions().use(activeNamed,kit);
        refreshReadiness();
        boolean moves=database!=null&&!database.equals(kit.serverRevision);
        status=activeNamed.name+" now runs the server built on this device ("+kit.shortCommit()+")."
            +(moves?" The next start updates its database from "+database.substring(0,8)+"; your characters are backed up first. Until the new servers have run once you can go back to the version before."
                :activeNamed.bundledServer()?" The bundled server stays installed; Use the bundled server goes back.":"");
        log("Server build deployed kit="+kit.kitId+" commit="+kit.serverCommit+" revision="+kit.serverRevision+" recipe="+activeProfile.id+" databaseRevision="+database);
    }
    private void useBundledServer()throws IOException {
        activeNamed=versions().useBundled(activeNamed);
        refreshReadiness();
        status=activeNamed.name+" runs the bundled server again.";
        log("Server build override removed");
    }
    private void goBack()throws IOException {
        io.github.russianranger.esteria.core.serverbuild.BuiltPrograms.Version before=ServerVersions.backTo(root);
        if(before!=null&&EsteriaServer.databasePrepared(root))prepareServerRuntime(false);
        status="Going back to the version before…";
        activeNamed=versions().goBack(activeNamed,this::preparationProgress);
        refreshReadiness();
        status=activeNamed.name+" is back on "+(before==null?"the version before":(before.bundled?"the bundled server ":"")+before.shortRevision())+", with the database it had then.";
        log("Server version gone back slot="+activeNamed.slot+" source="+(activeNamed.ref.isEmpty()?"the app's":activeNamed.ref));
    }
    /** The same sample of objects at 1, 2, 3 and 4 workers (or as many as there are cores): time and memory. */
    private void measureWorkers(String kitId)throws IOException {
        io.github.russianranger.esteria.core.serverbuild.KitManifest kit=io.github.russianranger.esteria.serverbuild.BuildKits.find(this,root,kitId);
        int most=Math.min(4,io.github.russianranger.esteria.serverbuild.ServerBuild.cores());
        int[] counts=new int[most];for(int i=0;i<most;i++)counts[i]=i+1;
        log("Worker measurement began kit="+kit.kitId+" counts="+most);
        io.github.russianranger.esteria.serverbuild.ServerBuild.Result result=io.github.russianranger.esteria.serverbuild.ServerBuild.measure(
            this,root,kit,counts,(phase,line,done,total)->status="Measuring workers…\n"+line,cancelled::get);
        status=result.summary;
        log("Worker measurement finished kit="+kit.kitId+" file="+result.receipt.getFileName()+" "+result.summary.replace('\n',' '));
    }
    boolean building(){return busy.get()&&(BUILD_SERVER.equals(activeAction)||BUILD_MEASURE.equals(activeAction));}
    private void rememberEsteriaLogs(Path session) {
        try {
            Map<String,Path> logs=new LinkedHashMap<>();
            if(session!=null){logs.put("esteria.helper.stdout.log",session.resolve("logs/stdout.log"));logs.put("esteria.helper.stderr.log",session.resolve("logs/stderr.log"));}
            Path servers=EsteriaServer.work(root).resolve("state/logs/servers");
            logs.put("esteria.authserver.log",servers.resolve("authserver.console.log"));
            logs.put("esteria.worldserver.log",servers.resolve("worldserver.console.log"));
            rememberLogs(logs);
        }catch(IOException|RuntimeException unavailable){log("Esteria logs unavailable for the support bundle");}
    }
    /**
     * The game of a recipe profile: its server brought to the version it runs now, its client prepared
     * on first use (this app's client, its shader translator and the shaders translated from this
     * profile's own client), then its database, authserver, worldserver and client as one session, closed
     * as the stock session is.
     */
    /** The program in the linked folder that is the server's own client. */
    private io.github.russianranger.esteria.core.windowsclient.WindowsClientFolder windowsClientFolder() throws IOException {
        Path imported=new GameDataImporter(root.resolve("game")).resolveCurrent();
        if(imported==null)throw new IOException("Link the server's client folder first (Setup → 2 Client).");
        ImportedClientView view=ImportedClientView.of(imported);
        if(!view.isLinked())throw new IOException("A server's own client runs from its linked folder, and this profile's client was copied into the app. Link the folder instead (Setup → 2 Client).");
        if(!Files.isDirectory(view.linked.root))throw new IOException("The linked client folder is not there now. Is the SD card inserted?");
        return io.github.russianranger.esteria.core.windowsclient.WindowsClientFolder.inspect(view.linked.root,null);
    }
    /** For the question to the owner: what the program is, with its digest; read off the UI thread. */
    String[] describeWindowsClient() throws IOException {
        io.github.russianranger.esteria.core.windowsclient.WindowsClientFolder client=windowsClientFolder();
        String digest=client.sha256();
        return new String[]{client.name(),digest,client.describe(digest)};
    }
    private void allowClient(String digest) throws IOException {
        io.github.russianranger.esteria.core.windowsclient.WindowsClientFolder client=windowsClientFolder();
        Path state=root.resolve("state");
        if(!Files.isDirectory(state,java.nio.file.LinkOption.NOFOLLOW_LINKS))Files.createDirectory(state,java.nio.file.attribute.PosixFilePermissions
            .asFileAttribute(java.nio.file.attribute.PosixFilePermissions.fromString("rwx------")));
        io.github.russianranger.esteria.core.windowsclient.WindowsClientFolder.allow(state,client,digest);
        readinessAt=0;
        log("Windows client allowed sha256="+digest+" libraries="+client.libraries.size()+" programs="+client.programs.size());
        status=client.name()+" may run in this profile. The app asks again if the program changes.";
    }
    /**
     * The server's own Windows client, ready to start: the shared Wine, display and graphics support, the
     * controller AddOns, the runner with its Direct3D layer, and the Wine prefix it runs in. The program must be
     * the one the owner allowed.
     */
    private io.github.russianranger.esteria.runtime.WindowsClientSetup.Launch prepareWindowsClient(String locale) throws IOException {
        if(!io.github.russianranger.esteria.runtime.WindowsClientSetup.packaged())
            throw new IOException("This build does not include what servers' own Windows clients need. Install a build that includes it.");
        if(locale==null||!java.util.Set.of(MainActivity.CLIENT_LOCALES).contains(locale))throw new IOException("Select the client language first");
        io.github.russianranger.esteria.core.windowsclient.WindowsClientFolder client=windowsClientFolder();
        RuntimeSetup wine=new RuntimeSetup(this,root);
        GuestBridgeSetup bridges=new GuestBridgeSetup(this,root);
        TurnipSetup graphics=new TurnipSetup(this,root);
        bridges.requireWineArchive(wine.archiveSha256());graphics.requireWineArchive(wine.archiveSha256());
        installRuntime("Preparing the Wine runtime…",wine::prepare);
        installRuntime("Preparing display, input and audio support…",bridges::prepare);
        installRuntime("Preparing graphics support…",graphics::prepare);
        io.github.russianranger.esteria.core.runtime.install.ClientLaunchView.BundledAddOns addOns=null;
        if(ControllerAddOnsSetup.packaged()) {
            ControllerAddOnsSetup controller=new ControllerAddOnsSetup(this,root);
            installRuntime("Preparing the controller AddOns ("+controller.label+")…",controller::prepare);
            addOns=controller.bundled();
        }
        status="Preparing "+client.name()+" from the linked folder…";
        io.github.russianranger.esteria.runtime.WindowsClientSetup.Launch launch=
            new io.github.russianranger.esteria.runtime.WindowsClientSetup(this,root).prepare(client,locale,addOns,wine.archiveSha256(),cancelled::get);
        GameSession.prepareWindowsClient(this,root,launch,graphics,(phase,path,completed,total)->{
            keepAwake();preparationProgress(phase,path,completed,total);
            status="Setting up Windows for this client. The first time this takes a few minutes…";
        },cancelled::get);
        log("Windows client prepared sha256="+launch.digest+" locale="+locale+" consolePort="+(addOns!=null));
        return launch;
    }
    private void startEsteriaGame(String locale) throws Exception {
        clearSelectedLogs("game.");
        ServerPackage server=serverPackage();
        String label=server.recipe().label;
        if(!EsteriaServer.databasePrepared(root))throw new IOException("Prepare the "+label+" server first (Setup → Prepare).");
        // An app update can carry another server version, or rebuild the same one (its runtimes are identified
        // by the profile lock, which also pins the client). The start installs the runtimes itself, and
        // brings the database and the world data to the server's version when that changed.
        boolean runtimesCurrent=server.prepared();
        requireMaps(label);
        String chosen=locale!=null?locale:getSharedPreferences("world",MODE_PRIVATE).getString("locale","enUS");
        ServerRuntimeSetup runtime=new ServerRuntimeSetup(this,root);
        final ShaderSetup.Result[] shaders={null};
        boolean windows=activeNamed.windowsClient();
        final io.github.russianranger.esteria.runtime.WindowsClientSetup.Launch[] launch={null};
        runPreparation(START,()->{
            if(!runtimesCurrent) {
                status="Installing the updated "+label+" server's programs, content and map tools…";
                log("Server runtimes differ from this app's; installing them for server "+server.serverRevision());
                server.prepare(this::preparationProgress,cancelled::get);
            }
            bringServerForward(server,runtime);
            if(windows)launch[0]=prepareWindowsClient(chosen);
            else shaders[0]=prepareEsteriaClient(chosen,false);
        });
        if(cancelled.get())throw new RuntimeWork.CancelledException();
        Path world=requireMaps(label);
        if(windows) {
            log("Game starting recipe="+server.recipe().id+" server="+server.serverRevision()+" world="+world.getFileName()
                +" client=windows sha256="+launch[0].digest+" locale="+launch[0].locale);
            // The offline Android fixture has no graphics chip; a debug build may draw there with the runtime's software driver.
            boolean chip=!BuildConfig.DEBUG||!Files.exists(root.resolve("state/qa-software-graphics"));
            GameSession.Handle owner=GameSession.beginWindows(this,root,new GameSession.EsteriaSetup(new RuntimeSetup(this,root),runtime,server,world,launch[0]),
                new GuestBridgeSetup(this,root),chip?new TurnipSetup(this,root):null,sessionEvents());
            try{playGame(owner);}
            finally{
                rememberEsteriaLogs(null);
                String why=owner.windowsClientFailure();
                if(!why.isEmpty())log("Windows client: "+why);
            }
            return;
        }
        // ConsolePort and its setup join the client's own AddOns (prepareEsteriaClient installed them).
        io.github.russianranger.esteria.core.runtime.install.ClientLaunchView.BundledAddOns addOns=
            ControllerAddOnsSetup.packaged()?new ControllerAddOnsSetup(this,root).bundled():null;
        if(ControllerAddOnsSetup.packaged()&&addOns==null)throw new IOException("The controller AddOns are not prepared; start again");
        // The bottom-screen companion (Options → Bottom screen in game → Companion): a loopback link the client's
        // EsteriaCompanion extension connects to; the bundled add-on feeds it. It lives exactly as long as this session.
        CompanionLink companion=startCompanion(addOns!=null);
        try {
            GameSession.EsteriaSetup setup=new GameSession.EsteriaSetup(new RuntimeSetup(this,root),ShaderToolsSetup.esteria(this,root),
                shaders[0],runtime,server,world,addOns,companion==null?java.util.Map.of():companion.environment());
            log("Game starting recipe="+server.recipe().id+" server="+server.serverRevision()+" world="+world.getFileName()+" shaders="+shaders[0].generation
                +" locale="+shaders[0].locale+" companion="+(companion!=null));
            GameSession.Handle owner=GameSession.beginEsteria(this,root,setup,ownClient(),new GuestBridgeSetup(this,root),
                new TurnipSetup(this,root),sessionEvents());
            try{playGame(owner);}
            finally{rememberEsteriaLogs(null);}
        } finally {CompanionHub.stop(companion);}
    }
    /** This app's client in the build the profile's server needs. */
    private ClientRuntimeSetup ownClient() throws IOException {
        return ClientRuntimeSetup.forRecipe(this,root,activeProfile.recipe());
    }
    /** The companion's link for an Esteria session, when the player chose it and the build bundles its add-on. */
    private CompanionLink startCompanion(boolean addOnsBundled) {
        if(!addOnsBundled||BottomScreenHold.mode(this)!=BottomScreenHold.Mode.COMPANION)return null;
        try{return CompanionHub.start(this::log,this::companionInput);}
        catch(IOException|RuntimeException failure){log("Companion link not started: "+failure.getClass().getSimpleName());return null;}
    }
    /** The running game's input, for the companion's use key; null until the display is ready. */
    private io.github.russianranger.esteria.core.presentation.InputSink companionInput() {
        GameSession.Handle owner=game;
        try{return owner==null||owner.presentation()==null?null:owner.presentation().input();}
        catch(IOException unavailable){return null;}
    }
    /**
     * The Esteria client side: the shared Wine, display and graphics support, the Esteria client and its
     * shader translator, then the client's shaders. A generation already prepared for this client, tools
     * and language is selected without translating; otherwise (or with {@code rebuild}) the translator
     * runs, and a damaged generation is set aside and rebuilt.
     */
    private ShaderSetup.Result prepareEsteriaClient(String locale,boolean rebuild) throws IOException {
        if(!BuildConfig.PROOT_PACKAGED||!BuildConfig.GUEST_BRIDGES_PACKAGED||!BuildConfig.TURNIP_PACKAGED)
            throw new IOException("This build does not include the complete local game profile");
        if(locale==null||!java.util.Set.of("deDE","enGB","enUS","esES","frFR","koKR","zhCN","zhTW","enCN","enTW","esMX","ruRU").contains(locale))
            throw new IOException("Select the client language first");
        if(new GameDataImporter(root.resolve("game")).resolveCurrent()==null)
            throw new IOException("Link or import the Esteria client first (Setup → Link client folder).");
        RuntimeSetup wine=new RuntimeSetup(this,root);
        GuestBridgeSetup bridges=new GuestBridgeSetup(this,root);
        TurnipSetup graphics=new TurnipSetup(this,root);
        ClientRuntimeSetup client=ownClient();
        ShaderToolsSetup tools=ShaderToolsSetup.esteria(this,root);
        // Every provider must pair with the one Wine before any of them is installed.
        bridges.requireWineArchive(wine.archiveSha256());graphics.requireWineArchive(wine.archiveSha256());
        client.requireWineArchive(wine.archiveSha256());tools.requireWineArchive(wine.archiveSha256());
        preparationProgress("esteria-client-runtime","",0,-1);
        installRuntime("Preparing the Wine runtime…",wine::prepare);
        installRuntime("Preparing display, input and audio support…",bridges::prepare);
        installRuntime("Preparing graphics support…",graphics::prepare);
        RuntimeInstaller.Result installed=installRuntime("Preparing the Esteria client files…",client::prepare);
        log("Esteria client prepared generation="+installed.generation+" revision="+client.sourceRevision()+" build="+client.buildId()
            +" gameRuntimeQualified=false");
        installed=installRuntime("Preparing the Esteria shader translator…",tools::prepare);
        log("Esteria shader tools prepared generation="+installed.generation+" revision="+tools.revision()+" archiveSha256="+tools.archiveSha256());
        if(ControllerAddOnsSetup.packaged()) {
            ControllerAddOnsSetup addOns=new ControllerAddOnsSetup(this,root);
            installed=installRuntime("Preparing the controller AddOns ("+addOns.label+")…",addOns::prepare);
            log("Esteria controller AddOns prepared generation="+installed.generation+" label="+addOns.label+" archiveSha256="+addOns.archiveSha256());
        }
        preparationProgress("esteria-client-shaders","",0,-1);
        status="Checking the Esteria client's shaders…";
        RuntimeWork.Progress progress=(phase,path,completed,total)->{
            keepAwake();preparationProgress(phase,path,completed,total);
            status=(phase.startsWith("shaders-generating")||phase.startsWith("shaders-child")||phase.startsWith("shaders-WORLD")
                ?"Translating the Esteria client's shaders. The first time this takes a while; keep the device charging…"
                :"Preparing the Esteria client's shaders…")+(path==null||path.isEmpty()?"":"\n"+path);
        };
        ShaderSetup.retryPendingCleanup(this,root);
        // The client stays unchanged while its shaders are selected or translated, as for map packs.
        try(io.github.russianranger.esteria.core.runtime.ExclusiveFileLease imported=io.github.russianranger.esteria.core.runtime.ExclusiveFileLease
                .acquire(root.resolve("game/import.lock"),"The client is in use by another operation")) {
            if(!rebuild) {
                try(ShaderSetup.Handle owner=ShaderSetup.begin(this,root,wine,tools,locale)) {
                    ShaderSetup.Result selected=owner.selectPrepared(progress,cancelled::get);
                    log("Esteria shaders selected generation="+selected.generation+" modules="+selected.outputFiles+" locale="+selected.locale);
                    return selected;
                } catch(RuntimeWork.CancelledException stop) {throw stop;}
                catch(IOException none) {log("Esteria shaders need preparation: "+none.getMessage());}
            }
            status="Translating the Esteria client's shaders. The first time this takes a while; keep the device charging…";
            try(ShaderSetup.Handle owner=ShaderSetup.begin(this,root,wine,tools,locale)) {
                ShaderSetup.Result prepared;
                try{prepared=owner.repair(progress,cancelled::get);}
                finally{rememberLogs(owner.diagnosticLogs());}
                String leftOut=esteriaShadersLeftOut(prepared);
                log("Esteria shaders prepared generation="+prepared.generation+" modules="+prepared.outputFiles+" bytes="+prepared.outputBytes
                    +" locale="+prepared.locale+(leftOut.isEmpty()?"":" leftOut="+leftOut));
                return prepared;
            }
        }
    }
    private interface RuntimeStep { RuntimeInstaller.Result prepare(RuntimeWork.Progress progress,RuntimeWork.Cancellation cancelled) throws IOException; }
    private RuntimeInstaller.Result installRuntime(String label,RuntimeStep step) throws IOException {
        status=label;final long[] last={0};
        return step.prepare((phase,path,completed,total)->{
            keepAwake();long now=android.os.SystemClock.elapsedRealtime();
            if(now-last[0]>=250||completed==total){last[0]=now;status=label+"\n"+mib(completed)+(total>=0?" / "+mib(total):"")+" MiB";}
        },cancelled::get);
    }
    /** What the shader translation left out, from the report beside its receipt; empty when nothing was.
     * The first items of each kind, with their reasons, go to the log (the report itself stays private). */
    private String esteriaShadersLeftOut(ShaderSetup.Result shaders) {
        try {
            Path report=root.resolve("state/shader-work/shaders/generations").resolve(shaders.generation).resolve("left-out.json");
            if(!Files.isRegularFile(report,java.nio.file.LinkOption.NOFOLLOW_LINKS)||Files.size(report)>(1<<20))return "";
            JSONObject parsed=new JSONObject(new String(Files.readAllBytes(report),StandardCharsets.UTF_8));
            JSONObject counts=parsed.getJSONObject("counts");
            StringBuilder text=new StringBuilder(),detail=new StringBuilder();
            for(String kind:new String[]{"archives","listfiles","containers","records"}) {
                int count=counts.optInt(kind);
                if(count<=0)continue;
                text.append(text.length()==0?"":", ").append(count).append(' ').append(kind);
                org.json.JSONArray items=parsed.optJSONArray(kind);
                for(int index=0;items!=null&&index<Math.min(8,items.length());index++) {
                    String item=items.getJSONObject(index).toString();
                    detail.append("\n  ").append(kind).append(": ").append(item,0,Math.min(200,item.length()));
                }
            }
            if(detail.length()>0)log("Esteria shaders left out ("+text+"), first of each:"+detail);
            return text.toString();
        } catch(IOException|org.json.JSONException|RuntimeException unavailable) {return "";}
    }
    private void prepareServerRuntime() throws IOException { prepareServerRuntime(true); }
    /**
     * The shared Ubuntu dependency runtime and the world data tools; with {@code stockServer}, also the
     * stock server programs, content and extractors. The Esteria profile brings its own programs and
     * content, and its runtimes share those store names, so it never installs the stock ones there.
     */
    private void prepareServerRuntime(boolean stockServer) throws IOException {
        preparationProgress("world-server-runtime","",0,-1);
        status = "Preparing bundled database and server dependencies…";
        ServerRuntimeSetup setup = new ServerRuntimeSetup(this, root);
        ServerProgramsSetup programs = stockServer && BuildConfig.SERVER_PROGRAMS_PACKAGED ? new ServerProgramsSetup(this, root) : null;
        ServerContentSetup content = stockServer && BuildConfig.SERVER_CONTENT_PACKAGED ? new ServerContentSetup(this, root) : null;
        ServerExtractorsSetup extractors = stockServer && BuildConfig.SERVER_EXTRACTORS_PACKAGED ? new ServerExtractorsSetup(this, root) : null;
        ServerDataToolsSetup dataTools = BuildConfig.SERVER_DATA_TOOLS_PACKAGED ? new ServerDataToolsSetup(this,root) : null;
        // Validate the complete selected pair before either installation can change its pointer.
        if (programs != null) programs.requireServerRuntimeArchive(setup.archiveSha256());
        if (content != null) content.requireServerRuntimeArchive(setup.archiveSha256());
        if (extractors != null) extractors.requireServerRuntimeArchive(setup.archiveSha256());
        if (dataTools != null) dataTools.requireServerRuntimeArchive(setup.archiveSha256());
        final long[] lastUpdate = {0};
        // prepare() reuses a verified dependency generation without opening its archive.
        // Continue after reuse so an app update can add a new programs generation.
        RuntimeInstaller.Result result = setup.prepare((phase, path, completed, total) -> {
            keepAwake();
            long now = android.os.SystemClock.elapsedRealtime();
            if (now - lastUpdate[0] >= 250 || completed == total) {
                lastUpdate[0] = now;
                status = "Preparing database and server dependencies…\n" + mib(completed)
                        + (total >= 0 ? " / " + mib(total) : "") + " MiB"
                        + (path == null || path.isEmpty() ? "" : "\n" + path);
            }
        }, cancelled::get);
        log("Server dependencies prepared generation=" + result.generation + " reusedFiles=" + result.reusedFiles
                + " copiedBytes=" + result.copiedBytes + " hardLinkCopies=" + result.hardLinkCopies
                + " hardLinkCopyBytes=" + result.hardLinkCopyBytes + " directorySyncSupported=" + result.directorySyncSupported
                + " mysqlVersion=" + setup.expectedMysqlVersion() + " gameRuntimeQualified=false");
        if (programs != null) {
            status = "Preparing bundled server programs…";
            RuntimeInstaller.Result installed = programs.prepare(setup.archiveSha256(), (phase, path, completed, total) -> {
                keepAwake();
                long now = android.os.SystemClock.elapsedRealtime();
                if (now - lastUpdate[0] >= 250 || completed == total) {
                    lastUpdate[0] = now;
                    status = "Preparing bundled server programs…\n" + mib(completed)
                            + (total >= 0 ? " / " + mib(total) : "") + " MiB"
                            + (path == null || path.isEmpty() ? "" : "\n" + path);
                }
            }, cancelled::get);
            log("Server programs prepared generation=" + installed.generation + " revision=" + BuildConfig.SERVER_PROGRAMS_REVISION
                    + " archiveSha256=" + programs.archiveSha256() + " sourcePinSha256=" + BuildConfig.SERVER_PROGRAMS_PIN
                    + " reusedFiles=" + installed.reusedFiles + " copiedBytes=" + installed.copiedBytes
                    + " androidRuntimeQualified=false gameRuntimeQualified=false");
        }
        if (content != null) {
            status = "Preparing bundled server data…";
            RuntimeInstaller.Result installed = content.prepare(setup.archiveSha256(), (phase, path, completed, total) -> {
                keepAwake();
                long now = android.os.SystemClock.elapsedRealtime();
                if (now - lastUpdate[0] >= 250 || completed == total) {
                    lastUpdate[0] = now;
                    status = "Preparing bundled server data…\n" + mib(completed)
                            + (total >= 0 ? " / " + mib(total) : "") + " MiB";
                }
            }, cancelled::get);
            log("Server source content prepared generation=" + installed.generation
                    + " archiveSha256=" + content.archiveSha256() + " receiptSha256=" + content.receiptSha256()
                    + " reusedFiles=" + installed.reusedFiles + " copiedBytes=" + installed.copiedBytes
                    + " schemaInitialized=false gameRuntimeQualified=false");
        }
        if (extractors != null) {
            status = "Preparing bundled data tools…";
            RuntimeInstaller.Result installed = extractors.prepare(setup.archiveSha256(), (phase, path, completed, total) -> {
                keepAwake();
                long now = android.os.SystemClock.elapsedRealtime();
                if (now - lastUpdate[0] >= 250 || completed == total) {
                    lastUpdate[0] = now;
                    status = "Preparing bundled data tools…\n" + mib(completed)
                            + (total >= 0 ? " / " + mib(total) : "") + " MiB";
                }
            }, cancelled::get);
            log("Server extractors prepared generation=" + installed.generation + " archiveSha256=" + extractors.archiveSha256()
                    + " reusedFiles=" + installed.reusedFiles + " copiedBytes=" + installed.copiedBytes
                    + " clientDataConverted=false customDataLoadOrderQualified=false androidRuntimeQualified=false");
        }
        if(dataTools!=null) {
            status="Preparing world data tools…";
            RuntimeInstaller.Result installed=dataTools.prepare(setup.archiveSha256(),(phase,path,completed,total)->
                status="Preparing world data tools…\n"+mib(completed)+(total>=0?" / "+mib(total):"")+" MiB",cancelled::get);
            log("Composed data tools prepared generation="+installed.generation+" archiveSha256="+dataTools.archiveSha256()
                +" clientDataConverted=false worldQualified=false");
        }
        status = programs == null
                ? "Database and server dependencies are prepared. Local server startup is still under development."
                : "Database dependencies and server programs are prepared. Local server startup is still under development.";
    }
    private void prepareWorld(String locale)throws IOException {
        worldOperation(locale,null,false);
    }
    private void selectPreparedWorld(String locale)throws IOException {
        RuntimeSetup wine=new RuntimeSetup(this,root);ClientRuntimeSetup client=new ClientRuntimeSetup(this,root);
        GuestBridgeSetup bridges=new GuestBridgeSetup(this,root);TurnipSetup turnip=new TurnipSetup(this,root);
        try {
            client.requireWineArchive(wine.archiveSha256());bridges.requireWineArchive(wine.archiveSha256());turnip.requireWineArchive(wine.archiveSha256());
            if(client.current()==null||bridges.current()==null||turnip.current()==null)
                throw new IOException("The matching reconstructed client, presentation or graphics provider is not installed");
        }catch(IOException error){throw new LocalWorldSetup.PreparationRequired(LocalWorldSetup.Component.CLIENT_RUNTIME,error);}
        worldOperation(locale,null,true);
    }
    private void worldOperation(String locale,LocalWorldSetup.Component repair,boolean selectOnly)throws IOException {
        // Keep the previous fixed logs until a replacement owner supplies its paths.
        preparationProgress("world-admission","",0,-1);
        if(locale==null||!java.util.Set.of("deDE","enGB","enUS","esES","frFR","koKR","zhCN","zhTW","enCN","enTW","esMX","ruRU").contains(locale))
            throw new IOException("Select the language of the imported client before preparing the world");
        if(repair==LocalWorldSetup.Component.DATABASE) {
            try{log("Database slots before named repair "+ServerInstallationSetup.retainedDiagnostics(root));}
            catch(IOException error){log("Database slot inspection incomplete: "+error.getMessage());}
        }
        boolean shaderOnly=repair==LocalWorldSetup.Component.SHADERS;
        if(!BuildConfig.SHADER_TOOLS_PACKAGED||(!shaderOnly&&(!BuildConfig.SERVER_RUNTIME_PACKAGED||!BuildConfig.SERVER_PROGRAMS_PACKAGED||
                !BuildConfig.SERVER_CONTENT_PACKAGED||!BuildConfig.SERVER_DATA_TOOLS_PACKAGED)))
            throw new IOException("This build does not include the complete source-qualified local world setup profile");
        preparedWorld=null;pendingUiReview=null;
        RuntimeSetup wine=new RuntimeSetup(this,root);ShaderToolsSetup shaders=new ShaderToolsSetup(this,root);
        if(!selectOnly&&repair==null){
            preparationProgress("world-graphics-check","",0,-1);
            if(BuildConfig.TURNIP_PACKAGED)verifyGraphics(wine,new TurnipSetup(this,root));
        }
        status=selectOnly?"Selecting prepared local components…":repair==null?"Preparing and fully verifying the local world…":"Repairing "+repair.label+"…";
        // Four GiB is a conservative free-space policy for fresh database work,
        // separate from imported/extracted assets; no device footprint claim.
        LocalWorldSetup.Handle owner;
        if(shaderOnly)owner=LocalWorldSetup.beginShaderRepair(this,root,wine,shaders,locale);
        else {
            ServerRuntimeSetup server=new ServerRuntimeSetup(this,root);
            ServerProgramsSetup programs=new ServerProgramsSetup(this,root);
            ServerContentSetup content=new ServerContentSetup(this,root);
            ServerDataToolsSetup tools=new ServerDataToolsSetup(this,root);
            owner=LocalWorldSetup.begin(this,root,server,programs,content,tools,wine,shaders,locale,1,4L<<30,this::preparationProgress);
        }
        worldSetup=owner;
        Throwable operationFailure=null;LocalWorldSetup.Result result;
        try {
            RuntimeWork.Progress progress=(phase,path,completed,total)->{keepAwake();preparationProgress(phase,path,completed,total);};
            if(shaderOnly){
                ShaderSetup.Result repaired=owner.repairShaders(progress,cancelled::get);
                log("Shader repair verified generation="+repaired.generation+" files="+repaired.outputFiles+" bytes="+repaired.outputBytes);
                status="Shaders are ready for the selected import. Start local game to check the next component.";
                return;
            }
            result=selectOnly?owner.selectPrepared(progress,cancelled::get):repair==null?owner.prepare(progress,cancelled::get):owner.repair(repair,progress,cancelled::get);
            log((selectOnly?"World setup reused":"World setup completed")+" dataGeneration="+result.data.generation+" shaders="+result.shaders.generation
                +" installation="+result.installation.slotId+" reusedInstallation="+result.reusedInstallation
                +(selectOnly?" reason=source-import-provider-helper-receipts-match extractionInvocations=0 shaderCompilerInvocations=0 runtimeDownloads=0 clientCopiedBytes=0 integrity=verify-under-new-session-ownership":"")
                +" worldQualified=false gameplayQualified=false");
        }catch(IOException|RuntimeException error){operationFailure=error;throw error;}
        finally {
            rememberLogs(owner.diagnosticLogs());
            IOException cleanup=closeWorldSetup(owner);
            String installation=owner.installationDiagnostic();
            if(installation!=null)log("Database installation "+installation+" cleanup="+(cleanup==null?"finished":"failed"));
            if(cleanup!=null&&cleanup!=operationFailure){if(operationFailure!=null)operationFailure.addSuppressed(cleanup);else throw cleanup;}
        }
        preparedWorld=result;
        getSharedPreferences("world",MODE_PRIVATE).edit().putString("locale",locale).apply();
        status=selectOnly?"Reusing prepared world data, shaders and saved database; checking integrity at session startup.":"World data, shaders and the local database are prepared. World entry has not yet been validated.";
        if(!selectOnly)sealWorldDataIndex(result);
    }
    /** Preparation already owns the device's time: seal the private world-data
     * integrity index now so the first start compares file stats instead of
     * re-reading every prepared byte. Prepared data stays valid without it; the
     * first session then seals it exactly as before. Stop still stops. */
    private void sealWorldDataIndex(LocalWorldSetup.Result result)throws IOException {
        long began=System.nanoTime();
        try {
            RuntimeWork.Progress progress=(phase,path,completed,total)->{keepAwake();preparationProgress(phase,path,completed,total);};
            boolean sealed=LocalServerSession.sealPreparedDataIndex(this,result,progress,cancelled::get);
            log("World data integrity index "+(sealed?"sealed":"already current")+" dataGeneration="+result.data.generation
                +" elapsedSeconds="+java.util.concurrent.TimeUnit.NANOSECONDS.toSeconds(System.nanoTime()-began));
            status=sealed?"World data, shaders and the local database are prepared. The first start reuses the sealed integrity index. World entry has not yet been validated."
                :"World data, shaders and the local database are prepared. World entry has not yet been validated.";
        }catch(RuntimeWork.CancelledException stopped){
            log("World data integrity index stopped; the first start will verify world data in full");throw stopped;
        }catch(IOException|WorldPreparationDiagnostics.MemoryPause deferred){
            String reason=deferred.getMessage()==null?deferred.getClass().getSimpleName():deferred.getMessage();
            log("World data integrity index deferred to the first start: "+(reason.length()>160?reason.substring(0,160):reason));
            status="World data, shaders and the local database are prepared. The first start verifies world data in full. World entry has not yet been validated.";
        }
    }
    /** Explicit setup checks the installed driver before lengthy extraction or
     * SQL. The Service keeps cleanup ownership and logs through cancellation. */
    private void verifyGraphics(RuntimeSetup wine,TurnipSetup graphics)throws IOException {
        graphicsProbeFacts=Map.of("turnip.probe.result","pending","turnip.probe.gameplayQualified","false");
        TurnipReadinessProbe.Handle owner;
        try {
            TurnipReadinessProbe.Handle prior=TurnipReadinessProbe.pendingCleanup(this);
            if(prior!=null) {
                graphicsProbe=prior;
                IOException cleanup=closeGraphicsProbe(prior);
                if(cleanup!=null)throw cleanup;
            }
            owner=TurnipReadinessProbe.begin(this,wine,graphics);
        }catch(IOException|RuntimeException error){
            graphicsProbeFacts=Map.of("turnip.probe.result","not-started","turnip.probe.failureStage","admission-or-prior-cleanup",
                "turnip.probe.gameplayQualified","false");
            throw error;
        }
        graphicsProbe=owner;Throwable operationFailure=null;
        try {
            status="Checking graphics support…";
            rememberLogs(owner.diagnosticLogs());
            TurnipReadinessProbe.Result result=owner.run((phase,path,completed,total)->{
                keepAwake();
                if(activePreparationIo!=null)preparationProgress(phase,path,completed,total);
            },cancelled::get);
            graphicsProbeFacts=result.diagnosticFacts();
            log("Graphics component readback passed deviceId="+result.deviceId+" elapsedMillis="+result.elapsedMillis
                +" driverGeneration="+result.driverGeneration+" wineGeneration="+result.wineGeneration+" gameplayQualified=false");
        }catch(IOException|RuntimeException error){
            graphicsProbeFacts=Map.of("turnip.probe.result","failed","turnip.probe.gameplayQualified","false");
            operationFailure=error;throw error;
        }finally {
            IOException cleanup=closeGraphicsProbe(owner);
            if(cleanup!=null&&cleanup!=operationFailure){if(operationFailure!=null)operationFailure.addSuppressed(cleanup);else throw cleanup;}
        }
    }
    private IOException closeGraphicsProbe(TurnipReadinessProbe.Handle owner) {
        IOException failure=null;boolean interrupted=Thread.interrupted();
        while(owner.state()!=TurnipReadinessProbe.State.CLOSED) {
            keepAwake();rememberLogs(owner.diagnosticLogs());
            try{owner.close(Duration.ofSeconds(2));}
            catch(IOException error){if(failure==null)failure=error;else if(failure!=error&&failure.getSuppressed().length<15)failure.addSuppressed(error);}
            catch(RuntimeException error){IOException wrapped=new IOException("Graphics cleanup failed; ownership retained",error);
                if(failure==null)failure=wrapped;else if(failure.getSuppressed().length<15)failure.addSuppressed(wrapped);}
            if(owner.state()!=TurnipReadinessProbe.State.CLOSED) {
                status="Stopping the graphics check safely…";
                try{Thread.sleep(100);}catch(InterruptedException ignored){interrupted=true;}
            }
        }
        rememberLogs(owner.diagnosticLogs());graphicsProbe=null;
        if(interrupted)Thread.currentThread().interrupt();return failure;
    }
    /** Keep the foreground operation busy while actual cleanup is outstanding.
     * This worker is the explicit retry mechanism; no new setup/import can run. */
    private IOException closeWorldSetup(LocalWorldSetup.Handle owner) {
        IOException failure=null;boolean interrupted=Thread.interrupted();
        while(owner.state()!=LocalWorldSetup.State.CLOSED) {
            keepAwake();
            rememberLogs(owner.diagnosticLogs());
            try{owner.close(Duration.ofSeconds(20));}
            catch(IOException error){if(failure==null)failure=error;else if(failure!=error&&failure.getSuppressed().length<15)failure.addSuppressed(error);}
            catch(RuntimeException error){IOException wrapped=new IOException("Local setup cleanup failed; ownership retained",error);
                if(failure==null)failure=wrapped;else if(failure.getSuppressed().length<15)failure.addSuppressed(wrapped);}
            if(owner.state()!=LocalWorldSetup.State.CLOSED) {
                status="Stopping local setup safely. Data remains in use until cleanup finishes…";
                try{Thread.sleep(250);}catch(InterruptedException ignored){interrupted=true;}
            }
        }
        rememberLogs(owner.diagnosticLogs());
        worldSetup=null;if(interrupted)Thread.currentThread().interrupt();return failure;
    }
    private void exportBundle(Uri destination) throws Exception {
        if (destination == null || !"content".equals(destination.getScheme())) throw new IOException("No export destination selected");
        String previousStatus = status; supportStatus = "Writing support bundle…";
        Map<String, String> facts = new LinkedHashMap<>();
        facts.put("app.id", BuildConfig.APPLICATION_ID); facts.put("app.version", BuildConfig.VERSION_NAME);
        facts.put("app.sourceRevision", BuildConfig.SOURCE_REVISION);
        facts.put("buildPin.preparedClient", BuildConfig.CLIENT_REVISION);
        facts.put("buildPin.client", BuildConfig.CLIENT_REVISION); facts.put("buildPin.server", BuildConfig.SERVER_REVISION);
        facts.put("app.versionCode", String.valueOf(BuildConfig.VERSION_CODE));
        io.github.russianranger.esteria.core.profile.ServerProfile profile=activeProfile;
        facts.put("content.profile",ContentProfile.active());
        String layout=clientLayout();
        if(layout!=null)facts.put("client.layout",layout);
        facts.put("content.label",profile==null?ContentProfile.LABEL:profile.label);
        // Named profiles by slot and template (names are the owner's own labels and stay out of bundles).
        io.github.russianranger.esteria.core.profile.ProfileRegistry.Profile named=activeNamed;
        facts.put("profiles.active",named==null?"unknown":named.slot);
        StringBuilder registered=new StringBuilder();
        for(io.github.russianranger.esteria.core.profile.ProfileRegistry.Profile item:namedProfiles())
            registered.append(registered.length()==0?"":",").append(item.slot).append(':').append(item.family)
                .append(profileHasFiles(item.slot)?":files":":empty");
        facts.put("profiles.registered",registered.toString());
        StringBuilder clients=new StringBuilder();
        for(io.github.russianranger.esteria.core.profile.ProfileRegistry.Profile item:namedProfiles()) {
            boolean active=named!=null&&item.slot.equals(named.slot);
            String held=active?clientFiles:profileHasClient(item.slot)?"parked client":"none";
            clients.append(clients.length()==0?"":",").append(item.slot).append(':').append(held);
        }
        facts.put("profiles.clients",clients.toString());
        facts.put("client.fit",clientFitFact());
        if(profile!=null&&!profile.isStock()) {
            facts.put("buildPin.esteriaServer",BuildConfig.ESTERIA_SERVER_REVISION);
            facts.put("buildPin.esteriaClient",BuildConfig.ESTERIA_CLIENT_REVISION);
            facts.put("buildPin.controllerAddOns",ControllerAddOnsSetup.packaged()?BuildConfig.ESTERIA_CONTROLLER_ADDONS_SHA256:"none");
            facts.put("content.compatibility","The stock content check does not apply to the "+profile.label+" profile");
            serverFacts(profile,named,facts);
        } else {
            try { facts.put("content.compatibility",inspectStockClient(getSharedPreferences("world",MODE_PRIVATE).getString("locale","enUS"),false).toText()); }
            catch(IOException failure){facts.put("content.compatibility",failure.getMessage());}
        }
        facts.put("android.api", String.valueOf(Build.VERSION.SDK_INT)); facts.put("android.release", Build.VERSION.RELEASE);
        facts.put("device.model", Build.MODEL); facts.put("device.manufacturer", Build.MANUFACTURER);
        facts.put("device.abis", android.text.TextUtils.join(",", Build.SUPPORTED_ABIS));
        // Kernel release decides which Wine synchronization backends are possible (futex_waitv 5.16, ntsync 6.14).
        String kernel = System.getProperty("os.version", "");
        facts.put("device.kernelRelease", kernel.matches("[0-9A-Za-z._+-]{1,96}") ? kernel : "unavailable");
        io.github.russianranger.esteria.runtime.SessionMemoryFlight.lowMemoryKillerFacts(this,facts);
        facts.put("status", previousStatus); facts.put("runtime.qualified", "false");
        facts.put("operation.busy", Boolean.toString(busy.get()));
        facts.put("operation.action", activeAction == null ? "none" : activeAction);
        facts.put("operation.id",operationIdForLog);
        facts.put("operation.elapsedSeconds",Long.toString(operationBeganNanos==0?0:java.util.concurrent.TimeUnit.NANOSECONDS.toSeconds(System.nanoTime()-operationBeganNanos)));
        facts.put("preparation.selectedSpeed",preparationSpeed().id);
        facts.put("storage.maintenance.summary",storageStatus);
        if (Build.VERSION.SDK_INT >= 29) facts.put("operation.foregroundServiceType", Integer.toString(getForegroundServiceType()));
        facts.putAll(ProcessExitDiagnostics.collect(this));
        try{facts.put("database.retained.slots",new JSONObject(ServerInstallationSetup.retainedDiagnostics(root)).toString());}
        catch(IOException unavailable){facts.put("database.retained.inspection","unavailable");}
        ImportDiagnostics importDiagnostic = lastImport;
        if (importDiagnostic != null) facts.putAll(importDiagnostic.facts());
        WorldPreparationDiagnostics preparationDiagnostic=lastPreparation;
        if(preparationDiagnostic!=null)facts.putAll(preparationDiagnostic.facts());
        facts.put("support.ownedLogsRejected",Integer.toString(supportLogRejected));
        facts.put("support.ownedLogsRecoveryReason",supportLogRecoveryReason);
        GameSession.Handle gameOwner=game;
        android.content.SharedPreferences display=getSharedPreferences("game-display",MODE_PRIVATE);
        facts.put("game.frameCap.nextStart",String.valueOf(display.getInt("frameCap",30)));
        facts.put("game.input.lookPercent",String.valueOf(display.getInt("lookPercent",100)));
        // Counts and states only (MainActivity.noteGameInputSummary): no keys, text or positions.
        facts.put("game.lastSession.input",display.getString("lastSessionInput","none recorded"));
        facts.put("game.bottomScreen.hold",Boolean.toString(display.getBoolean(BottomScreenHold.PREFERENCE,true)));
        facts.put("game.bottomScreen.mode",BottomScreenHold.mode(this).name().toLowerCase(java.util.Locale.ROOT));
        facts.put("game.bottomScreen.showing",Boolean.toString(BottomScreenHold.showing()));
        // Counts only: the link's port and token never leave the session.
        for(java.util.Map.Entry<String,String> fact:CompanionHub.facts().entrySet())facts.put("game.companion."+fact.getKey(),fact.getValue());
        facts.put("runtime.prootSeccompAcceleration.nextStart",Boolean.toString(ProotProcess.seccompAcceleration(this)));
        io.github.russianranger.esteria.runtime.ServerSettingsStore.supportFacts(this,facts);
        io.github.russianranger.esteria.serverbuild.ServerBuild.supportFacts(this,root,facts);
        sourceFacts(facts);
        // Whether the active profile's configuration can be read for server settings (no path, no values).
        try{facts.put("server.settings.configurationReadable",Boolean.toString(
            io.github.russianranger.esteria.runtime.ServerSettingsStore.configurations(this,activeProfile)!=null));}
        catch(IOException|RuntimeException unreadable){facts.put("server.settings.configurationReadable","unreadable");}
        String lastSession=getSharedPreferences("session",MODE_PRIVATE).getString("lastSessionObservations",null);
        if(lastSession!=null && lastSession.length()<=8192)facts.put("game.lastSession.observations",lastSession);
        String lastHeat=getSharedPreferences("session",MODE_PRIVATE).getString("lastSessionThermal",null);
        if(lastHeat!=null && lastHeat.length()<=8192)facts.put("game.lastSession.thermal",lastHeat);
        android.content.SharedPreferences sessionRecord=getSharedPreferences("session",MODE_PRIVATE);
        String lastMemory=sessionRecord.getString("lastSessionMemory",null);
        if(lastMemory!=null && lastMemory.length()<=8192)facts.put("game.lastSession.memory",lastMemory);
        io.github.russianranger.esteria.runtime.SessionMemoryFlight.supportFacts(this,gameOwner!=null,facts);
        String interruptedMemory=sessionRecord.getString("interruptedSessionMemory",null);
        if(interruptedMemory!=null && interruptedMemory.length()<=8192)facts.put("game.interruptedSession.memory",interruptedMemory);
        String liveMemory=sessionRecord.getString("liveSessionMemory",null);
        // Without a running owner, a live record is a session that ended before cleanup.
        if(liveMemory!=null && liveMemory.length()<=8192)facts.put(gameOwner!=null?"game.currentSession.memory":"game.interruptedSession.memory",liveMemory);
        if(gameOwner!=null && gameOwner.presentation()!=null) {
            facts.put("game.frameCap.session",String.valueOf(gameOwner.presentation().frameCap()));
            facts.putAll(gameOwner.presentation().presentationFacts());
        }
        facts.put("game.retained",Boolean.toString(gameOwner!=null));
        facts.put("game.lastRecoveryRequired",Boolean.toString(lastRecoveryRequired));
        facts.put("game.lastClientExitAcknowledged",Boolean.toString(lastClientExitAcknowledged));
        facts.put("game.characterSaveQualified","false");
        try {
            Path imported=new GameDataImporter(root.resolve("game")).resolveCurrent();
            ImportedClientView clientView=imported==null?null:ImportedClientView.of(imported);
            if(clientView!=null) {
                // Source kind only; the linked folder's path stays out of the bundle.
                facts.put("import.client.source",clientView.isLinked()?"linked-folder":"imported-copy");
                if(clientView.isLinked()) {
                    facts.put("import.client.linkedBinds",String.valueOf(clientView.linked.binds().size()));
                    facts.put("import.client.linkedFiles",String.valueOf(clientView.linked.fileNames().size()));
                    facts.put("import.client.launchLayout",clientView.linked.launchSummary());
                    facts.put("import.client.topLevel",clientView.linked.topLevelSummary());
                    facts.put("import.client.looseAddOnFolders",Integer.toString(clientView.linked.addOnFolders().size()));
                    facts.put("import.client.looseAddOns",looseAddOnNames(clientView.linked.addOnFolders()));
                    // The launch check: the full check reads every file and kept large exports waiting minutes.
                    facts.put("import.client.linkedAvailableScope","launch");
                    try{clientView.requireLaunchAvailable(null);facts.put("import.client.linkedAvailable","true");}
                    catch(IOException unavailable){facts.put("import.client.linkedAvailable","false");}
                }
            }
            ContentPackageLayout.ServerManifest supplied=clientView==null?null:clientView.serverManifest();
            facts.put("import.serverData.supplied",Boolean.toString(supplied!=null));
            if(supplied!=null){facts.put("import.serverData.mode",supplied.mode);
                facts.put("import.serverData.manifestSha256",supplied.manifestSha256);
                facts.put("import.serverData.clientProviderOrderSha256",supplied.clientProviderOrderSha256);
                facts.put("import.serverData.provenance","user-supplied-format-checked-not-world-qualified");}
        }catch(IOException invalid){facts.put("import.serverData.selection","unavailable-or-invalid");}
        if(gameOwner!=null) {
            rememberLogs(gameOwner.diagnosticLogs());
            collectWrapperUsage(facts, "game.usage.", gameOwner);
            facts.put("game.state",gameOwner.state().name());
            facts.put("game.clientAlive",Boolean.toString(gameOwner.isClientAlive()));
            facts.put("game.needsExplicitForceStop",Boolean.toString(gameOwner.needsForceStop()));
            facts.put("game.recoveryRequired",Boolean.toString(gameOwner.recoveryRequired()));
            facts.put("game.handoffRecoveryRequired",Boolean.toString(gameOwner.handoffRecoveryRequired()));
            if(gameOwner.presentation()!=null) {
                long[] metrics=gameOwner.presentation().diagnostics();
                facts.put("game.presentation.ready",Long.toString(metrics[0]));
                facts.put("game.presentation.children",Long.toString(metrics[2]));
                facts.put("game.presentation.failed",Long.toString(metrics[3]));
            }
        }
        LocalWorldSetup.Handle setupOwner=worldSetup;
        StockClientSetup.Handle stockOwner=stockSetup;
        facts.put("stockSetup.retained",Boolean.toString(stockOwner!=null));
        if(stockOwner!=null){facts.put("stockSetup.state",stockOwner.state().name());rememberLogs(stockOwner.diagnosticLogs());}
        facts.put("worldSetup.retained",Boolean.toString(setupOwner!=null));
        facts.putAll(graphicsProbeFacts);
        TurnipReadinessProbe.Handle probeOwner=graphicsProbe;
        facts.put("turnip.probe.retained",Boolean.toString(probeOwner!=null));
        if(probeOwner!=null){facts.put("turnip.probe.state",probeOwner.state().name());rememberLogs(probeOwner.diagnosticLogs());}
        if(setupOwner!=null){facts.put("worldSetup.state",setupOwner.state().name());rememberLogs(setupOwner.diagnosticLogs());}
        LocalWorldSetup.Result world=preparedWorld;
        if(world!=null) {
            facts.put("worldSetup.dataGeneration",world.data.generation);
            facts.put("worldSetup.shaderGeneration",world.shaders.generation);
            facts.put("worldSetup.installationSlot",world.installation.slotId);
            facts.put("worldSetup.gameplayQualified","false");
        }
        try {
            RuntimeSetup setup = new RuntimeSetup(this, root);
            facts.put("runtime.client.archiveSha256", setup.archiveSha256());
            facts.put("runtime.client.sourcePinSha256", setup.sourcePinSha256());
            facts.put("runtime.client.expectedGeneration", setup.generation());
            facts.put("runtime.client.privatePeCopyRequested", String.valueOf(setup.wineEnvironment().containsKey("WINE_ANDROID_PRIVATE_PE_COPY")));
            facts.put("runtime.client.prepared", String.valueOf(setup.current() != null));
        } catch (IOException error) {
            facts.put("runtime.client.prepared", "false");
            facts.put("runtime.client.installationError", error.getMessage());
        }
        facts.put("runtime.server.packaged", String.valueOf(BuildConfig.SERVER_RUNTIME_PACKAGED));
        facts.put("runtime.server.prepared", "false");
        if (BuildConfig.SERVER_RUNTIME_PACKAGED) {
            try {
                ServerRuntimeSetup setup = new ServerRuntimeSetup(this, root);
                facts.put("runtime.server.archiveSha256", setup.archiveSha256());
                facts.put("runtime.server.expectedGeneration", setup.generation());
                facts.put("runtime.server.expectedMysqlVersion", setup.expectedMysqlVersion());
                facts.put("runtime.server.prepared", String.valueOf(setup.current() != null));
            } catch (IOException error) {
                facts.put("runtime.server.installationError", error.getMessage());
            }
        }
        facts.put("runtime.serverPrograms.packaged", String.valueOf(BuildConfig.SERVER_PROGRAMS_PACKAGED));
        facts.put("runtime.serverPrograms.prepared", "false");
        facts.put("runtime.serverPrograms.androidExecutionQualified", "false");
        if (BuildConfig.SERVER_PROGRAMS_PACKAGED) {
            facts.put("runtime.serverPrograms.sourceRevision", BuildConfig.SERVER_PROGRAMS_REVISION);
            facts.put("runtime.serverPrograms.sourcePinSha256", BuildConfig.SERVER_PROGRAMS_PIN);
            try {
                ServerProgramsSetup programs = new ServerProgramsSetup(this, root);
                ServerRuntimeSetup dependencies = new ServerRuntimeSetup(this, root);
                programs.requireServerRuntimeArchive(dependencies.archiveSha256());
                facts.put("runtime.serverPrograms.archiveSha256", programs.archiveSha256());
                facts.put("runtime.serverPrograms.expectedGeneration", programs.generation());
                facts.put("runtime.serverPrograms.prepared", String.valueOf(programs.current() != null));
            } catch (IOException error) {
                facts.put("runtime.serverPrograms.installationError", error.getMessage());
            }
        }
        facts.put("runtime.serverContent.packaged", String.valueOf(BuildConfig.SERVER_CONTENT_PACKAGED));
        facts.put("runtime.serverContent.prepared", "false");
        if (BuildConfig.SERVER_CONTENT_PACKAGED) {
            try {
                ServerContentSetup content = new ServerContentSetup(this, root);
                content.requireServerRuntimeArchive(new ServerRuntimeSetup(this, root).archiveSha256());
                facts.put("runtime.serverContent.archiveSha256", content.archiveSha256());
                facts.put("runtime.serverContent.receiptSha256", content.receiptSha256());
                facts.put("runtime.serverContent.expectedGeneration", content.generation());
                facts.put("runtime.serverContent.prepared", String.valueOf(content.current() != null));
            } catch (IOException error) { facts.put("runtime.serverContent.installationError", error.getMessage()); }
        }
        facts.put("runtime.serverExtractors.packaged", String.valueOf(BuildConfig.SERVER_EXTRACTORS_PACKAGED));
        facts.put("runtime.serverExtractors.prepared", "false");
        facts.put("runtime.serverExtractors.customDataLoadOrderQualified", "false");
        if (BuildConfig.SERVER_EXTRACTORS_PACKAGED) {
            try {
                ServerExtractorsSetup tools = new ServerExtractorsSetup(this, root);
                tools.requireServerRuntimeArchive(new ServerRuntimeSetup(this, root).archiveSha256());
                facts.put("runtime.serverExtractors.archiveSha256", tools.archiveSha256());
                facts.put("runtime.serverExtractors.sourcePinSha256", BuildConfig.SERVER_EXTRACTORS_PIN);
                facts.put("runtime.serverExtractors.expectedGeneration", tools.generation());
                facts.put("runtime.serverExtractors.prepared", String.valueOf(tools.current() != null));
            } catch (IOException error) { facts.put("runtime.serverExtractors.installationError", error.getMessage()); }
        }
        // The stock complete profile uses this composed provider independently of the historical optional extractor provider.
        facts.put("runtime.serverDataTools.packaged", String.valueOf(BuildConfig.SERVER_DATA_TOOLS_PACKAGED));
        facts.put("runtime.serverDataTools.prepared", "false");
        if (BuildConfig.SERVER_DATA_TOOLS_PACKAGED) {
            try {
                ServerDataToolsSetup tools = new ServerDataToolsSetup(this, root);
                tools.requireServerRuntimeArchive(new ServerRuntimeSetup(this, root).archiveSha256());
                facts.put("runtime.serverDataTools.archiveSha256", tools.archiveSha256());
                facts.put("runtime.serverDataTools.sourcePinSha256", BuildConfig.SERVER_DATA_TOOLS_PIN);
                facts.put("runtime.serverDataTools.expectedGeneration", tools.packagePlan().generation);
                facts.put("runtime.serverDataTools.prepared", String.valueOf(tools.current() != null));
            } catch (IOException error) { facts.put("runtime.serverDataTools.installationError", error.getMessage()); }
        }
        facts.put("runtime.guestBridges.packaged", String.valueOf(BuildConfig.GUEST_BRIDGES_PACKAGED));
        facts.put("runtime.guestBridges.prepared", "false");
        if (BuildConfig.GUEST_BRIDGES_PACKAGED) {
            try {
                GuestBridgeSetup bridges = new GuestBridgeSetup(this, root);
                bridges.requireWineArchive(new RuntimeSetup(this, root).archiveSha256());
                facts.put("runtime.guestBridges.archiveSha256", bridges.archiveSha256());
                facts.put("runtime.guestBridges.requiredWineArchiveSha256", bridges.requiredWineArchiveSha256());
                facts.put("runtime.guestBridges.expectedGeneration", bridges.generation());
                facts.put("runtime.guestBridges.prepared", String.valueOf(bridges.current() != null));
            } catch (IOException error) {
                facts.put("runtime.guestBridges.installationError", error.getMessage());
            }
        }
        facts.put("runtime.reconstructedClient.packaged", String.valueOf(BuildConfig.CLIENT_RUNTIME_PACKAGED));
        facts.put("runtime.reconstructedClient.prepared", "false");
        if (BuildConfig.CLIENT_RUNTIME_PACKAGED) {
            try {
                ClientRuntimeSetup client = new ClientRuntimeSetup(this, root);
                client.requireWineArchive(new RuntimeSetup(this, root).archiveSha256());
                facts.put("runtime.reconstructedClient.archiveSha256", client.archiveSha256());
                facts.put("buildPin.client", client.sourceRevision());
                facts.put("runtime.reconstructedClient.sourceRevision", client.sourceRevision());
                facts.put("runtime.reconstructedClient.preparedSourceRevision", client.preparedSourceRevision());
                facts.put("runtime.reconstructedClient.buildId", client.buildId());
                facts.put("runtime.reconstructedClient.expectedGeneration", client.generation());
                facts.put("runtime.reconstructedClient.prepared", String.valueOf(client.current() != null));
            } catch (IOException error) {
                facts.put("runtime.reconstructedClient.installationError", error.getMessage());
            }
        }
        facts.put("runtime.shaderTools.packaged", String.valueOf(BuildConfig.SHADER_TOOLS_PACKAGED));
        facts.put("runtime.shaderTools.prepared", "false");
        if (BuildConfig.SHADER_TOOLS_PACKAGED) {
            try {
                ShaderToolsSetup shaders = new ShaderToolsSetup(this, root);
                shaders.requireWineArchive(new RuntimeSetup(this, root).archiveSha256());
                facts.put("runtime.shaderTools.archiveSha256", shaders.archiveSha256());
                facts.put("runtime.shaderTools.sourceRevision", shaders.revision());
                facts.put("runtime.shaderTools.toolManifestSha256", shaders.toolManifestSha256());
                facts.put("runtime.shaderTools.expectedGeneration", shaders.generation());
                facts.put("runtime.shaderTools.prepared", String.valueOf(shaders.current() != null));
            } catch (IOException error) {
                facts.put("runtime.shaderTools.installationError", error.getMessage());
            }
        }
        facts.put("proot.packaged", String.valueOf(BuildConfig.PROOT_PACKAGED));
        facts.put("proot.androidExecutionQualified", "false");
        if (BuildConfig.PROOT_PACKAGED) {
            JSONObject bridge = new JSONObject(readAsset("proot/build-evidence.json"));
            facts.put("proot.sourceLockSha256", bridge.getString("sourceLockSha256"));
            facts.put("proot.ndkVersion", bridge.getString("ndkVersion"));
            for (String name : new String[]{"libproot.so", "libproot-loader.so"})
                facts.put("proot.payload." + name + ".sha256", bridge.getJSONObject("payloads").getJSONObject(name).getString("sha256"));
            try {
                io.github.russianranger.esteria.runtime.InstalledProot.inspect(this);
                facts.put("proot.installedBytesVerified", "true");
            } catch (IOException error) {
                facts.put("proot.installedBytesVerified", "false");
                facts.put("proot.installationError", error.getMessage());
            }
        }
        ClientLaunchSetup.UiReview review=pendingUiReview;
        facts.put("clientUi.reviewPending",Boolean.toString(review!=null));
        if(review!=null) {
            facts.put("clientUi.reviewDigest",review.digest);
            facts.put("clientUi.currentChanges",Integer.toString(review.currentChanges));
            facts.put("clientUi.candidateChanges",Integer.toString(review.candidateChanges));
            facts.put("clientUi.conflicts",Integer.toString(review.conflicts));
        }
        addPerformanceSnapshot(facts);
        Properties runtime = new Properties();
        try (InputStream input = getAssets().open("runtime.properties")) { runtime.load(input); }
        for (String key : runtime.stringPropertyNames()) facts.put("runtime.manifest." + key, runtime.getProperty(key));
        JSONObject pins = new JSONObject(readAsset("sources.lock.json")).getJSONObject("sources");
        for (String source : new String[]{"client", "server"}) {
            JSONObject pin = pins.getJSONObject(source);
            facts.put("sourcePin." + source + ".commit", pin.getString("commit"));
            facts.put("sourcePin." + source + ".url", pin.getString("url"));
            JSONObject submodules = pin.optJSONObject("submodules");
            if (submodules != null) {
                int index = 0;
                for (Iterator<String> keys = submodules.keys(); keys.hasNext();) {
                    String path = keys.next(), prefix = "sourcePin." + source + ".submodule" + index++;
                    facts.put(prefix + ".path", path); facts.put(prefix + ".commit", submodules.getString(path));
                }
            }
        }
        Map<String, Path> logs = new LinkedHashMap<>();
        for (String name : new String[]{"launcher", "database", "authserver", "worldserver", "client"})
            logs.put(name + ".log", root.resolve("state/logs/" + name + ".log"));
        // The client's own logs (interface load errors, extensions, graphics), behind the launch
        // view's Logs link in this profile's client state. Chat and combat logs stay out.
        for (String name : SupportBundle.CLIENT_LOGS)
            logs.put("client." + name, root.resolve("state/client-work/client-state/Logs/" + name));
        // Revalidate every selected path against current filesystem metadata at
        // export, including ancestor links. Persisted metadata grants no open lease.
        synchronized(selectedLogs) {
            try{SupportLogSelection.Recovery recovery=SupportLogSelection.recoverPreference(root,selectedLogsEncoded);logs.putAll(recovery.logs);recordLogRecovery(recovery);}
            catch(IOException invalid){facts.put("support.ownedLogs","selection-invalid-private-files-excluded");}
        }
        try (OutputStream output = getContentResolver().openOutputStream(destination, "w")) {
            if (output == null) throw new IOException("Export destination could not be opened");
            SupportBundle.writeSession(output, facts, logs, this::withoutNames);
        }
        supportStatus = "Support bundle saved. It contains status and bounded, redacted logs; no game assets or databases.";
    }
    /** Cumulative CPU of currently visible members. Even equal counts across endpoints do not establish identity. */
    private static void collectWrapperUsage(Map<String,String> facts, String prefix, GameSession.Handle owner) {
        facts.put(prefix + "elapsedRealtimeMs", Long.toString(android.os.SystemClock.elapsedRealtime()));
        try {
            for(Map.Entry<String,ProcessUsageSnapshot> sample:owner.usage().entrySet()) {
                ProcessUsageSnapshot usage=sample.getValue();
                facts.put(prefix+sample.getKey(),"scope="+usage.scope()+"; flags="+usage.flags
                    +"; visibleMembers="+usage.visibleMembers+"; scanned="+usage.scannedProcesses
                    +"; rssCoverage="+usage.rssMeasuredMembers+"; pssCoverage="+usage.pssMeasuredMembers
                    +"; cpuCoverage="+usage.cpuMeasuredMembers+"; startedMonotonicNanos="+usage.startedMonotonicNanos
                    +"; windowNanos="+usage.durationNanos
                    +"; visibleRssBytes="+optionalMetric(usage.visibleMembersRssBytes())
                    +"; visiblePssBytes="+optionalMetric(usage.visibleMembersPssBytes())
                    +"; visibleCpuNanos="+optionalMetric(usage.visibleMembersCpuNanos())
                    +"; wholeGroupMembershipVerified=false; combinedBudgetQualified=false");
            }
        } catch (RuntimeException unavailable) {
            facts.put(prefix + "status", "unavailable");
        }
    }
    private static String optionalMetric(java.util.OptionalLong value){return value.isPresent()?Long.toString(value.getAsLong()):"unavailable";}
    /** The linked folder's loose AddOns by folder name (under Interface/AddOns), at most 60 and 2000 characters. */
    static String looseAddOnNames(java.util.Collection<String> folders){
        StringBuilder names=new StringBuilder();int listed=0;
        for(String folder:folders){
            String name=folder.substring(folder.lastIndexOf('/')+1);
            if(listed==60||names.length()+name.length()+2>2000){names.append(names.length()==0?"":", ").append("and ").append(folders.size()-listed).append(" more");break;}
            names.append(names.length()==0?"":", ").append(name);listed++;
        }
        return names.toString();
    }
    @SuppressLint("ApplySharedPref") // Keep fixed log selection with the retained operation's recovery state.
    private void rememberLogs(Map<String,Path> fixed) {
        synchronized(selectedLogs) {
            Map<String,Path> candidate=new LinkedHashMap<>(selectedLogs);candidate.putAll(fixed);
            if(!selectedLogsEncoded.isEmpty()&&candidate.equals(selectedLogs))return;
            try {
                SupportLogSelection.Recovery recovery=SupportLogSelection.recover(root,candidate);
                recordLogRecovery(recovery);
                String encoded=SupportLogSelection.encode(root,recovery.logs);
                if(encoded.equals(selectedLogsEncoded))return;
                selectedLogs.clear();selectedLogs.putAll(recovery.logs);selectedLogsEncoded=encoded;
                if(!persistLogSelection(recovery.logs))
                    log("Support-log metadata could not be retained across service recreation");
            }catch(IOException|RuntimeException invalid){log("Invalid owned support-log paths excluded");}
        }
    }
    @SuppressLint("ApplySharedPref")
    private boolean persistLogSelection(Map<String,Path> logs)throws IOException{
        return getSharedPreferences("session",MODE_PRIVATE).edit().putString("ownedSupportLogs",SupportLogSelection.encodePreference(root,logs)).commit();
    }
    @SuppressLint("ApplySharedPref")
    private void recordLogRecovery(SupportLogSelection.Recovery recovery){
        if(recovery.rejected<=0){
            if(supportLogRejected==0){supportLogRejected=getSharedPreferences("session",MODE_PRIVATE).getInt("ownedLogsRejected",0);supportLogRecoveryReason=getSharedPreferences("session",MODE_PRIVATE).getString("ownedLogsRecoveryReason","");}
            return;
        }
        supportLogRejected=recovery.rejected;supportLogRecoveryReason=recovery.reason;
        getSharedPreferences("session",MODE_PRIVATE).edit().putInt("ownedLogsRejected",supportLogRejected).putString("ownedLogsRecoveryReason",supportLogRecoveryReason).commit();
        log("Owned support-log recovery retained="+recovery.logs.size()+" rejected="+recovery.rejected+" reason="+recovery.reason);
    }
    private void clearSelectedLogs(String prefix) {
        synchronized(selectedLogs) {
            selectedLogs.keySet().removeIf(name->name.startsWith(prefix));
            // Force persistence even if a malformed older selection was discarded.
            selectedLogsEncoded="";rememberLogs(Map.of());
        }
    }
    // Setup steps: a snapshot read off the UI thread, at most every 2.5 seconds while a screen asks for it.
    private final java.util.concurrent.ExecutorService readinessWorker=java.util.concurrent.Executors.newSingleThreadExecutor();
    private volatile SetupReadiness readiness;
    private volatile long readinessAt;
    private final java.util.concurrent.atomic.AtomicBoolean readinessPending=new java.util.concurrent.atomic.AtomicBoolean();
    /** The latest snapshot (null before the first read); asks for a fresh one when it is older than 2.5 seconds. */
    SetupReadiness readiness() {
        long now=android.os.SystemClock.elapsedRealtime();
        if(now-readinessAt>2500&&root!=null&&!(busy.get()&&isProfileMove(activeAction))&&readinessPending.compareAndSet(false,true)) {
            try {
                readinessWorker.execute(()->{
                    try {
                        // While profiles switch the snapshot keeps its last reading (see isProfileMove).
                        if(busy.get()&&isProfileMove(activeAction))return;
                        boolean before=building();
                        SetupReadiness.ClientFit unrecorded=unrecordedClientFit();
                        SetupReadiness.OwnProgram own=ownProgram();
                        SetupReadiness read=SetupReadiness.read(this,root,activeProfile,activeNamed,clientFiles,before,
                            BuildConfig.PROOT_PACKAGED&&BuildConfig.CLIENT_RUNTIME_PACKAGED&&BuildConfig.GUEST_BRIDGES_PACKAGED&&
                            BuildConfig.TURNIP_PACKAGED&&BuildConfig.SERVER_RUNTIME_PACKAGED&&BuildConfig.SERVER_PROGRAMS_PACKAGED&&
                            BuildConfig.SERVER_CONTENT_PACKAGED&&BuildConfig.SERVER_DATA_TOOLS_PACKAGED&&BuildConfig.SHADER_TOOLS_PACKAGED,
                            busy.get()?activeAction:null,unrecorded,own);
                        // A build that started or ended while this was read is read again next time.
                        if(building()==before){readiness=read;readinessAt=android.os.SystemClock.elapsedRealtime();}
                    } catch(RuntimeException unreadable) {
                        log("Setup steps unreadable: "+unreadable.getClass().getSimpleName());
                    } finally { readinessPending.set(false); }
                });
            } catch(java.util.concurrent.RejectedExecutionException closing){readinessPending.set(false);}
        }
        return readiness;
    }
    void refreshReadiness(){readinessAt=0;}
    /**
     * A client linked or imported before v6 has no fit record (state/client-fit.properties), so a Stock profile
     * holding the Esteria client looked ready until preparation failed. The readiness worker checks such a
     * client once per profile and client generation, reading only: it creates no folder and writes no record.
     */
    private volatile String unrecordedFitKey;
    private volatile SetupReadiness.ClientFit unrecordedFit;
    private volatile long unrecordedFitRetryAt;
    /** The linked folder's own client program for the steps; null when the profile plays with this app's client. */
    private SetupReadiness.OwnProgram ownProgram() {
        io.github.russianranger.esteria.core.profile.ProfileRegistry.Profile named=activeNamed;
        if(root==null||named==null||!named.windowsClient()||!"linked folder".equals(clientFiles)&&!"imported".equals(clientFiles))return null;
        try{
            io.github.russianranger.esteria.core.windowsclient.WindowsClientFolder client=windowsClientFolder();
            return new SetupReadiness.OwnProgram(client.name(),"",io.github.russianranger.esteria.core.windowsclient.WindowsClientFolder
                .allowed(root.resolve("state")).looksLike(client));
        }catch(IOException problem){return new SetupReadiness.OwnProgram("",problem.getMessage(),false);}
        catch(RuntimeException unreadable){return new SetupReadiness.OwnProgram("","The linked folder cannot be read now",false);}
    }
    private SetupReadiness.ClientFit unrecordedClientFit() {
        io.github.russianranger.esteria.core.profile.ServerProfile profile=activeProfile;
        if(root==null||profile==null||!profile.isStock()||busy.get())return null;
        if(unrecordedFitKey==null&&android.os.SystemClock.elapsedRealtime()<unrecordedFitRetryAt)return null;
        if(!"linked folder".equals(clientFiles)&&!"imported".equals(clientFiles))return null;
        if(Files.isRegularFile(root.resolve(CLIENT_FIT),java.nio.file.LinkOption.NOFOLLOW_LINKS))return null;
        String key=clientKey();
        if(key==null)return null;
        if(key.equals(unrecordedFitKey))return unrecordedFit;
        unrecordedFit=null;unrecordedFitKey=key;
        try {
            Path data=root.resolve("game/generations").resolve(key.substring(key.indexOf(':')+1)).resolve("data");
            if(!Files.isRegularFile(data.resolveSibling("complete"),java.nio.file.LinkOption.NOFOLLOW_LINKS)
                    ||!Files.isDirectory(data,java.nio.file.LinkOption.NOFOLLOW_LINKS)||!data.toRealPath().equals(data))
                throw new IOException("The current client generation is incomplete");
            ImportedClientView view=ImportedClientView.of(data);view.requireAvailable(cancelled::get);
            StockClientCompatibility.Report report=StockClientCompatibility.inspect(view.root,
                getSharedPreferences("world",MODE_PRIVATE).getString("locale","enUS"),view::visible);
            // The profile or its client changed while this read: read again next time.
            if(!key.equals(clientKey())||busy.get()){unrecordedFitKey=null;return null;}
            unrecordedFit=new SetupReadiness.ClientFit(report.fits(),report.fits()?"":report.errors.get(0),report.looksLikeEsteria());
            log("Client fit checked (no record from its link or import) template="+profile.id+" fits="+report.fits()
                +" esteria="+report.looksLikeEsteria()+(report.fits()?"":" reason="+report.errors.get(0)));
        } catch(IOException|RuntimeException unavailable) {
            // Only the kind: an unavailable linked folder's message names its path, which stays out of support bundles.
            log("Client fit check unavailable: "+unavailable.getClass().getSimpleName());
            // The card may be back in a minute: try again then.
            unrecordedFitKey=null;unrecordedFitRetryAt=android.os.SystemClock.elapsedRealtime()+60_000;
        }
        return unrecordedFit;
    }
    /** "slot:generation" of the active profile's current client, read without creating anything; null if none. */
    private String clientKey() {
        io.github.russianranger.esteria.core.profile.ProfileRegistry.Profile named=activeNamed;
        Path pointer=root.resolve("game/current");
        try {
            if(!Files.isRegularFile(pointer,java.nio.file.LinkOption.NOFOLLOW_LINKS)||Files.size(pointer)>80)return null;
            String id=new String(Files.readAllBytes(pointer),StandardCharsets.UTF_8).trim();
            return id.matches("[0-9a-f]{64}")?(named==null?"?":named.slot)+":"+id:null;
        } catch(IOException unreadable){return null;}
    }
    /** While a build runs, the ongoing notification shows its step, progress and time left. */
    private final Runnable buildNotification=new Runnable(){public void run(){
        if(!building())return;
        io.github.russianranger.esteria.serverbuild.BuildStatus build=io.github.russianranger.esteria.serverbuild.BuildStatus.CURRENT;
        int percent=build.percent();
        String eta=build.etaText();
        String title=(BUILD_MEASURE.equals(activeAction)?"Measuring workers":"Building the server")+(build.step.isEmpty()?"":" · "+build.step);
        String text=(percent>=0?percent+"%"+(eta.isEmpty()?"":" · "+eta):"Working…")+(build.workers.isEmpty()?"":" · "+build.workers);
        Notification.Builder builder=new Notification.Builder(SessionService.this,CHANNEL).setContentTitle(title).setContentText(text)
            .setSmallIcon(android.R.drawable.ic_media_play).setOnlyAlertOnce(true).setOngoing(true)
            .setContentIntent(PendingIntent.getActivity(SessionService.this,2,new Intent(SessionService.this,BuildActivity.class),
                PendingIntent.FLAG_IMMUTABLE|PendingIntent.FLAG_UPDATE_CURRENT))
            .addAction(new Notification.Action.Builder(null,"Stop",PendingIntent.getService(SessionService.this,1,
                new Intent(SessionService.this,SessionService.class).setAction(CANCEL),PendingIntent.FLAG_IMMUTABLE|PendingIntent.FLAG_UPDATE_CURRENT)).build());
        if(build.total>0)builder.setProgress(1000,(int)Math.min(1000,build.finished*1000/Math.max(1,build.total)),false);
        else builder.setProgress(0,0,true);
        NotificationManager manager=getSystemService(NotificationManager.class);
        if(manager!=null)try{manager.notify(NOTIFICATION,builder.build());}catch(RuntimeException refused){/* the next update tries again */}
        main.postDelayed(this,5000);
    }};
    /** A separate, audible notification when a build or measurement ends, so a person away from the device hears it. */
    private void buildFinished(boolean measurement,boolean succeeded,boolean cancelledByPerson) {
        io.github.russianranger.esteria.serverbuild.BuildStatus build=io.github.russianranger.esteria.serverbuild.BuildStatus.CURRENT;
        String what=measurement?"Worker measurement":"Server build";
        String title=succeeded?what+" finished":cancelledByPerson?what+" stopped":what+" did not finish";
        String text=build.outcome.isEmpty()?status:build.outcome;
        if(text!=null&&text.length()>240)text=text.substring(0,240)+"…";
        Notification notification=new Notification.Builder(this,RESULT_CHANNEL).setContentTitle(title).setContentText(text)
            .setStyle(new Notification.BigTextStyle().bigText(text))
            .setSmallIcon(succeeded?android.R.drawable.stat_sys_download_done:android.R.drawable.stat_notify_error).setAutoCancel(true)
            .setContentIntent(PendingIntent.getActivity(this,3,new Intent(this,BuildActivity.class),PendingIntent.FLAG_IMMUTABLE|PendingIntent.FLAG_UPDATE_CURRENT))
            .build();
        NotificationManager manager=getSystemService(NotificationManager.class);
        if(manager!=null)try{manager.notify(BUILD_RESULT_NOTIFICATION,notification);}catch(RuntimeException refused){log("Build result notification refused");}
    }
    private void foreground(String text,String action) {
        Intent open = new Intent(this, MainActivity.class);
        Intent cancel = new Intent(this, SessionService.class).setAction(CANCEL);
        Notification notification = new Notification.Builder(this, CHANNEL)
                .setContentTitle(BuildConfig.APP_NAME).setContentText(text).setSmallIcon(android.R.drawable.ic_media_play)
                .setContentIntent(PendingIntent.getActivity(this, 0, open, PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT))
                .addAction(new Notification.Action.Builder(null, "Stop", PendingIntent.getService(this, 1, cancel, PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT)).build())
                .setOngoing(true).build();
        if(Build.VERSION.SDK_INT>=34&&(START.equals(action)||PREPARE_WORLD.equals(action)||BUILD_SERVER.equals(action)||BUILD_MEASURE.equals(action)))
            startForeground(NOTIFICATION,notification,ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE);
        else if (Build.VERSION.SDK_INT >= 29) startForeground(NOTIFICATION, notification,
            START.equals(action)||PREPARE_WORLD.equals(action)||BUILD_SERVER.equals(action)||BUILD_MEASURE.equals(action)?0:ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC);
        else startForeground(NOTIFICATION, notification);
    }
    private String readAsset(String name) throws IOException {
        try (InputStream input = getAssets().open(name); ByteArrayOutputStream bytes = new ByteArrayOutputStream()) {
            byte[] chunk = new byte[4096];
            for (int count; (count = input.read(chunk)) != -1;) {
                if (bytes.size() + count > 64 * 1024) throw new IOException("Build metadata exceeds its size limit");
                bytes.write(chunk, 0, count);
            }
            return new String(bytes.toByteArray(), StandardCharsets.UTF_8);
        }
    }
    /** Cheap observations captured only on explicit export; these are not gameplay measurements. */
    private void addPerformanceSnapshot(Map<String, String> facts) {
        facts.put("snapshot.scope", "launcher-process and Android system observation; excludes child-process PSS; not a combined gameplay benchmark");
        facts.put("snapshot.capturedAtEpochMs", String.valueOf(System.currentTimeMillis()));
        facts.put("snapshot.launcherProcess.lastTrimLevel", Integer.toString(lastMemoryTrimLevel));
        facts.put("snapshot.launcherProcess.lastTrimAtEpochMs", Long.toString(lastMemoryTrimAt));
        try {
            ActivityManager.RunningAppProcessInfo self = new ActivityManager.RunningAppProcessInfo();
            ActivityManager.getMyMemoryState(self);
            facts.put("snapshot.launcherProcess.importance", Integer.toString(self.importance));
            facts.put("snapshot.launcherProcess.importanceReasonCode", Integer.toString(self.importanceReasonCode));
        } catch (RuntimeException unavailable) { facts.put("snapshot.launcherProcess.importance", "unavailable"); }
        try {
            ActivityManager manager = getSystemService(ActivityManager.class);
            if (manager == null) facts.put("snapshot.memory.status", "unavailable");
            else {
                ActivityManager.MemoryInfo memory = new ActivityManager.MemoryInfo();
                manager.getMemoryInfo(memory);
                facts.put("snapshot.memory.totalBytes", String.valueOf(memory.totalMem));
                facts.put("snapshot.memory.availableBytes", String.valueOf(memory.availMem));
                facts.put("snapshot.memory.lowMemory", String.valueOf(memory.lowMemory));
                facts.put("snapshot.memory.lowMemoryThresholdBytes", String.valueOf(memory.threshold));
            }
        } catch (RuntimeException unavailable) {
            facts.put("snapshot.memory.status", "unavailable: " + unavailable.getClass().getSimpleName());
        }
        try {
            Debug.MemoryInfo processMemory = new Debug.MemoryInfo();
            Debug.getMemoryInfo(processMemory);
            facts.put("snapshot.launcherProcess.pssKiB", String.valueOf(processMemory.getTotalPss()));
            facts.put("snapshot.launcherProcess.privateDirtyKiB", String.valueOf(processMemory.getTotalPrivateDirty()));
            facts.put("snapshot.launcherProcess.sharedDirtyKiB", String.valueOf(processMemory.getTotalSharedDirty()));
            Runtime vm = Runtime.getRuntime();
            facts.put("snapshot.launcherProcess.javaHeapUsedBytes", String.valueOf(vm.totalMemory() - vm.freeMemory()));
            facts.put("snapshot.launcherProcess.javaHeapLimitBytes", String.valueOf(vm.maxMemory()));
        } catch (RuntimeException unavailable) {
            facts.put("snapshot.launcherProcess.status", "unavailable: " + unavailable.getClass().getSimpleName());
        }
        try {
            if (Build.VERSION.SDK_INT < 29) facts.put("snapshot.thermal.status", "unsupported before Android API 29");
            else {
                PowerManager power = getSystemService(PowerManager.class);
                if (power == null) facts.put("snapshot.thermal.status", "unavailable");
                else {
                    int thermal = power.getCurrentThermalStatus();
                    facts.put("snapshot.thermal.androidStatusCode", String.valueOf(thermal));
                    String[] labels = {"none", "light", "moderate", "severe", "critical", "emergency", "shutdown"};
                    facts.put("snapshot.thermal.status", thermal >= 0 && thermal < labels.length ? labels[thermal] : "unknown");
                }
            }
        } catch (RuntimeException unavailable) {
            facts.put("snapshot.thermal.status", "unavailable: " + unavailable.getClass().getSimpleName());
        }
        try {
            // Android intentionally rejects Files.getFileStore; File uses statvfs.
            java.io.File storage = root.toFile();
            facts.put("snapshot.storage.freeBytes", String.valueOf(storage.getUsableSpace()));
            facts.put("snapshot.storage.totalBytes", String.valueOf(storage.getTotalSpace()));
        } catch (RuntimeException unavailable) {
            facts.put("snapshot.storage.status", "unavailable: " + unavailable.getClass().getSimpleName());
        }
    }
    /** True from a game owner's start until it has closed; the bottom-screen panel watches it. */
    private static volatile boolean gameSessionActive;
    static boolean gameSessionActive(){return gameSessionActive;}
    /** A line from the activities (display focus, the bottom-screen panel) for the launcher log. */
    void note(String line){log(line);}
    /** Every profile seen since the app started, by slot and name: a name stays out of logs after its profile is renamed or removed too. */
    private final Map<String,io.github.russianranger.esteria.core.profile.ProfileRegistry.Profile> nameHolders=new LinkedHashMap<>();
    private volatile boolean namesChanged=true;
    private String withoutNames(String text) {
        synchronized(nameHolders) {
            if(namesChanged) {
                for(io.github.russianranger.esteria.core.profile.ProfileRegistry.Profile each:namedProfiles())nameHolders.put(each.slot+each.name,each);
                namesChanged=profiles==null;
            }
            return io.github.russianranger.esteria.core.profile.ProfileRegistry.withoutNames(text,nameHolders.values());
        }
    }
    private void log(String text) {
        if (root == null) return;
        String line = withoutNames(text);
        try {
            Path path = root.resolve("state/logs/launcher.log");
            if (Files.exists(path) && Files.size(path) > 256 * 1024) Files.delete(path);
            Files.write(path, (System.currentTimeMillis() + " " + SupportBundle.redact(line) + "\n").getBytes(StandardCharsets.UTF_8), StandardOpenOption.CREATE, StandardOpenOption.APPEND);
        } catch (IOException ignored) { }
    }
    private static long mib(long value) { return value / (1024 * 1024); }
    private static boolean isRuntimeSetup(String action) {
        return PREPARE_RUNTIME.equals(action) || PREPARE_SERVER_RUNTIME.equals(action) || PREPARE_WORLD.equals(action) || ACCEPT_UI.equals(action) || KEEP_UI.equals(action)
            || ESTERIA_MAPS.equals(action);
    }
    private static String setupPaused(String action, boolean interrupted) {
        if(BUILD_SERVER.equals(action))return "Build stopped. Finished steps are kept; Resume build continues where it stopped.";
        if(BUILD_MEASURE.equals(action))return "Measurement stopped. The runs that finished are kept in the build folder.";
        if(BUILD_KIT_IMPORT.equals(action))return "Build kit import stopped. Choose the same ZIP again; files already checked are not copied again.";
        if(SOURCE_IMPORT.equals(action))return "Source import stopped. Nothing was stored; choose the archive again to import it.";
        if(SOURCE_VERIFY.equals(action))return "Source check stopped. Stored sources are unchanged; check again at any time.";
        if(SOURCE_GITHUB.equals(action))return "Download stopped. Archives already stored are kept; Download them now (under Waiting for archives) "
            +"fetches only what is still missing.";
        if(isStorageAction(action))return "Storage maintenance stopped. Imported client, saves and resumable world work are retained.";
        if(START.equals(action))return "Local preparation "+(interrupted?"was interrupted":"paused")
            +". Choose Start local game to reuse completed work. Previous databases and saves are retained.";
        if(PREPARE_WORLD.equals(action))return "Local world setup "+(interrupted?"was interrupted":"paused")
            +". Choose Prepare local world to reuse completed data. Previous databases and saves are retained.";
        if(ACCEPT_UI.equals(action)||KEEP_UI.equals(action))return "UI preparation " + (interrupted ? "was interrupted" : "paused")
                + ". Prior UI generations and saved variables are retained. Choose Prepare client runtime to check the current selection and review again.";
        String label = PREPARE_SERVER_RUNTIME.equals(action) ? "Prepare server dependencies" : "Prepare client runtime";
        return "Runtime setup " + (interrupted ? "was interrupted" : "paused") + ". Choose " + label
                + " to resume; current data and saves are preserved.";
    }
    private static String runtimePhase(String phase) {
        switch (phase) {
            case "download": return "Downloading client runtime…";
            case "verify-download": case "verify-resume": return "Checking runtime download…";
            case "resume-runtime": return "Resuming prepared runtime files…";
            case "verify-runtime": return "Checking prepared runtime files…";
            case "cached": case "download-verified": return "Runtime download is ready";
            case "runtime-prepared": case "runtime-cached": return "Client runtime files are ready";
            default: return "Preparing local runtime files…";
        }
    }
    private static String importProgress(String verb, String path, long bytes, long total, int count, int files) {
        return verb + " " + count + " / " + files + " files · " + mib(bytes) + " / " + mib(total) + " MiB\n" + path;
    }
    private void requestCancellation() {
        cancelled.set(true);
        SafTreeSource source = activeFolderSource;
        if (source != null) source.cancel();
    }
    /** Bounded renewable CPU lease. Progress/monitor renew at most once a minute;
     * even a lost callback cannot leave an indefinite power lease behind. */
    private synchronized void keepAwake() {
        long now=android.os.SystemClock.elapsedRealtime();
        if(operationWake!=null&&now>=wakeRenewAfter){operationWake.acquire(10*60*1000L);wakeRenewAfter=now+60*1000L;}
    }
    private synchronized void releaseWake(){if(operationWake!=null&&operationWake.isHeld())operationWake.release();wakeRenewAfter=0;}
    @Override public void onDestroy() {
        destroyed=true;
        if(busy.get())log("Operation cancellation requested id="+operationIdForLog+" reason=service-destroyed action="+activeAction);
        requestCancellation();
        if(root!=null)worker.execute(()->{
            try {StockWinePrefixRepair.retryPendingCleanup(root);}
            catch(IOException failure){log("Wine prefix repair cleanup retained: "+failure.getMessage());}
        });
        if(mediaReceiverRegistered){unregisterReceiver(mediaRemoval);mediaReceiverRegistered=false;}
        worker.shutdown();supportWorker.shutdown();readinessWorker.shutdownNow();main.removeCallbacks(buildNotification);
        if(!busy.get())releaseWake();super.onDestroy();
    }
    @Override public void onTrimMemory(int level) {
        super.onTrimMemory(level);
        // Observe pressure without cancelling valid work or allocating an export.
        lastMemoryTrimLevel = level; lastMemoryTrimAt = System.currentTimeMillis();
        ImportIoController io = activeImportIo;
        if (io != null) io.onTrimMemory(level);
        ImportIoController preparation=activePreparationIo;if(preparation!=null)preparation.onTrimMemory(level);
    }
    @SuppressWarnings("deprecation") // Retain Android 13 callback compatibility.
    @Override public void onLowMemory() {
        super.onLowMemory();
        ImportIoController io = activeImportIo;
        if (io != null) io.onTrimMemory(android.content.ComponentCallbacks2.TRIM_MEMORY_RUNNING_CRITICAL);
        ImportIoController preparation=activePreparationIo;if(preparation!=null)preparation.onTrimMemory(android.content.ComponentCallbacks2.TRIM_MEMORY_RUNNING_CRITICAL);
    }
    @Override public void onTimeout(int startId, int foregroundServiceType) {
        log("Operation cancellation requested id="+operationIdForLog+" reason=android-service-timeout action="+activeAction);
        requestCancellation(); status = "Android stopped this setup operation. Start it again to resume completed work where supported.";
        stopForeground(STOP_FOREGROUND_REMOVE); stopSelf(startId);
    }
}
