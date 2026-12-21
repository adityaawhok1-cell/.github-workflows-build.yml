package id.mhtml.pembuka;

import android.app.Activity;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.SharedPreferences;
import android.database.Cursor;
import android.net.Uri;
import android.os.BatteryManager;
import android.os.Bundle;
import android.print.PrintAttributes;
import android.print.PrintDocumentAdapter;
import android.print.PrintManager;
import android.provider.OpenableColumns;
import android.util.Base64;
import android.view.ActionMode;
import android.view.KeyEvent;
import android.view.Menu;
import android.view.MenuItem;
import android.view.View;
import android.view.WindowManager;
import android.webkit.JavascriptInterface;
import android.webkit.ValueCallback;
import android.webkit.WebChromeClient;
import android.webkit.WebResourceRequest;
import android.webkit.WebResourceResponse;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;

import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Color;
import android.graphics.pdf.PdfRenderer;
import android.os.ParcelFileDescriptor;
import android.provider.DocumentsContract;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedOutputStream;
import java.io.ByteArrayOutputStream;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;
import java.io.ByteArrayInputStream;
import java.io.InputStream;
import java.io.OutputStream;

public class MainActivity extends Activity {
    private static final int REQ_PICK = 1;
    private static final int REQ_SAVE = 2;
    private static final int REQ_BOOKS = 3;
    private static final int REQ_TREE = 4;
    private static final String HOST = "app.local";

    private final java.util.concurrent.ExecutorService coverEx = java.util.concurrent.Executors.newSingleThreadExecutor();
    private WebView web;
    private ValueCallback<Uri[]> chooserCallback;
    private boolean pageReady = false;
    private boolean resumed = false;
    private Uri pendingUri;
    private volatile Uri sharedUri;
    private volatile boolean reading = false;
    private SharedPreferences prefs;
    private volatile Uri lastUri;      // file yang baru dipilih / dibuka
    private volatile String lastName;
    private boolean pickFont = false;     // file chooser sedang dipakai untuk impor font
    private volatile OutputStream saveOut;   // tujuan simpan PDF yang sedang dibuka

    private JSONObject loadRecent() {
        try { return new JSONObject(prefs.getString("recent", "{}")); }
        catch (Exception e) { return new JSONObject(); }
    }

    private boolean openRecentInternal(String id) {
        try {
            JSONObject e = loadRecent().optJSONObject(id);
            if (e == null) return false;
            Uri u = Uri.parse(e.getString("uri"));
            InputStream in = getContentResolver().openInputStream(u);   // cek masih bisa dibaca
            if (in == null) return false;
            in.close();
            final String name = e.optString("name", "komik");
            sharedUri = u; lastUri = u; lastName = name;
            runOnUiThread(new Runnable() {
                @Override
                public void run() { web.evaluateJavascript("openShared(" + JSONObject.quote(name) + ")", null); }
            });
            return true;
        } catch (Exception ex) {
            return false;
        }
    }

    // Buka bacaan terakhir kalau app tadi ditutup saat sedang membaca.
    private void autoResume() {
        String id = prefs.getString("resume", null);
        if (id != null && !openRecentInternal(id)) prefs.edit().remove("resume").apply();
    }

    private String displayName(Uri uri) {
        try (Cursor c = getContentResolver().query(uri, new String[]{OpenableColumns.DISPLAY_NAME}, null, null, null)) {
            if (c != null && c.moveToFirst()) {
                String n = c.getString(0);
                if (n != null && !n.isEmpty()) return n;
            }
        } catch (Exception ignored) { }
        String s = uri.getLastPathSegment();
        return s == null ? "komik" : s;
    }

    private void jsSaveReady(final boolean ok) {
        runOnUiThread(new Runnable() {
            @Override
            public void run() { web.evaluateJavascript("window.saveReady && saveReady(" + ok + ")", null); }
        });
    }

    private String mimeFor(String path) {
        if (path.endsWith(".mjs") || path.endsWith(".js")) return "text/javascript";
        if (path.endsWith(".wasm")) return "application/wasm";
        return "application/octet-stream";
    }

    private class Bridge {
        @JavascriptInterface
        public void exitApp() {
            runOnUiThread(new Runnable() {
                @Override
                public void run() { finishAndRemoveTask(); }
            });
        }

        // Simpan alamat file yang sedang dibaca, supaya riwayat bisa dibuka langsung.
        @JavascriptInterface
        public void remember(String id) {
            Uri u = lastUri;
            if (id == null || u == null) { prefs.edit().remove("resume").apply(); return; }
            try {
                JSONObject all = loadRecent();
                JSONObject e = new JSONObject();
                e.put("uri", u.toString());
                e.put("name", lastName == null ? "komik" : lastName);
                all.put(id, e);
                prefs.edit().putString("recent", all.toString()).putString("resume", id).apply();
            } catch (Exception ignored) { }
        }

        // Level baterai "persen:mengisi(1/0)" untuk bar info.
        @JavascriptInterface
        public String battery() {
            try {
                Intent b = registerReceiver(null, new IntentFilter(Intent.ACTION_BATTERY_CHANGED));
                if (b == null) return "";
                int l = b.getIntExtra(BatteryManager.EXTRA_LEVEL, -1);
                int sc = b.getIntExtra(BatteryManager.EXTRA_SCALE, 100);
                int st = b.getIntExtra(BatteryManager.EXTRA_STATUS, -1);
                boolean ch = st == BatteryManager.BATTERY_STATUS_CHARGING || st == BatteryManager.BATTERY_STATUS_FULL;
                if (l < 0 || sc <= 0) return "";
                return (l * 100 / sc) + ":" + (ch ? 1 : 0);
            } catch (Exception e) { return ""; }
        }

        // Salin teks ke clipboard (menu seleksi buatan sendiri).
        @JavascriptInterface
        public boolean copy(final String t) {
            runOnUiThread(new Runnable() {
                @Override
                public void run() {
                    try {
                        ClipboardManager cm = (ClipboardManager) getSystemService(Context.CLIPBOARD_SERVICE);
                        cm.setPrimaryClip(ClipData.newPlainText("teks", t));
                    } catch (Exception ignored) { }
                }
            });
            return true;
        }

        // Terjemahkan teks lewat Google Translate (atau aplikasi lain yang menerima PROCESS_TEXT).
        @JavascriptInterface
        public boolean translate(final String t) {
            runOnUiThread(new Runnable() {
                @Override
                public void run() {
                    Intent i = new Intent(Intent.ACTION_PROCESS_TEXT);
                    i.setType("text/plain");
                    i.putExtra(Intent.EXTRA_PROCESS_TEXT, t);
                    i.putExtra(Intent.EXTRA_PROCESS_TEXT_READONLY, true);
                    try {
                        Intent g = new Intent(i);
                        g.setPackage("com.google.android.apps.translate");
                        startActivity(g);
                    } catch (Exception e1) {
                        try { startActivity(Intent.createChooser(i, "Terjemahkan")); }
                        catch (Exception ignored) { }
                    }
                }
            });
            return true;
        }


        // ---------- Pustaka: buku & folder dari HP ----------
        @JavascriptInterface
        public void addBooks() {
            runOnUiThread(new Runnable() {
                @Override
                public void run() {
                    Intent i = new Intent(Intent.ACTION_OPEN_DOCUMENT);
                    i.addCategory(Intent.CATEGORY_OPENABLE);
                    i.setType("*/*");
                    i.putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true);
                    i.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION);
                    try { startActivityForResult(i, REQ_BOOKS); } catch (Exception ignored) { }
                }
            });
        }

        @JavascriptInterface
        public void addFolder() {
            runOnUiThread(new Runnable() {
                @Override
                public void run() {
                    Intent i = new Intent(Intent.ACTION_OPEN_DOCUMENT_TREE);
                    i.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION);
                    try { startActivityForResult(i, REQ_TREE); } catch (Exception ignored) { }
                }
            });
        }

        @JavascriptInterface
        public String library() {
            try {
                JSONObject o = new JSONObject();
                o.put("books", loadArr("lib"));
                o.put("folders", loadArr("folders"));
                return o.toString();
            } catch (Exception e) { return "{\"books\":[],\"folders\":[]}"; }
        }

        @JavascriptInterface
        public void removeEntry(String key, String uri) {
            try {
                JSONArray a = loadArr(key), r = new JSONArray();
                for (int i = 0; i < a.length(); i++) {
                    JSONObject e = a.getJSONObject(i);
                    if (!uri.equals(e.optString("u"))) r.put(e);
                }
                prefs.edit().putString(key, r.toString()).apply();
                try { getContentResolver().releasePersistableUriPermission(Uri.parse(uri), Intent.FLAG_GRANT_READ_URI_PERMISSION); }
                catch (Exception ignored) { }
            } catch (Exception ignored) { }
        }

        // Pindai folder di thread lain; hasil dikirim balik ke halaman.
        @JavascriptInterface
        public void scan(final String tree) {
            new Thread(new Runnable() {
                @Override
                public void run() {
                    final JSONArray out = new JSONArray();
                    try { scanTree(Uri.parse(tree), out); } catch (Exception ignored) { }
                    runOnUiThread(new Runnable() {
                        @Override
                        public void run() {
                            web.evaluateJavascript("window.folderScanned && folderScanned(" + JSONObject.quote(tree) + "," + JSONObject.quote(out.toString()) + ")", null);
                        }
                    });
                }
            }).start();
        }

        // Sampul buku (halaman 1 PDF / gambar pertama CBZ / sampul EPUB), dibuat di thread lain.
        @JavascriptInterface
        public void cover(final String uri, final String name, final String key) {
            coverEx.execute(new Runnable() {
                @Override
                public void run() {
                    String d = "";
                    try { d = makeCover(Uri.parse(uri), name); } catch (Throwable ignored) { }
                    final String data = d == null ? "" : d;
                    runOnUiThread(new Runnable() {
                        @Override
                        public void run() { web.evaluateJavascript("window.coverReady && coverReady(" + JSONObject.quote(key) + "," + JSONObject.quote(data) + ")", null); }
                    });
                }
            });
        }

        @JavascriptInterface
        public boolean openDoc(final String uri, final String name) {
            try {
                final Uri u = Uri.parse(uri);
                InputStream in = getContentResolver().openInputStream(u);
                if (in == null) return false;
                in.close();
                sharedUri = u; lastUri = u; lastName = name;
                runOnUiThread(new Runnable() {
                    @Override
                    public void run() { web.evaluateJavascript("openShared(" + JSONObject.quote(name) + ")", null); }
                });
                return true;
            } catch (Exception e) { return false; }
        }

        @JavascriptInterface
        public boolean openRecent(String id) {
            return openRecentInternal(id);
        }

        @JavascriptInterface
        public void forget(String id) {
            try {
                JSONObject all = loadRecent();
                JSONObject e = all.optJSONObject(id);
                if (e == null) return;
                all.remove(id);
                prefs.edit().putString("recent", all.toString()).apply();
                try {
                    getContentResolver().releasePersistableUriPermission(
                            Uri.parse(e.getString("uri")), Intent.FLAG_GRANT_READ_URI_PERMISSION);
                } catch (Exception ignored) { }
            } catch (Exception ignored) { }
        }

        // Ekspor PDF: JS memanggil saveBegin -> (pilih lokasi) -> saveReady -> saveChunk* -> saveEnd.
        @JavascriptInterface
        public void saveBegin(final String name) {
            runOnUiThread(new Runnable() {
                @Override
                public void run() {
                    Intent i = new Intent(Intent.ACTION_CREATE_DOCUMENT);
                    i.addCategory(Intent.CATEGORY_OPENABLE);
                    i.setType(name.toLowerCase().endsWith(".epub") ? "application/epub+zip" : "application/pdf");
                    i.putExtra(Intent.EXTRA_TITLE, name);
                    try { startActivityForResult(i, REQ_SAVE); }
                    catch (Exception e) { jsSaveReady(false); }
                }
            });
        }

        @JavascriptInterface
        public boolean saveChunk(String b64) {
            try {
                OutputStream o = saveOut;
                if (o == null) return false;
                o.write(Base64.decode(b64, Base64.DEFAULT));
                return true;
            } catch (Exception e) { return false; }
        }

        @JavascriptInterface
        public boolean saveEnd() {
            try {
                OutputStream o = saveOut;
                saveOut = null;
                if (o == null) return false;
                o.flush(); o.close();
                return true;
            } catch (Exception e) { return false; }
        }

        // Cetak halaman yang tampil (CSS @media print mengatur isinya) -> "Simpan sebagai PDF".
        @JavascriptInterface
        public void printPage(final String title) {
            runOnUiThread(new Runnable() {
                @Override
                public void run() {
                    try {
                        PrintManager pm = (PrintManager) getSystemService(Context.PRINT_SERVICE);
                        PrintDocumentAdapter ad = web.createPrintDocumentAdapter(title);
                        pm.print(title, ad, new PrintAttributes.Builder().build());
                    } catch (Exception ignored) { }
                }
            });
        }

        @JavascriptInterface
        public void setReading(final boolean value) {
            reading = value;
            if (!value) prefs.edit().remove("resume").apply();
            runOnUiThread(new Runnable() {
                @Override
                public void run() { applyReadingMode(); }
            });
        }
    }

    private JSONArray loadArr(String key) {
        try { return new JSONArray(prefs.getString(key, "[]")); }
        catch (Exception e) { return new JSONArray(); }
    }

    private boolean hasUri(JSONArray a, String uri) {
        for (int i = 0; i < a.length(); i++) if (uri.equals(a.optJSONObject(i).optString("u"))) return true;
        return false;
    }

    private long sizeOf(Uri uri) {
        try (Cursor c = getContentResolver().query(uri, new String[]{OpenableColumns.SIZE}, null, null, null)) {
            if (c != null && c.moveToFirst() && !c.isNull(0)) return c.getLong(0);
        } catch (Exception ignored) { }
        return 0;
    }

    private static boolean isBook(String name) {
        String n = name.toLowerCase(java.util.Locale.ROOT);
        return n.endsWith(".pdf") || n.endsWith(".epub") || n.endsWith(".cbz") || n.endsWith(".zip") || n.endsWith(".mhtml") || n.endsWith(".mht")
                || n.endsWith(".html") || n.endsWith(".htm") || n.endsWith(".xhtml") || n.endsWith(".txt") || n.endsWith(".md") || n.endsWith(".markdown");
    }

    private void scanTree(Uri tree, JSONArray out) throws Exception {
        java.util.ArrayList<String[]> stack = new java.util.ArrayList<String[]>();   // {docId, path}
        stack.add(new String[]{DocumentsContract.getTreeDocumentId(tree), ""});
        int guard = 0;
        while (!stack.isEmpty() && guard++ < 3000 && out.length() < 5000) {
            String[] cur = stack.remove(stack.size() - 1);
            Uri kids = DocumentsContract.buildChildDocumentsUriUsingTree(tree, cur[0]);
            try (Cursor c = getContentResolver().query(kids, new String[]{
                    DocumentsContract.Document.COLUMN_DOCUMENT_ID, DocumentsContract.Document.COLUMN_DISPLAY_NAME,
                    DocumentsContract.Document.COLUMN_MIME_TYPE, DocumentsContract.Document.COLUMN_SIZE}, null, null, null)) {
                if (c == null) continue;
                while (c.moveToNext()) {
                    String id = c.getString(0), name = c.getString(1), mime = c.getString(2);
                    if (name == null) continue;
                    if (DocumentsContract.Document.MIME_TYPE_DIR.equals(mime)) {
                        stack.add(new String[]{id, cur[1].isEmpty() ? name : cur[1] + " / " + name});
                    } else if (isBook(name)) {
                        JSONObject o = new JSONObject();
                        o.put("u", DocumentsContract.buildDocumentUriUsingTree(tree, id).toString());
                        o.put("n", name);
                        o.put("s", c.isNull(3) ? 0 : c.getLong(3));
                        o.put("r", cur[1]);
                        out.put(o);
                    }
                }
            }
        }
    }

    private static int natCmp(String a, String b) {
        int i = 0, k = 0;
        while (i < a.length() && k < b.length()) {
            char x = a.charAt(i), y = b.charAt(k);
            if (Character.isDigit(x) && Character.isDigit(y)) {
                int i2 = i, k2 = k;
                while (i2 < a.length() && Character.isDigit(a.charAt(i2))) i2++;
                while (k2 < b.length() && Character.isDigit(b.charAt(k2))) k2++;
                String s1 = a.substring(i, i2).replaceFirst("^0+(?=.)", ""), s2 = b.substring(k, k2).replaceFirst("^0+(?=.)", "");
                if (s1.length() != s2.length()) return s1.length() - s2.length();
                int c = s1.compareTo(s2);
                if (c != 0) return c;
                i = i2; k = k2;
            } else {
                int c = Character.toLowerCase(x) - Character.toLowerCase(y);
                if (c != 0) return c;
                i++; k++;
            }
        }
        return (a.length() - i) - (b.length() - k);
    }

    private static boolean isImg(String n) {
        n = n.toLowerCase(java.util.Locale.ROOT);
        return n.endsWith(".jpg") || n.endsWith(".jpeg") || n.endsWith(".png") || n.endsWith(".webp") || n.endsWith(".gif");
    }

    private String encodeCover(Bitmap src) {
        if (src == null) return "";
        int w = 160;
        Bitmap b = src;
        if (src.getWidth() > w) b = Bitmap.createScaledBitmap(src, w, Math.max(1, src.getHeight() * w / src.getWidth()), true);
        ByteArrayOutputStream o = new ByteArrayOutputStream();
        b.compress(Bitmap.CompressFormat.JPEG, 68, o);
        return "data:image/jpeg;base64," + Base64.encodeToString(o.toByteArray(), Base64.NO_WRAP);
    }

    private Bitmap decodeBytes(byte[] by) {
        BitmapFactory.Options op = new BitmapFactory.Options();
        op.inJustDecodeBounds = true;
        BitmapFactory.decodeByteArray(by, 0, by.length, op);
        int s = 1;
        while (op.outWidth / (s * 2) >= 320) s *= 2;
        op = new BitmapFactory.Options();
        op.inSampleSize = s;
        return BitmapFactory.decodeByteArray(by, 0, by.length, op);
    }

    private String makeCover(Uri uri, String name) throws Exception {
        String n = name.toLowerCase(java.util.Locale.ROOT);
        if (n.endsWith(".pdf")) {
            ParcelFileDescriptor fd = getContentResolver().openFileDescriptor(uri, "r");
            if (fd == null) return "";
            try {
                PdfRenderer r = new PdfRenderer(fd);
                try {
                    if (r.getPageCount() < 1) return "";
                    PdfRenderer.Page pg = r.openPage(0);
                    int w = 320, h = Math.max(1, Math.round(w * (float) pg.getHeight() / pg.getWidth()));
                    Bitmap bm = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888);
                    bm.eraseColor(Color.WHITE);
                    pg.render(bm, null, null, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY);
                    pg.close();
                    return encodeCover(bm);
                } finally { r.close(); }
            } finally { try { fd.close(); } catch (Exception ignored) { } }
        }
        if (n.endsWith(".epub") || n.endsWith(".cbz") || n.endsWith(".zip")) {
            boolean epub = n.endsWith(".epub");
            String pick = null;
            InputStream in = getContentResolver().openInputStream(uri);
            if (in == null) return "";
            try {
                ZipInputStream z = new ZipInputStream(new java.io.BufferedInputStream(in));
                ZipEntry e;
                String firstCover = null;
                while ((e = z.getNextEntry()) != null) {
                    String en = e.getName();
                    if (e.isDirectory() || !isImg(en) || en.contains("__MACOSX") || en.startsWith(".")) continue;
                    if (epub && en.toLowerCase(java.util.Locale.ROOT).contains("cover")) { if (firstCover == null || natCmp(en, firstCover) < 0) firstCover = en; }
                    if (pick == null || natCmp(en, pick) < 0) pick = en;
                }
                if (epub && firstCover != null) pick = firstCover;
            } finally { try { in.close(); } catch (Exception ignored) { } }
            if (pick == null) return "";
            in = getContentResolver().openInputStream(uri);
            if (in == null) return "";
            try {
                ZipInputStream z = new ZipInputStream(new java.io.BufferedInputStream(in));
                ZipEntry e;
                while ((e = z.getNextEntry()) != null) {
                    if (!pick.equals(e.getName())) continue;
                    ByteArrayOutputStream o = new ByteArrayOutputStream();
                    byte[] buf = new byte[16384];
                    int k, tot = 0;
                    while ((k = z.read(buf)) > 0) { o.write(buf, 0, k); tot += k; if (tot > 12 * 1024 * 1024) return ""; }
                    return encodeCover(decodeBytes(o.toByteArray()));
                }
            } finally { try { in.close(); } catch (Exception ignored) { } }
        }
        return "";
    }

    private void jsLibChanged() {
        runOnUiThread(new Runnable() {
            @Override
            public void run() { web.evaluateJavascript("window.libChanged && libChanged()", null); }
        });
    }

    private WebResourceResponse empty(int code) {
        return new WebResourceResponse("text/plain", "utf-8", code, code == 404 ? "Not Found" : "Blocked",
                null, new ByteArrayInputStream(new byte[0]));
    }

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        prefs = getSharedPreferences("riwayat", MODE_PRIVATE);
        web = new WebView(this) {
            // Sembunyikan menu seleksi bawaan Android; menu seleksi dibuat di dalam halaman.
            private ActionMode.Callback quiet(final ActionMode.Callback cb) {
                return new ActionMode.Callback2() {
                    @Override public boolean onCreateActionMode(ActionMode m, Menu menu) { boolean r = cb.onCreateActionMode(m, menu); menu.clear(); return r; }
                    @Override public boolean onPrepareActionMode(ActionMode m, Menu menu) { boolean r = cb.onPrepareActionMode(m, menu); menu.clear(); return r; }
                    @Override public boolean onActionItemClicked(ActionMode m, MenuItem item) { return cb.onActionItemClicked(m, item); }
                    @Override public void onDestroyActionMode(ActionMode m) { cb.onDestroyActionMode(m); }
                    @Override public void onGetContentRect(ActionMode m, View v, android.graphics.Rect outRect) {
                        if (cb instanceof ActionMode.Callback2) ((ActionMode.Callback2) cb).onGetContentRect(m, v, outRect);
                        else super.onGetContentRect(m, v, outRect);
                    }
                };
            }
            @Override public ActionMode startActionMode(ActionMode.Callback cb) { return super.startActionMode(quiet(cb)); }
            @Override public ActionMode startActionMode(ActionMode.Callback cb, int type) { return super.startActionMode(quiet(cb), type); }
        };
        setContentView(web);

        WebSettings s = web.getSettings();
        s.setJavaScriptEnabled(true);
        s.setDomStorageEnabled(true);
        s.setAllowFileAccess(false);
        web.addJavascriptInterface(new Bridge(), "Android");

        web.setWebViewClient(new WebViewClient() {
            @Override
            public WebResourceResponse shouldInterceptRequest(WebView view, WebResourceRequest request) {
                Uri u = request.getUrl();
                if (!HOST.equals(u.getHost())) return empty(403); // tidak ada akses internet
                String path = u.getPath();
                try {
                    if ("/index.html".equals(path) || "/".equals(path)) {
                        return new WebResourceResponse("text/html", "utf-8", getAssets().open("index.html"));
                    }
                    if (path != null && path.startsWith("/pdfjs/") && !path.contains("..")) {
                        return new WebResourceResponse(mimeFor(path), null, getAssets().open(path.substring(1)));
                    }
                    if ("/shared".equals(path) && sharedUri != null) {
                        InputStream in = getContentResolver().openInputStream(sharedUri);
                        return new WebResourceResponse("application/octet-stream", null, in);
                    }
                } catch (Exception e) {
                    return empty(404);
                }
                return empty(404);
            }

            @Override
            public boolean shouldOverrideUrlLoading(WebView view, WebResourceRequest request) {
                return true;
            }

            @Override
            public void onPageFinished(WebView view, String url) {
                pageReady = true;
                if (pendingUri != null) {
                    Uri x = pendingUri;
                    pendingUri = null;
                    openUri(x);
                } else if (!resumed) {
                    autoResume();
                }
                resumed = true;
            }
        });

        web.setWebChromeClient(new WebChromeClient() {
            @Override
            public boolean onShowFileChooser(WebView view, ValueCallback<Uri[]> callback,
                                             FileChooserParams params) {
                if (chooserCallback != null) chooserCallback.onReceiveValue(null);
                chooserCallback = callback;
                pickFont = false;
                try {
                    String[] acc = params.getAcceptTypes();
                    if (acc != null) for (String t : acc) {
                        if (t != null && (t.contains("ttf") || t.contains("otf") || t.contains("woff") || t.contains("font"))) pickFont = true;
                    }
                } catch (Exception ignored) { }
                // OPEN_DOCUMENT: izin baca file bisa disimpan, jadi riwayat bisa dibuka lagi
                Intent i = new Intent(Intent.ACTION_OPEN_DOCUMENT);
                i.addCategory(Intent.CATEGORY_OPENABLE);
                i.setType("*/*");
                i.putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true);
                i.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION);
                try {
                    startActivityForResult(i, REQ_PICK);
                } catch (Exception e) {
                    chooserCallback = null;
                    callback.onReceiveValue(null);
                    return false;
                }
                return true;
            }
        });

        web.loadUrl("https://" + HOST + "/index.html");
        handleIntent(getIntent());
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        handleIntent(intent);
    }

    private void handleIntent(Intent intent) {
        if (intent == null || !Intent.ACTION_VIEW.equals(intent.getAction())) return;
        Uri u = intent.getData();
        if (u == null) return;
        if (pageReady) openUri(u); else pendingUri = u;
    }

    private void openUri(Uri uri) {
        try { getContentResolver().takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION); }
        catch (Exception ignored) { }
        sharedUri = uri;
        String name = displayName(uri);
        lastUri = uri; lastName = name;
        web.evaluateJavascript("openShared(" + JSONObject.quote(name) + ")", null);
    }

    private void applyReadingMode() {
        if (reading) {
            getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
            getWindow().getDecorView().setSystemUiVisibility(
                    View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
                            | View.SYSTEM_UI_FLAG_FULLSCREEN
                            | View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
                            | View.SYSTEM_UI_FLAG_LAYOUT_STABLE
                            | View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION
                            | View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN);
        } else {
            getWindow().clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
            getWindow().getDecorView().setSystemUiVisibility(View.SYSTEM_UI_FLAG_VISIBLE);
        }
    }

    @Override
    protected void onPause() {
        super.onPause();
        if (web != null) web.evaluateJavascript("window.flushProgress && flushProgress()", null);
    }

    @Override
    public void onWindowFocusChanged(boolean hasFocus) {
        super.onWindowFocusChanged(hasFocus);
        if (hasFocus) applyReadingMode();
    }

    @Override
    public boolean onKeyDown(int keyCode, KeyEvent event) {
        if (reading && (keyCode == KeyEvent.KEYCODE_VOLUME_DOWN || keyCode == KeyEvent.KEYCODE_VOLUME_UP)) {
            web.evaluateJavascript("volKey(" + (keyCode == KeyEvent.KEYCODE_VOLUME_DOWN ? 1 : -1) + ")", null);
            return true;
        }
        return super.onKeyDown(keyCode, event);
    }

    @Override
    public boolean onKeyUp(int keyCode, KeyEvent event) {
        if (reading && (keyCode == KeyEvent.KEYCODE_VOLUME_DOWN || keyCode == KeyEvent.KEYCODE_VOLUME_UP)) {
            return true;
        }
        return super.onKeyUp(keyCode, event);
    }

    @Override
    public void onBackPressed() {
        if (reading) {
            web.evaluateJavascript("handleBack()", null);
        } else {
            super.onBackPressed();
        }
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode == REQ_SAVE) {
            boolean ok = false;
            if (resultCode == RESULT_OK && data != null && data.getData() != null) {
                try {
                    OutputStream o = getContentResolver().openOutputStream(data.getData(), "wt");
                    if (o != null) { saveOut = new BufferedOutputStream(o, 1 << 16); ok = true; }
                } catch (Exception ignored) { }
            }
            jsSaveReady(ok);
            return;
        }
        if (requestCode == REQ_BOOKS) {
            if (resultCode == RESULT_OK && data != null) {
                java.util.ArrayList<Uri> us = new java.util.ArrayList<Uri>();
                if (data.getClipData() != null) for (int i = 0; i < data.getClipData().getItemCount(); i++) us.add(data.getClipData().getItemAt(i).getUri());
                else if (data.getData() != null) us.add(data.getData());
                JSONArray a = loadArr("lib");
                for (Uri u : us) {
                    try { getContentResolver().takePersistableUriPermission(u, Intent.FLAG_GRANT_READ_URI_PERMISSION); } catch (Exception ignored) { }
                    try {
                        if (hasUri(a, u.toString())) continue;
                        JSONObject o = new JSONObject();
                        o.put("u", u.toString()); o.put("n", displayName(u)); o.put("s", sizeOf(u));
                        a.put(o);
                    } catch (Exception ignored) { }
                }
                prefs.edit().putString("lib", a.toString()).apply();
                jsLibChanged();
            }
            return;
        }
        if (requestCode == REQ_TREE) {
            if (resultCode == RESULT_OK && data != null && data.getData() != null) {
                Uri t = data.getData();
                try { getContentResolver().takePersistableUriPermission(t, Intent.FLAG_GRANT_READ_URI_PERMISSION); } catch (Exception ignored) { }
                try {
                    JSONArray a = loadArr("folders");
                    if (!hasUri(a, t.toString())) {
                        String name = "Folder";
                        try { name = displayName(DocumentsContract.buildDocumentUriUsingTree(t, DocumentsContract.getTreeDocumentId(t))); } catch (Exception ignored) { }
                        JSONObject o = new JSONObject();
                        o.put("u", t.toString()); o.put("n", name);
                        a.put(o);
                        prefs.edit().putString("folders", a.toString()).apply();
                    }
                } catch (Exception ignored) { }
                jsLibChanged();
            }
            return;
        }
        if (requestCode == REQ_PICK && chooserCallback != null) {
            Uri[] r = WebChromeClient.FileChooserParams.parseResult(resultCode, data);
            if (r != null) {
                for (Uri u : r) {
                    try { getContentResolver().takePersistableUriPermission(u, Intent.FLAG_GRANT_READ_URI_PERMISSION); }
                    catch (Exception ignored) { }
                }
            }
            if (!pickFont) {   // font tidak boleh menimpa file komik yang sedang dibaca
                if (r != null && r.length == 1) { lastUri = r[0]; lastName = displayName(r[0]); }
                else { lastUri = null; lastName = null; }
            }
            pickFont = false;
            chooserCallback.onReceiveValue(r);
            chooserCallback = null;
        }
    }
}
