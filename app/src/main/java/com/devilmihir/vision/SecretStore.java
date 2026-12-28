package com.devilmihir.vision;

import android.content.Context;
import android.content.SharedPreferences;
import android.security.keystore.KeyGenParameterSpec;
import android.security.keystore.KeyProperties;
import android.util.Base64;

import java.nio.charset.StandardCharsets;
import java.security.KeyStore;

import javax.crypto.Cipher;
import javax.crypto.KeyGenerator;
import javax.crypto.SecretKey;
import javax.crypto.spec.GCMParameterSpec;

/**
 * Encrypts the phone PIN at rest with an AES-GCM key held in Android Keystore.
 * The ciphertext lives in private SharedPreferences; the key never leaves the
 * Keystore. The plaintext PIN is only decrypted transiently when unlocking.
 */
public final class SecretStore {
    private static final String KEY_ALIAS = "vision_pin_key_v1";
    private static final String PREFS = "vision_secure";
    private static final String K_CIPHER = "pin_cipher";
    private static final String K_IV = "pin_iv";

    private SecretStore() {}

    private static SharedPreferences sp(Context ctx) {
        return ctx.getApplicationContext().getSharedPreferences(PREFS, Context.MODE_PRIVATE);
    }

    private static SecretKey getOrCreateKey() throws Exception {
        KeyStore ks = KeyStore.getInstance("AndroidKeyStore");
        ks.load(null);
        if (ks.containsAlias(KEY_ALIAS)) {
            KeyStore.Entry entry = ks.getEntry(KEY_ALIAS, null);
            if (entry instanceof KeyStore.SecretKeyEntry) {
                return ((KeyStore.SecretKeyEntry) entry).getSecretKey();
            }
        }
        KeyGenerator kg = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore");
        kg.init(new KeyGenParameterSpec.Builder(KEY_ALIAS,
                KeyProperties.PURPOSE_ENCRYPT | KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .setRandomizedEncryptionRequired(true)
                .build());
        return kg.generateKey();
    }

    public static boolean hasPin(Context ctx) {
        SharedPreferences p = sp(ctx);
        String c = p.getString(K_CIPHER, "");
        String iv = p.getString(K_IV, "");
        return c != null && !c.isEmpty() && iv != null && !iv.isEmpty();
    }

    /** Saves the PIN encrypted. Returns false if Keystore encryption failed. */
    public static boolean savePin(Context ctx, String pin) {
        if (pin == null || pin.isEmpty()) return false;
        try {
            Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(Cipher.ENCRYPT_MODE, getOrCreateKey());
            byte[] enc = cipher.doFinal(pin.getBytes(StandardCharsets.UTF_8));
            if (!sp(ctx).edit()
                    .putString(K_CIPHER, Base64.encodeToString(enc, Base64.NO_WRAP))
                    .putString(K_IV, Base64.encodeToString(cipher.getIV(), Base64.NO_WRAP))
                    .commit()) {
                return false;
            }
            return true;
        } catch (Throwable t) {
            return false;
        }
    }

    /** Decrypts the PIN for immediate use only. Returns null if none/invalid. */
    public static String getPin(Context ctx) {
        try {
            SharedPreferences p = sp(ctx);
            String c = p.getString(K_CIPHER, "");
            String iv = p.getString(K_IV, "");
            if (c == null || c.isEmpty() || iv == null || iv.isEmpty()) return null;
            KeyStore ks = KeyStore.getInstance("AndroidKeyStore");
            ks.load(null);
            if (!ks.containsAlias(KEY_ALIAS)) return null;
            KeyStore.Entry entry = ks.getEntry(KEY_ALIAS, null);
            if (!(entry instanceof KeyStore.SecretKeyEntry)) return null;
            SecretKey key = ((KeyStore.SecretKeyEntry) entry).getSecretKey();
            Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(Cipher.DECRYPT_MODE, key,
                    new GCMParameterSpec(128, Base64.decode(iv, Base64.NO_WRAP)));
            byte[] plain = cipher.doFinal(Base64.decode(c, Base64.NO_WRAP));
            return new String(plain, StandardCharsets.UTF_8);
        } catch (Throwable t) {
            return null;
        }
    }

    public static void clearPin(Context ctx) {
        sp(ctx).edit().remove(K_CIPHER).remove(K_IV).apply();
    }
}
