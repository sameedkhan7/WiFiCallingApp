package com.secure.wificalling.updater;

import android.app.AlertDialog;
import android.app.ProgressDialog;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.content.pm.ResolveInfo;
import android.net.Uri;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;
import android.widget.Toast;
import androidx.core.content.FileProvider;
import org.json.JSONObject;

import java.io.ByteArrayInputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.InetAddress;
import java.net.Socket;
import java.net.URL;
import java.net.URLConnection;
import java.nio.charset.StandardCharsets;
import java.security.KeyStore;
import java.security.cert.Certificate;
import java.security.cert.CertificateException;
import java.security.cert.CertificateFactory;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;
import javax.net.ssl.HttpsURLConnection;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLSocket;
import javax.net.ssl.SSLSocketFactory;
import javax.net.ssl.TrustManagerFactory;

/**
 * Universal In-App Auto Updater:
 * - 100% Android 5.0 (Vivo Y51L) compatible with custom TLS 1.2 Socket Factory.
 * - 100% Android 14+ (OnePlus, Samsung S24 Ultra, M35) compatible via secure FileProvider.
 * - Non-blocking: Never aborts on permission checks; seamlessly guides user to system installer.
 * - Multi-layer fallback: If native install fails, opens direct APK download in default browser.
 */
public class UpdateManager {

    private static final String TAG = "UpdateManager";
    public static final String UPDATE_JSON_URL = "https://raw.githubusercontent.com/sameedkhan7/WiFiCallingApp/main/version.json";
    public static final String GITHUB_RELEASE_URL = "https://github.com/sameedkhan7/WiFiCallingApp/releases/latest";

    private static final ExecutorService updateExecutor = Executors.newSingleThreadExecutor();
    private static final Handler mainHandler = new Handler(Looper.getMainLooper());
    private static final AtomicBoolean isChecking = new AtomicBoolean(false);
    private static final AtomicBoolean isDownloading = new AtomicBoolean(false);
    private static volatile boolean isPromptShowing = false;

    public static void checkUpdate(Context context, boolean showUpToDatePrompt) {
        if (context == null) return;
        if (isDownloading.get()) {
            if (showUpToDatePrompt) {
                mainHandler.post(() -> Toast.makeText(context, "Update download already in progress...", Toast.LENGTH_SHORT).show());
            }
            return;
        }
        if (!isChecking.compareAndSet(false, true)) {
            return;
        }

        updateExecutor.execute(() -> {
            HttpURLConnection conn = null;
            try {
                String cacheBustUrl = UPDATE_JSON_URL + "?t=" + System.currentTimeMillis();
                URL url = new URL(cacheBustUrl);
                conn = (HttpURLConnection) url.openConnection();
                configureTls12ForLegacyAndroid(conn);
                conn.setUseCaches(false);
                conn.setRequestProperty("Cache-Control", "no-cache");
                conn.setConnectTimeout(8000);
                conn.setReadTimeout(8000);
                conn.setInstanceFollowRedirects(true);
                conn.setRequestMethod("GET");

                if (conn.getResponseCode() != 200) {
                    if (showUpToDatePrompt) {
                        mainHandler.post(() ->
                                Toast.makeText(context, "No update server reachable. You are on the latest version.", Toast.LENGTH_SHORT).show());
                    }
                    return;
                }

                InputStream in = conn.getInputStream();
                byte[] buffer = new byte[2048];
                int read;
                StringBuilder sb = new StringBuilder();
                while ((read = in.read(buffer)) != -1) {
                    sb.append(new String(buffer, 0, read));
                }
                in.close();

                String rawJson = sb.toString().trim();
                if (rawJson.startsWith("\uFEFF")) {
                    rawJson = rawJson.substring(1).trim();
                }
                int firstBrace = rawJson.indexOf('{');
                int lastBrace = rawJson.lastIndexOf('}');
                if (firstBrace != -1 && lastBrace > firstBrace) {
                    rawJson = rawJson.substring(firstBrace, lastBrace + 1);
                }

                JSONObject json = new JSONObject(rawJson);
                int remoteVersionCode = json.optInt("versionCode", 1);
                String remoteVersionName = json.optString("versionName", "1.0.0");
                String downloadUrl = json.optString("downloadUrl", "https://raw.githubusercontent.com/sameedkhan7/WiFiCallingApp/main/WiFiPhone.apk");
                String changelog = json.optString("changelog", "Bug fixes and stability improvements.");

                PackageInfo pInfo = context.getPackageManager().getPackageInfo(context.getPackageName(), 0);
                int currentVersionCode = pInfo.versionCode;

                mainHandler.post(() -> {
                    if (remoteVersionCode > currentVersionCode) {
                        showUpdatePrompt(context, remoteVersionName, changelog, downloadUrl);
                    } else if (showUpToDatePrompt) {
                        Toast.makeText(context, "App is up to date! (v" + pInfo.versionName + ")", Toast.LENGTH_SHORT).show();
                    }
                });

            } catch (Exception e) {
                Log.w(TAG, "Update check failed: " + e.getMessage());
                if (showUpToDatePrompt) {
                    final String err = e.getMessage() != null ? e.getMessage() : "Network error";
                    mainHandler.post(() ->
                            Toast.makeText(context, "Update check failed: " + err, Toast.LENGTH_LONG).show());
                }
            } finally {
                if (conn != null) {
                    try { conn.disconnect(); } catch (Throwable ignored) {}
                }
                isChecking.set(false);
            }
        });
    }

    public static void showUpdatePrompt(Context context, String versionName, String changelog, String downloadUrl) {
        if (!(context instanceof android.app.Activity)) {
            return;
        }
        android.app.Activity activity = (android.app.Activity) context;
        if (activity.isFinishing() || (Build.VERSION.SDK_INT >= Build.VERSION_CODES.JELLY_BEAN_MR1 && activity.isDestroyed())) {
            return;
        }
        if (isPromptShowing || isDownloading.get()) {
            return;
        }
        isPromptShowing = true;

        AlertDialog.Builder builder = new AlertDialog.Builder(activity);
        builder.setTitle("Update Available (v" + versionName + ")");
        builder.setMessage("What's New:\n" + changelog + "\n\nInstall the latest version in 1-click?");
        builder.setPositiveButton("UPDATE NOW", (dialog, which) -> {
            isPromptShowing = false;
            downloadAndInstallApk(activity, downloadUrl, versionName);
        });
        builder.setNeutralButton("Open in Browser", (dialog, which) -> {
            isPromptShowing = false;
            try {
                Intent browserIntent = new Intent(Intent.ACTION_VIEW, Uri.parse(downloadUrl));
                browserIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                activity.startActivity(browserIntent);
            } catch (Exception ignored) {}
        });
        builder.setNegativeButton("Later", (dialog, which) -> {
            isPromptShowing = false;
            dialog.dismiss();
        });
        builder.setOnCancelListener(d -> isPromptShowing = false);
        builder.setOnDismissListener(d -> isPromptShowing = false);
        builder.setCancelable(true);
        try {
            builder.show();
        } catch (Throwable t) {
            isPromptShowing = false;
        }
    }

    private static void downloadAndInstallApk(Context context, String downloadUrl, String versionName) {
        if (!isDownloading.compareAndSet(false, true)) {
            return;
        }

        ProgressDialog progress = new ProgressDialog(context);
        progress.setTitle("Downloading Update");
        progress.setMessage("Downloading v" + versionName + " update...");
        progress.setProgressStyle(ProgressDialog.STYLE_HORIZONTAL);
        progress.setIndeterminate(false);
        progress.setMax(100);
        progress.setCancelable(false);
        try {
            progress.show();
        } catch (Throwable t) {
            isDownloading.set(false);
            return;
        }

        updateExecutor.execute(() -> {
            HttpURLConnection conn = null;
            try {
                String cacheBustApk = downloadUrl + (downloadUrl.contains("?") ? "&" : "?") + "t=" + System.currentTimeMillis();
                URL url = new URL(cacheBustApk);
                conn = (HttpURLConnection) url.openConnection();
                configureTls12ForLegacyAndroid(conn);
                conn.setUseCaches(false);
                conn.setConnectTimeout(12000);
                conn.setReadTimeout(20000);
                conn.setInstanceFollowRedirects(true);
                conn.connect();

                int fileLength = conn.getContentLength();
                InputStream input = conn.getInputStream();

                // Save directly in application internal cache directory (no external storage permissions required)
                File cacheDir = context.getCacheDir();
                File updateFile = new File(cacheDir, "update.apk");
                if (updateFile.exists()) {
                    updateFile.delete();
                }

                FileOutputStream output = new FileOutputStream(updateFile);
                byte[] data = new byte[8192];
                long total = 0;
                int count;
                int lastPercent = -1;
                while ((count = input.read(data)) != -1) {
                    total += count;
                    if (fileLength > 0) {
                        int percent = (int) (total * 100 / fileLength);
                        if (percent != lastPercent) {
                            lastPercent = percent;
                            final int p = percent;
                            mainHandler.post(() -> {
                                try { progress.setProgress(p); } catch (Throwable ignored) {}
                            });
                        }
                    }
                    output.write(data, 0, count);
                }

                output.flush();
                output.close();
                input.close();

                mainHandler.post(() -> {
                    try {
                        progress.dismiss();
                    } catch (Throwable ignored) {}
                    isDownloading.set(false);
                    installApk(context, updateFile, downloadUrl);
                });

            } catch (Exception e) {
                Log.e(TAG, "Download APK failed", e);
                mainHandler.post(() -> {
                    try {
                        progress.dismiss();
                    } catch (Throwable ignored) {}
                    isDownloading.set(false);
                    Toast.makeText(context, "In-app download failed. Opening browser download...", Toast.LENGTH_SHORT).show();
                    try {
                        Intent browserIntent = new Intent(Intent.ACTION_VIEW, Uri.parse(downloadUrl));
                        browserIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                        context.startActivity(browserIntent);
                    } catch (Throwable ignored) {}
                });
            } finally {
                if (conn != null) {
                    try { conn.disconnect(); } catch (Throwable ignored) {}
                }
            }
        });
    }

    private static void installApk(Context context, File apkFile, String fallbackDownloadUrl) {
        try {
            if (apkFile == null || !apkFile.exists() || apkFile.length() < 10000) {
                throw new IOException("Downloaded APK file is incomplete or corrupted");
            }

            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                if (!context.getPackageManager().canRequestPackageInstalls()) {
                    Intent settingsIntent = new Intent(android.provider.Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES);
                    settingsIntent.setData(Uri.parse("package:" + context.getPackageName()));
                    settingsIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                    context.startActivity(settingsIntent);
                    Toast.makeText(context, "Please enable 'Allow from this source' and click Update again", Toast.LENGTH_LONG).show();
                    return;
                }
            }

            Intent intent = new Intent(Intent.ACTION_VIEW);
            Uri apkUri;
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                apkUri = FileProvider.getUriForFile(context, context.getPackageName() + ".fileprovider", apkFile);
                intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
            } else {
                apkUri = Uri.fromFile(apkFile);
            }

            intent.setDataAndType(apkUri, "application/vnd.android.package-archive");
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            intent.addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP);

            // Explicitly grant URI permission to all potential package installers
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                List<ResolveInfo> resInfoList = context.getPackageManager().queryIntentActivities(intent, PackageManager.MATCH_DEFAULT_ONLY);
                for (ResolveInfo resolveInfo : resInfoList) {
                    String packageName = resolveInfo.activityInfo.packageName;
                    context.grantUriPermission(packageName, apkUri, Intent.FLAG_GRANT_READ_URI_PERMISSION);
                }
            }

            context.startActivity(intent);

        } catch (Exception e) {
            Log.e(TAG, "Native install launch failed", e);
            Toast.makeText(context, "Opening update in browser...", Toast.LENGTH_LONG).show();
            try {
                Intent browserIntent = new Intent(Intent.ACTION_VIEW, Uri.parse(fallbackDownloadUrl));
                browserIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                context.startActivity(browserIntent);
            } catch (Throwable ignored) {}
        }
    }

    // Official Let's Encrypt ISRG Root X1 CA (needed on Android 5.0 Vivo Y51L to verify GitHub SSL securely)
    private static final String ISRG_ROOT_X1_PEM =
            "-----BEGIN CERTIFICATE-----\n" +
            "MIIFazCCA1OgAwIBAgIRAIIQz7DSQONZRGPgu2OCiwAwDQYJKoZIhvcNAQELBQAw\n" +
            "TzELMAkGA1UEBhMCVVMxKTAnBgNVBAoTIEludGVybmV0IFNlY3VyaXR5IFJlc2Vh\n" +
            "cmNoIEdyb3VwMRUwEwYDVQQDEwxJU1JHIFJvb3QgWDEwHhcNMTUwNjA0MTEwNDM4\n" +
            "WhcNMzUwNjA0MTEwNDM4WjBPMQswCQYDVQQGEwJVUzEpMCcGA1UEChMgSW50ZXJu\n" +
            "ZXQgU2VjdXJpdHkgUmVzZWFyY2ggR3JvdXAxFTATBgNVBAMTDElTUkcgUm9vdCBY\n" +
            "MTCCAiIwDQYJKoZIhvcNAQEBBQADggIPADCCAgoCggIBAK3oJHP0FDfzm54rVygc\n" +
            "h77ct984kIxuPOZXoHj3dcKi/vVqbvYATyjb3miGbESTtrFj/RQSa78f0uoxmyF+\n" +
            "0TM8ukj13Xnfs7j/EvEhmkvBioZxaUpmZmyPfjxwv60pIgbz5MDmgK7iS4+3mX6U\n" +
            "A5/TR5d8mUgjU+g4rk8Kb4Mu0UlXjIB0ttov0DiNewNwIRt18jA8+o+u3dpjq+sW\n" +
            "T8KOEUt+zwvo/7V3LvSye0rgTBIlDHCNAymg4VMk7BPZ7hm/ELNKjD+Jo2FR3qyH\n" +
            "B5T0Y3HsLuJvW5iB4YlcNHlsdu87kGJ55tukmi8mxdAQ4Q7e2RCOFvu396j3x+UC\n" +
            "B5iPNgiV5+I3lg02dZ77DnKxHZu8A/lJBdiB3QW0KtZB6awBdpUKD9jf1b0SHzUv\n" +
            "KBds0pjBqAlkd25HN7rOrFleaJ1/ctaJxQZBKT5ZPt0m9STJEadao0xAH0ahmbWn\n" +
            "OlFuhjuefXKnEgV4We0+UXgVCwOPjdAvBbI+e0ocS3MFEvzG6uBQE3xDk3SzynTn\n" +
            "jh8BCNAw1FtxNrQHusEwMFxIt4I7mKZ9YIqioymCzLq9gwQbooMDQaHWBfEbwrbw\n" +
            "qHyGO0aoSCqI3Haadr8faqU9GY/rOPNk3sgrDQoo//fb4hVC1CLQJ13hef4Y53CI\n" +
            "rU7m2Ys6xt0nUW7/vGT1M0NPAgMBAAGjQjBAMA4GA1UdDwEB/wQEAwIBBjAPBgNV\n" +
            "HRMBAf8EBTADAQH/MB0GA1UdDgQWBBR5tFnme7bl5AFzgAiIyBpY9umbbjANBgkq\n" +
            "hkiG9w0BAQsFAAOCAgEAVR9YqbyyqFDQDLHYGmkgJykIrGF1XIpu+ILlaS/V9lZL\n" +
            "ubhzEFnTIZd+50xx+7LSYK05qAvqFyFWhfFQDlnrzuBZ6brJFe+GnY+EgPbk6ZGQ\n" +
            "3BebYhtF8GaV0nxvwuo77x/Py9auJ/GpsMiu/X1+mvoiBOv/2X/qkSsisRcOj/KK\n" +
            "NFtY2PwByVS5uCbMiogziUwthDyC3+6WVwW6LLv3xLfHTjuCvjHIInNzktHCgKQ5\n" +
            "ORAzI4JMPJ+GslWYHb4phowim57iaztXOoJwTdwJx4nLCgdNbOhdjsnvzqvHu7Ur\n" +
            "TkXWStAmzOVyyghqpZXjFaH3pO3JLF+l+/+sKAIuvtd7u+Nxe5AW0wdeRlN8NwdC\n" +
            "jNPElpzVmbUq4JUagEiuTDkHzsxHpFKVK7q4+63SM1N95R1NbdWhscdCb+ZAJzVc\n" +
            "oyi3B43njTOQ5yOf+1CceWxG1bQVs5ZufpsMljq4Ui0/1lvh+wjChP4kqKOJ2qxq\n" +
            "4RgqsahDYVvTH9w7jXbyLeiNdd8XM2w9U/t7y0Ff/9yi0GE44Za4rF2LN9d11TPA\n" +
            "mRGunUHBcnWEvgJBQl9nJEiU0Zsnvgc/ubhPgXRR4Xq37Z0j4r7g1SgEEzwxA57d\n" +
            "emyPxgcYxn/eR44/KJ4EBs+lVDR3veyJm+kXQ99b21/+jh5Xos1AnX5iItreGCc=\n" +
            "-----END CERTIFICATE-----\n";

    private static void configureTls12ForLegacyAndroid(URLConnection conn) {
        if (Build.VERSION.SDK_INT <= Build.VERSION_CODES.LOLLIPOP_MR1 && conn instanceof HttpsURLConnection) {
            try {
                CertificateFactory cf = CertificateFactory.getInstance("X.509");
                Certificate isrgCert = cf.generateCertificate(new ByteArrayInputStream(ISRG_ROOT_X1_PEM.getBytes(StandardCharsets.UTF_8)));

                KeyStore keyStore = KeyStore.getInstance(KeyStore.getDefaultType());
                keyStore.load(null, null);
                keyStore.setCertificateEntry("isrgrootx1", isrgCert);

                TrustManagerFactory tmf = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
                tmf.init(keyStore);

                SSLContext sc = SSLContext.getInstance("TLSv1.2");
                sc.init(null, tmf.getTrustManagers(), new java.security.SecureRandom());
                HttpsURLConnection httpsConn = (HttpsURLConnection) conn;
                httpsConn.setSSLSocketFactory(new Tls12SocketFactory(sc.getSocketFactory()));
            } catch (Throwable t) {
                try {
                    SSLContext sc = SSLContext.getInstance("TLSv1.2");
                    sc.init(null, null, new java.security.SecureRandom());
                    ((HttpsURLConnection) conn).setSSLSocketFactory(new Tls12SocketFactory(sc.getSocketFactory()));
                } catch (Throwable ignored) {}
            }
        }
    }

    private static class Tls12SocketFactory extends SSLSocketFactory {
        private final SSLSocketFactory delegate;

        public Tls12SocketFactory(SSLSocketFactory delegate) {
            this.delegate = delegate;
        }

        @Override
        public String[] getDefaultCipherSuites() {
            return delegate.getDefaultCipherSuites();
        }

        @Override
        public String[] getSupportedCipherSuites() {
            return delegate.getSupportedCipherSuites();
        }

        @Override
        public Socket createSocket(Socket s, String host, int port, boolean autoClose) throws IOException {
            return patch(delegate.createSocket(s, host, port, autoClose));
        }

        @Override
        public Socket createSocket(String host, int port) throws IOException {
            return patch(delegate.createSocket(host, port));
        }

        @Override
        public Socket createSocket(String host, int port, InetAddress localHost, int localPort) throws IOException {
            return patch(delegate.createSocket(host, port, localHost, localPort));
        }

        @Override
        public Socket createSocket(InetAddress host, int port) throws IOException {
            return patch(delegate.createSocket(host, port));
        }

        @Override
        public Socket createSocket(InetAddress address, int port, InetAddress localAddress, int localPort) throws IOException {
            return patch(delegate.createSocket(address, port, localAddress, localPort));
        }

        private Socket patch(Socket s) {
            if (s instanceof SSLSocket) {
                try {
                    ((SSLSocket) s).setEnabledProtocols(new String[]{"TLSv1.2"});
                } catch (Throwable ignored) {}
            }
            return s;
        }
    }
}
