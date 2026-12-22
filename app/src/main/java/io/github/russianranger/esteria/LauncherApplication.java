package io.github.russianranger.esteria;

import android.app.Application;
import android.util.Log;
import io.github.russianranger.esteria.runtime.ServerRecipes;
import java.io.IOException;

/** Registers the server recipes before any screen or service reads a profile. */
public final class LauncherApplication extends Application {
    @Override public void onCreate() {
        super.onCreate();
        try { ServerRecipes.register(this); }
        catch (IOException unreadable) { Log.e("AzeRRothMulti", "Server recipes unavailable: " + unreadable.getMessage()); }
    }
}
