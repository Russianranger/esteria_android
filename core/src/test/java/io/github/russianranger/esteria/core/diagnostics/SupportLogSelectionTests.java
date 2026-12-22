package io.github.russianranger.esteria.core.diagnostics;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/** Real temporary filesystem metadata fixtures. No log file contents are read
 * by the selection utility and no Android/guest execution is implied. */
public final class SupportLogSelectionTests {
    private static final String OP="a".repeat(32),SLOT="b".repeat(16);
    private static void check(boolean value,String reason){if(!value)throw new AssertionError(reason);}
    private interface Action {void run()throws IOException;}
    private static void refused(Action action)throws IOException {try{action.run();throw new AssertionError("Invalid diagnostic selection accepted");}catch(IOException expected){ }}
    private static Map<String,Path> roles(Path root) {
        Map<String,Path> result=new LinkedHashMap<>();
        for(String stream:List.of("stdout","stderr")) {
            result.put("game.database."+stream+".log",root.resolve("state/database-service-operations/"+OP+"/logs/"+stream+".log"));
            result.put("game.server.helper."+stream+".log",root.resolve("state/server-session-runtime-operations/"+OP+"/logs/"+stream+".log"));
            for(String component:List.of("xserver","frame","input","client"))result.put("game.presentation."+component+"."+stream+".log",root.resolve("s/"+SLOT+"/"+component+"/logs/"+stream+".log"));
            for(String setup:List.of("data","shader","stock","installation","turnip","mysql","bootstrap")) {
                String directory=setup.equals("data")?"server-data-operations":setup.equals("shader")?"shader-operations":setup.equals("stock")?"stock-client-operations":setup.equals("turnip")?"turnip-probe-operations":setup.equals("mysql")?"database-service-operations":setup.equals("bootstrap")?"database-operations":"server-installation-processes";
                result.put("setup."+setup+"."+stream+".log",root.resolve("state/"+directory+"/"+OP+"/logs/"+stream+".log"));
            }
        }
        for(String server:List.of("authserver","worldserver"))result.put("game.server."+server+".log",root.resolve("db/"+SLOT+"/server-sessions/"+OP+"/"+server+".log"));
        return result;
    }
    private static void roundTripAndRotation()throws Exception {
        Path root=Files.createTempDirectory("esteria-log-selection-").toRealPath();
        try {
            Map<String,Path> logs=roles(root);check(logs.size()==28,"Only 28 actual fixed roles are defined");
            // Every future log is initially absent: selection must not invent,
            // create or demand one before the source helper starts.
            String encoded=SupportLogSelection.encode(root,logs);check(SupportLogSelection.decode(root,encoded).equals(logs),"Missing future paths round-trip");
            try(var children=Files.list(root)){check(children.findAny().isEmpty(),"Metadata selection creates no files/directories");}
            Map<String,Path> reversed=new LinkedHashMap<>();List<String> names=new ArrayList<>(logs.keySet());java.util.Collections.reverse(names);names.forEach(name->reversed.put(name,logs.get(name)));
            check(encoded.equals(SupportLogSelection.encode(root,reversed)),"Encoding is deterministic across input order");
            Path target=logs.get("game.server.worldserver.log");Files.createDirectories(target.getParent());Files.writeString(target,"TEST_ONLY_LOG_CONTENT");
            var modified=Files.getLastModifiedTime(target);String saved=SupportLogSelection.encode(root,logs);Files.move(target,target.resolveSibling("rotated.log"));
            check(SupportLogSelection.decode(root,saved).equals(logs),"Rotated/missing log paths survive decode without replacement");
            check(Files.getLastModifiedTime(target.resolveSibling("rotated.log")).equals(modified),"Selection leaves existing log metadata unchanged");
            Map<String,Path> decoded=SupportLogSelection.decode(root,saved);try{decoded.clear();throw new AssertionError("Decoded map is mutable");}catch(UnsupportedOperationException expected){ }
            check(SupportLogSelection.decode(root,"").isEmpty()&&SupportLogSelection.decode(root,SupportLogSelection.encode(root,Map.of())).isEmpty(),"Absent and empty saved selections are explicit");
        }finally{remove(root);}
    }
    private static void badMetadata()throws Exception {
        Path root=Files.createTempDirectory("esteria-log-selection-bad-").toRealPath(),foreign=Files.createTempDirectory("esteria-log-selection-foreign-").toRealPath();
        try {
            Map<String,Path> logs=roles(root);String key="game.database.stdout.log",good=SupportLogSelection.encode(root,Map.of(key,logs.get(key)));
            for(Path bad:List.of(foreign.resolve("stdout.log"),root.resolve("state/../state/database-service-operations/"+OP+"/logs/stdout.log"),Path.of("relative/stdout.log")))refused(()->SupportLogSelection.encode(root,Map.of(key,bad)));
            for(String wrong:List.of("user.stdout.log","10.game.database.stdout.log","game.database.stdout.log\tsecret","game.database.stdout.log\nsecret","game.database.password.log","launcher.log"))refused(()->SupportLogSelection.encode(root,Map.of(wrong,logs.get(key))));
            String line=good.substring(good.indexOf('\n')+1);
            for(String changed:List.of(good.replace("v1","v2"),good.substring(0,good.length()-1),good+line,good+"\n",good.replace("\tstate/","\t/state/"),good.replace("logs/stdout.log","logs/../stdout.log"),good.replace("logs/stdout.log","logs\\stdout.log"),good.replace("stdout.log\n","stdout.log\r\n"),"x".repeat(SupportLogSelection.MAX_ENCODED_BYTES+1)))refused(()->SupportLogSelection.decode(root,changed));
            Map<String,Path> tooMany=new TreeMap<>();for(int index=0;index<=SupportLogSelection.MAX_NAMES;index++)tooMany.put("role"+index,logs.get(key));refused(()->SupportLogSelection.encode(root,tooMany));
            refused(()->SupportLogSelection.decode(root,good.replace(OP,"a".repeat(1025))));
            refused(()->SupportLogSelection.encode(root,Map.of(key,logs.get("game.database.stderr.log"))));
            refused(()->SupportLogSelection.encode(root,Map.of("setup.turnip.stdout.log",root.resolve("state/turnip-probe-work/"+OP+"/probe.json"))));
            refused(()->SupportLogSelection.encode(root,Map.of("setup.turnip.stdout.log",logs.get("setup.shader.stdout.log"))));
            refused(()->SupportLogSelection.encode(root.resolve(".."),Map.of()));
        }finally{remove(root);remove(foreign);}
    }
    private static void privatePathsAndSymlinks()throws Exception {
        Path root=Files.createTempDirectory("esteria-log-selection-private-").toRealPath(),foreign=Files.createTempDirectory("esteria-log-selection-target-").toRealPath();
        try {
            String key="game.database.stdout.log";Map<String,Path> logs=roles(root);Path target=logs.get(key);
            for(String forbidden:List.of("accounts","config","WTF","client-state","home","prefix","game","runtimes","handoffs")) {
                Path path=root.resolve("state/"+forbidden+"/stdout.log");refused(()->SupportLogSelection.encode(root,Map.of(key,path)));
            }
            for(String forbidden:List.of("engine-private.log","local-player.json","receipt.json","esteria-local-login.bin","Xauthority"))refused(()->SupportLogSelection.encode(root,Map.of(key,target.resolveSibling(forbidden))));
            refused(()->SupportLogSelection.encode(root,Map.of(key,root.resolve("server-data-work/logs/stdout.log"))));
            Files.createDirectories(target.getParent());Files.writeString(foreign.resolve("credential"),"TEST_ONLY_PRIVATE_SENTINEL");
            String saved=SupportLogSelection.encode(root,Map.of(key,target));Files.createSymbolicLink(target,foreign.resolve("credential"));
            refused(()->SupportLogSelection.encode(root,Map.of(key,target)));refused(()->SupportLogSelection.decode(root,saved));Files.delete(target);
            Path parent=target.getParent();Files.delete(parent);Files.createSymbolicLink(parent,foreign);
            refused(()->SupportLogSelection.decode(root,saved));Files.delete(parent);Files.writeString(parent,"TEST_ONLY_NON_DIRECTORY");refused(()->SupportLogSelection.decode(root,saved));Files.delete(parent);
            Files.createDirectories(parent);Files.createDirectory(target);refused(()->SupportLogSelection.decode(root,saved));Files.delete(target);
            Path alias=foreign.resolve("root-alias");Files.createSymbolicLink(alias,root);refused(()->SupportLogSelection.decode(alias,saved));
            check(Files.readString(foreign.resolve("credential")).equals("TEST_ONLY_PRIVATE_SENTINEL"),"Rejected symlinks never read/modify/delete private content");
        }finally{remove(root);remove(foreign);}
    }
    private static void independentRecovery()throws Exception {
        Path root=Files.createTempDirectory("esteria-log-recovery-").toRealPath();
        try{
            Map<String,Path> roles=roles(root);Map<String,Path> selected=Map.of("setup.stock.stdout.log",roles.get("setup.stock.stdout.log"),"setup.turnip.stdout.log",roles.get("setup.turnip.stdout.log"));
            String encoded=SupportLogSelection.encode(root,selected);
            String preference=SupportLogSelection.encodePreference(root,selected);
            check(!preference.contains("\n")&&!preference.contains("\t")&&SupportLogSelection.recoverPreference(root,preference).logs.equals(selected),"Single-line preference frame preserves the exact strict selection");
            refused(()->SupportLogSelection.decode(root,encoded+"    "));
            check(SupportLogSelection.recoverPreference(root,encoded+"    ").logs.equals(selected),"Legacy XML outer-space recovery preserves all valid roles");
            check(SupportLogSelection.recoverPreference(root,preference+" ").logs.isEmpty(),"Malformed preference frame padding is not normalized");
            String fieldSpace=encoded.replace("stock-client-operations/"+OP+"/logs/stdout.log\n","stock-client-operations/"+OP+"/logs/stdout.log \n");
            SupportLogSelection.Recovery fieldRecovery=SupportLogSelection.recoverPreference(root,fieldSpace+"    ");
            check(fieldRecovery.rejected==1&&!fieldRecovery.logs.containsKey("setup.stock.stdout.log"),"Legacy XML recovery never trims a path field");
            String privateRecord=encoded.replace("state/stock-client-operations/"+OP+"/logs/stdout.log","config/private.log");
            String preferencePrefix=preference.substring(0,preference.indexOf(':')+1);
            fieldRecovery=SupportLogSelection.recoverPreference(root,preferencePrefix+java.util.Base64.getEncoder().encodeToString(privateRecord.getBytes(java.nio.charset.StandardCharsets.US_ASCII)));
            check(fieldRecovery.rejected==1&&fieldRecovery.logs.size()==1&&fieldRecovery.logs.containsKey("setup.turnip.stdout.log"),"Framed private paths remain excluded independently");
            String invalid=encoded.replace("stock-client-operations/","stock-client-work/");
            refused(()->SupportLogSelection.decode(root,invalid));
            SupportLogSelection.Recovery recovered=SupportLogSelection.recover(root,invalid);
            check(recovered.rejected==1&&recovered.logs.equals(Map.of("setup.turnip.stdout.log",selected.get("setup.turnip.stdout.log"))),"One invalid role must not discard the other fixed valid role");
            check(!recovered.reason.isEmpty()&&recovered.reason.length()<128,"Recovery carries a bounded fixed reason");
            check(SupportLogSelection.decode(root,SupportLogSelection.encode(root,recovered.logs)).equals(recovered.logs),"Recovered metadata passes strict validation");
            String line=encoded.substring(encoded.indexOf("setup.stock.stdout.log"),encoded.indexOf('\n',encoded.indexOf("setup.stock.stdout.log"))+1);
            recovered=SupportLogSelection.recover(root,encoded+line);
            check(recovered.rejected==1&&!recovered.logs.containsKey("setup.stock.stdout.log")&&recovered.logs.size()==1,"Duplicate role ambiguity excludes that role only");
            Map<String,Path> partial=new LinkedHashMap<>(selected);partial.put("setup.data.stdout.log",root.resolve("config/private.log"));
            recovered=SupportLogSelection.recover(root,partial);check(recovered.rejected==1&&recovered.logs.equals(selected),"Live fixed maps recover independently with the same allowlist");
            check(SupportLogSelection.recover(root,encoded.replace("v1","v2")).logs.isEmpty(),"Unknown whole format grants no paths");
        }finally{remove(root);}
    }
    private static void remove(Path root)throws IOException {try(var paths=Files.walk(root)){for(Path path:paths.sorted(Comparator.reverseOrder()).toArray(Path[]::new))Files.delete(path);}}
    private static void exportRecoveredSession()throws IOException {
        Path root=Files.createTempDirectory("esteria-poststop-export-").toRealPath();
        try {
            Map<String,Path> owned=roles(root);
            // Setup and gameplay SQL helpers own different operations.
            owned.replaceAll((name,path)->name.startsWith("setup.mysql.")
                ? root.resolve(root.relativize(path).toString().replace(OP,"c".repeat(32))) : path);
            String saved=SupportLogSelection.encodePreference(root,owned);
            Map<String,Path> selected=new LinkedHashMap<>(SupportLogSelection.recoverPreference(root,saved).logs);
            for(String base:List.of("launcher","database","authserver","worldserver","client"))
                selected.put(base+".log",root.resolve("state/logs/"+base+".log"));
            for(var role:selected.entrySet()) {
                Files.createDirectories(role.getValue().getParent());
                Files.writeString(role.getValue(),"password=fixture-only\nclosed "+role.getKey()+"\n");
            }
            Map<String,String> facts=new LinkedHashMap<>();
            for(int i=0;i<254;i++)facts.put("runtime.manifest.fixture"+i,"inventory");
            facts.put("game.frameCap.nextStart","60");
            facts.put("game.lastSession.observations","{\"frameCap\":\"30\"}");
            facts.put("game.lastClientExitAcknowledged","true");
            Path archive=root.resolve("support.zip");
            SupportBundle.writeSession(Files.newOutputStream(archive),facts,selected);
            try(var zip=new java.util.zip.ZipFile(archive.toFile())) {
                check(zip.size()==34,"status and all concrete log roles");
                String status=new String(zip.getInputStream(zip.getEntry("status.txt")).readAllBytes(),java.nio.charset.StandardCharsets.UTF_8);
                check(status.contains("support.omittedFacts=2\n") && status.contains("game.lastSession.observations={\"frameCap\":\"30\"}\n")
                    && status.contains("game.frameCap.nextStart=60\n") && status.contains("game.lastClientExitAcknowledged=true\n"),
                    "stopped session settings and outcome survive a bounded export");
                for(String name:selected.keySet()) {
                    String body=new String(zip.getInputStream(zip.getEntry("logs/"+name)).readAllBytes(),java.nio.charset.StandardCharsets.UTF_8);
                    check(body.equals("password=[redacted]\nclosed "+name+"\n"),"redacted tail for "+name);
                }
            }
        } finally {remove(root);}
    }
    /** Esteria's own roles: its operations' helper, its servers' consoles, and the run helper of a game session. */
    private static void esteriaRoles()throws Exception {
        Path root=Files.createTempDirectory("esteria-log-selection-").toRealPath();
        try {
            Map<String,Path> logs=new LinkedHashMap<>();
            for(String stream:List.of("stdout","stderr")) {
                logs.put("esteria.helper."+stream+".log",root.resolve("state/esteria-operations/"+OP+"/logs/"+stream+".log"));
                logs.put("game.server.esteria."+stream+".log",root.resolve("state/esteria-operations/"+OP+"/logs/"+stream+".log"));
            }
            for(String server:List.of("authserver","worldserver"))logs.put("esteria."+server+".log",root.resolve("state/server-work/state/logs/servers/"+server+".console.log"));
            // A server's own Windows client: Direct3D's log is named after the program, the runner's report is not.
            logs.put("game.windowsClient.d3d9.log",root.resolve("state/client-work/windows-client/logs/Wow_d3d9.log"));
            logs.put("game.windowsClient.report.log",root.resolve("state/client-work/windows-client/logs/client-report.log"));
            check(SupportLogSelection.decode(root,SupportLogSelection.encode(root,logs)).equals(logs),"Esteria roles round-trip");
            Map<String,Path> wrong=new LinkedHashMap<>();
            wrong.put("game.server.esteria.stdout",root.resolve("state/esteria-operations/"+OP+"/logs/stdout.log"));
            wrong.put("game.server.esteria.stderr.log",root.resolve("state/server-session-runtime-operations/"+OP+"/logs/stderr.log"));
            wrong.put("game.server.esteria.stdout.log",root.resolve("state/esteria-operations/"+OP+"/logs/stdout.log"));
            SupportLogSelection.Recovery recovery=SupportLogSelection.recover(root,wrong);
            check(recovery.rejected==2&&recovery.logs.keySet().equals(java.util.Set.of("game.server.esteria.stdout.log")),
                "A role without .log or at another path is refused; the run helper's own log is kept");
            // Nothing else beside a Windows client's logs: not its settings, its saved accounts or the crash report as the client wrote it.
            for(String place:List.of("state/WTF/Config.wtf","state/Errors/report.txt","logs/other.log","state/Logs/client-report.log")) {
                recovery=SupportLogSelection.recover(root,Map.of("game.windowsClient.report.log",root.resolve("state/client-work/windows-client/"+place)));
                check(recovery.rejected==1&&recovery.logs.isEmpty(),"The Windows client's "+place+" is refused");
            }
        }finally{remove(root);}
    }
    public static void main(String[] arguments)throws Exception {
        roundTripAndRotation();badMetadata();privatePathsAndSymlinks();independentRecovery();exportRecoveredSession();esteriaRoles();
        System.out.println("Support log selection passed4 actual filesystem metadata groups:28 fixed roles, missing/rotated roundtrip, bounds/private/foreign/traversal/symlink refusal, independently validated recovery; no log bytes read by selector");
    }
}
