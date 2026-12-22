package io.github.russianranger.esteria.runtime;

import io.github.russianranger.esteria.core.profile.ServerRecipe;
import io.github.russianranger.esteria.core.runtime.install.RuntimeWork;
import io.github.russianranger.esteria.core.runtime.process.ProotLaunch;
import java.io.IOException;
import java.util.List;

/**
 * The server the active profile runs, for {@link EsteriaServer}: the recipe it follows, one exact
 * source revision, and that revision's programs and content as read-only guest folders. Either the
 * bundle the APK carries ({@link EsteriaProfileSetup}) or a build from this device
 * ({@link BuiltServerSetup}).
 */
public interface ServerPackage {
    ServerRecipe recipe();

    /** The exact source commit the programs and the content are. */
    String serverRevision();

    /** True when nothing has to be installed before the servers can start. */
    boolean prepared() throws IOException;

    /** Installs what is missing; resumable. It never touches the profile's database. */
    void prepare(RuntimeWork.Progress progress, RuntimeWork.Cancellation cancelled) throws IOException;

    /** The programs and the content, mounted where the guest helper looks for them. */
    List<ProotLaunch.Mount> serverMounts() throws IOException;

    /** The app's own map tools (its navigation generator), which every recipe uses. */
    EsteriaProfileSetup mapTools();
}
