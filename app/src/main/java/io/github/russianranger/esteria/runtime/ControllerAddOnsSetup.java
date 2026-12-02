package io.github.russianranger.esteria.runtime;

import android.content.Context;
import android.content.res.AssetFileDescriptor;
import android.content.res.AssetManager;
import io.github.russianranger.esteria.BuildConfig;
import io.github.russianranger.esteria.core.runtime.install.ClientLaunchView;
import io.github.russianranger.esteria.core.runtime.install.EmbeddedArchiveCache;
import io.github.russianranger.esteria.core.runtime.install.RuntimeInstaller;
import io.github.russianranger.esteria.core.runtime.install.RuntimePackagePlan;
import io.github.russianranger.esteria.core.runtime.install.RuntimeWork;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

/**
 * The Esteria profile's controller AddOns: ConsolePortLK, packaged unmodified from the release asset
 * that profiles/esteria/controller-addons.lock.json pins, and the Esteria controller setup AddOn,
 * which gives ConsolePort the calibration of the app's ConsolePort controller layout
 * (tools/esteria_controller_addons.py builds the bundle). They are installed from the APK as an
 * immutable runtime generation that the game binds at {@link ClientLaunchView.BundledAddOns#GUEST};
 * the launch view links each folder into Interface/AddOns. Preparation executes nothing.
 */
public final class ControllerAddOnsSetup {
    private static final String PREFIX="profiles/esteria-custom/";
    private static final String DESCRIPTOR=PREFIX+"controller-addons.json",ARCHIVE=PREFIX+"controller-addons.archive";
    private final AssetManager assets;
    private final Path store,cache;
    private final RuntimePackagePlan plan;
    private final List<String> folders;
    /** For example "ConsolePortLK 1.5.0-rc2". */
    public final String label;

    public static boolean packaged(){return BuildConfig.ESTERIA_CONTROLLER_ADDONS_PACKAGED;}

    public ControllerAddOnsSetup(Context context,Path privateRoot)throws IOException {
        if(!packaged())throw new IOException("This build has no controller AddOns");
        if(!privateRoot.equals(context.getFilesDir().getCanonicalFile().toPath()))
            throw new IOException("Controller AddOn setup requires private canonical application storage");
        assets=context.getApplicationContext().getAssets();
        byte[] raw=asset(DESCRIPTOR,65536);
        String pin=hash(raw);
        if(!pin.equals(BuildConfig.ESTERIA_CONTROLLER_ADDONS_SHA256))
            throw new IOException("Controller AddOn bundle differs from the one this build pinned");
        try {
            JSONObject described=new JSONObject(new String(raw,StandardCharsets.UTF_8));
            if(described.getInt("formatVersion")!=1||!"esteria-controller-addons".equals(described.getString("scope"))||
                    !"esteria-custom".equals(described.getString("profile"))||
                    !ClientLaunchView.BundledAddOns.GUEST.equals(described.getString("guestMount"))||
                    described.getBoolean("androidRuntimeQualified")||described.getBoolean("gameplayQualified"))
                throw new IOException("Unexpected controller AddOn bundle scope");
            label=described.getString("label");
            JSONArray names=described.getJSONArray("folders");
            List<String> list=new ArrayList<>();
            for(int i=0;i<names.length();i++)list.add(names.getString(i));
            folders=Collections.unmodifiableList(list);
            JSONObject archive=described.getJSONObject("archive"),bounds=described.getJSONObject("limits"),required=described.getJSONObject("requiredFiles");
            if(!"controller-addons.tar.gz".equals(archive.getString("file")))throw new IOException("Invalid controller AddOn archive name");
            Map<String,RuntimePackagePlan.RequiredFile> files=new TreeMap<>();
            for(Iterator<String> keys=required.keys();keys.hasNext();) {
                String name=keys.next();JSONObject file=required.getJSONObject(name);
                files.put(name,new RuntimePackagePlan.RequiredFile(file.getLong("bytes"),file.getString("sha256"),0,0));
            }
            for(String name:new String[]{"NOTICE.txt","ConsolePort/LICENSE.md","ConsolePort/ConsolePort.toc"})
                if(!files.containsKey(name))throw new IOException("Controller AddOn bundle lacks "+name);
            RuntimePackagePlan.Limits limits=new RuntimePackagePlan.Limits(bounds.getInt("entries"),bounds.getLong("memberBytes"),
                    bounds.getLong("fileBytes"),bounds.getInt("pathBytes"),bounds.getLong("metadataBytes"));
            plan=new RuntimePackagePlan("esteria-controller-addons",pin,archive.getString("file"),archive.getLong("bytes"),
                    archive.getString("sha256"),described.getLong("entries"),described.getLong("fileBytes"),limits,files);
        }catch(JSONException|IllegalArgumentException error){throw new IOException("Invalid controller AddOn metadata",error);}
        store=privateRoot.resolve("runtimes/esteria-controller-addons");
        cache=privateRoot.resolve("runtime-embedded-cache/esteria-controller-addons");
        try(AssetFileDescriptor descriptor=assets.openFd(ARCHIVE)) {
            if(descriptor.getLength()!=plan.archiveBytes)throw new IOException("Controller AddOn archive is not stored as pinned APK bytes");
        }
    }

    /** Installs or reuses the AddOn generation; resumable through the embedded archive cache. */
    public RuntimeInstaller.Result prepare(RuntimeWork.Progress progress,RuntimeWork.Cancellation cancelled)throws IOException {
        RuntimeInstaller installer=new RuntimeInstaller(store);
        if(installer.resolveCurrent(plan)!=null)return installer.install(cache.resolve("unused-completed-generation"),plan,progress,cancelled);
        Path archive=new EmbeddedArchiveCache(cache).obtain(plan.archiveName,plan.archiveBytes,plan.archiveSha256,this::openArchive,progress,cancelled);
        return installer.install(archive,plan,progress,cancelled);
    }

    public Path current()throws IOException{return new RuntimeInstaller(store).resolveCurrent(plan);}

    /** The installed AddOns as a launch view links them; null before {@link #prepare}. */
    public ClientLaunchView.BundledAddOns bundled()throws IOException {
        Path root=current();
        return root==null?null:new ClientLaunchView.BundledAddOns(root,folders,label);
    }

    public String generation(){return plan.generation;}
    public String archiveSha256(){return plan.archiveSha256;}

    private InputStream openArchive(long offset)throws IOException {
        AssetFileDescriptor descriptor=assets.openFd(ARCHIVE);InputStream stream=null;
        try {
            if(offset<0||offset>plan.archiveBytes||descriptor.getLength()!=plan.archiveBytes)throw new IOException("Invalid controller AddOn archive resume offset");
            stream=descriptor.createInputStream();long remaining=offset;
            while(remaining>0){long count=stream.skip(remaining);if(count>0)remaining-=count;else if(stream.read()<0)throw new IOException("Truncated controller AddOn archive");else remaining--;}
            return stream;
        }catch(IOException|RuntimeException error){if(stream!=null)stream.close();else descriptor.close();throw error;}
    }
    private byte[] asset(String name,int maximum)throws IOException {
        try(InputStream input=assets.open(name);ByteArrayOutputStream out=new ByteArrayOutputStream()) {
            byte[] buffer=new byte[4096];
            for(int count;(count=input.read(buffer))!=-1;){if(out.size()+count>maximum)throw new IOException("Controller AddOn metadata exceeds its bound");out.write(buffer,0,count);}
            return out.toByteArray();
        }
    }
    private static String hash(byte[] raw)throws IOException {
        try{StringBuilder text=new StringBuilder(64);for(byte b:MessageDigest.getInstance("SHA-256").digest(raw))text.append(String.format(java.util.Locale.ROOT,"%02x",b&255));return text.toString();}
        catch(NoSuchAlgorithmException impossible){throw new IOException("SHA-256 unavailable",impossible);}
    }
}
