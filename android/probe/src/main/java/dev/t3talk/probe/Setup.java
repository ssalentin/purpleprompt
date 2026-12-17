package dev.t3talk.probe;

import android.app.Activity;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.net.Uri;
import android.os.Bundle;
import java.net.HttpURLConnection;
import java.net.URL;

/** A browser stand-in limited to the AVD's test issuer and a registered loopback callback. */
public final class Setup extends Activity {
    static final String BASE = "http://127.0.0.1:19131";

    static HttpURLConnection get(String url) throws Exception {
        HttpURLConnection conn = (HttpURLConnection) new URL(url).openConnection();
        conn.setInstanceFollowRedirects(false);
        conn.setConnectTimeout(5000);
        conn.setReadTimeout(15000);
        return conn;
    }
    static void event(String name) {
        new Thread(() -> {
            try {
                HttpURLConnection c = get(BASE + "/fixture/" + name);
                c.getResponseCode();
                c.disconnect();
            } catch (Exception ignored) { /* Host assertion times out. */ }
        }).start();
    }

    @Override public void onCreate(Bundle state) {
        super.onCreate(state);
        Uri request = getIntent().getData();
        if (request == null) {
            if ("dev.t3talk.probe.COPY_PAIR".equals(getIntent().getAction())) {
                getSystemService(ClipboardManager.class).setPrimaryClip(
                    ClipData.newPlainText("Local test pairing", BASE + "/#pair=emu_only_1234567890"));
            } else if ("dev.t3talk.probe.COPY".equals(getIntent().getAction())) {
                getSystemService(ClipboardManager.class).setPrimaryClip(ClipData.newPlainText("Local test MCP", BASE + "/mcp"));
            }
            finish();
            return;
        }
        if (!request.toString().startsWith(BASE + "/oauth/mcp/authorize?")) { finish(); return; }
        new Thread(() -> {
            try {
                HttpURLConnection approval = get(request.toString());
                if (approval.getResponseCode() != 302) return;
                String redirect = approval.getHeaderField("Location");
                approval.disconnect();
                Uri callback = Uri.parse(redirect);
                if (!"http".equals(callback.getScheme()) || !"127.0.0.1".equals(callback.getHost()) ||
                    callback.getPort() < 1024 || callback.getUserInfo() != null ||
                    !callback.getPath().startsWith("/callback/") ||
                    !redirect.startsWith(request.getQueryParameter("redirect_uri") + "?")) return;
                HttpURLConnection local = get(redirect);
                if (local.getResponseCode() == 200) event("approved");
                local.disconnect();
            } catch (Exception ignored) { /* Never log an authorization URL or code. */ }
            finally { runOnUiThread(this::finish); }
        }).start();
    }
}
