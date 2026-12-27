package org.loa.companion;

import android.content.res.AssetManager;
import java.io.IOException;
import java.io.InputStream;
import org.loa.companion.core.BundledWorld;

/** The server database content among the assets of this APK, if it has any. */
final class AndroidWorldSeed implements BundledWorld.Source {
    private static final String ROOT = "world/";
    private final AssetManager assets;

    private AndroidWorldSeed(AssetManager assets) {
        this.assets = assets;
    }

    /** Null when this build was made without it. */
    static BundledWorld load(AssetManager assets) {
        return BundledWorld.load(new AndroidWorldSeed(assets));
    }

    @Override
    public InputStream open(String name) throws IOException {
        return assets.open(ROOT + name);
    }
}
