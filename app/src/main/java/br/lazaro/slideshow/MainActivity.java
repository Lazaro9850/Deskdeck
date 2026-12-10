package br.lazaro.slideshow;

import android.Manifest;
import android.annotation.SuppressLint;
import android.app.Activity;
import android.content.ContentResolver;
import android.content.ContentUris;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.content.res.Configuration;
import android.database.Cursor;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.ImageDecoder;
import android.graphics.Matrix;
import android.media.ExifInterface;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.provider.MediaStore;
import android.provider.Settings;
import android.util.DisplayMetrics;
import android.util.Size;
import android.view.View;
import android.view.Window;
import android.view.WindowInsets;
import android.view.WindowInsetsController;
import android.view.WindowManager;
import android.webkit.JavascriptInterface;
import android.webkit.WebChromeClient;
import android.webkit.WebResourceRequest;
import android.webkit.WebResourceResponse;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;

import org.json.JSONArray;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

public class MainActivity extends Activity {

    private static final int REQ_PERM = 7;
    private WebView web;

    @SuppressLint("SetJavaScriptEnabled")
    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        web = new WebView(this);
        setContentView(web);

        WebSettings s = web.getSettings();
        s.setJavaScriptEnabled(true);
        s.setDomStorageEnabled(true);
        s.setAllowFileAccess(true);
        s.setAllowContentAccess(true);
        s.setMediaPlaybackRequiresUserGesture(false);

        web.addJavascriptInterface(new Bridge(), "Android");
        web.setWebChromeClient(new WebChromeClient());
        web.setWebViewClient(new WebViewClient() {
            @Override
            public WebResourceResponse shouldInterceptRequest(WebView view, WebResourceRequest req) {
                Uri u = req.getUrl();
                String host = u.getHost();
                if ("thumb.local".equals(host)) return serve(u, true);
                if ("full.local".equals(host)) return serve(u, false);
                return null;
            }

            @Override
            public boolean shouldOverrideUrlLoading(WebView view, WebResourceRequest req) {
                return true; // o app nunca sai da própria página
            }
        });
        web.loadUrl("file:///android_asset/index.html");
    }

    // ---------- fotos e vídeos do aparelho ----------

    private Uri contentUri(boolean video, long id) {
        return ContentUris.withAppendedId(video
                ? MediaStore.Video.Media.EXTERNAL_CONTENT_URI
                : MediaStore.Images.Media.EXTERNAL_CONTENT_URI, id);
    }

    /** URLs: https://thumb.local/{i|v}/{id}, https://full.local/i/{id}, https://full.local/vs/{id} */
    private WebResourceResponse serve(Uri u, boolean thumb) {
        Map<String, String> headers = new HashMap<>();
        headers.put("Access-Control-Allow-Origin", "*");
        try {
            List<String> seg = u.getPathSegments();
            String kind = seg.get(0);
            long id = Long.parseLong(seg.get(1));
            ContentResolver cr = getContentResolver();

            if (!thumb && "vs".equals(kind)) { // vídeo enviado como fluxo (plano B)
                Uri c = contentUri(true, id);
                String mime = cr.getType(c);
                InputStream in = cr.openInputStream(c);
                return new WebResourceResponse(mime != null ? mime : "video/mp4", null, 200, "OK", headers, in);
            }

            boolean video = "v".equals(kind);
            Uri c = contentUri(video, id);
            Bitmap bmp = thumb ? thumbnail(cr, c, video, id) : fullImage(cr, c);
            if (bmp == null) return notFound();
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            bmp.compress(Bitmap.CompressFormat.JPEG, thumb ? 78 : 90, out);
            bmp.recycle();
            headers.put("Cache-Control", "max-age=31536000");
            return new WebResourceResponse("image/jpeg", null, 200, "OK", headers,
                    new ByteArrayInputStream(out.toByteArray()));
        } catch (Throwable t) {
            return notFound();
        }
    }

    private WebResourceResponse notFound() {
        return new WebResourceResponse("text/plain", "utf-8", 404, "Not Found",
                new HashMap<>(), new ByteArrayInputStream(new byte[0]));
    }

    @SuppressWarnings("deprecation")
    private Bitmap thumbnail(ContentResolver cr, Uri c, boolean video, long id) throws Exception {
        if (Build.VERSION.SDK_INT >= 29) return cr.loadThumbnail(c, new Size(320, 320), null);
        return video
                ? MediaStore.Video.Thumbnails.getThumbnail(cr, id, MediaStore.Video.Thumbnails.MINI_KIND, null)
                : MediaStore.Images.Thumbnails.getThumbnail(cr, id, MediaStore.Images.Thumbnails.MINI_KIND, null);
    }

    private int maxSide() {
        DisplayMetrics dm = getResources().getDisplayMetrics();
        int m = Math.max(dm.widthPixels, dm.heightPixels);
        return Math.min(2560, Math.max(1280, m));
    }

    /** Abre a foto em tamanho de tela (funciona também com HEIC e já gira conforme o EXIF). */
    private Bitmap fullImage(ContentResolver cr, Uri c) throws Exception {
        final int max = maxSide();
        if (Build.VERSION.SDK_INT >= 28) {
            ImageDecoder.Source src = ImageDecoder.createSource(cr, c);
            return ImageDecoder.decodeBitmap(src, (decoder, info, source) -> {
                int w = info.getSize().getWidth(), h = info.getSize().getHeight();
                float sc = Math.min(1f, (float) max / Math.max(w, h));
                if (sc < 1f) decoder.setTargetSize(Math.max(1, Math.round(w * sc)), Math.max(1, Math.round(h * sc)));
                decoder.setAllocator(ImageDecoder.ALLOCATOR_SOFTWARE);
            });
        }
        BitmapFactory.Options o = new BitmapFactory.Options();
        o.inJustDecodeBounds = true;
        try (InputStream in = cr.openInputStream(c)) { BitmapFactory.decodeStream(in, null, o); }
        int ss = 1;
        while (Math.max(o.outWidth, o.outHeight) / (ss * 2) >= max) ss *= 2;
        BitmapFactory.Options o2 = new BitmapFactory.Options();
        o2.inSampleSize = ss;
        Bitmap b;
        try (InputStream in = cr.openInputStream(c)) { b = BitmapFactory.decodeStream(in, null, o2); }
        if (b == null) return null;
        int rot = 0;
        try (InputStream in = cr.openInputStream(c)) {
            int or = new ExifInterface(in).getAttributeInt(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL);
            if (or == ExifInterface.ORIENTATION_ROTATE_90) rot = 90;
            else if (or == ExifInterface.ORIENTATION_ROTATE_180) rot = 180;
            else if (or == ExifInterface.ORIENTATION_ROTATE_270) rot = 270;
        } catch (Exception ignored) { }
        if (rot != 0) {
            Matrix m = new Matrix();
            m.postRotate(rot);
            Bitmap r = Bitmap.createBitmap(b, 0, 0, b.getWidth(), b.getHeight(), m, true);
            if (r != b) b.recycle();
            b = r;
        }
        return b;
    }

    /** Lista tudo: [[tipo, id, dataMs, album, duracaoMs], ...] */
    private String listMedia() {
        JSONArray out = new JSONArray();
        query(false, out);
        query(true, out);
        return out.toString();
    }

    private void query(boolean video, JSONArray out) {
        Uri uri = video ? MediaStore.Video.Media.EXTERNAL_CONTENT_URI : MediaStore.Images.Media.EXTERNAL_CONTENT_URI;
        String[] proj = video
                ? new String[]{"_id", "datetaken", "date_added", "bucket_display_name", "duration"}
                : new String[]{"_id", "datetaken", "date_added", "bucket_display_name"};
        try (Cursor c = getContentResolver().query(uri, proj, null, null, "date_added DESC")) {
            if (c == null) return;
            while (c.moveToNext()) {
                long id = c.getLong(0);
                long t = c.isNull(1) ? 0 : c.getLong(1);
                if (t <= 0) t = c.getLong(2) * 1000L;
                String b = c.isNull(3) ? "" : c.getString(3);
                JSONArray a = new JSONArray();
                a.put(video ? "v" : "i");
                a.put(id);
                a.put(t);
                a.put(b);
                a.put(video && !c.isNull(4) ? c.getLong(4) : 0L);
                out.put(a);
            }
        } catch (Exception ignored) { }
    }

    // ---------- permissões ----------

    private String[] perms() {
        if (Build.VERSION.SDK_INT >= 34) return new String[]{
                Manifest.permission.READ_MEDIA_IMAGES,
                Manifest.permission.READ_MEDIA_VIDEO,
                Manifest.permission.READ_MEDIA_VISUAL_USER_SELECTED};
        if (Build.VERSION.SDK_INT >= 33) return new String[]{
                Manifest.permission.READ_MEDIA_IMAGES,
                Manifest.permission.READ_MEDIA_VIDEO};
        return new String[]{Manifest.permission.READ_EXTERNAL_STORAGE};
    }

    private boolean has(String p) {
        return checkSelfPermission(p) == PackageManager.PERMISSION_GRANTED;
    }

    /** "all", "partial" ou "none" */
    private String permState() {
        if (Build.VERSION.SDK_INT >= 33) {
            if (has(Manifest.permission.READ_MEDIA_IMAGES) || has(Manifest.permission.READ_MEDIA_VIDEO)) return "all";
            if (Build.VERSION.SDK_INT >= 34 && has(Manifest.permission.READ_MEDIA_VISUAL_USER_SELECTED)) return "partial";
            return "none";
        }
        return has(Manifest.permission.READ_EXTERNAL_STORAGE) ? "all" : "none";
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, String[] permissions, int[] results) {
        super.onRequestPermissionsResult(requestCode, permissions, results);
        if (requestCode == REQ_PERM) js("window.onPerm&&onPerm('" + permState() + "')");
    }

    // ---------- tela ----------

    @SuppressWarnings("deprecation")
    private void setTelaCheia(boolean on) {
        Window w = getWindow();
        if (Build.VERSION.SDK_INT >= 30) {
            WindowInsetsController c = w.getInsetsController();
            if (c == null) return;
            if (on) {
                c.hide(WindowInsets.Type.systemBars());
                c.setSystemBarsBehavior(WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE);
            } else {
                c.show(WindowInsets.Type.systemBars());
            }
        } else {
            View d = w.getDecorView();
            boolean night = (getResources().getConfiguration().uiMode & Configuration.UI_MODE_NIGHT_MASK)
                    == Configuration.UI_MODE_NIGHT_YES;
            d.setSystemUiVisibility(on
                    ? View.SYSTEM_UI_FLAG_FULLSCREEN | View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
                      | View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY | View.SYSTEM_UI_FLAG_LAYOUT_STABLE
                    : (night ? 0 : View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR));
        }
    }

    private void js(String code) {
        if (web != null) web.post(() -> web.evaluateJavascript(code, null));
    }

    @SuppressWarnings("deprecation")
    @Override
    public void onBackPressed() {
        web.evaluateJavascript("window.onBack?onBack():false", v -> {
            if (!"true".equals(v)) finish();
        });
    }

    @Override
    protected void onResume() {
        super.onResume();
        if (web != null) {
            web.onResume();
            js("window.onAppResume&&onAppResume()");
        }
    }

    @Override
    protected void onPause() {
        if (web != null) {
            js("window.onAppPause&&onAppPause()");
            web.onPause();
        }
        super.onPause();
    }

    // ---------- ponte com a página ----------

    public class Bridge {
        @JavascriptInterface public String perm() { return permState(); }

        @JavascriptInterface public void askPerm() {
            runOnUiThread(() -> requestPermissions(perms(), REQ_PERM));
        }

        @JavascriptInterface public void openSettings() {
            runOnUiThread(() -> {
                Intent i = new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                        Uri.fromParts("package", getPackageName(), null));
                startActivity(i);
            });
        }

        @JavascriptInterface public String list() { return listMedia(); }

        @JavascriptInterface public void immersive(boolean on) {
            runOnUiThread(() -> setTelaCheia(on));
        }

        @JavascriptInterface public void keepOn(boolean on) {
            runOnUiThread(() -> {
                if (on) getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
                else getWindow().clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
            });
        }
    }
}
