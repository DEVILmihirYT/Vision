package com.devilmihir.vision;

import android.content.Context;
import android.content.res.AssetManager;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;

/**
 * Copies the bundled Vosk model from APK assets to app-private storage once,
 * because the native library needs a real filesystem path.
 */
public final class VoskModelManager {
    public static final String ASSET_DIR = "model-en-in";
    private static final String TARGET_DIR = "vosk-model-en-in";
    private static final String MARKER = ".ready_v1";

    private VoskModelManager() {}

    public static synchronized String ensureModel(Context ctx) throws IOException {
        File target = new File(ctx.getFilesDir(), TARGET_DIR);
        File marker = new File(target, MARKER);
        if (marker.exists() && new File(target, "am/final.mdl").exists()) {
            return target.getAbsolutePath();
        }
        if (target.exists()) deleteRecursive(target);
        if (!target.mkdirs()) throw new IOException("Could not create model directory");

        AssetManager assets = ctx.getAssets();
        copyAssetDir(assets, ASSET_DIR, target);
        if (!new File(target, "am/final.mdl").exists()) {
            throw new IOException("Bundled speech model is missing from the APK");
        }
        try (FileOutputStream fos = new FileOutputStream(marker)) {
            fos.write('1');
        }
        return target.getAbsolutePath();
    }

    private static void copyAssetDir(AssetManager assets, String assetPath, File dest) throws IOException {
        String[] children = assets.list(assetPath);
        if (children == null || children.length == 0) {
            // It's a file.
            String name = assetPath.contains("/") ? assetPath.substring(assetPath.lastIndexOf('/') + 1) : assetPath;
            File outFile = new File(dest, name);
            try (InputStream in = assets.open(assetPath);
                 OutputStream out = new FileOutputStream(outFile)) {
                byte[] buf = new byte[64 * 1024];
                int n;
                while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
            }
            return;
        }
        if (!dest.exists() && !dest.mkdirs()) throw new IOException("mkdirs failed: " + dest);
        for (String child : children) {
            String childAsset = assetPath + "/" + child;
            String[] grand = assets.list(childAsset);
            if (grand != null && grand.length > 0) {
                copyAssetDir(assets, childAsset, new File(dest, child));
            } else {
                File outFile = new File(dest, child);
                if (outFile.getParentFile() != null && !outFile.getParentFile().exists()) {
                    outFile.getParentFile().mkdirs();
                }
                try (InputStream in = assets.open(childAsset);
                     OutputStream out = new FileOutputStream(outFile)) {
                    byte[] buf = new byte[64 * 1024];
                    int n;
                    while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
                }
            }
        }
    }

    private static void deleteRecursive(File f) {
        if (f.isDirectory()) {
            File[] kids = f.listFiles();
            if (kids != null) for (File k : kids) deleteRecursive(k);
        }
        //noinspection ResultOfMethodCallIgnored
        f.delete();
    }
}
