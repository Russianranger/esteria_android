package io.github.russianranger.esteria.core.runtime;

import io.github.russianranger.esteria.core.runtime.process.OwnedProcess;
import io.github.russianranger.esteria.core.runtime.process.ProotLaunch;
import io.github.russianranger.esteria.core.runtime.process.ShaderRunPlan;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.List;
import java.util.Map;

/** Argument/path behavior only; these fixtures never pretend to execute PRoot. */
public final class ProotMountTests {
    @FunctionalInterface private interface Action { void run() throws Exception; }
    private static void check(boolean value,String reason) { if (!value) throw new AssertionError(reason); }
    private static void rejects(Action action) throws Exception {
        try { action.run(); }
        catch (IOException | IllegalArgumentException expected) { return; }
        throw new AssertionError("Unsafe launch was accepted");
    }
    private static final class Fixture implements AutoCloseable {
        final Path base=Files.createTempDirectory("esteria-mounts-").toRealPath();
        final Path runtime=Files.createDirectory(base.resolve("runtime")), work=Files.createDirectory(base.resolve("work")),
                temp=Files.createDirectory(base.resolve("temp")), logs=Files.createDirectory(base.resolve("logs")),
                data=Files.createDirectory(base.resolve("data with spaces")), binary=Files.createDirectory(base.resolve("client"));
        final Path tracer=executable("proot"),loader=executable("loader");
        Fixture() throws IOException { }
        private Path executable(String name) throws IOException {
            Path file=Files.write(base.resolve(name),new byte[]{1});
            Files.setPosixFilePermissions(file,PosixFilePermissions.fromString("rwx------"));return file;
        }
        OwnedProcess.Specification create(List<ProotLaunch.Mount> mounts) throws IOException {
            return ProotLaunch.create(tracer,loader,runtime,work,temp,logs,List.of("/work/client/WowClient64.exe","one argument"),
                    Map.of("WINEPREFIX","/work/wine"),mounts);
        }
        @Override public void close() throws IOException {
            try (var paths=Files.walk(base)) {
                for (Path path:(Iterable<Path>)paths.sorted(java.util.Comparator.reverseOrder())::iterator) Files.delete(path);
            }
        }
    }
    public static void main(String[] args) throws Exception {
        try (Fixture fixture=new Fixture()) {
            OwnedProcess.Specification spec=fixture.create(List.of(new ProotLaunch.Mount(fixture.data,"/esteria-data"),
                    new ProotLaunch.Mount(fixture.binary,"/esteria-client")));
            check(spec.arguments.contains(fixture.data+":/esteria-data!"),"Space-containing source must remain a single argv element");
            check(spec.arguments.contains(fixture.binary+":/esteria-client!"),"Guest destination must not follow links");
            check(spec.arguments.indexOf(fixture.data+":/esteria-data!")<spec.arguments.indexOf("/usr/bin/env"),"Bindings precede command");
            check(spec.arguments.get(spec.arguments.size()-1).equals("one argument"),"Guest argument preserved verbatim");
            check(spec.environment.get("PROOT_LOADER").equals(fixture.loader.toString()),"Installed native loader retained");
            check(spec.arguments.contains("WINEPREFIX=/work/wine"),"Explicit guest environment retained");
            WineRuntimeProfile legacy = new WineRuntimeProfile(Map.of());
            WineRuntimeProfile selected = new WineRuntimeProfile(Map.of(WineRuntimeProfile.PRIVATE_PE_COPY,"1"));
            check(legacy.environment().isEmpty() && !legacy.requiresPrivatePeCopy(),"Old runtime gains no adaptation");
            OwnedProcess.Specification adapted=ProotLaunch.create(fixture.tracer,fixture.loader,fixture.runtime,fixture.work,fixture.temp,fixture.logs,
                List.of("/opt/wine/bin/wine","owned-client.exe"),selected.merge(Map.of("WINEPREFIX","/work/wine")));
            check(adapted.arguments.contains("WINE_ANDROID_PRIVATE_PE_COPY=1") && adapted.arguments.contains("WINEPREFIX=/work/wine"),
                "Selected adaptation must reach the clean guest environment");
            check(!adapted.environment.containsKey(WineRuntimeProfile.PRIVATE_PE_COPY),"Adaptation must not enter the Android owner environment");
            rejects(()->legacy.merge(Map.of(WineRuntimeProfile.PRIVATE_PE_COPY,"1")));
            rejects(()->legacy.merge(Map.of(WineRuntimeProfile.PRIVATE_PE_COPY,"")));
            rejects(()->selected.merge(Map.of(WineRuntimeProfile.PRIVATE_PE_COPY,"0")));
            rejects(()->new WineRuntimeProfile(Map.of(WineRuntimeProfile.PRIVATE_PE_COPY,1)));
            rejects(()->new WineRuntimeProfile(Map.of(WineRuntimeProfile.PRIVATE_PE_COPY,true)));
            rejects(()->new WineRuntimeProfile(Map.of("LD_PRELOAD","/unselected/library")));
            rejects(()->new WineRuntimeProfile(Map.of(WineRuntimeProfile.PRIVATE_PE_COPY,"1","OTHER","value")));
            check(!fixture.create(List.of()).arguments.contains(fixture.data+":/esteria-data!"),"No implicit data exposure");
            check(fixture.create(List.of(new ProotLaunch.Mount(fixture.binary,"/esteria-shader-tools")))
                    .arguments.contains(fixture.binary+":/esteria-shader-tools!"),"Fixed shader tools binding is explicit and does not follow guest links");
            for(String target:List.of("/esteria-server-programs","/esteria-server-content","/esteria-server-extractors")) {
                check(fixture.create(List.of(new ProotLaunch.Mount(fixture.binary,target))).arguments
                    .contains(fixture.binary+":"+target+"!"),"Fixed server providers are exact no-dereference mounts");
                rejects(()->new ProotLaunch.Mount(fixture.binary,target+"/source"));
                rejects(()->fixture.create(List.of(new ProotLaunch.Mount(fixture.work,target))));
            }
            rejects(()->new ProotLaunch.Mount(fixture.binary,"/esteria-shader-tools/tools"));
            check(fixture.create(List.of(new ProotLaunch.Mount(fixture.binary,"/esteria-stock-client")))
                    .arguments.contains(fixture.binary+":/esteria-stock-client!"),"Fixed stock helper binding is explicit");
            rejects(()->new ProotLaunch.Mount(fixture.binary,"/esteria-stock-client/helpers"));
            check(fixture.create(List.of(new ProotLaunch.Mount(fixture.binary,ShaderRunPlan.REPAIR_MOUNT)))
                    .arguments.contains(fixture.binary+":/esteria-shader-repair!"),"Named repair has a separate pinned helper mount");
            rejects(()->fixture.create(List.of(new ProotLaunch.Mount(fixture.work,"/esteria-shader-tools"))));

            for (String target:List.of("/", "/work", "/tmp", "/proc", "/dev", "/usr", "/esteria-data/child", "/esteria-data!"))
                rejects(()->new ProotLaunch.Mount(fixture.data,target));
            rejects(()->fixture.create(List.of(new ProotLaunch.Mount(fixture.data,"/esteria-data"),
                    new ProotLaunch.Mount(fixture.binary,"/esteria-data"))));
            rejects(()->fixture.create(List.of(new ProotLaunch.Mount(fixture.data,"/esteria-data"),
                    new ProotLaunch.Mount(fixture.data,"/esteria-client"))));
            Path nested=Files.createDirectory(fixture.data.resolve("nested"));
            rejects(()->fixture.create(List.of(new ProotLaunch.Mount(fixture.data,"/esteria-data"),
                    new ProotLaunch.Mount(nested,"/esteria-client"))));
            for (Path protectedPath:List.of(fixture.runtime,fixture.work,fixture.temp,fixture.logs,fixture.base))
                rejects(()->fixture.create(List.of(new ProotLaunch.Mount(protectedPath,"/esteria-data"))));
            Path mutableChild=Files.createDirectory(fixture.work.resolve("child"));
            rejects(()->fixture.create(List.of(new ProotLaunch.Mount(mutableChild,"/esteria-data"))));
            rejects(()->ProotLaunch.create(fixture.tracer,fixture.loader,fixture.runtime,fixture.work,mutableChild,fixture.logs,
                    List.of("/bin/true"),Map.of()));
            Path nestedLogs=Files.createDirectory(fixture.temp.resolve("logs"));
            rejects(()->ProotLaunch.create(fixture.tracer,fixture.loader,fixture.runtime,fixture.work,fixture.temp,nestedLogs,
                    List.of("/bin/true"),Map.of()));
            rejects(()->ProotLaunch.create(fixture.tracer,fixture.loader,fixture.runtime,fixture.work,fixture.temp,fixture.temp,
                    List.of("/bin/true"),Map.of()));
            Path symlink=Files.createSymbolicLink(fixture.base.resolve("data-link"),fixture.data);
            rejects(()->fixture.create(List.of(new ProotLaunch.Mount(symlink,"/esteria-data"))));
            rejects(()->fixture.create(List.of(new ProotLaunch.Mount(symlink.resolve("nested"),"/esteria-data"))));
            rejects(()->fixture.create(List.of(new ProotLaunch.Mount(fixture.data.resolve("../client"),"/esteria-data"))));
            Path colon=Files.createDirectory(fixture.base.resolve("colon:source"));
            rejects(()->fixture.create(List.of(new ProotLaunch.Mount(colon,"/esteria-data"))));
            rejects(()->fixture.create(List.of(new ProotLaunch.Mount(Path.of("relative"),"/esteria-data"))));
            Path endpoints=Files.createDirectory(fixture.base.resolve("ipc")),x11=Files.createDirectory(fixture.base.resolve("x11"));
            ProotLaunch.PresentationBindings shared=new ProotLaunch.PresentationBindings(endpoints,x11);
            OwnedProcess.Specification presentation=ProotLaunch.create(fixture.tracer,fixture.loader,fixture.runtime,fixture.work,
                    fixture.temp,fixture.logs,List.of("/usr/bin/Xtigervnc"),Map.of(),List.of(),shared);
            check(presentation.arguments.contains(endpoints+":/session!")&&presentation.arguments.contains(x11+":/tmp/.X11-unix!"),"Explicit fixed shared IPC bindings");
            check(presentation.arguments.contains(fixture.temp+":/tmp")&&presentation.environment.get("PROOT_TMP_DIR").equals(fixture.temp.toString()),"Per-process temp remains isolated");
            check(!spec.environment.containsKey("PROOT_NO_SECCOMP")&&"1".equals(spec.environment.get(ProotLaunch.SECCOMP_REPORT))&&
                !presentation.environment.containsKey("PROOT_NO_SECCOMP"),"Seccomp acceleration is the default and reports when it engages");
            OwnedProcess.Specification traced=ProotLaunch.create(fixture.tracer,fixture.loader,fixture.runtime,fixture.work,
                    fixture.temp,fixture.logs,List.of("/usr/bin/Xtigervnc"),Map.of(),List.of(),shared,false);
            check("1".equals(traced.environment.get("PROOT_NO_SECCOMP"))&&!traced.environment.containsKey(ProotLaunch.SECCOMP_REPORT)&&
                traced.arguments.equals(presentation.arguments),"Fallback restores full tracing without changing the guest command");
            check(!spec.arguments.contains(ProotLaunch.SECCOMP_REPORT+"=1"),"Tracer report variable never enters the guest environment");
            for(Path invalid:List.of(fixture.work,fixture.temp,fixture.logs,fixture.runtime,fixture.base,x11))
                rejects(()->ProotLaunch.create(fixture.tracer,fixture.loader,fixture.runtime,fixture.work,fixture.temp,fixture.logs,
                        List.of("/bin/true"),Map.of(),List.of(),new ProotLaunch.PresentationBindings(invalid,x11)));
            rejects(()->ProotLaunch.create(fixture.tracer,fixture.loader,fixture.runtime,fixture.work,fixture.temp,fixture.logs,
                    List.of("/bin/true"),Map.of(),List.of(new ProotLaunch.Mount(endpoints,"/esteria-bridges")),shared));
            check(fixture.create(List.of(new ProotLaunch.Mount(fixture.binary,"/esteria-turnip"))).arguments
                    .contains(fixture.binary+":/esteria-turnip!"),"Optional Turnip mount only by explicit request");
            // The runner of a server's own Windows client gets the processor's layout, which its translator needs; nobody else does.
            List<String> windows=fixture.create(List.of(new ProotLaunch.Mount(fixture.binary,"/windows-helpers"))).arguments;
            check(windows.indexOf("/sys/devices/system/cpu")>0&&windows.get(windows.indexOf("/sys/devices/system/cpu")-1).equals("-b")&&
                windows.indexOf("/sys/devices/system/cpu")<windows.indexOf("/usr/bin/env"),"Windows programs see the processor's layout");
            check(!spec.arguments.contains("/sys/devices/system/cpu"),"Other guests keep the bindings they had");
            // A server built on this device: its stored source is read and its content written through these.
            List<String> content=fixture.create(List.of(new ProotLaunch.Mount(fixture.data,"/azm-vault"),new ProotLaunch.Mount(fixture.binary,"/azm-content"))).arguments;
            List<String> folder=fixture.create(List.of(ProotLaunch.Mount.dataFolder(fixture.data))).arguments;
            check(ProotLaunch.Mount.dataFolder(fixture.data).linked&&folder.contains(fixture.data+":/esteria-terrain!"),"The owner's data folder is read where it is");
            rejects(()->ProotLaunch.Mount.dataFolder(Path.of("relative")));
            rejects(()->fixture.create(List.of(ProotLaunch.Mount.dataFolder(fixture.work))));
            rejects(()->fixture.create(List.of(ProotLaunch.Mount.dataFolder(fixture.base.resolve("not there")))));
            check(content.contains(fixture.data+":/azm-vault!")&&content.contains(fixture.binary+":/azm-content!"),"Stored sources and server content are mounted");
            rejects(()->fixture.create(null));
        }
        System.out.println("PRoot provider mount isolation and argv checks passed; no guest execution claimed");
    }
}
