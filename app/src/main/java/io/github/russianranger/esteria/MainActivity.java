package io.github.russianranger.esteria;

import android.Manifest;
import android.app.Activity;
import android.content.ComponentName;
import android.content.Intent;
import android.content.ServiceConnection;
import android.content.pm.PackageManager;
import android.graphics.Color;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.view.KeyEvent;
import android.view.View;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.ArrayAdapter;
import android.widget.Spinner;
import android.widget.AdapterView;
import android.widget.FrameLayout;
import io.github.russianranger.esteria.core.presentation.DisplayRefreshChoice;
import io.github.russianranger.esteria.core.runtime.install.PreparationSpeed;
import io.github.russianranger.esteria.runtime.GameSession;
import io.github.russianranger.esteria.core.input.GameInputRouter;
import io.github.russianranger.esteria.presentation.GamePresentationPanel;
import io.github.russianranger.esteria.runtime.ClientLaunchSetup;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

public final class MainActivity extends Activity {
    private static final int BASE = 10, OVERLAY = 11, EXPORT = 12, BASE_FOLDER = 13, OVERLAY_FOLDER = 14, LINK_FOLDER = 15, TERRAIN_ARCHIVE = 16,
        PROFILE_TEMPLATE_EXPORT = 17, PROFILE_TEMPLATE_IMPORT = 18, DATA_FOLDER = 19, RECIPE_FILE = 20, CLIENT_PACKAGE_FILE = 21;
    /** The profile whose template the document picker is saving. */
    private String templateExportSlot;
    // Set while the person is in Android's All files access screen for a folder link.
    private boolean linkAfterAccess;
    private final Handler ui = new Handler(Looper.getMainLooper());
    private final List<Button> actions = new ArrayList<>();
    private SessionService service;
    private TextView status;
    private Button cancel, useImportedUi, keepCurrentUi;
    private TextView uiReview;
    private String displayedUiDigest;
    private boolean bound;
    private Spinner clientLanguage;
    private Spinner preparationSpeed;
    private TextView storageSummary;
    private Button scanStorage, trimStorage;
    private FrameLayout rootView;
    private RealmLauncher launcher;
    private ControllerNavigation navigation;
    private FrameLayout gameRoot;
    private io.github.russianranger.esteria.presentation.SettingsGear gear;
    private android.app.AlertDialog gameSettings;
    private GamePresentationPanel gamePanel;
    private GameSession.Handle boundGame;
    /**
     * Controller and keyboard events that reached this activity while the game view was attached (counts only,
     * never which keys), and whether the first one's state was logged: with the view's and the guest's counts,
     * the session's input summary says where input stopped.
     */
    private int gameKeysHere, gameSticksHere;
    private boolean firstGameInputLogged;
    /** Android's top resumed activity (keys and the controller go to its display); see BottomScreenHold.lostInput. */
    private boolean topResumed=true;

    private Button startGame,exportSupport,launcherForceStop;
    // Options page entries; each shows its current choice.
    private Button frameLimit,prootAcceleration,controllerLayoutOption,lookSensitivity,sustainedPerformance,bottomScreenOption,serverLoad;
    private TextView profileLabel;
    /** Setup's step cards and each step's main action (the controller lands on the highlighted step's). */
    private final Ui.StepCard[] steps=new Ui.StepCard[5];
    private final Button[] stepPrimary=new Button[5];
    private Button useBundled,monitorSetup,monitorOption,extrasReviewed,moveClient;
    private TextView clientNeeds;
    private TextView readyChecklist;
    /** The interruption count the "Android stopped the build" question was shown for (once each). */
    private long comebackShownFor=-1;
    /** Set on a fresh start (no saved page): the first snapshot decides between Setup and Play. */
    private boolean openSetupIfNotReady;
    /** Shown for every profile made from a recipe (all but the stock one), and what depends on the recipe itself. */
    private final List<View> esteriaOnly=new ArrayList<>();
    private TextView serverIntro,buildIntro,clientChoiceText;
    private Button getSource,clientKind,clientBuild,allowClient,mapsFromClient,mapsFromFolder,mapsFromStock,mapsFromArchive;
    private boolean resumed;
    static final String[] CLIENT_LOCALES={"enUS","enGB","ruRU","deDE","esES","esMX","frFR","koKR","zhCN","zhTW","enCN","enTW"};
    private final Runnable refresh = new Runnable() {
        public void run() {
            if (service != null) {
                String latestStatus = service.status();
                if (!android.text.TextUtils.equals(status.getText(), latestStatus)) status.setText(latestStatus);
                // Each button gets its state once: one that goes on and off within a refresh keeps the screen from ever resting.
                boolean busy=service.busy();
                Button toPlay=stepPrimary[SetupReadiness.READY];
                for (Button action : actions)
                    if(action!=startGame&&action!=exportSupport&&action!=launcherForceStop&&action!=scanStorage&&action!=trimStorage&&action!=toPlay)enable(action,!busy);
                enable(startGame,!busy&&completeProfile());
                enable(exportSupport,service.supportExportAvailable());
                launcherForceStop.setVisibility(service.forceStopAvailable()?View.VISIBLE:View.GONE);
                enable(launcherForceStop,service.forceStopAvailable());
                enable(clientLanguage,!busy);
                enable(preparationSpeed,!busy);
                enable(scanStorage,service.storageMaintenanceAvailable());
                enable(trimStorage,service.storageTrimAvailable());
                if(!android.text.TextUtils.equals(storageSummary.getText(),service.storageStatus()))storageSummary.setText(service.storageStatus());
                io.github.russianranger.esteria.core.profile.ServerProfile profile=service.activeProfile();
                io.github.russianranger.esteria.core.profile.ProfileRegistry.Profile named=service.activeNamedProfile();
                String profileText="Setting up: "+(named==null?profile.label:named.name+" ("+profile.label+" template)")+" · "+profile.summary;
                if(!android.text.TextUtils.equals(profileLabel.getText(),profileText))profileLabel.setText(profileText);
                launcher.showRealm("Local realm   ·   "+(named==null?profile.label:named.name),realmDetails(profile,named,service.clientFiles()));
                for(View view:esteriaOnly)view.setVisibility(profile.isStock()?View.GONE:View.VISIBLE);
                showRecipe(profile,named);
                SetupReadiness ready=service.readiness();
                if(ready!=null){
                    showSteps(ready,service.busy());
                    // A fresh start opens on Setup until the profile is ready to play, then on Play.
                    if(openSetupIfNotReady){openSetupIfNotReady=false;
                        if(!ready.ready()&&launcher.selectedPage()==RealmLauncher.PLAY){launcher.selectAndHighlight(RealmLauncher.SETUP);focusNextStep();}}
                    if(ready.buildStoppedByAndroid&&resumed&&comebackShownFor!=ready.buildInterruptions&&!service.busy())comebackPrompt(ready);
                }
                showStrip(service,ready);
                BuildMonitor.sync(MainActivity.this,service.building(),
                    io.github.russianranger.esteria.serverbuild.BuildStatus.CURRENT.startedAt,service::note);
                enable(cancel,service.busy());
                cancel.setVisibility(service.busy()?View.VISIBLE:View.GONE);
                ClientLaunchSetup.UiReview review=service.uiReview();
                if(review==null) {
                    displayedUiDigest=null; uiReview.setVisibility(View.GONE);
                    useImportedUi.setVisibility(View.GONE); keepCurrentUi.setVisibility(View.GONE);
                } else {
                    // The click sends the digest of the report actually shown, never a newer service value.
                    if(!review.digest.equals(displayedUiDigest)) uiReview.setText(review.text);
                    displayedUiDigest=review.digest; uiReview.setVisibility(View.VISIBLE);
                    useImportedUi.setVisibility(View.VISIBLE); keepCurrentUi.setVisibility(View.VISIBLE);
                }
                syncGameView();
                // While a session runs, an Esteria panel keeps the second display (see BottomScreenActivity).
                SessionService bound=service;
                BottomScreenHold.sync(MainActivity.this,bound.game(),bound::note);
            }
            // In-game changes (the gear) show here once the launcher returns.
            if(launcher.getVisibility()==View.VISIBLE&&launcher.selectedPage()==RealmLauncher.OPTIONS)refreshOptionLabels();
            ui.postDelayed(this, 250);
        }
    };
    private final ServiceConnection connection = new ServiceConnection() {
        @Override public void onServiceConnected(ComponentName name, IBinder binder) {
            service = ((SessionService.LocalBinder) binder).service();
        }
        @Override public void onServiceDisconnected(ComponentName name) { detachGameView();service = null; }
    };
    @Override public void onCreate(Bundle savedState) {
        super.onCreate(savedState);
        launcher = new RealmLauncher(this,savedState==null?0:savedState.getInt("realmPage",0));
        openSetupIfNotReady=savedState==null;
        linkAfterAccess = savedState != null && savedState.getBoolean("linkAfterAccess", false);
        LinearLayout layout = launcher.setup;
        profileLabel=text("Profile: …",15,RealmLauncher.GOLD);layout.addView(profileLabel);
        button(layout,"Profiles · switch, add, rename",this::chooseProfile);
        layout.addView(text("Set up the active profile in five steps, in any order. The next step is highlighted and finished "
            +"steps show ✓.",13,Ui.MUTED));
        button(layout,"Guide · the whole process",()->GuideActivity.open(this,GuideActivity.PROCESS));
        // 1 · Server: the bundled server by default; building it on this device is the alternative.
        steps[SetupReadiness.SERVER]=new Ui.StepCard(this,layout,1,"Server · bundled or other",launcher.display());
        LinearLayout step=steps[SetupReadiness.SERVER].body;
        serverIntro=text("",13,Ui.MUTED);step.addView(serverIntro);
        useBundled=button(step,"Use the bundled server",this::confirmUseBundled);
        // The call-out for the other choice: building the same server here.
        LinearLayout callout=new LinearLayout(this);callout.setOrientation(LinearLayout.VERTICAL);
        callout.setPadding(dp(10),dp(8),dp(10),dp(6));
        callout.setBackground(Ui.plate(this,0x332c2a1f,0xffb8975a,1,6));
        LinearLayout.LayoutParams calloutLayout=new LinearLayout.LayoutParams(-1,-2);calloutLayout.setMargins(0,dp(6),0,dp(4));
        step.addView(callout,calloutLayout);
        callout.addView(text("Or build it yourself",15,RealmLauncher.GOLD));
        buildIntro=text("",13,RealmLauncher.PAPER);callout.addView(buildIntro);
        stepPrimary[SetupReadiness.SERVER]=button(callout,"Build the server on this device",this::openBuild);
        actions.remove(stepPrimary[SetupReadiness.SERVER]);   // stays enabled while a build runs: the build screen shows it
        getSource=button(callout,"Get the server's source",this::getServerSource);getSource.setVisibility(View.GONE);
        button(callout,"Guide · bundled or device-built server",()->GuideActivity.open(this,GuideActivity.SERVER));
        Button guideBelow=button(callout,"Show the guide on the bottom screen",()->GuideActivity.openBelow(this,GuideActivity.SERVER));
        actions.remove(guideBelow);
        if(!BuildMonitor.twoScreens(this))guideBelow.setVisibility(View.GONE);
        // 2 · Client.
        steps[SetupReadiness.CLIENT]=new Ui.StepCard(this,layout,2,"Client",launcher.display());
        step=steps[SetupReadiness.CLIENT].body;
        clientNeeds=text("",13,RealmLauncher.PAPER);step.addView(clientNeeds);
        // A client that does not fit this profile (the Esteria client in a Stock profile): move it where it belongs.
        moveClient=button(step,"Move this client to an Esteria custom profile",this::moveClientToEsteria);
        moveClient.setVisibility(View.GONE);
        // Either/or, per profile: this app's native client, or the server's own Windows client from the folder.
        clientChoiceText=text("",13,Ui.MUTED);step.addView(clientChoiceText);
        clientKind=button(step,"Plays with",this::chooseClientKind);clientKind.setVisibility(View.GONE);
        clientBuild=button(step,"Client build",this::chooseClientBuild);clientBuild.setVisibility(View.GONE);
        // The server's own client program runs only once its owner has said so, for exactly that program.
        allowClient=button(step,"Check and allow the folder's client program",this::askAboutClientProgram);allowClient.setVisibility(View.GONE);
        stepPrimary[SetupReadiness.CLIENT]=button(step, "Link client folder · SD card, no copy", this::explainLinkedFolder);
        button(step, "Import client folder", () -> chooseFolder(BASE_FOLDER));
        button(step, "Import client ZIP", () -> chooseArchive(BASE));
        Ui.about(this,step,"A linked folder is read in place: it saves app storage, and the card must stay inserted while you "
            +"prepare and play. Importing copies the client into the app. A custom client with its own executable is fine.");
        // 3 · World.
        steps[SetupReadiness.WORLD]=new Ui.StepCard(this,layout,3,"World",launcher.display());
        step=steps[SetupReadiness.WORLD].body;
        layout=step;
        layout.addView(text("World preparation speed",14,Color.rgb(184,199,211)));
        preparationSpeed=new Spinner(this);preparationSpeed.setId(R.id.preparation_speed);
        PreparationSpeed[] speeds=PreparationSpeed.values();
        String[] speedLabels=new String[speeds.length];for(int i=0;i<speeds.length;i++)speedLabels[i]=speeds[i].label;
        ArrayAdapter<String> speedAdapter=new ArrayAdapter<>(this,android.R.layout.simple_spinner_item,speedLabels);
        speedAdapter.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item);preparationSpeed.setAdapter(speedAdapter);
        PreparationSpeed savedSpeed=PreparationSpeed.DEFAULT;
        try{savedSpeed=PreparationSpeed.fromId(getSharedPreferences("preparation",MODE_PRIVATE).getString("speed",PreparationSpeed.DEFAULT.id));}
        catch(IllegalArgumentException invalid){getSharedPreferences("preparation",MODE_PRIVATE).edit().remove("speed").apply();}
        preparationSpeed.setSelection(savedSpeed.ordinal());
        preparationSpeed.setOnItemSelectedListener(new AdapterView.OnItemSelectedListener(){
            public void onItemSelected(AdapterView<?> parent,View view,int position,long id){
                getSharedPreferences("preparation",MODE_PRIVATE).edit().putString("speed",speeds[position].id).apply();
            }
            public void onNothingSelected(AdapterView<?> parent){ }
        });
        layout.addView(preparationSpeed);
        if(BuildConfig.SERVER_DATA_TOOLS_PACKAGED&&BuildConfig.SERVER_PROGRAMS_PACKAGED&&BuildConfig.SERVER_CONTENT_PACKAGED&&BuildConfig.SHADER_TOOLS_PACKAGED) {
            layout.addView(text("Imported client language",14,Color.rgb(184,199,211)));
            clientLanguage=new Spinner(this);
            ArrayAdapter<String> languages=new ArrayAdapter<>(this,android.R.layout.simple_spinner_item,CLIENT_LOCALES);
            languages.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item);clientLanguage.setAdapter(languages);
            String selected=getPreferences(MODE_PRIVATE).getString("clientLanguage","enUS");
            for(int i=0;i<CLIENT_LOCALES.length;i++)if(CLIENT_LOCALES[i].equals(selected))clientLanguage.setSelection(i);
            layout.addView(clientLanguage);
            stepPrimary[SetupReadiness.WORLD]=button(layout,"Prepare / fully verify local runtime and world",()->{
                String locale=(String)clientLanguage.getSelectedItem();
                getPreferences(MODE_PRIVATE).edit().putString("clientLanguage",locale).apply();
                operation(new Intent(this,SessionService.class).setAction(SessionService.PREPARE_WORLD).putExtra(SessionService.WORLD_LOCALE,locale));
            });
            Ui.about(this,layout,"Preparation reads the client, prepares the world data and the database, and verifies them; "
                +"completed work is reused, and the speed above only controls how fast it reads. Every game start verifies "
                +"again. A custom server's profile also gets its client installed and its shaders translated, so the first start is quick.");

            button(launcher.tools,"Repair local component",()->{
                io.github.russianranger.esteria.runtime.LocalWorldSetup.Component[] components=io.github.russianranger.esteria.runtime.LocalWorldSetup.Component.values();
                String[] labels=new String[components.length];for(int i=0;i<components.length;i++)labels[i]=components[i].label;
                new android.app.AlertDialog.Builder(this,R.style.RealmDialog).setTitle("Choose the component reported as not ready")
                    .setItems(labels,(dialog,index)->{
                        String locale=(String)clientLanguage.getSelectedItem();
                        operation(new Intent(this,SessionService.class).setAction(SessionService.PREPARE_WORLD)
                            .putExtra(SessionService.WORLD_LOCALE,locale).putExtra(SessionService.REPAIR_COMPONENT,components[index].name()));
                    }).setNegativeButton("Cancel",null).show();
            });

        }
        TextView maps=text("Maps for the server · installed once and kept with this profile",14,Color.rgb(184,199,211));
        layout.addView(maps);esteriaOnly.add(maps);
        mapsFromClient=button(layout,"Generate maps from the linked client (custom zones included)",()->{
            Intent intent=new Intent(this,SessionService.class).setAction(SessionService.ESTERIA_MAPS).putExtra(SessionService.MAP_SOURCE,"client");
            if(clientLanguage!=null)intent.putExtra(SessionService.WORLD_LOCALE,(String)clientLanguage.getSelectedItem());
            operation(intent);
        });
        mapsFromFolder=button(layout,"Use the server's own data folder (dbc, maps, vmaps, mmaps)",this::chooseDataFolder);
        esteriaOnly.add(Ui.about(this,layout,"Generating reads this profile's client (link it in step 2 first) with the map extractors and builds navigation with Esteria's generator, which handles custom maps numbered 1000 and up. Maps whose files match your Stock 3.3.5a world copy its navigation instead of building it again. The first run can take several hours; finished parts are kept, so stop it whenever you like and run it again to continue. Keep the device charging.\n\nA data folder is the one a desktop server reads (often called Data): it is checked and copied into the app, which takes minutes instead of hours."));
        mapsFromStock=button(layout,"Quick test maps: terrain from Stock 3.3.5a (no custom zones)",()->operation(new Intent(this,SessionService.class)
            .setAction(SessionService.ESTERIA_MAPS).putExtra(SessionService.MAP_SOURCE,"stock")));
        mapsFromArchive=button(layout,"Quick test maps: AzerothCore v20 Data.zip (no custom zones)",this::chooseTerrainArchive);
        esteriaOnly.add(Ui.about(this,layout,"The quick options reuse the world a Stock 3.3.5a profile already prepared, or the official client-data v20.0 Data.zip (github.com/wowgaming/client-data, 1.2 GB). They have no terrain for a server's custom maps, so use them only to test the server quickly."));
        // 4 · Extras (optional).
        layout=launcher.setup;
        steps[SetupReadiness.EXTRAS]=new Ui.StepCard(this,layout,4,"Extras · optional",launcher.display());
        step=steps[SetupReadiness.EXTRAS].body;
        button(step,"Server settings · world and modules",()->startActivity(new Intent(this,ServerSettingsActivity.class)));
        monitorSetup=button(step,"Bottom-screen monitor during builds",this::toggleBuildMonitor);
        button(step,"Game options · frame limit, controller, bottom screen in game",()->launcher.selectAndHighlight(RealmLauncher.OPTIONS));
        extrasReviewed=button(step,"Mark the extras as reviewed",this::toggleExtrasReviewed);
        Ui.about(this,step,"Server settings change rates, gameplay and the options of every server module; they apply at the next "
            +"game start. The bottom-screen monitor shows a running build's progress on a second screen and keeps that screen "
            +"for "+BuildConfig.APP_NAME+" (recommended on two-screen devices; the guide explains why). Nothing here is required to play.");
        // 5 · Ready to Play.
        steps[SetupReadiness.READY]=new Ui.StepCard(this,layout,5,"Ready to Play",launcher.display());
        step=steps[SetupReadiness.READY].body;
        readyChecklist=text("",14,RealmLauncher.PAPER);step.addView(readyChecklist);
        stepPrimary[SetupReadiness.READY]=button(step,"Go to Play",()->launcher.selectAndHighlight(RealmLauncher.PLAY));
        layout=launcher.play;
        esteriaOnly.add(Ui.about(this,layout,"The first start installs the client and translates its shaders from your linked "
            +"client, which takes a while; later starts reuse them. Setup → step 3 (Prepare) does the same in advance. After an app "
            +"update brings a new server version, the start backs up your characters and updates the database by itself."));
        esteriaOnly.add(button(layout,"Test-start the servers",()->operation(new Intent(this,SessionService.class).setAction(SessionService.ESTERIA_SERVER_TEST))));
        uiReview=text("",14,Color.rgb(220,186,113)); uiReview.setTextIsSelectable(true);
        uiReview.setPadding(0,dp(16),0,dp(8)); uiReview.setVisibility(View.GONE); layout.addView(uiReview);
        useImportedUi=button(layout,"Use imported UI version",()->reviewDecision(SessionService.ACCEPT_UI));
        keepCurrentUi=button(layout,"Keep current UI",()->reviewDecision(SessionService.KEEP_UI));
        useImportedUi.setVisibility(View.GONE); keepCurrentUi.setVisibility(View.GONE);
        startGame=button(layout, "Start local game", () -> {
            Intent intent=new Intent(this,SessionService.class).setAction(SessionService.START);
            if(clientLanguage!=null)intent.putExtra(SessionService.WORLD_LOCALE,(String)clientLanguage.getSelectedItem());
            operation(intent);
        });startGame.setEnabled(completeProfile());launcher.style(startGame,true);
        if(!completeProfile())layout.addView(text("This installation has an incomplete runtime profile.",14,RealmLauncher.GOLD));
        layout=launcher.options;
        layout.addView(heading("Game · used from the next game start"));
        frameLimit=button(layout,"Frame limit",this::showDisplaySettings);
        prootAcceleration=button(layout,"PRoot acceleration",this::showProotSettings);
        controllerLayoutOption=button(layout,"Controller layout",this::showControllerLayouts);esteriaOnly.add(controllerLayoutOption);
        lookSensitivity=button(layout,"Right-stick sensitivity",this::showLookSettings);
        sustainedPerformance=button(layout,"Sustained performance",this::toggleSustainedPerformance);
        bottomScreenOption=button(layout,"Bottom screen in game",this::toggleBottomScreen);
        layout.addView(text("The gear in the game opens the same choices while you play.",13,Ui.MUTED));
        Ui.about(this,layout,"On a second screen (the Thor's bottom screen) "+BuildConfig.APP_NAME+" keeps the screen while a session "
            +"runs, so Android does not close the game when it relaunches the launcher there. Companion shows the Esteria profile's "
            +"map, bags and quest log there, from the game itself and with its own icons; tap an item or a quest to open it, use it "
            +"out of combat or track it. "+BuildConfig.APP_NAME+" panel shows a plain panel instead. A change applies from the next "
            +"game start. In the game, the gear menu shows the bottom screen again after it was closed, or closes it.");
        layout.addView(heading("Server"));
        button(layout,"Server settings · world and modules",()->startActivity(new Intent(this,ServerSettingsActivity.class)));
        Ui.about(this,layout,"Rates, gameplay and the options of every server module (worldserver.conf and each module's .conf). "
            +"Change them here at any time without starting the server; they apply the next time you start the local game. "
            +"Database, paths, network and logging stay managed by "+BuildConfig.APP_NAME+". Building the server on this device "
            +"is in Setup → step 1.");
        serverLoad=button(layout,"Server load",this::showServerLoad);esteriaOnly.add(serverLoad);
        esteriaOnly.add(Ui.about(this,layout,"How much of the device the servers may take: computer players, wandering bots, auctions and map "
            +"threads, for servers that have them. Automatic starts with what this device's memory allows and goes one level down when Android "
            +"ends a session because memory ran short. What you set yourself in Server settings always wins."));
        button(layout,"Backups · accounts and characters",()->startActivity(new Intent(this,BackupsActivity.class)));
        button(layout,"Server recipes · which servers this app knows",this::showRecipes);
        button(layout,"Server sources · stored source archives",()->startActivity(new Intent(this,SourcesActivity.class)));
        monitorOption=button(layout,"Bottom-screen monitor during builds",this::toggleBuildMonitor);
        refreshOptionLabels();
        layout=launcher.tools;
        exportSupport=button(layout,"Export support bundle",this::chooseExport);
        scanStorage=button(layout,"Check reclaimable storage",()->operation(new Intent(this,SessionService.class).setAction(SessionService.SCAN_STORAGE)));
        trimStorage=button(layout,"Trim obsolete files",()->operation(new Intent(this,SessionService.class).setAction(SessionService.TRIM_STORAGE)));
        trimStorage.setEnabled(false);
        storageSummary=text("Check how much space can be reclaimed from obsolete runtime files and unused client copies.",13,Color.rgb(145,163,177));layout.addView(storageSummary);
        layout=launcher.footer;
        cancel = new Button(this); cancel.setText(R.string.stop_session); cancel.setEnabled(false); cancel.setVisibility(View.GONE);
        cancel.setOnClickListener(v -> startService(new Intent(this, SessionService.class).setAction(SessionService.CANCEL))); layout.addView(cancel);launcher.style(cancel,false);
        launcherForceStop=button(layout,"Force stop client · unsaved state may be lost",()->
            startService(new Intent(this,SessionService.class).setAction(SessionService.FORCE_STOP)));
        launcherForceStop.setVisibility(View.GONE);
        status = text("Connecting to local storage…", 16, Color.WHITE); status.setTextIsSelectable(true);
        status.setPadding(0, dp(20), 0, dp(12)); layout.addView(status);
        rootView=new FrameLayout(this);rootView.addView(launcher,new FrameLayout.LayoutParams(-1,-1));setContentView(rootView);
        // Controller: d-pad / left stick move, A selects, B goes back, LB/RB switch pages (launcher only, never the game).
        navigation=new ControllerNavigation(this,launcher,new ControllerNavigation.Sections(){
            @Override public void previous(){int n=launcher.pageCount();launcher.selectAndHighlight((launcher.selectedPage()+n-1)%n);focusNextStep();}
            @Override public void next(){launcher.selectAndHighlight((launcher.selectedPage()+1)%launcher.pageCount());focusNextStep();}
        },this::controllerBack);
        if (Build.VERSION.SDK_INT >= 33 && checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED)
            requestPermissions(new String[]{Manifest.permission.POST_NOTIFICATIONS}, 20);
    }
    private Button button(LinearLayout layout, String label, Runnable action) {
        Button button = new Button(this); button.setText(label); button.setOnClickListener(v -> action.run());
        button.setFocusable(true); actions.add(button); layout.addView(button); launcher.style(button,false); return button;
    }
    private TextView text(String text, int size, int color) {
        TextView view = new TextView(this); view.setText(text); view.setTextSize(size); view.setTextColor(color); return view;
    }
    private TextView heading(String label) {
        TextView view=text(label,14,RealmLauncher.GOLD);view.setPadding(0,dp(10),0,dp(2));return view;
    }
    /** The server and client the active profile runs, by their exact versions, and how its client files are present. */
    private static String realmDetails(io.github.russianranger.esteria.core.profile.ServerProfile profile,
            io.github.russianranger.esteria.core.profile.ProfileRegistry.Profile named,String clientFiles) {
        String server,client;
        if(profile.isStock()) {
            server="EsteriaWoW "+shortRevision(BuildConfig.SERVER_REVISION)+" server (stock world)";
            client="3.3.5a client "+shortRevision(BuildConfig.CLIENT_REVISION);
        } else if(profile.missing()) {
            return "Its server recipe is not installed (Options → Server recipes)";
        } else if(!BuildConfig.ESTERIA_PROFILE_PACKAGED) {
            return "Not included in this build";
        } else {
            String revision="";
            try{revision=named==null?"":io.github.russianranger.esteria.runtime.ServerVersions.revision(named);}catch(IOException unknown){revision="";}
            server=profile.label+(revision.isEmpty()?" server":" "+shortRevision(revision)+" server");
            boolean own=false,standard=false;
            try{own=io.github.russianranger.esteria.runtime.ClientRuntimeSetup.packagedFor(profile.recipe());standard=profile.recipe().standardLayout();}catch(IOException unknown){own=false;}
            client=named!=null&&named.windowsClient()?"its own Windows client"
                :own?"client "+shortRevision(standard?BuildConfig.STANDARD_CLIENT_REVISION:BuildConfig.ESTERIA_CLIENT_REVISION):"client not included";
        }
        return server+" · "+client+(clientFiles==null||clientFiles.isEmpty()?"":" · "+clientFiles);
    }
    private static String shortRevision(String revision) {
        return revision!=null&&revision.matches("[0-9a-f]{40}")?revision.substring(0,7):"unpinned";
    }
    /** Each Options entry names its current choice; read from the same preferences the dialogs write. */
    private void refreshOptionLabels() {
        if(frameLimit==null)return;
        relabel(frameLimit,"Frame limit · "+frameCap()+" FPS");
        relabel(prootAcceleration,"PRoot acceleration · "+(io.github.russianranger.esteria.runtime.ProotProcess.seccompAcceleration(this)?"On":"Off"));
        relabel(controllerLayoutOption,"Controller layout · "+(preferredControllerLayout()==GameInputRouter.Layout.CONSOLEPORT?"ConsolePort":"Classic"));
        relabel(lookSensitivity,"Right-stick sensitivity · "+lookPercent()+"%");
        relabel(sustainedPerformance,sustainedLabel());
        relabel(bottomScreenOption,"Bottom screen in game · "+BottomScreenHold.mode(this).label);
        SetupReadiness ready=service==null?null:service.readiness();
        if(serverLoad!=null&&ready!=null&&ready.load!=null)relabel(serverLoad,"Server load · "+loadLabel(ready.load));
        String monitor="Bottom-screen monitor during builds · "+BuildMonitor.label(this);
        if(monitorOption!=null)relabel(monitorOption,monitor);
        if(monitorSetup!=null)relabel(monitorSetup,monitor);
    }
    private static String loadLabel(io.github.russianranger.esteria.core.server.ServerLoad load) {
        return (load.automatic()?"Automatic, now ":"")+io.github.russianranger.esteria.core.server.ServerLoad.label(load.level());
    }
    private void showServerLoad() {
        SetupReadiness ready=service==null?null:service.readiness();
        if(ready==null||ready.load==null)return;
        io.github.russianranger.esteria.core.server.ServerLoad load=ready.load;
        int levels=io.github.russianranger.esteria.core.server.ServerLoad.LEAST+1;
        String[] labels=new String[levels+1];
        labels[0]="Automatic · by this device's memory"+(!load.automatic()?"":", now "+io.github.russianranger.esteria.core.server.ServerLoad.label(load.level())
            +(load.steps()==0?"":" (lowered "+(load.steps()==1?"once":load.steps()+" times")+" after memory ran short)"));
        for(int level=0;level<levels;level++)labels[level+1]=io.github.russianranger.esteria.core.server.ServerLoad.label(level)+" · "
            +io.github.russianranger.esteria.core.server.ServerLoad.meaning(level);
        android.app.AlertDialog.Builder dialog=new android.app.AlertDialog.Builder(this,R.style.RealmDialog)
            .setTitle("Server load")
            .setSingleChoiceItems(labels,load.automatic()?0:load.level()+1,(shown,index)->{
                shown.dismiss();
                operation(new Intent(this,SessionService.class).setAction(SessionService.SERVER_LOAD).putExtra(SessionService.LOAD_LEVEL,index-1));
            }).setNegativeButton("Cancel",null);
        dialog.show();
    }
    private void toggleBuildMonitor() {
        if(!BuildMonitor.twoScreens(this)){
            android.widget.Toast.makeText(this,"This device has no second screen for the monitor.",android.widget.Toast.LENGTH_LONG).show();
            return;
        }
        BuildMonitor.setEnabled(this,!BuildMonitor.enabled(this));
        refreshOptionLabels();
    }
    private void toggleExtrasReviewed() {
        boolean reviewed=getSharedPreferences(SetupReadiness.PREFERENCES,MODE_PRIVATE).getBoolean(SetupReadiness.EXTRAS_REVIEWED,false);
        SetupReadiness.markExtrasReviewed(this,!reviewed);
        if(service!=null)service.refreshReadiness();
    }
    private void confirmUseBundled() {
        new android.app.AlertDialog.Builder(this,R.style.RealmDialog).setTitle("Use the bundled server?")
            .setMessage("This profile goes back to the server that comes with the app (built by CI). The build on this device "
                +"stays in its build folder, so you can use it again later. The database, world and settings do not change.")
            .setPositiveButton("Use the bundled server",(dialog,which)->operation(new Intent(this,SessionService.class)
                .setAction(SessionService.BUILD_USE_BUNDLED)))
            .setNegativeButton("Keep the device build",null).show();
    }
    private String recipeShown="";
    /** Setup's texts and choices that depend on the active profile's recipe. */
    private void showRecipe(io.github.russianranger.esteria.core.profile.ServerProfile profile,
            io.github.russianranger.esteria.core.profile.ProfileRegistry.Profile named) {
        io.github.russianranger.esteria.core.profile.ServerRecipe recipe=null;
        try{recipe=profile.recipe();}catch(IOException missing){recipe=null;}
        boolean bundled=false;
        try{bundled=recipe!=null&&(named==null?recipe.bundled():named.bundledServer());}catch(IOException missing){bundled=false;}
        String key=profile.id+"|"+(named==null?"":named.client+"|"+named.ref)+"|"+(recipe==null)+bundled;
        if(key.equals(recipeShown))return;
        recipeShown=key;
        boolean stock=profile.isStock();
        serverIntro.setText(recipe==null?"The recipe this profile was made from is not installed. Import its file again: Options → Server recipes."
            :bundled?"The bundled server comes with the app and is ready to use: nothing to download or compile."
            :recipe.bundled()?"This profile runs a version of "+profile.label+" built on this device. The app also carries one, ready to use."
            :profile.label+" is built on this device from its own source; the app does not carry it ready-made.");
        buildIntro.setText(bundled?"Compile the same server on this device, or a newer version of it from its source, with no network: hours of heavy work, best "
            +"while charging. "+(stock?"For profiles made from another template. ":"")+"The bundled server stays ready meanwhile."
            :"Get the server's source, import the build tools once, and build it with no network (hours of heavy work, best while charging). Newer versions later "
            +"take less: what did not change is compiled already.");
        boolean choice=recipe!=null&&!stock&&recipe.clientKinds.size()>1;
        clientKind.setVisibility(choice?View.VISIBLE:View.GONE);
        clientChoiceText.setVisibility(choice?View.VISIBLE:View.GONE);
        if(choice){
            boolean windows=named!=null&&named.windowsClient();
            clientKind.setText("Plays with · "+(windows?"the folder's own Windows client":"this app's own client"));
            clientChoiceText.setText(windows?"The Wow.exe in the linked folder runs as it is, with every patch and library it brings; you log in yourself. "
                +"It needs more from the device than the app's own client.":"The app's own client reads the linked folder: native, with automatic login. What the "
                +"server's own Wow.exe adds (its patches and libraries) is not there.");
        }
        boolean maps=recipe!=null&&!stock;
        mapsFromClient.setVisibility(maps&&recipe.terrainSources.contains("client")?View.VISIBLE:View.GONE);
        mapsFromFolder.setVisibility(maps&&recipe.terrainSources.contains("folder")?View.VISIBLE:View.GONE);
        mapsFromStock.setVisibility(maps&&recipe.terrainSources.contains("stock-profile")&&recipe.dbcSources.contains("snapshot")?View.VISIBLE:View.GONE);
        mapsFromArchive.setVisibility(maps&&recipe.terrainSources.contains("official-v20")?View.VISIBLE:View.GONE);
        clientNeeds.setText(stock?"This profile needs an unmodified 3.3.5a (build 12340) client: the original Wow.exe with its "
            +"Data and locale archives. A custom client belongs in a profile made from its own template."
            :"esteria-custom".equals(profile.id)?"This profile needs the Esteria client folder (its own Wow.exe and the Esteria patches)."
            :"This profile needs the client folder players of "+profile.label+" use (its Wow.exe, Data and Interface folders).");
    }
    /** The build screen: it opens on a running build, else on the version of this profile's server. */
    private void openBuild() {
        startActivity(new Intent(this,BuildActivity.class));
    }
    /** The recipe's own repository at the exact commit this profile runs: the lookup and every link are still shown first. */
    private void getServerSource() {
        if(service==null)return;
        io.github.russianranger.esteria.core.profile.ProfileRegistry.Profile named=service.activeNamedProfile();
        Intent intent=new Intent(this,SourcesActivity.class);
        try{
            String repository=named==null?"":named.sourceRepository();
            if(io.github.russianranger.esteria.core.source.GitHubSource.isImported(repository))repository="";
            String commit=named==null?"":named.sourceCommit();
            if(!repository.isEmpty()&&!commit.isEmpty())intent.putExtra(SourcesActivity.REPOSITORY,repository).putExtra(SourcesActivity.COMMIT,commit);
        }catch(IOException none){/* The sources screen opens without a suggestion. */}
        startActivity(intent);
    }
    /** Reads the linked folder's client program off the UI thread, then asks whether it may run here. */
    private void askAboutClientProgram() {
        SessionService bound=service;
        if(bound==null)return;
        new Thread(()->{
            String[] found=null;String problem=null;
            try{found=bound.describeWindowsClient();}catch(IOException|RuntimeException error){problem=error.getMessage();}
            String[] program=found;String why=problem;
            runOnUiThread(()->{
                if(isFinishing()||isDestroyed())return;
                android.app.AlertDialog.Builder dialog=new android.app.AlertDialog.Builder(this,R.style.RealmDialog);
                if(program==null){dialog.setTitle("The client program").setMessage(why==null?"The linked folder cannot be read now.":why).setPositiveButton("OK",null).show();return;}
                dialog.setTitle("May "+program[0]+" run here?")
                    .setMessage(program[2]+"\n\nThis program and the libraries beside it run exactly as they are, inside the app's Wine, with the same "
                        +"access the app has (its own storage, the folders you allowed it, the network). Allow it only if it comes from the people who run "
                        +"the server. Your folder is only read. The app asks again if the program changes.")
                    .setPositiveButton("Allow it",(view,which)->operation(new Intent(this,SessionService.class).setAction(SessionService.ALLOW_CLIENT)
                        .putExtra(SessionService.CLIENT_DIGEST,program[1])))
                    .setNegativeButton("Not now",null).show();
            });
        },"azm-client-program").start();
    }
    /** On the login screen of a server's own client: types this profile's password, by the player's own tap. */
    private void typeLogin() {
        GameSession.Handle owner=boundGame;
        if(owner!=null)typeIntoGame(owner::typeLogin,"The login could not be typed: ");
    }
    /** Esc for the films of a server's own client at its first start. */
    private void skipFilm() {
        GameSession.Handle owner=boundGame;
        if(owner!=null)typeIntoGame(owner::skipFilm,"The film could not be skipped: ");
    }
    private interface Typing{void run()throws IOException;}
    private void typeIntoGame(Typing typing,String failed) {
        new Thread(()->{
            String problem=null;
            try{typing.run();}catch(IOException|RuntimeException error){problem=failed+error.getMessage();}
            String text=problem;
            if(text!=null)runOnUiThread(()->android.widget.Toast.makeText(this,text,android.widget.Toast.LENGTH_LONG).show());
        },"azm-type-login").start();
    }
    private void chooseClientKind() {
        if(service==null)return;
        io.github.russianranger.esteria.core.profile.ProfileRegistry.Profile named=service.activeNamedProfile();
        if(named==null)return;
        String[] kinds={io.github.russianranger.esteria.core.profile.ServerRecipe.WINDOWS_CLIENT,io.github.russianranger.esteria.core.profile.ServerRecipe.OWN_CLIENT};
        String[] labels={"The folder's own Windows client · the server's Wow.exe with everything it adds","This app's own client · native, automatic login"};
        new android.app.AlertDialog.Builder(this,R.style.RealmDialog).setTitle(named.name+" plays with")
            .setSingleChoiceItems(labels,named.windowsClient()?0:1,(dialog,index)->{
                dialog.dismiss();
                operation(new Intent(this,SessionService.class).setAction(SessionService.CHOOSE_CLIENT).putExtra(SessionService.CLIENT_KIND,kinds[index]));
            }).setNegativeButton("Cancel",null).show();
    }
    /** The builds of the app's own client this profile can play with: the one in the app, and client packages that came as a ZIP. */
    private void chooseClientBuild() {
        SessionService bound=service;
        io.github.russianranger.esteria.core.profile.ProfileRegistry.Profile named=bound==null?null:bound.activeNamedProfile();
        if(named==null)return;
        new Thread(()->{
            java.util.List<io.github.russianranger.esteria.core.clientpackage.ClientPackage> found=new java.util.ArrayList<>();
            io.github.russianranger.esteria.core.profile.ServerRecipe recipe;boolean packaged;
            try{
                java.nio.file.Path root=getFilesDir().getCanonicalFile().toPath();
                recipe=named.template().recipe();packaged=io.github.russianranger.esteria.runtime.ClientRuntimeSetup.packagedFor(recipe);
                found.addAll(new io.github.russianranger.esteria.core.clientpackage.ClientPackageStore(root).list());
            }catch(IOException unreadable){return;}
            io.github.russianranger.esteria.core.profile.ServerRecipe server=recipe;boolean own=packaged;
            runOnUiThread(()->{
                if(isFinishing()||isDestroyed())return;
                java.util.List<String> labels=new java.util.ArrayList<>();
                java.util.List<Runnable> actions=new java.util.ArrayList<>();
                if(own){labels.add("The client that comes with the app");actions.add(()->operation(new Intent(this,SessionService.class).setAction(SessionService.CLIENT_PACKAGE_USE)));}
                for(io.github.russianranger.esteria.core.clientpackage.ClientPackage each:found) {
                    boolean fits=each.fits(server.questLogSlots,server.containerSlots);
                    labels.add(each.label()+(fits?"":" · for another server"));
                    actions.add(()->clientPackageDetails(each,named,fits));
                }
                labels.add("+  Import a client package (ZIP)…");
                actions.add(()->startActivityForResult(new Intent(Intent.ACTION_OPEN_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE).setType("*/*")
                    .putExtra(Intent.EXTRA_MIME_TYPES,new String[]{"application/zip","application/x-zip-compressed","application/octet-stream"}),CLIENT_PACKAGE_FILE));
                new android.app.AlertDialog.Builder(this,R.style.RealmDialog).setTitle("Client build for "+named.name)
                    .setItems(labels.toArray(new String[0]),(dialog,index)->actions.get(index).run()).setNegativeButton("Close",null).show();
            });
        },"azm-client-packages").start();
    }
    /** What a client package is, by its own descriptor, and the owner's word before anything of it runs. */
    private void clientPackageDetails(io.github.russianranger.esteria.core.clientpackage.ClientPackage chosen,
            io.github.russianranger.esteria.core.profile.ProfileRegistry.Profile named,boolean fits) {
        android.app.AlertDialog.Builder dialog=new android.app.AlertDialog.Builder(this,R.style.RealmDialog).setTitle(chosen.label())
            .setMessage("Source revision "+chosen.clientRevision+"\nPackage SHA-256 "+chosen.id+"\n"+(chosen.totalBytes>>20)+" MB, "
                +(chosen.ownTranslator?"with its own shader translator":"with the app's shader translator")+".\n\nThis program runs inside the app with the access the app has. "
                +"Allow it only if it comes from the people who build this client; compare the SHA-256 with the one they publish."
                +(fits?"":"\n\nIt speaks another server's layout than "+named.template().label+" does, so this profile cannot use it."))
            .setNeutralButton("Remove it",(view,which)->operation(new Intent(this,SessionService.class).setAction(SessionService.CLIENT_PACKAGE_REMOVE)
                .putExtra(SessionService.CLIENT_PACKAGE,chosen.id)))
            .setNegativeButton("Close",null);
        if(fits)dialog.setPositiveButton("Allow and use it",(view,which)->operation(new Intent(this,SessionService.class).setAction(SessionService.CLIENT_PACKAGE_USE)
            .putExtra(SessionService.CLIENT_PACKAGE,chosen.id)));
        dialog.show();
    }
    private void chooseDataFolder() {
        if(!LinkedClientFolders.hasAccess()){explainLinkedFolder();return;}
        startActivityForResult(new Intent(Intent.ACTION_OPEN_DOCUMENT_TREE),DATA_FOLDER);
    }
    /** Every recipe this app knows, importing one, and forgetting an imported one. */
    private void showRecipes() {
        java.util.List<String> labels=new java.util.ArrayList<>();
        java.util.List<Runnable> actions=new java.util.ArrayList<>();
        for(io.github.russianranger.esteria.core.profile.ServerProfile template:io.github.russianranger.esteria.core.profile.ServerProfile.all()) {
            boolean shipped=true;
            try{shipped=io.github.russianranger.esteria.runtime.ServerRecipes.isShipped(this,template.id);}catch(IOException unreadable){shipped=true;}
            labels.add(template.label+" · "+(shipped?"part of the app":"imported"));
            boolean imported=!shipped;
            actions.add(()->recipeDetails(template,imported));
        }
        labels.add("+  Import a recipe file…");
        actions.add(()->startActivityForResult(new Intent(Intent.ACTION_OPEN_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE).setType("*/*")
            .putExtra(Intent.EXTRA_MIME_TYPES,new String[]{"application/json","text/plain","application/octet-stream"}),RECIPE_FILE));
        new android.app.AlertDialog.Builder(this,R.style.RealmDialog).setTitle("Server recipes")
            .setItems(labels.toArray(new String[0]),(dialog,index)->actions.get(index).run()).setNegativeButton("Close",null).show();
    }
    private void recipeDetails(io.github.russianranger.esteria.core.profile.ServerProfile template,boolean imported) {
        StringBuilder text=new StringBuilder(template.summary);
        try{
            io.github.russianranger.esteria.core.profile.ServerRecipe recipe=template.recipe();
            text.append("\n\nServer: ").append(recipe.bundled()?"in the app":"built on this device").append(recipe.repository.isEmpty()?"":" from "+recipe.repository)
                .append(recipe.commit.isEmpty()?"":" at "+recipe.commit.substring(0,12)).append("\nClient: ").append(recipe.questLogSlots).append(" quest slots; ")
                .append(recipe.clientKinds.size()>1?"this app's own or the server's Windows client":recipe.ownClient()?"this app's own":"the server's Windows client")
                .append("\nWorld data: ").append(String.join(", ",recipe.terrainSources));
            for(String note:recipe.notes)text.append("\n\n").append(note);
        }catch(IOException missing){text.append("\n\n").append(missing.getMessage());}
        android.app.AlertDialog.Builder dialog=new android.app.AlertDialog.Builder(this,R.style.RealmDialog).setTitle(template.label).setMessage(text)
            .setPositiveButton("Add a profile",(view,which)->addProfile(template.id)).setNegativeButton("Close",null);
        if(imported)dialog.setNeutralButton("Forget it",(view,which)->operation(new Intent(this,SessionService.class).setAction(SessionService.RECIPE_REMOVE)
            .putExtra(SessionService.RECIPE_ID,template.id)));
        dialog.show();
    }
    /** Setup's cards from the latest snapshot; the highlighted step is the next to do. */
    private void showSteps(SetupReadiness ready,boolean busy) {
        for(int i=0;i<steps.length;i++)if(steps[i]!=null)steps[i].show(ready.steps[i],i==ready.next);
        if(useBundled!=null)useBundled.setVisibility(ready.deviceBuildInUse?View.VISIBLE:View.GONE);
        if(moveClient!=null)moveClient.setVisibility(ready.clientMisfit?View.VISIBLE:View.GONE);
        if(getSource!=null){
            getSource.setVisibility(ready.sourceMissing?View.VISIBLE:View.GONE);
            relabel(getSource,ready.sourceUnchosen?"Choose the server's source (GitHub or an archive)":"Get the server's source");
        }
        if(allowClient!=null)allowClient.setVisibility(ready.clientNeedsWord?View.VISIBLE:View.GONE);
        if(clientBuild!=null){
            clientBuild.setVisibility(ready.clientBuild.isEmpty()?View.GONE:View.VISIBLE);
            relabel(clientBuild,"Client build · "+ready.clientBuild);
        }
        if(extrasReviewed!=null)relabel(extrasReviewed,ready.steps[SetupReadiness.EXTRAS].done()?"Reviewed ✓ · tap to undo":"Mark the extras as reviewed");
        if(readyChecklist!=null){
            String[] names={"Server","Client","World"};
            StringBuilder text=new StringBuilder();
            for(int i=0;i<names.length;i++){
                SetupReadiness.Step item=ready.steps[i];
                text.append(item.done()?"✓  ":item.state==SetupReadiness.State.RUNNING?"…  ":"○  ").append(names[i]).append(" · ").append(item.text).append('\n');
            }
            text.append(ready.steps[SetupReadiness.EXTRAS].done()?"✓  Extras · reviewed":"·  Extras · optional");
            if(!android.text.TextUtils.equals(readyChecklist.getText(),text))readyChecklist.setText(text);
        }
        enable(stepPrimary[SetupReadiness.READY],!busy||ready.ready());
    }
    private static void enable(View view,boolean on) { if(view!=null&&view.isEnabled()!=on)view.setEnabled(on); }
    /**
     * The client in this Stock profile is the Esteria client: give it to an Esteria custom profile that has no
     * client and switch to it (nothing is copied), or add one first.
     */
    private void moveClientToEsteria() {
        if(service==null)return;
        io.github.russianranger.esteria.core.profile.ProfileRegistry.Profile active=service.activeNamedProfile();
        io.github.russianranger.esteria.core.profile.ProfileRegistry.Profile target=null,withClient=null;
        for(io.github.russianranger.esteria.core.profile.ProfileRegistry.Profile profile:service.namedProfiles()){
            if(profile.template().isStock()||active!=null&&profile.slot.equals(active.slot))continue;
            if(!service.profileHasClient(profile.slot)){target=profile;break;}
            if(withClient==null)withClient=profile;
        }
        if(target!=null){
            io.github.russianranger.esteria.core.profile.ProfileRegistry.Profile chosen=target;
            new android.app.AlertDialog.Builder(this,R.style.RealmDialog).setTitle("Move this client to "+chosen.name+"?")
                .setMessage("The linked client goes to "+chosen.name+" (Esteria custom template), which then becomes the active "
                    +"profile. Nothing is copied or checked again. "+(active==null?"This profile":active.name)+" keeps its other "
                    +"settings and can get a stock 3.3.5a client later.\n\nThen continue with step 1 (choose the bundled server or "
                    +"your device build) and step 3 (prepare the world and the Esteria maps).")
                .setPositiveButton("Move and switch",(dialog,which)->operation(new Intent(this,SessionService.class)
                    .setAction(SessionService.MOVE_CLIENT).putExtra(SessionService.PROFILE_ID,chosen.slot)))
                .setNegativeButton("Cancel",null).show();
        }else if(withClient!=null){
            io.github.russianranger.esteria.core.profile.ProfileRegistry.Profile chosen=withClient;
            new android.app.AlertDialog.Builder(this,R.style.RealmDialog).setTitle(chosen.name+" already has a client")
                .setMessage("Switch to "+chosen.name+" and use its own client, or add another Esteria custom profile for this one.")
                .setPositiveButton("Switch to "+chosen.name,(dialog,which)->switchTo(chosen))
                .setNeutralButton("Add a profile",(dialog,which)->addProfile(io.github.russianranger.esteria.core.profile.ServerProfile.ESTERIA.id))
                .setNegativeButton("Cancel",null).show();
        }else{
            android.widget.Toast.makeText(this,"Add a profile made from the Esteria custom template first, then move the client to it.",
                android.widget.Toast.LENGTH_LONG).show();
            addProfile(io.github.russianranger.esteria.core.profile.ServerProfile.ESTERIA.id);
        }
    }
    /** On the Setup page, the controller starts on the highlighted step's main action. */
    private void focusNextStep() {
        if(launcher.selectedPage()!=RealmLauncher.SETUP||service==null)return;
        SetupReadiness ready=service.readiness();
        if(ready==null)return;
        // A client in the wrong profile: moving it is the step's main action.
        Button target=ready.next==SetupReadiness.CLIENT&&ready.clientMisfit&&moveClient!=null?moveClient
            :ready.next==SetupReadiness.CLIENT&&ready.clientNeedsWord&&allowClient!=null?allowClient:stepPrimary[ready.next];
        if(target!=null&&target.isShown()&&target.isEnabled())target.requestFocus();
    }
    /** The status strip: a running build or operation, or a build Android stopped; tap opens it. */
    private void showStrip(SessionService bound,SetupReadiness ready) {
        if(bound.building()){
            io.github.russianranger.esteria.serverbuild.BuildStatus build=io.github.russianranger.esteria.serverbuild.BuildStatus.CURRENT;
            int percent=build.percent();String eta=build.etaText();
            launcher.showStrip("⚙  "+(build.label.isEmpty()?"Building the server":build.label)+" · "+build.step+(percent>=0?" "+percent+"%":"")
                +(eta.isEmpty()?"":" · "+eta)+"   ›",()->startActivity(new Intent(this,BuildActivity.class)));
        }else if(bound.busy()){
            String line=bound.status();int cut=line.indexOf('\n');
            launcher.showStrip("⏳  "+(cut>0?line.substring(0,cut):line),null);
        }else if(ready!=null&&ready.buildStoppedByAndroid){
            launcher.showStrip("⚠  Android stopped the server build"+(ready.buildProgressAtStop.isEmpty()?"":" at "+ready.buildProgressAtStop)
                +" · tap to resume   ›",()->comebackPrompt(ready));
        }else launcher.showStrip(null,null);
    }
    /** Once per stop: Android ended the app during a build; offer to resume one worker lower. */
    private void comebackPrompt(SetupReadiness ready) {
        comebackShownFor=ready.buildInterruptions;
        new android.app.AlertDialog.Builder(this,R.style.RealmDialog).setTitle("Android stopped the server build")
            .setMessage("Android ended "+BuildConfig.APP_NAME+" while the server was building"+(ready.buildProgressAtStop.isEmpty()?""
                :" (compile at "+ready.buildProgressAtStop+")")+", usually because memory ran short. Finished steps and compiled "
                +"objects are kept.\n\nResume with "+ready.resumeWorkers+" worker"+(ready.resumeWorkers==1?"":"s")+", one fewer than it "
                +"had? Close other apps and games first.")
            .setPositiveButton("Resume the build",(dialog,which)->{
                SetupReadiness.acknowledge(this,ready.kitId,ready.buildInterruptions);
                operation(new Intent(this,SessionService.class).setAction(SessionService.BUILD_SERVER).putExtra(SessionService.KIT_ID,ready.kitId));
                BuildMonitor.show(this,line->{SessionService bound=service;if(bound!=null)bound.note(line);});
            })
            .setNeutralButton("Open the build screen",(dialog,which)->{
                SetupReadiness.acknowledge(this,ready.kitId,ready.buildInterruptions);
                startActivity(new Intent(this,BuildActivity.class));
            })
            .setNegativeButton("Later",(dialog,which)->SetupReadiness.acknowledge(this,ready.kitId,ready.buildInterruptions)).show();
    }
    private void toggleBottomScreen() {
        BottomScreenHold.setMode(this,BottomScreenHold.mode(this).next());
        refreshOptionLabels();
    }
    /** A session's focus changes go to the launcher log: v48 was killed 61 ms after losing it. */
    @android.annotation.TargetApi(29)
    @Override public void onTopResumedActivityChanged(boolean top) {
        super.onTopResumedActivityChanged(top);
        topResumed=top;
        BottomScreenHold.topResumedChanged(this,top);
        SessionService bound=service;
        if(bound!=null&&bound.game()!=null)bound.note(top?"Game activity is the top resumed activity again":"Game activity lost the top resumed activity");
        // Holding the bottom screen (or starting the build monitor) moved Android's top display there. Neither takes
        // keys, so the controller would wait there until the top screen is touched: take the top display back.
        if(top||!BottomScreenHold.lostInput(this))return;
        if(bound!=null&&bound.game()!=null&&BottomScreenHold.justHeld())BottomScreenHold.refocus(this,bound::note);
        else if(BuildMonitor.justShown())BottomScreenHold.refocus(this,line->{SessionService now=service;if(now!=null)now.note(line);});
    }
    private static void relabel(Button button,String label) {
        if(button!=null&&!android.text.TextUtils.equals(button.getText(),label))button.setText(label);
    }
    private int frameCap() {
        int rate=getSharedPreferences("game-display",MODE_PRIVATE).getInt("frameCap",30);
        return rate==24||rate==60?rate:30;
    }
    private void toggleSustainedPerformance() {
        if(!sustainedSupported()) {
            android.widget.Toast.makeText(this,"This device does not offer a sustained performance mode.",android.widget.Toast.LENGTH_SHORT).show();
            return;
        }
        getSharedPreferences("game-display",MODE_PRIVATE).edit().putBoolean("sustainedPerformance",!sustainedRequested()).apply();
        if(gamePanel!=null)applyGamePacing(true);
        refreshOptionLabels();
    }
    private int dp(int value) { return Math.round(value * getResources().getDisplayMetrics().density); }
    private static boolean completeProfile(){return BuildConfig.PROOT_PACKAGED&&BuildConfig.CLIENT_RUNTIME_PACKAGED&&BuildConfig.GUEST_BRIDGES_PACKAGED&&
        BuildConfig.TURNIP_PACKAGED&&BuildConfig.SERVER_RUNTIME_PACKAGED&&BuildConfig.SERVER_PROGRAMS_PACKAGED&&BuildConfig.SERVER_CONTENT_PACKAGED&&
        BuildConfig.SERVER_DATA_TOOLS_PACKAGED&&BuildConfig.SHADER_TOOLS_PACKAGED;}
    /** Activities own views only. Rebinding never starts/stops a native process. */
    private void syncGameView() {
        GameSession.Handle owner=service==null?null:service.game();
        if(owner==null){detachGameView();return;}
        if(boundGame!=owner) {
            if(owner.state()!=GameSession.State.CLIENT_STARTED||owner.presentation()==null||!owner.presentation().isReady()||service.presentationEvents()==null)return;
            detachGameView();
            gameRoot=new FrameLayout(this);gameRoot.setBackgroundColor(Color.BLACK);
            gamePanel=new GamePresentationPanel(this,service.presentationEvents(),()->startService(new Intent(this,SessionService.class).setAction(SessionService.CANCEL)));
            try{gamePanel.bind(owner.presentation());}catch(java.io.IOException error){gamePanel=null;gameRoot=null;return;}
            gamePanel.setLookPercent(lookPercent());
            gameRoot.addView(gamePanel,new FrameLayout.LayoutParams(-1,-1));
            gear=new io.github.russianranger.esteria.presentation.SettingsGear(this,gameRoot,this::showGameSettings);
            rootView.addView(gameRoot,new FrameLayout.LayoutParams(-1,-1));launcher.setVisibility(View.GONE);boundGame=owner;
            gameKeysHere=gameSticksHere=0;firstGameInputLogged=false;
            applyControllerLayout();
            getWindow().addFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
            immersive(true);
            applyGamePacing(true);
            if(resumed)gamePanel.resume();
            if(owner.windowsClient())android.widget.Toast.makeText(this,"A first start plays the game's film: tap the gear, then Skip film. On the login screen: the gear, then Log in.",
                android.widget.Toast.LENGTH_LONG).show();
        }
        if(owner.state()!=GameSession.State.CLIENT_STARTED&&gamePanel!=null)gamePanel.pause();
    }
    private void detachGameView() {
        if(gameRoot==null)return;
        noteGameInputSummary();
        if(gameSettings!=null)gameSettings.dismiss();
        if(gamePanel!=null){gamePanel.pause();gamePanel.unbind();}
        if(gameRoot!=null)rootView.removeView(gameRoot);
        gamePanel=null;gameRoot=null;gear=null;boundGame=null;immersive(false);
        applyGamePacing(false);
        if(launcher!=null)launcher.setVisibility(View.VISIBLE);
        getWindow().clearFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
    }
    /**
     * One line per game view for the launcher log and support bundle: what reached this activity, the game view
     * and the guest's input helper. Counts and states only: no keys, text or positions.
     */
    private void noteGameInputSummary(){
        GameSession.Handle owner=boundGame;
        io.github.russianranger.esteria.presentation.ClientPresentationSession presentation=owner==null?null:owner.presentation();
        String line="Game input: activity controllerOrKeyboard="+gameKeysHere+" sticks="+gameSticksHere
            +"; view "+(gamePanel==null?"none":gamePanel.inputSummary())
            +"; guest accepted "+(presentation==null?"unknown":presentation.inputApplied());
        getSharedPreferences("game-display",MODE_PRIVATE).edit().putString("lastSessionInput",line).apply();
        SessionService bound=service;
        if(bound!=null)bound.note(line);
    }
    /** The first controller or keyboard event of a game view, with where Android and the view had focus then. */
    private void noteFirstGameInput(String kind){
        if(firstGameInputLogged)return;
        firstGameInputLogged=true;
        SessionService bound=service;
        if(bound!=null)bound.note("Game input: first "+kind+" reached the app; topResumed="+topResumed
            +" windowFocus="+hasWindowFocus()+" gameViewFocused="+(gamePanel!=null&&gamePanel.gameFocused()));
    }
    /** While the game is shown, prefer the slowest display mode that fits the frame cap and,
     * when chosen and supported, clocks the device can sustain. Both are cleared on leaving
     * the game. Android treats both as requests; the support bundle records the observed refresh. */
    private void applyGamePacing(boolean active){
        android.view.Window window=getWindow();
        int mode=0;float modeHz=0;
        android.view.Display display=active&&boundGame!=null&&boundGame.presentation()!=null?gameDisplay():null;
        if(display!=null) {
            android.view.Display.Mode current=display.getMode();
            List<DisplayRefreshChoice.Mode> modes=new ArrayList<>();
            for(android.view.Display.Mode supported:display.getSupportedModes())
                modes.add(new DisplayRefreshChoice.Mode(supported.getModeId(),supported.getPhysicalWidth(),supported.getPhysicalHeight(),supported.getRefreshRate()));
            mode=DisplayRefreshChoice.preferredModeId(boundGame.presentation().frameCap(),new DisplayRefreshChoice.Mode(
                current.getModeId(),current.getPhysicalWidth(),current.getPhysicalHeight(),current.getRefreshRate()),modes);
            for(DisplayRefreshChoice.Mode candidate:modes)if(candidate.id==mode)modeHz=candidate.refreshHz;
        }
        android.view.WindowManager.LayoutParams attributes=window.getAttributes();
        if(attributes.preferredDisplayModeId!=mode){attributes.preferredDisplayModeId=mode;window.setAttributes(attributes);}
        boolean sustained=active&&sustainedRequested()&&sustainedSupported();
        window.setSustainedPerformanceMode(sustained);
        getSharedPreferences("game-display",MODE_PRIVATE).edit()
            .putString("preferredModeHz",mode==0?"none":String.format(Locale.ROOT,"%.1f",modeHz))
            .putBoolean("sustainedApplied",sustained).apply();
    }
    @SuppressWarnings("deprecation")
    private android.view.Display gameDisplay(){
        if(Build.VERSION.SDK_INT>=30)return getDisplay();
        return getWindowManager().getDefaultDisplay();
    }
    private boolean sustainedRequested(){return getSharedPreferences("game-display",MODE_PRIVATE).getBoolean("sustainedPerformance",true);}
    private boolean sustainedSupported(){
        android.os.PowerManager power=getSystemService(android.os.PowerManager.class);
        return power!=null&&power.isSustainedPerformanceModeSupported();
    }
    private String sustainedLabel(){
        if(!sustainedSupported())return "Sustained performance · unavailable on this device";
        return sustainedRequested()?"Sustained performance · On (cooler)":"Sustained performance · Off";
    }
    @SuppressWarnings("deprecation")
    void immersive(boolean active){
        if(Build.VERSION.SDK_INT>=30){
            android.view.WindowInsetsController bars=getWindow().getInsetsController();
            if(bars!=null){
                bars.setSystemBarsBehavior(android.view.WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE);
                if(active)bars.hide(android.view.WindowInsets.Type.systemBars());else bars.show(android.view.WindowInsets.Type.systemBars());
            }
        }else getWindow().getDecorView().setSystemUiVisibility(active?
                View.SYSTEM_UI_FLAG_FULLSCREEN|View.SYSTEM_UI_FLAG_HIDE_NAVIGATION|View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY:View.SYSTEM_UI_FLAG_VISIBLE);
    }
    @Override public void onWindowFocusChanged(boolean focus){
        super.onWindowFocusChanged(focus);
        if(focus && gamePanel!=null)immersive(true);
        // Starting the bottom-screen panel can take input focus to the other display: take it back.
        SessionService bound=service;
        if(!focus&&bound!=null&&bound.game()!=null&&BottomScreenHold.justHeld())BottomScreenHold.refocus(this,bound::note);
    }
    @Override protected void onSaveInstanceState(Bundle out){
        super.onSaveInstanceState(out);out.putInt("realmPage",launcher.selectedPage());out.putBoolean("linkAfterAccess",linkAfterAccess);
    }
    @Override public void onBackPressed(){
        if(gamePanel!=null){showGameSettings();return;}
        if(launcher.selectedPage()!=0){launcher.select(0);return;}
        super.onBackPressed();
    }
    private int lookPercent(){
        int value=getSharedPreferences("game-display",MODE_PRIVATE).getInt("lookPercent",100);
        return value==75 || value==150 ? value : 100;
    }
    private void showLookSettings(){
        int percent=lookPercent();
        int[] values={75,100,150};
        new android.app.AlertDialog.Builder(this,R.style.RealmDialog).setTitle("Right-stick sensitivity")
            .setSingleChoiceItems(new String[]{"75% · precise","100% · standard","150% · fast"},percent==75?0:percent==150?2:1,(d,i)->{
                getSharedPreferences("game-display",MODE_PRIVATE).edit().putInt("lookPercent",values[i]).apply();
                if(gamePanel!=null)gamePanel.setLookPercent(values[i]);
                refreshOptionLabels();
                d.dismiss();
            }).setNegativeButton("Cancel",null).show();
    }
    private void showDisplaySettings(){
        int[] rates={24,30,60};
        android.content.SharedPreferences prefs=getSharedPreferences("game-display",MODE_PRIVATE);
        int rate=prefs.getInt("frameCap",30);
        String[] choices={"24 FPS · lower load","30 FPS · balanced","60 FPS · higher load"};
        new android.app.AlertDialog.Builder(this,R.style.RealmDialog).setTitle("Frame limit · next game start")
            .setSingleChoiceItems(choices,rate==24?0:rate==60?2:1,(d,i)->{
                prefs.edit().putInt("frameCap",rates[i]).apply(); refreshOptionLabels(); d.dismiss();
            }).setNegativeButton("Cancel",null).show();
    }
    /** Fallback only: full tracing is the v26 behavior, slower and hotter but kept for any device where the filter misbehaves. */
    private void showProotSettings(){
        android.content.SharedPreferences prefs=getSharedPreferences(io.github.russianranger.esteria.runtime.ProotProcess.RUNTIME_SETTINGS,MODE_PRIVATE);
        boolean on=io.github.russianranger.esteria.runtime.ProotProcess.seccompAcceleration(this);
        String[] choices={"On · faster and cooler (default)","Off · full tracing, use only if the game fails to start"};
        new android.app.AlertDialog.Builder(this,R.style.RealmDialog).setTitle("PRoot acceleration · next start")
            .setSingleChoiceItems(choices,on?0:1,(d,i)->{
                prefs.edit().putBoolean(io.github.russianranger.esteria.runtime.ProotProcess.SECCOMP_ACCELERATION,i==0).apply();
                refreshOptionLabels(); d.dismiss();
            }).setNegativeButton("Cancel",null).show();
    }
    /**
     * ConsolePort's layout while the running client links ConsolePort (the Esteria profile carries it),
     * unless the player chose the classic one; the classic layout otherwise.
     */
    private GameInputRouter.Layout controllerLayout(){
        if(boundGame==null||!boundGame.consolePort())return GameInputRouter.Layout.CLASSIC;
        return preferredControllerLayout();
    }
    /** The player's choice, used whenever the running client links ConsolePort. */
    private GameInputRouter.Layout preferredControllerLayout(){
        return "classic".equals(getSharedPreferences("game-display",MODE_PRIVATE).getString("controllerLayout","consoleport"))
            ?GameInputRouter.Layout.CLASSIC:GameInputRouter.Layout.CONSOLEPORT;
    }
    private void applyControllerLayout(){
        if(gamePanel==null)return;
        GameInputRouter.Layout layout=controllerLayout();
        gamePanel.setControllerLayout(layout);
        getSharedPreferences("game-display",MODE_PRIVATE).edit()
            .putString("controllerLayoutApplied",layout==GameInputRouter.Layout.CONSOLEPORT?"consoleport":"classic").apply();
    }
    private void showControllerLayouts(){
        boolean consolePort=preferredControllerLayout()==GameInputRouter.Layout.CONSOLEPORT;
        String[] choices={"ConsolePort · the controller drives the ConsolePort AddOn",
            "Classic · the built-in mapping (Y switches camera and pointer)"};
        new android.app.AlertDialog.Builder(this,R.style.RealmDialog).setTitle("Controller layout · with ConsolePort")
            .setSingleChoiceItems(choices,consolePort?0:1,(d,i)->{
                getSharedPreferences("game-display",MODE_PRIVATE).edit().putString("controllerLayout",i==0?"consoleport":"classic").apply();
                applyControllerLayout();
                refreshOptionLabels();
                d.dismiss();
            })
            .setNegativeButton("Cancel",null).show();
    }
    private void showGameSettings(){
        if(gamePanel==null || gameSettings!=null)return;
        java.util.List<String> items=new ArrayList<>();
        java.util.List<Runnable> choices=new ArrayList<>();
        // A server's own client asks for the password on its login screen; the account name is filled in.
        if(boundGame.windowsClient()) {
            items.add("Log in · types your password on the login screen");choices.add(this::typeLogin);
            // On the login screen the same key would close the client.
            items.add("Skip film · Esc, only while it plays");choices.add(this::skipFilm);
        }
        items.add("Frame limit · "+boundGame.presentation().frameCap()+" FPS this session");choices.add(this::showDisplaySettings);
        items.add("Open keyboard");choices.add(()->gamePanel.requestKeyboard());
        // The second screen (the Thor's bottom screen): show it again after it was closed, or close it.
        if(BottomScreenHold.secondDisplay(this)!=null) {
            if(BottomScreenHold.showing()) {
                items.add("Close the bottom screen");
                choices.add(()->{BottomScreenHold.released();BottomScreenActivity.finishCurrent();});
            } else {
                items.add("Show the bottom screen");
                choices.add(()->{
                    SessionService bound=service;
                    if(bound==null||!BottomScreenHold.reopen(this,boundGame,bound::note))
                        android.widget.Toast.makeText(this,"The bottom screen could not be shown.",android.widget.Toast.LENGTH_SHORT).show();
                });
            }
        }
        if(boundGame.consolePort()) {
            // ConsolePort maps the buttons in game (/cp); the app sends it one fixed key per button.
            items.add("Controller layout · "+(controllerLayout()==GameInputRouter.Layout.CONSOLEPORT?"ConsolePort":"Classic"));
            choices.add(this::showControllerLayouts);
        }
        items.add("Session details");
        choices.add(()->new android.app.AlertDialog.Builder(this,R.style.RealmDialog).setTitle("Local session")
            .setMessage(gamePanel.inputStatus()+"\n\n"+service.status())
            .setPositiveButton("Return",null).show());
        items.add("Export support bundle");
        choices.add(()->{
            if(service.supportExportAvailable())chooseExport();
            else android.widget.Toast.makeText(this,"Wait for the current operation to finish.",android.widget.Toast.LENGTH_SHORT).show();
        });
        items.add("Reset gear position");choices.add(()->gear.resetPosition());
        items.add("Right-stick sensitivity · "+lookPercent()+"%");choices.add(this::showLookSettings);
        items.add(sustainedLabel());choices.add(this::toggleSustainedPerformance);
        items.add("Stop session");choices.add(()->gamePanel.requestStop());
        if(service!=null && service.forceStopAvailable()) {
            items.add("Force stop · unsaved state may be lost");
            choices.add(()->{if(service.forceStopAvailable())startService(new Intent(this,SessionService.class).setAction(SessionService.FORCE_STOP));});
        }
        android.app.AlertDialog dialog=new android.app.AlertDialog.Builder(this,R.style.RealmDialog).setTitle("Game settings")
            .setItems(items.toArray(new String[0]),(d,i)->{
                if(gamePanel==null||i<0||i>=choices.size())return;
                choices.get(i).run();
            }).setNegativeButton("Return to game",null).create();
        gameSettings=dialog;
        dialog.setOnDismissListener(d->gameSettings=null);
        dialog.show();
    }
    private void chooseArchive(int request) {
        Intent intent = new Intent(Intent.ACTION_OPEN_DOCUMENT).setType("*/*").addCategory(Intent.CATEGORY_OPENABLE);
        intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION);
        startActivityForResult(intent, request);
    }
    private void chooseFolder(int request) {
        Intent intent = new Intent(Intent.ACTION_OPEN_DOCUMENT_TREE);
        intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION);
        startActivityForResult(intent, request);
    }
    /** Explains a linked folder before Android's permission screen, so the request has context. */
    private void explainLinkedFolder() {
        if (!LinkedClientFolders.supported()) {
            new android.app.AlertDialog.Builder(this,R.style.RealmDialog).setTitle("Link client folder")
                .setMessage("Linking a folder needs Android 11 or newer. Import the client folder or ZIP instead.")
                .setPositiveButton("OK",null).show();
            return;
        }
        new android.app.AlertDialog.Builder(this,R.style.RealmDialog).setTitle("Link client folder")
            .setMessage(BuildConfig.APP_NAME+" will use your 3.3.5a client where it is, for example on an SD card, instead of copying it into app storage. "
                +"Choose the folder that contains Data; a custom client's own executable and archives are kept as they are.\n\n"
                +"Android asks you to allow All files access so "+BuildConfig.APP_NAME+" can read the folder directly. It only reads it and never changes it.\n\n"
                +"Every file is read once to check it: a few minutes for a stock client, about half an hour for a 100 GB custom client. Keep the card inserted while you prepare and play. "
                +"Your current client stays in use until the check finishes, and your saves are not affected.")
            .setPositiveButton("Choose folder",(dialog,which)->linkFolderWithAccess())
            .setNegativeButton("Cancel",null).show();
    }
    private void linkFolderWithAccess() {
        if (LinkedClientFolders.hasAccess()) { chooseFolder(LINK_FOLDER); return; }
        linkAfterAccess = true;
        try { startActivity(LinkedClientFolders.accessSettings(this)); }
        catch (android.content.ActivityNotFoundException missing) {
            try { startActivity(LinkedClientFolders.anyAccessSettings()); }
            catch (android.content.ActivityNotFoundException none) {
                linkAfterAccess = false;
                android.widget.Toast.makeText(this,"This device has no All files access setting. Import the client instead.",android.widget.Toast.LENGTH_LONG).show();
            }
        }
    }
    private void chooseExport() {
        startActivityForResult(new Intent(Intent.ACTION_CREATE_DOCUMENT).setType("application/zip")
                .addCategory(Intent.CATEGORY_OPENABLE).putExtra(Intent.EXTRA_TITLE, BuildConfig.APP_NAME + "-support-" + System.currentTimeMillis() + ".zip"), EXPORT);
    }
    @Override protected void onActivityResult(int request, int result, Intent data) {
        super.onActivityResult(request, result, data);
        if (result != RESULT_OK || data == null || data.getData() == null) return;
        Uri uri = data.getData();
        if (request == BASE || request == OVERLAY || request == BASE_FOLDER || request == OVERLAY_FOLDER) {
            try {
                int readGrant = data.getFlags() & Intent.FLAG_GRANT_READ_URI_PERMISSION;
                if (readGrant != 0) getContentResolver().takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION);
            }
            catch (SecurityException ignored) { /* The current grant still permits this import. */ }
            operation(new Intent(this, SessionService.class).setAction(SessionService.IMPORT).setData(uri)
                    .putExtra("overlay", request == OVERLAY || request == OVERLAY_FOLDER)
                    .putExtra("folder", request == BASE_FOLDER || request == OVERLAY_FOLDER));
        } else if (request == LINK_FOLDER) {
            // The folder is read through its storage path under All files access; no document grant is kept.
            operation(new Intent(this, SessionService.class).setAction(SessionService.LINK_CLIENT).setData(uri));
        } else if (request == EXPORT) operation(new Intent(this, SessionService.class).setAction(SessionService.EXPORT).setData(uri));
        else if (request == TERRAIN_ARCHIVE) operation(new Intent(this, SessionService.class).setAction(SessionService.ESTERIA_MAPS)
                .putExtra(SessionService.MAP_SOURCE,"archive").setData(uri).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION));
        else if (request == PROFILE_TEMPLATE_EXPORT && templateExportSlot != null) operation(new Intent(this, SessionService.class)
                .setAction(SessionService.EXPORT_PROFILE_TEMPLATE).putExtra(SessionService.PROFILE_ID, templateExportSlot).setData(uri)
                .addFlags(Intent.FLAG_GRANT_WRITE_URI_PERMISSION));
        else if (request == DATA_FOLDER) operation(new Intent(this, SessionService.class).setAction(SessionService.ESTERIA_MAPS)
                .putExtra(SessionService.MAP_SOURCE,"folder").setData(uri).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION));
        else if (request == CLIENT_PACKAGE_FILE) operation(new Intent(this, SessionService.class).setAction(SessionService.CLIENT_PACKAGE_IMPORT)
                .setData(uri).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION));
        else if (request == RECIPE_FILE) operation(new Intent(this, SessionService.class).setAction(SessionService.RECIPE_IMPORT)
                .setData(uri).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION));
        else if (request == PROFILE_TEMPLATE_IMPORT) operation(new Intent(this, SessionService.class)
                .setAction(SessionService.IMPORT_PROFILE_TEMPLATE).setData(uri).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION));
    }
    private void chooseTerrainArchive() {
        Intent intent = new Intent(Intent.ACTION_OPEN_DOCUMENT).setType("application/zip").addCategory(Intent.CATEGORY_OPENABLE);
        startActivityForResult(intent, TERRAIN_ARCHIVE);
    }
    /** Named profiles (up to five): switch, add from a template or a template file, rename, export, remove an empty one. */
    private void chooseProfile() {
        if(service==null)return;
        java.util.List<io.github.russianranger.esteria.core.profile.ProfileRegistry.Profile> all=service.namedProfiles();
        io.github.russianranger.esteria.core.profile.ProfileRegistry.Profile active=service.activeNamedProfile();
        java.util.List<String> labels=new java.util.ArrayList<>();
        for(io.github.russianranger.esteria.core.profile.ProfileRegistry.Profile profile:all) {
            boolean included=profile.template().isStock()||BuildConfig.ESTERIA_PROFILE_PACKAGED&&!profile.template().missing();
            labels.add(profile.name+" · "+profile.template().label+(active!=null&&profile.slot.equals(active.slot)?"  (active)":"")
                +(included?"":profile.template().missing()?" · its recipe is not installed":" · not included in this build"));
        }
        int listed=labels.size();
        boolean room=all.size()<io.github.russianranger.esteria.core.profile.ProfileRegistry.SLOTS.size();
        if(room){labels.add("+  Add a profile…");labels.add("+  Add a profile from a template file…");}
        new android.app.AlertDialog.Builder(this,R.style.RealmDialog)
            .setTitle("Profiles · "+all.size()+" of "+io.github.russianranger.esteria.core.profile.ProfileRegistry.SLOTS.size())
            .setItems(labels.toArray(new String[0]),(dialog,index)->{
                if(index<listed)profileActions(all.get(index));
                else if(index==listed)addProfile();
                else chooseProfileTemplateFile();
            }).setNegativeButton("Close",null).show();
    }
    private void profileActions(io.github.russianranger.esteria.core.profile.ProfileRegistry.Profile profile) {
        if(service==null)return;
        io.github.russianranger.esteria.core.profile.ProfileRegistry.Profile active=service.activeNamedProfile();
        boolean isActive=active!=null&&active.slot.equals(profile.slot), files=service.profileHasFiles(profile.slot);
        java.util.List<String> labels=new java.util.ArrayList<>();
        java.util.List<Runnable> actions=new java.util.ArrayList<>();
        if(!isActive){labels.add("Switch to this profile");actions.add(()->switchTo(profile));}
        labels.add("Rename…");actions.add(()->renameProfile(profile));
        labels.add("Export template…");actions.add(()->exportProfileTemplate(profile));
        if(!isActive&&!files){labels.add("Remove (it keeps no files)");actions.add(()->removeProfile(profile));}
        new android.app.AlertDialog.Builder(this,R.style.RealmDialog).setTitle(profile.name)
            .setItems(labels.toArray(new String[0]),(dialog,index)->actions.get(index).run())
            .setNegativeButton("Back",(dialog,which)->chooseProfile()).show();
    }
    private void switchTo(io.github.russianranger.esteria.core.profile.ProfileRegistry.Profile target) {
        if(service==null)return;
        if(!service.profileSwitchAvailable()){android.widget.Toast.makeText(this,"Stop the game and any preparation first.",android.widget.Toast.LENGTH_LONG).show();return;}
        new android.app.AlertDialog.Builder(this,R.style.RealmDialog).setTitle("Switch to "+target.name+"?")
            .setMessage(target.template().label+": "+target.template().summary+".\n\nThe current profile's client link, database, world and "
                +"settings are set aside, unchanged, and come back when you switch back. Nothing is copied or deleted.")
            .setPositiveButton("Switch",(confirm,which)->operation(new Intent(this,SessionService.class)
                .setAction(SessionService.SWITCH_PROFILE).putExtra(SessionService.PROFILE_ID,target.slot)))
            .setNegativeButton("Cancel",null).show();
    }
    private android.widget.EditText nameField(String preset) {
        android.widget.EditText field=new android.widget.EditText(this);
        field.setSingleLine(true);
        field.setFilters(new android.text.InputFilter[]{new android.text.InputFilter.LengthFilter(
            2*io.github.russianranger.esteria.core.profile.ProfileRegistry.MAX_NAME_CODE_POINTS)});
        field.setHint("Profile name (1 to "+io.github.russianranger.esteria.core.profile.ProfileRegistry.MAX_NAME_CODE_POINTS+" characters)");
        if(preset!=null){field.setText(preset);field.setSelection(preset.length());}
        return field;
    }
    private void addProfile() { addProfile(null); }
    /** Add a profile; {@code family} preselects its template (null: the first offered). */
    private void addProfile(String family) {
        if(service==null)return;
        LinearLayout form=new LinearLayout(this);form.setOrientation(LinearLayout.VERTICAL);form.setPadding(dp(18),dp(8),dp(18),0);
        android.widget.EditText name=nameField(null);form.addView(name);
        form.addView(text("Server template",13,RealmLauncher.GOLD));
        android.widget.RadioGroup templates=new android.widget.RadioGroup(this);
        java.util.List<io.github.russianranger.esteria.core.profile.ServerProfile> offered=new java.util.ArrayList<>();
        for(io.github.russianranger.esteria.core.profile.ServerProfile template:io.github.russianranger.esteria.core.profile.ServerProfile.all()) {
            if(!template.isStock()&&!BuildConfig.ESTERIA_PROFILE_PACKAGED||!buildable(template))continue;
            android.widget.RadioButton option=new android.widget.RadioButton(this);
            option.setId(View.generateViewId());option.setText(template.label+" · "+template.summary);
            templates.addView(option);offered.add(template);
            if(offered.size()==1||template.id.equals(family))templates.check(option.getId());
        }
        form.addView(templates);
        form.addView(text("A new profile has its own client, database, world and settings, all empty until you set it up.",12,RealmLauncher.PAPER));
        new android.app.AlertDialog.Builder(this,R.style.RealmDialog).setTitle("Add a profile").setView(form)
            .setPositiveButton("Add",(dialog,which)->{
                int checked=templates.indexOfChild(templates.findViewById(templates.getCheckedRadioButtonId()));
                if(checked<0||checked>=offered.size())return;
                operation(new Intent(this,SessionService.class).setAction(SessionService.CREATE_PROFILE)
                    .putExtra(SessionService.PROFILE_NAME,name.getText().toString())
                    .putExtra(SessionService.PROFILE_FAMILY,offered.get(checked).id));
            }).setNegativeButton("Cancel",null).show();
    }
    /** A template whose server can be had here: every recipe's, since servers are built from stored sources. */
    private boolean buildable(io.github.russianranger.esteria.core.profile.ServerProfile template) { return template.isStock()||!template.missing(); }
    private void renameProfile(io.github.russianranger.esteria.core.profile.ProfileRegistry.Profile profile) {
        android.widget.EditText name=nameField(profile.name);
        LinearLayout form=new LinearLayout(this);form.setPadding(dp(18),dp(8),dp(18),0);form.addView(name,new LinearLayout.LayoutParams(-1,-2));
        new android.app.AlertDialog.Builder(this,R.style.RealmDialog).setTitle("Rename "+profile.name).setView(form)
            .setPositiveButton("Rename",(dialog,which)->operation(new Intent(this,SessionService.class)
                .setAction(SessionService.RENAME_PROFILE).putExtra(SessionService.PROFILE_ID,profile.slot)
                .putExtra(SessionService.PROFILE_NAME,name.getText().toString())))
            .setNegativeButton("Cancel",null).show();
    }
    private void removeProfile(io.github.russianranger.esteria.core.profile.ProfileRegistry.Profile profile) {
        new android.app.AlertDialog.Builder(this,R.style.RealmDialog).setTitle("Remove "+profile.name+"?")
            .setMessage("It keeps no files, so nothing is deleted but its name and slot. Profiles with files can be removed once backups exist.")
            .setPositiveButton("Remove",(dialog,which)->operation(new Intent(this,SessionService.class)
                .setAction(SessionService.REMOVE_PROFILE).putExtra(SessionService.PROFILE_ID,profile.slot)))
            .setNegativeButton("Cancel",null).show();
    }
    private void exportProfileTemplate(io.github.russianranger.esteria.core.profile.ProfileRegistry.Profile profile) {
        templateExportSlot=profile.slot;
        String file=profile.name.replaceAll("[^A-Za-z0-9._-]+","-").replaceAll("^-+|-+$","");
        Intent intent=new Intent(Intent.ACTION_CREATE_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE).setType("application/json")
            .putExtra(Intent.EXTRA_TITLE,(file.isEmpty()?"profile":file)+".azerrothmulti-profile.json");
        startActivityForResult(intent,PROFILE_TEMPLATE_EXPORT);
    }
    private void chooseProfileTemplateFile() {
        Intent intent=new Intent(Intent.ACTION_OPEN_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE).setType("*/*")
            .putExtra(Intent.EXTRA_MIME_TYPES,new String[]{"application/json","text/plain","application/octet-stream"});
        startActivityForResult(intent,PROFILE_TEMPLATE_IMPORT);
    }
    private void reviewDecision(String action) {
        String digest=displayedUiDigest;
        if(digest!=null)operation(new Intent(this,SessionService.class).setAction(action)
                .putExtra(SessionService.UI_REVIEW_DIGEST,digest));
    }
    private void operation(Intent intent) { startForegroundService(intent); }
    @Override protected void onStart() {
        super.onStart(); bound = bindService(new Intent(this, SessionService.class), connection, BIND_AUTO_CREATE); ui.post(refresh);
    }
    @Override protected void onStop() {
        ui.removeCallbacks(refresh);detachGameView();if (bound) { unbindService(connection); bound = false; } service = null; super.onStop();
    }
    @Override protected void onResume(){
        super.onResume();resumed=true;if(gamePanel!=null)gamePanel.resume();
        if(linkAfterAccess) {
            linkAfterAccess=false;
            if(LinkedClientFolders.hasAccess())chooseFolder(LINK_FOLDER);
            else android.widget.Toast.makeText(this,"All files access was not allowed. You can still import the client.",android.widget.Toast.LENGTH_LONG).show();
        }
    }
    @Override protected void onPause(){resumed=false;if(gamePanel!=null)gamePanel.pause();super.onPause();}
    @Override public boolean onKeyDown(int code, KeyEvent event) {
        // In the game the controller belongs to the game; a B it leaves over sends the app to the background.
        if (gamePanel != null && code == KeyEvent.KEYCODE_BUTTON_B) { if (event.getRepeatCount() == 0) moveTaskToBack(true); return true; }
        return super.onKeyDown(code, event);
    }
    @Override public boolean dispatchKeyEvent(KeyEvent event) {
        if (gamePanel == null && navigation != null && navigation.key(event)) return true;
        if (gamePanel != null && io.github.russianranger.esteria.input.GameInputView.gameKey(event)) {
            if (event.getAction() == KeyEvent.ACTION_DOWN && event.getRepeatCount() == 0) { gameKeysHere++; noteFirstGameInput("button or key"); }
            // The controller and keyboard belong to the game, whichever view of this window holds focus.
            if (gamePanel.routeToGame(event)) return true;
        }
        return super.dispatchKeyEvent(event);
    }
    @Override public boolean dispatchGenericMotionEvent(android.view.MotionEvent event) {
        if (gamePanel == null && navigation != null && navigation.motion(event)) return true;
        if (navigation != null) navigation.release();
        if (gamePanel != null && event.isFromSource(android.view.InputDevice.SOURCE_JOYSTICK)) {
            gameSticksHere++; noteFirstGameInput("stick or trigger");
            if (gamePanel.routeToGame(event)) return true;
        }
        return super.dispatchGenericMotionEvent(event);
    }
    /** B: back to Play from another page; on Play the launcher steps aside (the session keeps running). */
    private void controllerBack() {
        if (launcher.selectedPage() != RealmLauncher.PLAY) { launcher.selectAndHighlight(RealmLauncher.PLAY); return; }
        moveTaskToBack(true);
    }
}
