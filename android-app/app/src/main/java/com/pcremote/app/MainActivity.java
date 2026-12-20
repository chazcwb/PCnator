package com.pcremote.app;

import android.annotation.SuppressLint;
import android.app.Activity;
import android.app.AlertDialog;
import android.content.Context;
import android.content.SharedPreferences;
import android.graphics.Color;
import android.graphics.Rect;
import android.graphics.drawable.GradientDrawable;
import android.net.DhcpInfo;
import android.net.wifi.WifiManager;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.text.InputType;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.View;
import android.view.WindowManager;
import android.view.inputmethod.InputMethodManager;
import android.webkit.JavascriptInterface;
import android.webkit.WebResourceError;
import android.webkit.WebResourceRequest;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.Button;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.TextView;

import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetAddress;
import java.net.SocketTimeoutException;
import java.util.ArrayList;
import java.util.List;

/**
 * PCnator: casca em volta da página de controle servida pelo PC.
 * - Reconecta sozinho; se o IP do PC mudar, encontra o PC de novo na rede.
 * - Os botões físicos de volume controlam o volume do PC.
 * - Reserva uma faixa de 320x50 para anúncio no rodapé (hoje só um espaço vazio).
 */
public class MainActivity extends Activity {
    private static final String PREFS = "pcremote";
    private static final String KEY_SERVER = "server";
    private static final int DEFAULT_PORT = 8765;
    private static final int DISCOVERY_PORT = 8766;

    /** Mostra o quadro tracejado "Espaço para anúncio". Coloque false para esconder a faixa. */
    private static final boolean SHOW_AD_SLOT = true;

    private final Handler handler = new Handler(Looper.getMainLooper());
    private WebView web;
    private LinearLayout overlay;
    private TextView overlayTitle;
    private FrameLayout adBox;
    private boolean loadFailed = false;
    private volatile boolean searching = false;

    @SuppressLint({"SetJavaScriptEnabled", "AddJavascriptInterface"})
    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);

        final LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(Color.BLACK);

        // --- área principal: WebView + tela "procurando o PC" ---
        FrameLayout frame = new FrameLayout(this);
        root.addView(frame, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f));

        web = new WebView(this);
        web.setBackgroundColor(Color.parseColor("#070607"));
        frame.addView(web, new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT));

        overlay = new LinearLayout(this);
        overlay.setOrientation(LinearLayout.VERTICAL);
        overlay.setGravity(Gravity.CENTER);
        overlay.setBackgroundColor(Color.parseColor("#0f1115"));
        overlay.setPadding(dp(28), dp(28), dp(28), dp(28));
        overlayTitle = new TextView(this);
        overlayTitle.setTextColor(Color.WHITE);
        overlayTitle.setTextSize(22);
        overlayTitle.setGravity(Gravity.CENTER);
        TextView sub = new TextView(this);
        sub.setTextColor(Color.parseColor("#9aa0ae"));
        sub.setTextSize(14);
        sub.setGravity(Gravity.CENTER);
        sub.setText("Confira se o PCnator está aberto no PC e se o celular está na mesma rede Wi-Fi. Vou tentar de novo sozinho.");
        sub.setPadding(0, dp(12), 0, dp(20));
        Button change = new Button(this);
        change.setText("Trocar IP do PC");
        change.setOnClickListener(v -> askServer(true));
        overlay.addView(overlayTitle);
        overlay.addView(sub);
        overlay.addView(change);
        overlay.setVisibility(View.GONE);
        frame.addView(overlay, new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT));

        // --- faixa reservada para anúncio 320x50 (AdMob banner) ---
        adBox = new FrameLayout(this);
        adBox.setBackgroundColor(Color.BLACK);
        if (SHOW_AD_SLOT) {
            FrameLayout slot = new FrameLayout(this);
            GradientDrawable border = new GradientDrawable();
            border.setColor(Color.parseColor("#0c0c0e"));
            border.setStroke(dp(1), Color.parseColor("#3a3a42"), dp(4), dp(3));
            slot.setBackground(border);
            TextView ph = new TextView(this);
            ph.setText("Espaço para anúncio  320×50");
            ph.setTextColor(Color.parseColor("#6b6b75"));
            ph.setTextSize(11);
            ph.setGravity(Gravity.CENTER);
            slot.addView(ph, new FrameLayout.LayoutParams(
                    FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT));
            FrameLayout.LayoutParams lp = new FrameLayout.LayoutParams(dp(320), dp(50), Gravity.CENTER);
            adBox.addView(slot, lp); // <- no futuro: adicionar aqui o AdView do AdMob (320x50)
            root.addView(adBox, new LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT, dp(50)));
        }
        setContentView(root);

        // esconde o anúncio enquanto o teclado do celular está aberto
        root.getViewTreeObserver().addOnGlobalLayoutListener(() -> {
            Rect r = new Rect();
            root.getWindowVisibleDisplayFrame(r);
            int full = root.getRootView().getHeight();
            boolean keyboardOpen = full > 0 && (full - r.height()) > full * 0.25;
            adBox.setVisibility(keyboardOpen ? View.GONE : View.VISIBLE);
        });

        WebSettings s = web.getSettings();
        s.setJavaScriptEnabled(true);
        s.setDomStorageEnabled(true);
        s.setCacheMode(WebSettings.LOAD_NO_CACHE);
        s.setTextZoom(100);

        web.addJavascriptInterface(new Bridge(), "Android");
        web.setWebViewClient(new WebViewClient() {
            @Override
            public void onPageStarted(WebView view, String url, android.graphics.Bitmap favicon) {
                loadFailed = false;
            }

            @Override
            public void onPageFinished(WebView view, String url) {
                if (!loadFailed) {
                    overlay.setVisibility(View.GONE);
                }
            }

            @Override
            public void onReceivedError(WebView view, WebResourceRequest req, WebResourceError err) {
                if (req.isForMainFrame()) {
                    loadFailed = true;
                    showSearching();
                }
            }
        });

        String server = getPrefs().getString(KEY_SERVER, "");
        if (server.isEmpty()) {
            showOverlay("Procurando o seu PC…");
            findFirstServer();
        } else {
            load(server);
        }
    }

    private int dp(int v) {
        return Math.round(v * getResources().getDisplayMetrics().density);
    }

    private SharedPreferences getPrefs() {
        return getSharedPreferences(PREFS, MODE_PRIVATE);
    }

    private String currentServer() {
        return getPrefs().getString(KEY_SERVER, "");
    }

    private void load(String hostPort) {
        web.loadUrl("http://" + hostPort + "/");
    }

    private void showOverlay(String title) {
        overlayTitle.setText(title);
        overlay.setVisibility(View.VISIBLE);
    }

    // ------------------------------------------------------------------
    // Reconexão: tenta de novo a cada poucos segundos e procura o PC na rede
    // ------------------------------------------------------------------
    private final Runnable retry = new Runnable() {
        @Override
        public void run() {
            new Thread(() -> {
                String found = discover();
                handler.post(() -> {
                    if (found != null && !found.equals(currentServer())) {
                        getPrefs().edit().putString(KEY_SERVER, found).apply();
                    }
                    String s = currentServer();
                    if (!s.isEmpty()) load(s);
                });
            }).start();
        }
    };

    private void showSearching() {
        showOverlay("Procurando o seu PC…");
        handler.removeCallbacks(retry);
        handler.postDelayed(retry, 3000);
    }

    private void findFirstServer() {
        new Thread(() -> {
            String found = discover();
            handler.post(() -> {
                if (found != null) {
                    getPrefs().edit().putString(KEY_SERVER, found).apply();
                    load(found);
                } else {
                    askServer(false);
                }
            });
        }).start();
    }

    /** Procura o PCnator na rede (broadcast UDP). Devolve "ip:porta" ou null. */
    private String discover() {
        DatagramSocket sock = null;
        try {
            sock = new DatagramSocket();
            sock.setBroadcast(true);
            sock.setSoTimeout(500);
            byte[] msg = "PCNATOR?".getBytes("UTF-8");
            for (InetAddress addr : broadcastAddresses()) {
                try {
                    sock.send(new DatagramPacket(msg, msg.length, addr, DISCOVERY_PORT));
                } catch (Exception ignored) {
                }
            }
            byte[] buf = new byte[64];
            long end = System.currentTimeMillis() + 2000;
            while (System.currentTimeMillis() < end) {
                DatagramPacket p = new DatagramPacket(buf, buf.length);
                try {
                    sock.receive(p);
                } catch (SocketTimeoutException e) {
                    continue;
                }
                String txt = new String(p.getData(), 0, p.getLength(), "UTF-8");
                if (txt.startsWith("PCNATOR!")) {
                    return p.getAddress().getHostAddress() + ":" + txt.substring(8).trim();
                }
            }
        } catch (Exception ignored) {
        } finally {
            if (sock != null) sock.close();
        }
        return null;
    }

    private List<InetAddress> broadcastAddresses() {
        List<InetAddress> list = new ArrayList<>();
        try {
            list.add(InetAddress.getByName("255.255.255.255"));
        } catch (Exception ignored) {
        }
        try {
            WifiManager wm = (WifiManager) getApplicationContext().getSystemService(Context.WIFI_SERVICE);
            DhcpInfo d = wm.getDhcpInfo();
            if (d != null && d.netmask != 0) {
                int bc = (d.ipAddress & d.netmask) | ~d.netmask;
                byte[] q = {(byte) (bc & 0xff), (byte) ((bc >> 8) & 0xff),
                        (byte) ((bc >> 16) & 0xff), (byte) ((bc >> 24) & 0xff)};
                list.add(InetAddress.getByAddress(q));
            }
        } catch (Exception ignored) {
        }
        return list;
    }

    // ------------------------------------------------------------------
    // Trocar IP manualmente
    // ------------------------------------------------------------------
    private String normalize(String raw) {
        String v = raw.trim().replace("http://", "").replace("https://", "");
        int slash = v.indexOf('/');
        if (slash >= 0) v = v.substring(0, slash);
        if (v.isEmpty()) return "";
        if (!v.contains(":")) v = v + ":" + DEFAULT_PORT;
        return v;
    }

    private void askServer(final boolean cancelable) {
        final EditText input = new EditText(this);
        input.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_URI);
        input.setHint("ex.: 192.168.0.10");
        input.setText(currentServer());

        AlertDialog.Builder b = new AlertDialog.Builder(this)
                .setTitle("IP do PC")
                .setMessage("Digite o IP mostrado na janela do PCnator no PC (só o IP, ou IP:porta).")
                .setView(input)
                .setCancelable(cancelable)
                .setPositiveButton("Conectar", (d, w) -> {
                    String v = normalize(input.getText().toString());
                    if (v.isEmpty()) {
                        askServer(cancelable);
                        return;
                    }
                    getPrefs().edit().putString(KEY_SERVER, v).apply();
                    handler.removeCallbacks(retry);
                    load(v);
                });
        if (cancelable) b.setNegativeButton("Cancelar", null);
        b.show();
    }

    // ------------------------------------------------------------------
    // Botões físicos de volume -> volume do PC (enquanto estiver conectado)
    // ------------------------------------------------------------------
    @Override
    public boolean dispatchKeyEvent(KeyEvent event) {
        int code = event.getKeyCode();
        boolean vol = code == KeyEvent.KEYCODE_VOLUME_UP || code == KeyEvent.KEYCODE_VOLUME_DOWN;
        if (vol && overlay.getVisibility() != View.VISIBLE) {
            if (event.getAction() == KeyEvent.ACTION_DOWN) {
                final String dir = code == KeyEvent.KEYCODE_VOLUME_UP ? "up" : "down";
                web.evaluateJavascript("window.hwVolume && window.hwVolume('" + dir + "')", null);
            }
            return true;
        }
        return super.dispatchKeyEvent(event);
    }

    @Override
    public void onBackPressed() {
        if (web.canGoBack()) web.goBack(); else super.onBackPressed();
    }

    @Override
    protected void onDestroy() {
        handler.removeCallbacksAndMessages(null);
        if (web != null) web.destroy();
        super.onDestroy();
    }

    /** Funções que a página pode chamar (objeto "Android" no JavaScript). */
    private class Bridge {
        @JavascriptInterface
        public void changeServer() {
            runOnUiThread(() -> askServer(true));
        }

        @JavascriptInterface
        public String getPref(String k) {
            return getPrefs().getString("p_" + k, "");
        }

        @JavascriptInterface
        public void setPref(String k, String v) {
            getPrefs().edit().putString("p_" + k, v).apply();
        }

        @JavascriptInterface
        public void showKeyboard() {
            runOnUiThread(() -> {
                web.requestFocus();
                InputMethodManager imm = (InputMethodManager) getSystemService(Context.INPUT_METHOD_SERVICE);
                if (imm != null) imm.showSoftInput(web, InputMethodManager.SHOW_IMPLICIT);
            });
        }

        @JavascriptInterface
        public void hideKeyboard() {
            runOnUiThread(() -> {
                InputMethodManager imm = (InputMethodManager) getSystemService(Context.INPUT_METHOD_SERVICE);
                if (imm != null) imm.hideSoftInputFromWindow(web.getWindowToken(), 0);
            });
        }

        /** A página perdeu a conexão várias vezes: o IP do PC pode ter mudado. */
        @JavascriptInterface
        public void rediscover() {
            if (searching) return;
            searching = true;
            new Thread(() -> {
                String found = discover();
                searching = false;
                if (found != null && !found.equals(currentServer())) {
                    getPrefs().edit().putString(KEY_SERVER, found).apply();
                    handler.post(() -> load(found));
                }
            }).start();
        }
    }
}
