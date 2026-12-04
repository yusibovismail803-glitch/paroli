package com.hefesto.paroli;

import android.Manifest;
import android.app.Activity;
import android.app.KeyguardManager;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.ComponentName;
import android.content.ContentValues;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.content.res.Configuration;
import android.graphics.Color;
import android.hardware.biometrics.BiometricManager;
import android.hardware.biometrics.BiometricPrompt;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.CancellationSignal;
import android.os.Environment;
import android.os.Handler;
import android.os.Looper;
import android.provider.MediaStore;
import android.provider.Settings;
import android.view.DisplayCutout;
import android.view.View;
import android.view.Window;
import android.view.WindowInsets;
import android.view.WindowManager;
import android.view.autofill.AutofillManager;
import android.webkit.JavascriptInterface;
import android.webkit.ValueCallback;
import android.webkit.WebChromeClient;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.Toast;

import java.io.File;
import java.io.FileOutputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;

public class MainActivity extends Activity {
    private WebView web;
    private ValueCallback<Uri[]> filePathCallback;
    private static final int FILE_CHOOSER_REQ = 1001;
    private static final int AUTOFILL_REQ = 1002;
    private static final int LOCK_REQ = 1003;
    private static final int SMS_REQ = 1004;
    private static final String LOCK_KEY = "vault.lock.v1";

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setupEdgeToEdge();

        String accent = getSharedPreferences("vault", Context.MODE_PRIVATE)
                .getString("vault.accent.v1", "#6c8cff");
        applyWindowAccent(accent);
        applySecureFlag(true);

        web = new WebView(this);
        web.setBackgroundColor(Color.parseColor("#0b0f1d"));
        WebSettings s = web.getSettings();
        s.setJavaScriptEnabled(true);
        s.setDomStorageEnabled(true);
        s.setDatabaseEnabled(true);
        s.setAllowFileAccess(true);
        s.setAllowContentAccess(true);
        s.setLoadWithOverviewMode(true);
        s.setUseWideViewPort(true);
        s.setSupportZoom(false);

        web.setWebViewClient(new WebViewClient() {
            @Override
            public boolean shouldOverrideUrlLoading(WebView view, String url) {
                if (url.startsWith("http://") || url.startsWith("https://")) {
                    try {
                        startActivity(new Intent(Intent.ACTION_VIEW, Uri.parse(url)));
                    } catch (Exception ignored) {
                    }
                    return true;
                }
                return false;
            }

            @Override
            public void onPageFinished(WebView view, String url) {
                applyWebInsets(view);
            }
        });

        web.setOnApplyWindowInsetsListener(new View.OnApplyWindowInsetsListener() {
            @Override
            public WindowInsets onApplyWindowInsets(View v, WindowInsets insets) {
                applyWebInsets(web);
                return insets;
            }
        });

        web.setWebChromeClient(new WebChromeClient() {
            @Override
            public boolean onShowFileChooser(WebView webView, ValueCallback<Uri[]> callback,
                                             FileChooserParams params) {
                if (filePathCallback != null) {
                    filePathCallback.onReceiveValue(null);
                }
                filePathCallback = callback;
                Intent intent = new Intent(Intent.ACTION_GET_CONTENT);
                intent.addCategory(Intent.CATEGORY_OPENABLE);
                intent.setType("*/*");
                try {
                    startActivityForResult(Intent.createChooser(intent, "JSON"), FILE_CHOOSER_REQ);
                } catch (Exception e) {
                    filePathCallback = null;
                    return false;
                }
                return true;
            }
        });

        web.addJavascriptInterface(new Bridge(), "Android");
        web.loadUrl("file:///android_asset/web/index.html");
        setContentView(web);
    }

    @Override
    public void onConfigurationChanged(Configuration newConfig) {
        super.onConfigurationChanged(newConfig);
        if (web != null) {
            web.post(new Runnable() {
                @Override
                public void run() {
                    applyWebInsets(web);
                }
            });
        }
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        if (requestCode == FILE_CHOOSER_REQ) {
            if (filePathCallback == null) return;
            Uri[] results = null;
            if (resultCode == Activity.RESULT_OK && data != null) {
                if (data.getData() != null) {
                    results = new Uri[]{ data.getData() };
                } else if (data.getClipData() != null) {
                    int n = data.getClipData().getItemCount();
                    results = new Uri[n];
                    for (int i = 0; i < n; i++) {
                        results[i] = data.getClipData().getItemAt(i).getUri();
                    }
                }
            }
            filePathCallback.onReceiveValue(results);
            filePathCallback = null;
        } else if (requestCode == AUTOFILL_REQ) {
            refreshAutofillStatus();
        } else if (requestCode == LOCK_REQ) {
            notifyUnlock(resultCode == Activity.RESULT_OK);
        } else {
            super.onActivityResult(requestCode, resultCode, data);
        }
    }

    @Override
    protected void onResume() {
        super.onResume();
        refreshAutofillStatus();
        refreshSmsStatus();
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, String[] permissions, int[] grantResults) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);
        if (requestCode != SMS_REQ) return;
        boolean granted = grantResults.length > 0
                && grantResults[0] == PackageManager.PERMISSION_GRANTED;
        OtpStore.setEnabled(this, granted);
        if (!granted) {
            Toast.makeText(this, R.string.sms_permission_denied, Toast.LENGTH_LONG).show();
        }
        refreshSmsStatus();
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);
        refreshAutofillStatus();
        refreshSmsStatus();
    }

    @Override
    protected void onStop() {
        super.onStop();
        lockApp();
    }

    private boolean hasSmsPermission() {
        return checkSelfPermission(Manifest.permission.RECEIVE_SMS) == PackageManager.PERMISSION_GRANTED;
    }

    private boolean isLockEnabled() {
        return getSharedPreferences("vault", Context.MODE_PRIVATE).getBoolean(LOCK_KEY, false);
    }

    private boolean isLockSupported() {
        KeyguardManager manager = (KeyguardManager) getSystemService(Context.KEYGUARD_SERVICE);
        return manager != null && manager.isKeyguardSecure();
    }

    private void applySecureFlag(boolean secure) {
        if (secure) getWindow().addFlags(WindowManager.LayoutParams.FLAG_SECURE);
        else getWindow().clearFlags(WindowManager.LayoutParams.FLAG_SECURE);
    }

    private void lockApp() {
        if (!isLockEnabled()) return;
        applySecureFlag(true);
        if (web != null) {
            web.evaluateJavascript("if (typeof window.lockApp === 'function') window.lockApp();", null);
        }
    }

    private void notifyUnlock(boolean ok) {
        applySecureFlag(true);
        if (web != null) {
            web.evaluateJavascript("if (typeof window.onUnlockResult === 'function') window.onUnlockResult(" + ok + ");", null);
        }
    }

    private void startUnlock() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q && isLockSupported()) {
            BiometricPrompt.Builder builder = new BiometricPrompt.Builder(this)
                    .setTitle(getString(R.string.unlock_title))
                    .setDescription(getString(R.string.unlock_desc));
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                builder.setAllowedAuthenticators(BiometricManager.Authenticators.BIOMETRIC_WEAK
                        | BiometricManager.Authenticators.DEVICE_CREDENTIAL);
            } else {
                builder.setDeviceCredentialAllowed(true);
            }
            BiometricPrompt prompt = builder.build();
            prompt.authenticate(new CancellationSignal(), getMainExecutor(), new BiometricPrompt.AuthenticationCallback() {
                @Override
                public void onAuthenticationError(int errorCode, CharSequence errString) {
                    notifyUnlock(false);
                }

                @Override
                public void onAuthenticationSucceeded(BiometricPrompt.AuthenticationResult result) {
                    notifyUnlock(true);
                }

                @Override
                public void onAuthenticationFailed() {
                }
            });
            return;
        }
        KeyguardManager manager = (KeyguardManager) getSystemService(Context.KEYGUARD_SERVICE);
        if (manager != null && manager.isKeyguardSecure()) {
            Intent intent = manager.createConfirmDeviceCredentialIntent(
                    getString(R.string.unlock_title), getString(R.string.unlock_desc));
            if (intent != null) {
                startActivityForResult(intent, LOCK_REQ);
                return;
            }
        }
        notifyUnlock(false);
    }

    private void refreshAutofillStatus() {
        if (web != null) {
            web.evaluateJavascript("if (typeof window.updateAutofillStatus === 'function') window.updateAutofillStatus();", null);
        }
    }

    private void refreshSmsStatus() {
        if (web != null) {
            web.evaluateJavascript("if (typeof window.updateSmsStatus === 'function') window.updateSmsStatus();", null);
        }
    }

    private void setupEdgeToEdge() {
        Window window = getWindow();
        window.setStatusBarColor(Color.TRANSPARENT);
        window.setNavigationBarColor(Color.TRANSPARENT);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            window.setNavigationBarDividerColor(Color.TRANSPARENT);
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            window.setStatusBarContrastEnforced(false);
            window.setNavigationBarContrastEnforced(false);
        }
        window.getDecorView().setSystemUiVisibility(
                View.SYSTEM_UI_FLAG_LAYOUT_STABLE
                        | View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN
                        | View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION
        );
    }

    private void applyWindowAccent(final String hex) {
        runOnUiThread(new Runnable() {
            @Override
            public void run() {
                setupEdgeToEdge();
            }
        });
    }

    private int getSystemDimen(String name) {
        int id = getResources().getIdentifier(name, "dimen", "android");
        return id > 0 ? getResources().getDimensionPixelSize(id) : 0;
    }

    private void applyWebInsets(WebView view) {
        int top = 0, right = 0, bottom = 0, left = 0;
        WindowInsets insets = getWindow().getDecorView().getRootWindowInsets();
        if (insets != null) {
            top = insets.getSystemWindowInsetTop();
            right = insets.getSystemWindowInsetRight();
            bottom = insets.getSystemWindowInsetBottom();
            left = insets.getSystemWindowInsetLeft();
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                DisplayCutout cutout = insets.getDisplayCutout();
                if (cutout != null) {
                    top = Math.max(top, cutout.getSafeInsetTop());
                    right = Math.max(right, cutout.getSafeInsetRight());
                    bottom = Math.max(bottom, cutout.getSafeInsetBottom());
                    left = Math.max(left, cutout.getSafeInsetLeft());
                }
            }
        } else {
            top = getSystemDimen("status_bar_height");
            bottom = getSystemDimen("navigation_bar_height");
        }
        if (top == 0) {
            top = getSystemDimen("status_bar_height");
        }
        String js = "(function(){var s=document.documentElement.style;"
                + "s.setProperty('--safe-top','" + top + "px');"
                + "s.setProperty('--safe-right','" + right + "px');"
                + "s.setProperty('--safe-bottom','" + bottom + "px');"
                + "s.setProperty('--safe-left','" + left + "px');})();";
        view.evaluateJavascript(js, null);
    }

    private class Bridge {
        @JavascriptInterface
        public boolean saveBackup(String json) {
            return saveBackupAs(json, "passwords-backup-" + System.currentTimeMillis() + ".json");
        }

        @JavascriptInterface
        public boolean saveBackupAs(String json, String requestedName) {
            try {
                String name = requestedName == null ? "" : requestedName.replaceAll("[^A-Za-z0-9._-]", "_");
                if (name.isEmpty()) name = "passwords-backup-" + System.currentTimeMillis() + ".json";
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    ContentValues cv = new ContentValues();
                    cv.put(MediaStore.Downloads.DISPLAY_NAME, name);
                    cv.put(MediaStore.Downloads.MIME_TYPE, "application/json");
                    cv.put(MediaStore.Downloads.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS);
                    Uri uri = getContentResolver().insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, cv);
                    if (uri == null) return false;
                    OutputStream os = getContentResolver().openOutputStream(uri);
                    if (os == null) return false;
                    os.write(json.getBytes(StandardCharsets.UTF_8));
                    os.close();
                } else {
                    File dir = getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS);
                    if (dir == null) dir = getFilesDir();
                    File f = new File(dir, name);
                    FileOutputStream fos = new FileOutputStream(f);
                    fos.write(json.getBytes(StandardCharsets.UTF_8));
                    fos.close();
                }
                return true;
            } catch (Exception e) {
                return false;
            }
        }

        @JavascriptInterface
        public void copySecret(final String text) {
            if (text == null) return;
            runOnUiThread(new Runnable() {
                @Override
                public void run() {
                    final ClipboardManager clipboard =
                            (ClipboardManager) getSystemService(Context.CLIPBOARD_SERVICE);
                    if (clipboard == null) return;
                    clipboard.setPrimaryClip(ClipData.newPlainText("Paroli", text));
                    new Handler(Looper.getMainLooper()).postDelayed(new Runnable() {
                        @Override
                        public void run() {
                            try {
                                ClipData clip = clipboard.getPrimaryClip();
                                if (clip != null && clip.getItemCount() > 0) {
                                    CharSequence current = clip.getItemAt(0).coerceToText(MainActivity.this);
                                    if (text.contentEquals(current)) {
                                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                                            clipboard.clearPrimaryClip();
                                        } else {
                                            clipboard.setPrimaryClip(ClipData.newPlainText("", ""));
                                        }
                                    }
                                }
                            } catch (Exception ignored) {
                            }
                        }
                    }, 45000L);
                }
            });
        }

        /** Открывает ссылку во внешнем браузере. Возвращает true, если удалось. */
        @JavascriptInterface
        public boolean openUrl(String url) {
            if (url == null) return false;
            final String target = url.trim();
            if (!target.startsWith("https://") && !target.startsWith("http://")) return false;
            runOnUiThread(new Runnable() {
                @Override
                public void run() {
                    try {
                        startActivity(new Intent(Intent.ACTION_VIEW, Uri.parse(target)));
                    } catch (Exception e) {
                        Toast.makeText(MainActivity.this, R.string.open_url_error,
                                Toast.LENGTH_LONG).show();
                    }
                }
            });
            return true;
        }

        @JavascriptInterface
        public boolean openOrionStore() {
            runOnUiThread(new Runnable() {
                @Override
                public void run() {
                    try {
                        startActivity(new Intent(Intent.ACTION_VIEW,
                                Uri.parse("orionstore://app/paroli")));
                    } catch (Exception e) {
                        try {
                            startActivity(new Intent(Intent.ACTION_VIEW,
                                    Uri.parse("https://orionstore.pages.dev")));
                        } catch (Exception e2) {
                            Toast.makeText(MainActivity.this, R.string.open_url_error,
                                    Toast.LENGTH_LONG).show();
                        }
                    }
                }
            });
            return true;
        }

        @JavascriptInterface
        public String appVersion() {
            try {
                return getPackageManager().getPackageInfo(getPackageName(), 0).versionName;
            } catch (Exception e) {
                return "";
            }
        }

        @JavascriptInterface
        public String prefsGet(String key) {
            if (VaultStore.KEY_ENVELOPE.equals(key)) {
                return MainActivity.this.getSharedPreferences("vault", Context.MODE_PRIVATE)
                        .getString(VaultStore.KEY_ENVELOPE, null);
            }
            return MainActivity.this.getSharedPreferences("vault", Context.MODE_PRIVATE).getString(key, null);
        }

        /* ---------- шифрование хранилища ---------- */

        @JavascriptInterface
        public String cryptoDerive(String password, String saltB64, int iterations) {
            return VaultStore.derive(password, saltB64, iterations);
        }

        @JavascriptInterface
        public String cryptoSeal(String keyB64, String ivB64, String plain, String aad) {
            return VaultStore.aesSeal(keyB64, ivB64, plain, aad);
        }

        @JavascriptInterface
        public String cryptoOpen(String keyB64, String ivB64, String ctB64, String aad) {
            return VaultStore.aesOpen(keyB64, ivB64, ctB64, aad);
        }

        @JavascriptInterface
        public String cryptoHmac(String keyB64, String text) {
            return VaultStore.hmac(keyB64, text);
        }

        /** Ключ устройства запечатывает/распечатывает ключ записей. */
        @JavascriptInterface
        public String keystoreSeal(String keyB64) {
            return VaultStore.sealWithDevice(keyB64);
        }

        @JavascriptInterface
        public String keystoreOpen(String blob) {
            return VaultStore.openWithDevice(blob);
        }

        @JavascriptInterface
        public boolean keystoreAvailable() {
            return VaultStore.hasDeviceKey();
        }

        @JavascriptInterface
        public boolean keystoreCreate() {
            try {
                VaultStore.sealWithDevice(VaultStore.b64(VaultStore.randomKey()));
                return VaultStore.hasDeviceKey();
            } catch (Exception e) {
                return false;
            }
        }

        /** Записи, расшифрованные ключом устройства, для автозаполнения. */
        @JavascriptInterface
        public String vaultRead() {
            return VaultStore.readEntries(MainActivity.this, null);
        }

        @JavascriptInterface
        public boolean vaultWrite(String plain, String keyB64) {
            return VaultStore.writeEntries(MainActivity.this, plain, keyB64);
        }

        @JavascriptInterface
        public boolean vaultIsEncrypted() {
            String raw = MainActivity.this.getSharedPreferences("vault", Context.MODE_PRIVATE)
                    .getString(VaultStore.KEY_ENVELOPE, null);
            return VaultStore.isEnvelope(raw);
        }

        @JavascriptInterface
        public void prefsSet(String key, String value) {
            MainActivity.this.getSharedPreferences("vault", Context.MODE_PRIVATE).edit()
                    .putString(key, value).apply();
        }

        @JavascriptInterface
        public boolean isLockEnabled() {
            return MainActivity.this.isLockEnabled();
        }

        @JavascriptInterface
        public boolean isLockSupported() {
            return MainActivity.this.isLockSupported();
        }

        @JavascriptInterface
        public void setLockEnabled(final boolean enabled) {
            MainActivity.this.getSharedPreferences("vault", Context.MODE_PRIVATE).edit()
                    .putBoolean(LOCK_KEY, enabled).apply();
            runOnUiThread(new Runnable() {
                @Override
                public void run() {
                    applySecureFlag(true);
                }
            });
        }

        @JavascriptInterface
        public void unlock() {
            runOnUiThread(new Runnable() {
                @Override
                public void run() {
                    startUnlock();
                }
            });
        }

        @JavascriptInterface
        public String systemAccent() {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                try {
                    int color = getResources().getColor(android.R.color.system_accent1_500, getTheme());
                    return "#" + Integer.toHexString(0x1000000 | (color & 0xffffff)).substring(1).toUpperCase();
                } catch (Exception ignored) {
                }
            }
            return "#6c8cff";
        }

        @JavascriptInterface
        public void setAccent(String hex) {
            applyWindowAccent(hex);
        }

        @JavascriptInterface
        public boolean isAutofillEnabled() {
            try {
                AutofillManager manager = getSystemService(AutofillManager.class);
                return manager != null && manager.hasEnabledAutofillServices();
            } catch (Exception e) {
                try {
                    String service = Settings.Secure.getString(getContentResolver(), "autofill_service");
                    return service != null && service.contains(getPackageName());
                } catch (Exception ignored) {
                    return false;
                }
            }
        }

        @JavascriptInterface
        public String autofillServiceName() {
            try {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                    AutofillManager manager = getSystemService(AutofillManager.class);
                    ComponentName component = manager != null ? manager.getAutofillServiceComponentName() : null;
                    if (component != null) return component.flattenToString();
                }
                String service = Settings.Secure.getString(getContentResolver(), "autofill_service");
                return service == null ? "" : service;
            } catch (Exception e) {
                return "";
            }
        }

        @JavascriptInterface
        public void openAutofillSettings() {
            runOnUiThread(new Runnable() {
                @Override
                public void run() {
                    Intent request = new Intent(Settings.ACTION_REQUEST_SET_AUTOFILL_SERVICE);
                    request.setData(Uri.parse("package:" + getPackageName()));
                    try {
                        startActivityForResult(request, AUTOFILL_REQ);
                        return;
                    } catch (Exception ignored) {
                    }

                    Intent[] fallbacks = new Intent[]{
                            new Intent("android.settings.AUTOFILL_SETTINGS"),
                            new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS)
                                    .setData(Uri.parse("package:" + getPackageName())),
                            new Intent(Settings.ACTION_SETTINGS)
                    };
                    for (Intent fallback : fallbacks) {
                        try {
                            startActivity(fallback);
                            return;
                        } catch (Exception ignored) {
                        }
                    }
                    Toast.makeText(MainActivity.this, R.string.autofill_settings_error, Toast.LENGTH_LONG).show();
                }
            });
        }

        @JavascriptInterface
        public boolean isSmsEnabled() {
            return OtpStore.isEnabled(MainActivity.this) && hasSmsPermission();
        }

        @JavascriptInterface
        public void enableSms() {
            runOnUiThread(new Runnable() {
                @Override
                public void run() {
                    if (hasSmsPermission()) {
                        OtpStore.setEnabled(MainActivity.this, true);
                        refreshSmsStatus();
                    } else {
                        requestPermissions(new String[]{Manifest.permission.RECEIVE_SMS}, SMS_REQ);
                    }
                }
            });
        }

        @JavascriptInterface
        public void disableSms() {
            OtpStore.setEnabled(MainActivity.this, false);
            refreshSmsStatus();
        }

        @JavascriptInterface
        public boolean isOtpAccessibilityEnabled() {
            try {
                String enabled = Settings.Secure.getString(getContentResolver(),
                        Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES);
                if (enabled == null) return false;
                String full = getPackageName() + "/" + OtpAccessibilityService.class.getName();
                String shortName = getPackageName() + "/.OtpAccessibilityService";
                return enabled.contains(full) || enabled.contains(shortName);
            } catch (Exception e) {
                return false;
            }
        }

        @JavascriptInterface
        public void openOtpAccessibilitySettings() {
            runOnUiThread(new Runnable() {
                @Override
                public void run() {
                    try {
                        startActivity(new Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS));
                    } catch (Exception e) {
                        Toast.makeText(MainActivity.this, R.string.autofill_settings_error,
                                Toast.LENGTH_LONG).show();
                    }
                }
            });
        }

        @JavascriptInterface
        public void openChromeSettings() {
            runOnUiThread(new Runnable() {
                @Override
                public void run() {
                    String[] packages = new String[]{
                            "com.android.chrome",
                            "com.chrome.beta",
                            "com.chrome.dev",
                            "com.chrome.canary"
                    };
                    for (String pkg : packages) {
                        Intent request = chromePreferencesIntent().setPackage(pkg);
                        if (request.resolveActivity(getPackageManager()) != null) {
                            try {
                                startActivity(request);
                                return;
                            } catch (Exception ignored) {
                            }
                        }
                    }
                    Intent chooser = Intent.createChooser(
                            chromePreferencesIntent(), MainActivity.this.getString(R.string.app_name));
                    if (chooser.resolveActivity(getPackageManager()) != null) {
                        try {
                            startActivity(chooser);
                            return;
                        } catch (Exception ignored) {
                        }
                    }
                    Toast.makeText(MainActivity.this, R.string.chrome_settings_error, Toast.LENGTH_LONG).show();
                }
            });
        }

        private Intent chromePreferencesIntent() {
            Intent request = new Intent(Intent.ACTION_APPLICATION_PREFERENCES);
            request.addCategory(Intent.CATEGORY_DEFAULT);
            request.addCategory(Intent.CATEGORY_APP_BROWSER);
            request.addCategory(Intent.CATEGORY_PREFERENCE);
            return request;
        }
    }

    @Override
    public void onBackPressed() {
        if (web != null && web.canGoBack()) {
            web.goBack();
        } else {
            super.onBackPressed();
        }
    }
}
