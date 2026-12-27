package org.loa.companion;

import android.content.res.AssetManager;

import org.loa.companion.core.RuntimeAssets;

import java.io.IOException;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.List;

public final class AndroidAssetSource implements RuntimeAssets.Source {
    private static final String ROOT = "runtime";
    private static final int MAX_DEPTH = 32;
    private final AssetManager assets;

    public AndroidAssetSource(AssetManager assets) throws IOException {
        if (assets == null) {
            throw new IOException("ASSET_MANAGER_NULL");
        }
        this.assets = assets;
    }

    @Override
    public List<String> listFiles() throws IOException {
        List<String> out = new ArrayList<>();
        walk("", out, 0);
        return out;
    }

    private void walk(String relDir, List<String> out, int depth)
            throws IOException {
        if (depth > MAX_DEPTH) {
            throw new IOException("ASSET_DEPTH_LIMIT");
        }
        String assetDir = relDir.isEmpty() ? ROOT : ROOT + "/" + relDir;
        String[] names;
        try {
            names = assets.list(assetDir);
        } catch (IOException exc) {
            throw new IOException("ASSET_LIST_FAILED", exc);
        }
        if (names == null) {
            throw new IOException("ASSET_LIST_NULL");
        }
        for (String name : names) {
            if (name == null || name.isEmpty() || ".".equals(name) ||
                    "..".equals(name) || name.indexOf('/') >= 0 ||
                    name.indexOf('\\') >= 0) {
                throw new IOException("ASSET_NAME_INVALID");
            }
            String child = relDir.isEmpty() ? name : relDir + "/" + name;
            String childAsset = assetDir + "/" + name;
            String[] children;
            try {
                children = assets.list(childAsset);
            } catch (IOException exc) {
                throw new IOException("ASSET_LIST_FAILED", exc);
            }
            if (children != null && children.length > 0) {
                walk(child, out, depth + 1);
            } else {
                out.add(child);
            }
        }
    }

    @Override
    public InputStream open(String path) throws IOException {
        try {
            InputStream in = assets.open(ROOT + "/" + path);
            if (in == null) {
                throw new IOException("ASSET_OPEN_FAILED");
            }
            return in;
        } catch (IOException exc) {
            throw new IOException("ASSET_OPEN_FAILED", exc);
        }
    }
}
