package ru.home.lanmonitor;

import android.Manifest;
import android.annotation.SuppressLint;
import android.app.Activity;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.os.Build;
import android.os.Bundle;
import android.view.ViewGroup;
import android.webkit.ValueCallback;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.FrameLayout;

/** Главный экран: WebView с готовым интерфейсом панели. */
public class MainActivity extends Activity {

    private WebView web;

    @SuppressLint("SetJavaScriptEnabled")
    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);

        FrameLayout root = new FrameLayout(this);
        root.setLayoutParams(new ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        web = new WebView(this);
        web.setLayoutParams(new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        WebSettings s = web.getSettings();
        s.setJavaScriptEnabled(true);
        s.setDomStorageEnabled(true);
        s.setDatabaseEnabled(true);
        s.setAllowFileAccess(true);
        s.setSupportZoom(false);
        s.setBuiltInZoomControls(false);
        s.setMediaPlaybackRequiresUserGesture(false);
        web.setBackgroundColor(0xFF0B1020);
        web.setWebViewClient(new WebViewClient());

        Monitor monitor = Monitor.get(this);
        web.addJavascriptInterface(new Bridge(monitor), "AndroidApi");

        root.addView(web);
        setContentView(root);

        web.loadUrl("file:///android_asset/web/index.html");

        // первый запуск — сразу открываем настройки, чтобы ввести пароль роутера
        if (monitor.store().getSetting("router_password", "").isEmpty()) {
            web.postDelayed(new Runnable() {
                @Override
                public void run() {
                    web.evaluateJavascript(
                            "try{document.getElementById('settingsModal').classList.remove('hidden');}catch(e){}",
                            null);
                }
            }, 900);
        }

        requestNotificationPermission();
        startMonitorService();
    }

    private void startMonitorService() {
        try {
            Intent intent = new Intent(this, MonitorService.class);
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) startForegroundService(intent);
            else startService(intent);
        } catch (Throwable ignored) {
        }
    }

    private void requestNotificationPermission() {
        if (Build.VERSION.SDK_INT >= 33
                && checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(new String[]{Manifest.permission.POST_NOTIFICATIONS}, 1);
        }
    }

    @Override
    public void onBackPressed() {
        // «Назад» закрывает открытое окно, иначе выходит из приложения
        web.evaluateJavascript(
                "(function(){var m=document.querySelectorAll('.modal:not(.hidden)');"
                        + "if(m.length){m.forEach(function(x){x.classList.add('hidden')});return '1';}"
                        + "return '0';})();",
                new ValueCallback<String>() {
                    @Override
                    public void onReceiveValue(String value) {
                        if (value == null || value.contains("0")) finish();
                    }
                });
    }

    @Override
    protected void onDestroy() {
        if (web != null) web.destroy();
        super.onDestroy();
    }
}
