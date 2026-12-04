package app.roadlog.tracks;

import android.content.Context;
import android.content.SharedPreferences;
import android.security.keystore.KeyGenParameterSpec;
import android.security.keystore.KeyProperties;
import android.util.Base64;

import java.nio.charset.StandardCharsets;
import java.security.KeyStore;
import java.util.Arrays;

import javax.crypto.Cipher;
import javax.crypto.KeyGenerator;
import javax.crypto.SecretKey;
import javax.crypto.spec.GCMParameterSpec;

final class BackupPreferences {
    private static final String KEY = "roadlog-server-credentials";
    private static final int IV_SIZE = 12;
    private final SharedPreferences prefs;

    BackupPreferences(Context context) {
        prefs = context.getSharedPreferences("server_settings", Context.MODE_PRIVATE);
    }

    RemoteBackup.Profile load(RemoteBackup.Protocol protocol) {
        String prefix = protocol.name() + ".";
        String host = prefs.getString(prefix + "host", "");
        if (host.isEmpty()) return null;
        return new RemoteBackup.Profile(protocol, host, prefs.getInt(prefix + "port", protocol.port),
                prefs.getString(prefix + "user", ""), password(protocol),
                prefs.getString(prefix + "share", ""), prefs.getString(prefix + "folder", ""),
                prefs.getString(prefix + "domain", ""));
    }

    void save(RemoteBackup.Profile profile) throws Exception {
        RemoteBackup.Protocol protocol = profile.protocol();
        String prefix = protocol.name() + ".";
        String password = profile.password().isEmpty() ? "" : seal(profile.password(), protocol);
        boolean saved = prefs.edit().putString(prefix + "host", profile.host())
                .putInt(prefix + "port", profile.port())
                .putString(prefix + "user", profile.user())
                .putString(prefix + "password", password)
                .putString(prefix + "share", profile.share())
                .putString(prefix + "folder", profile.folder())
                .putString(prefix + "domain", profile.domain()).commit();
        if (!saved) throw new java.io.IOException("无法保存服务器设置");
    }

    private static SecretKey encryptionKey(boolean create) throws Exception {
        KeyStore store = KeyStore.getInstance("AndroidKeyStore");
        store.load(null);
        SecretKey existing = (SecretKey) store.getKey(KEY, null);
        if (existing != null || !create) return existing;
        KeyGenerator generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore");
        generator.init(new KeyGenParameterSpec.Builder(KEY,
                KeyProperties.PURPOSE_ENCRYPT | KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .build());
        return generator.generateKey();
    }

    private static String seal(String value, RemoteBackup.Protocol protocol) throws Exception {
        Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
        cipher.init(Cipher.ENCRYPT_MODE, encryptionKey(true));
        cipher.updateAAD(protocol.name().getBytes(StandardCharsets.US_ASCII));
        byte[] encrypted = cipher.doFinal(value.getBytes(StandardCharsets.UTF_8));
        byte[] iv = cipher.getIV();
        if (iv.length != IV_SIZE) throw new IllegalStateException("Unexpected IV length");
        byte[] encoded = Arrays.copyOf(iv, IV_SIZE + encrypted.length);
        System.arraycopy(encrypted, 0, encoded, IV_SIZE, encrypted.length);
        return Base64.encodeToString(encoded, Base64.NO_WRAP);
    }

    private String password(RemoteBackup.Protocol protocol) {
        String encoded = prefs.getString(protocol.name() + ".password", "");
        if (encoded.isEmpty()) return "";
        try {
            byte[] data = Base64.decode(encoded, Base64.NO_WRAP);
            SecretKey key = encryptionKey(false);
            if (key == null || data.length <= IV_SIZE) return "";
            Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(Cipher.DECRYPT_MODE, key, new GCMParameterSpec(128, data, 0, IV_SIZE));
            cipher.updateAAD(protocol.name().getBytes(StandardCharsets.US_ASCII));
            return new String(cipher.doFinal(data, IV_SIZE, data.length - IV_SIZE), StandardCharsets.UTF_8);
        } catch (Exception ex) {
            return "";
        }
    }
}
