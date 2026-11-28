package io.github.d1zmer.starlinkdebug;

import android.app.Activity;
import android.content.ClipData;
import android.content.ClipDescription;
import android.content.ClipboardManager;
import android.content.Intent;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.PersistableBundle;
import android.view.WindowInsets;
import android.webkit.WebResourceRequest;
import android.webkit.WebResourceResponse;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.FrameLayout;
import android.widget.TextView;

import androidx.webkit.JavaScriptReplyProxy;
import androidx.webkit.WebViewAssetLoader;
import androidx.webkit.WebViewCompat;
import androidx.webkit.WebViewFeature;

import com.google.gson.JsonObject;
import com.google.gson.JsonParseException;
import com.google.gson.JsonParser;

import io.grpc.ManagedChannel;
import io.grpc.okhttp.OkHttpChannelBuilder;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.Collections;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

public final class MainActivity extends Activity {
    private static final String ORIGIN = "https://" + WebViewAssetLoader.DEFAULT_DOMAIN;
    private static final String START_URL = ORIGIN + "/assets/index.html";
    private static final String CSP = "default-src 'none'; script-src 'self' 'unsafe-inline'; "
            + "style-src 'unsafe-inline'; img-src data:; connect-src https://speed.cloudflare.com; "
            + "base-uri 'none'; frame-ancestors 'none'; form-action 'none'";
    private static final int DOCUMENT_REQUEST = 1;
    private static final int MAX_IMPORT_BYTES = 16 * 1024 * 1024;

    private final ExecutorService worker = Executors.newFixedThreadPool(4);
    private ManagedChannel dish;
    private ManagedChannel router;
    private WebView webView;
    private PendingDocument pendingDocument;

    private record PendingDocument(int id, String snapshot, JavaScriptReplyProxy reply) {}

    @Override
    public void onCreate(Bundle state) {
        super.onCreate(state);
        var root = new FrameLayout(this);
        if (Build.VERSION.SDK_INT >= 35) {
            getWindow().setDecorFitsSystemWindows(false);
            root.setOnApplyWindowInsetsListener((view, insets) -> {
                var padding = insets.getInsets(WindowInsets.Type.systemBars()
                        | WindowInsets.Type.displayCutout() | WindowInsets.Type.ime());
                view.setPadding(padding.left, padding.top, padding.right, padding.bottom);
                return insets;
            });
        }
        setContentView(root);

        if (!WebViewFeature.isFeatureSupported(WebViewFeature.WEB_MESSAGE_LISTENER)) {
            var message = new TextView(this);
            message.setText(R.string.update_webview);
            root.addView(message);
            return;
        }

        dish = localChannel(DashboardApi.DISH, DashboardApi.DISH_PORT);
        router = localChannel(DashboardApi.ROUTER, DashboardApi.ROUTER_PORT);
        var api = new DashboardApi(new StarlinkClient(dish), new StarlinkClient(router), Build.VERSION.RELEASE);
        var assets = new WebViewAssetLoader.Builder()
                .addPathHandler("/assets/", new WebViewAssetLoader.AssetsPathHandler(this))
                .build();
        webView = new WebView(this);
        var settings = webView.getSettings();
        settings.setJavaScriptEnabled(true);
        settings.setDomStorageEnabled(true);
        settings.setUseWideViewPort(true);
        settings.setAllowFileAccess(false);
        settings.setAllowContentAccess(false);
        webView.setWebViewClient(new WebViewClient() {
            @Override public boolean shouldOverrideUrlLoading(WebView view, WebResourceRequest request) {
                return true;
            }

            @Override public WebResourceResponse shouldInterceptRequest(WebView view, WebResourceRequest request) {
                var url = request.getUrl();
                if (!WebViewAssetLoader.DEFAULT_DOMAIN.equals(url.getHost())) return null;
                var response = assets.shouldInterceptRequest(url);
                if (response == null) return new WebResourceResponse("text/plain", "UTF-8", null);
                if (START_URL.equals(url.toString())) {
                    response.setResponseHeaders(Collections.singletonMap("Content-Security-Policy", CSP));
                }
                return response;
            }
        });

        WebViewCompat.addWebMessageListener(webView, "StarlinkNative", Collections.singleton(ORIGIN),
                (view, message, origin, mainFrame, reply) -> {
                    if (!mainFrame || !ORIGIN.equals(origin.toString())) return;
                    try {
                        var input = JsonParser.parseString(message.getData()).getAsJsonObject();
                        var requestId = input.get("id");
                        if (requestId == null || !requestId.isJsonPrimitive()
                                || !requestId.getAsJsonPrimitive().isNumber()) return;
                        int id = requestId.getAsInt();
                        switch (DashboardApi.string(input, "kind")) {
                            case "api" -> worker.execute(() -> respond(reply, id, api.handle(input)));
                            case "exit" -> finishAndRemoveTask();
                            case "import" -> chooseDocument(id, null, null, reply);
                            case "export" -> chooseDocument(id, DashboardApi.string(input, "name"),
                                    DashboardApi.string(input, "text"), reply);
                            case "copy" -> {
                                var clip = ClipData.newPlainText(getString(R.string.app_name),
                                        DashboardApi.string(input, "text"));
                                var extras = new PersistableBundle();
                                extras.putBoolean(ClipDescription.EXTRA_IS_SENSITIVE, true);
                                clip.getDescription().setExtras(extras);
                                getSystemService(ClipboardManager.class).setPrimaryClip(clip);
                                respond(reply, id, DashboardApi.success(new JsonObject()));
                            }
                            default -> respond(reply, id, DashboardApi.error("Unknown Android request."));
                        }
                    } catch (JsonParseException | IllegalStateException | UnsupportedOperationException e) {
                        // Messages from outside the dashboard protocol have no reply ID.
                    }
                });

        root.addView(webView, new FrameLayout.LayoutParams(-1, -1));
        webView.loadUrl(START_URL);
    }

    private static ManagedChannel localChannel(String host, int port) {
        return OkHttpChannelBuilder.forAddress(host, port)
                .proxyDetector(target -> null)
                .usePlaintext()
                .build();
    }

    @Override protected void onPause() {
        if (webView != null) webView.onPause();
        super.onPause();
    }

    @Override protected void onResume() {
        super.onResume();
        if (webView != null) webView.onResume();
    }

    @Override protected void onDestroy() {
        worker.shutdownNow();
        if (dish != null) dish.shutdownNow();
        if (router != null) router.shutdownNow();
        if (webView != null) {
            ((FrameLayout) webView.getParent()).removeView(webView);
            webView.destroy();
        }
        super.onDestroy();
    }

    private void chooseDocument(int id, String name, String snapshot, JavaScriptReplyProxy reply) {
        if (pendingDocument != null) {
            respond(reply, id, DashboardApi.error("A file picker is already open."));
            return;
        }
        var intent = new Intent(snapshot == null ? Intent.ACTION_OPEN_DOCUMENT : Intent.ACTION_CREATE_DOCUMENT)
                .addCategory(Intent.CATEGORY_OPENABLE)
                .setType(snapshot == null ? "*/*" : "application/json");
        if (snapshot != null) intent.putExtra(Intent.EXTRA_TITLE, name);

        try {
            pendingDocument = new PendingDocument(id, snapshot, reply);
            startActivityForResult(intent, DOCUMENT_REQUEST);
        } catch (android.content.ActivityNotFoundException e) {
            pendingDocument = null;
            respond(reply, id, DashboardApi.error("No Android file picker is available."));
        }
    }

    @Override protected void onActivityResult(int request, int result, Intent data) {
        super.onActivityResult(request, result, data);
        if (request != DOCUMENT_REQUEST || pendingDocument == null) return;
        var active = pendingDocument;
        pendingDocument = null;
        Uri uri = data == null ? null : data.getData();
        if (result != RESULT_OK || uri == null) {
            respond(active.reply(), active.id(), DashboardApi.success(new JsonObject()));
            return;
        }
        worker.execute(() -> respond(active.reply(), active.id(), useDocument(uri, active.snapshot())));
    }

    private JsonObject useDocument(Uri uri, String snapshot) {
        var data = new JsonObject();
        try {
            if (snapshot != null) {
                try (var out = getContentResolver().openOutputStream(uri, "wt")) {
                    if (out == null) return DashboardApi.error("Could not open the snapshot file.");
                    out.write(snapshot.getBytes(StandardCharsets.UTF_8));
                }
            } else {
                try (var in = getContentResolver().openInputStream(uri)) {
                    if (in == null) return DashboardApi.error("Could not read the debug file.");
                    var text = new ByteArrayOutputStream();
                    var buffer = new byte[8192];
                    int count;
                    while ((count = in.read(buffer)) != -1) {
                        if (text.size() + count > MAX_IMPORT_BYTES) {
                            return DashboardApi.error("The debug file exceeds 16 MB.");
                        }
                        text.write(buffer, 0, count);
                    }
                    data.addProperty("text", new String(text.toByteArray(), StandardCharsets.UTF_8));
                }
            }
            return DashboardApi.success(data);
        } catch (IOException | SecurityException e) {
            return DashboardApi.error(e.getMessage());
        }
    }

    private void respond(JavaScriptReplyProxy reply, int id, JsonObject data) {
        var message = new JsonObject();
        message.addProperty("id", id);
        message.add("result", data);
        runOnUiThread(() -> {
            if (!isDestroyed()) reply.postMessage(message.toString());
        });
    }
}
