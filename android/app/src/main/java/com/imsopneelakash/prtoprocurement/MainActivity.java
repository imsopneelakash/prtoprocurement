package com.imsopneelakash.prtoprocurement;

import android.app.Activity;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Rect;
import android.app.DownloadManager;
import android.content.ContentValues;
import android.content.Intent;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Environment;
import android.print.PrintAttributes;
import android.print.PrintDocumentAdapter;
import android.print.PrintManager;
import android.provider.MediaStore;
import android.util.Base64;
import android.webkit.CookieManager;
import android.webkit.DownloadListener;
import android.webkit.JavascriptInterface;
import android.webkit.URLUtil;
import android.webkit.ValueCallback;
import android.webkit.WebChromeClient;
import android.webkit.WebResourceRequest;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.Toast;

import com.google.mlkit.vision.common.InputImage;
import com.google.mlkit.vision.text.Text;
import com.google.mlkit.vision.text.TextRecognition;
import com.google.mlkit.vision.text.TextRecognizer;
import com.google.mlkit.vision.text.latin.TextRecognizerOptions;

import java.io.File;
import java.io.FileOutputStream;
import java.io.OutputStream;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * PR to Procurement — Android wrapper.
 *
 * Loads the live web system (GitHub Pages) so every web upgrade reaches
 * the app immediately without reinstalling. Login session persists via
 * DOM storage + cookies (Supabase). File upload (department PR PDF /
 * photo), CSV download and form printing are bridged to Android.
 * No AndroidX dependency.
 */
public class MainActivity extends Activity {

    private static final String APP_URL = "https://imsopneelakash.github.io/prtoprocurement/";
    private static final int FILE_CHOOSER_REQUEST = 1001;

    private WebView webView;
    private ValueCallback<Uri[]> filePathCallback;
    private PrintDocumentAdapter printAdapter;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);

        webView = new WebView(this);
        setContentView(webView);

        WebSettings settings = webView.getSettings();
        settings.setJavaScriptEnabled(true);
        settings.setDomStorageEnabled(true);
        settings.setDatabaseEnabled(true);
        settings.setAllowFileAccess(true);
        settings.setAllowContentAccess(true);
        settings.setLoadWithOverviewMode(true);
        settings.setUseWideViewPort(true);
        settings.setSupportZoom(true);
        settings.setBuiltInZoomControls(true);
        settings.setDisplayZoomControls(false);
        settings.setMediaPlaybackRequiresUserGesture(false);
        settings.setCacheMode(WebSettings.LOAD_DEFAULT);

        CookieManager.getInstance().setAcceptCookie(true);
        CookieManager.getInstance().setAcceptThirdPartyCookies(webView, true);

        webView.addJavascriptInterface(new AndroidBridge(), "AndroidBridge");

        webView.setWebViewClient(new WebViewClient() {
            @Override
            public boolean shouldOverrideUrlLoading(WebView view, WebResourceRequest request) {
                Uri url = request.getUrl();
                String host = url.getHost() == null ? "" : url.getHost();
                if (host.equals("imsopneelakash.github.io") || host.endsWith(".supabase.co")) {
                    return false; // stay inside the app
                }
                try {
                    startActivity(new Intent(Intent.ACTION_VIEW, url));
                } catch (Exception ignored) {
                }
                return true;
            }

            @Override
            public void onPageFinished(WebView view, String url) {
                super.onPageFinished(view, url);
                injectBridges(view);
            }
        });

        webView.setWebChromeClient(new WebChromeClient() {
            @Override
            public boolean onShowFileChooser(WebView view, ValueCallback<Uri[]> callback,
                                             FileChooserParams params) {
                if (filePathCallback != null) {
                    filePathCallback.onReceiveValue(null);
                }
                filePathCallback = callback;
                Intent intent = params.createIntent();
                // Department PR upload: PDF or photo. Master upload: Excel/CSV.
                intent.putExtra(Intent.EXTRA_MIME_TYPES, new String[]{
                        "application/pdf",
                        "image/jpeg",
                        "image/png",
                        "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet",
                        "application/vnd.ms-excel",
                        "text/csv",
                        "*/*"
                });
                try {
                    startActivityForResult(intent, FILE_CHOOSER_REQUEST);
                } catch (Exception e) {
                    filePathCallback = null;
                    Toast.makeText(MainActivity.this,
                            "No file picker available on this phone.", Toast.LENGTH_LONG).show();
                    return false;
                }
                return true;
            }
        });

        webView.setDownloadListener(new DownloadListener() {
            @Override
            public void onDownloadStart(String url, String userAgent, String contentDisposition,
                                        String mimeType, long contentLength) {
                String filename = URLUtil.guessFileName(url, contentDisposition, mimeType);
                if (url.startsWith("blob:") || url.startsWith("data:")) {
                    // Read the blob/data inside the page and hand it to the bridge.
                    String js = "window.__prDownload && window.__prDownload("
                            + jsString(url) + "," + jsString(filename) + ","
                            + jsString(mimeType == null ? "application/octet-stream" : mimeType) + ");";
                    webView.evaluateJavascript(js, null);
                    return;
                }
                try {
                    DownloadManager.Request request = new DownloadManager.Request(Uri.parse(url));
                    request.setMimeType(mimeType);
                    request.addRequestHeader("User-Agent", userAgent);
                    request.setNotificationVisibility(
                            DownloadManager.Request.VISIBILITY_VISIBLE_NOTIFY_COMPLETED);
                    request.setDestinationInExternalPublicDir(
                            Environment.DIRECTORY_DOWNLOADS, filename);
                    DownloadManager manager =
                            (DownloadManager) getSystemService(DOWNLOAD_SERVICE);
                    if (manager != null) {
                        manager.enqueue(request);
                        Toast.makeText(MainActivity.this,
                                "Downloading " + filename, Toast.LENGTH_SHORT).show();
                    }
                } catch (Exception e) {
                    Toast.makeText(MainActivity.this,
                            "Download failed: " + e.getMessage(), Toast.LENGTH_LONG).show();
                }
            }
        });

        if (savedInstanceState != null) {
            webView.restoreState(savedInstanceState);
        } else {
            // Drop the HTTP cache on each cold start so a web upgrade is
            // never masked by a stale cached page. Cookies and DOM
            // storage (the Supabase login session) are untouched.
            webView.clearCache(true);
            webView.loadUrl(APP_URL);
        }
    }

    /** JS helpers: window.print bridge + blob download capture. */
    private void injectBridges(WebView view) {
        String js = "(function(){"
                + "if(window.__prBridgeReady)return;window.__prBridgeReady=true;"
                + "window.print=function(){try{AndroidBridge.printPage();}catch(e){}};"
                + "var blobs={};var origCreate=URL.createObjectURL.bind(URL);"
                + "URL.createObjectURL=function(o){var u=origCreate(o);"
                + "try{if(o instanceof Blob)blobs[u]=o;}catch(e){}return u;};"
                + "window.__prDownload=function(url,filename,mime){"
                + "function send(blob){var r=new FileReader();"
                + "r.onloadend=function(){var s=String(r.result||'');"
                + "var b64=s.indexOf(',')>=0?s.split(',')[1]:s;"
                + "AndroidBridge.saveBase64File(filename,blob.type||mime,b64);};"
                + "r.readAsDataURL(blob);}"
                + "if(blobs[url]){send(blobs[url]);return;}"
                + "fetch(url).then(function(res){return res.blob();}).then(send)"
                + ".catch(function(){AndroidBridge.downloadFailed(filename);});};"
                + "})();";
        view.evaluateJavascript(js, null);
    }

    private static String jsString(String value) {
        if (value == null) return "''";
        return "'" + value.replace("\\", "\\\\").replace("'", "\\'")
                .replace("\n", "\\n").replace("\r", "\\r")
                .replace("\t", " ") + "'";
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode == FILE_CHOOSER_REQUEST) {
            Uri[] results = null;
            if (resultCode == Activity.RESULT_OK && data != null) {
                if (data.getClipData() != null) {
                    int count = data.getClipData().getItemCount();
                    results = new Uri[count];
                    for (int i = 0; i < count; i++) {
                        results[i] = data.getClipData().getItemAt(i).getUri();
                    }
                } else if (data.getData() != null) {
                    results = new Uri[]{data.getData()};
                }
            }
            if (filePathCallback != null) {
                filePathCallback.onReceiveValue(results);
                filePathCallback = null;
            }
        }
    }

    @Override
    public void onBackPressed() {
        // 1) Close the mobile side drawer if it is open.
        webView.evaluateJavascript(
                "(window.__closeDrawerIfOpen && window.__closeDrawerIfOpen()) ? 'closed' : 'open'",
                value -> {
                    if (value != null && value.contains("closed")) {
                        return;
                    }
                    // 2) Otherwise go back in page history, else exit.
                    if (webView.canGoBack()) {
                        webView.goBack();
                    } else {
                        finish();
                    }
                });
    }

    @Override
    protected void onSaveInstanceState(Bundle outState) {
        super.onSaveInstanceState(outState);
        webView.saveState(outState);
    }

    @Override
    protected void onDestroy() {
        if (webView != null) {
            webView.destroy();
        }
        super.onDestroy();
    }

    public class AndroidBridge {

        @JavascriptInterface
        public void printPage() {
            runOnUiThread(() -> {
                PrintManager printManager =
                        (PrintManager) getSystemService(PRINT_SERVICE);
                if (printManager == null) {
                    Toast.makeText(MainActivity.this,
                            "Printing is not available on this phone.",
                            Toast.LENGTH_LONG).show();
                    return;
                }
                printAdapter = webView.createPrintDocumentAdapter("PR to Procurement");
                printManager.print("PR to Procurement", printAdapter,
                        new PrintAttributes.Builder()
                                .setMediaSize(PrintAttributes.MediaSize.ISO_A4)
                                .build());
            });
        }

        @JavascriptInterface
        public void saveBase64File(final String filename, final String mimeType,
                                   final String base64) {
            runOnUiThread(() -> {
                try {
                    byte[] bytes = Base64.decode(base64, Base64.DEFAULT);
                    String safeName = (filename == null || filename.trim().isEmpty())
                            ? "download.csv" : filename.replaceAll("[\\\\/:*?\"<>|]", "_");
                    saveToDownloads(safeName,
                            mimeType == null ? "application/octet-stream" : mimeType, bytes);
                    Toast.makeText(MainActivity.this,
                            "Saved to Downloads: " + safeName, Toast.LENGTH_LONG).show();
                } catch (Exception e) {
                    Toast.makeText(MainActivity.this,
                            "Save failed: " + e.getMessage(), Toast.LENGTH_LONG).show();
                }
            });
        }

        @JavascriptInterface
        public void downloadFailed(final String filename) {
            runOnUiThread(() -> Toast.makeText(MainActivity.this,
                    "Download failed: " + filename, Toast.LENGTH_LONG).show());
        }
    }


        /**
         * Native offline OCR (ML Kit, model bundled in the APK).
         * The web page sends the photo as JPEG base64; recognized text is
         * returned via window.__ocrResult(id, text), errors via
         * window.__ocrError(id, message). Lines are regrouped into table
         * rows by vertical position so the web parser sees
         * "name qty UoM date" on one line.
         */
        @JavascriptInterface
        public void ocrImage(final String base64, final String callbackId) {
            new Thread(() -> {
                try {
                    byte[] bytes = Base64.decode(base64, Base64.DEFAULT);
                    BitmapFactory.Options bounds = new BitmapFactory.Options();
                    bounds.inJustDecodeBounds = true;
                    BitmapFactory.decodeByteArray(bytes, 0, bytes.length, bounds);
                    int sample = 1;
                    while (Math.max(bounds.outWidth, bounds.outHeight) / (sample * 2) >= 1600) {
                        sample *= 2;
                    }
                    BitmapFactory.Options opts = new BitmapFactory.Options();
                    opts.inSampleSize = sample;
                    Bitmap bitmap = BitmapFactory.decodeByteArray(bytes, 0, bytes.length, opts);
                    if (bitmap == null) {
                        throw new Exception("Could not decode the photo image.");
                    }
                    TextRecognizer recognizer = TextRecognition.getClient(
                            TextRecognizerOptions.DEFAULT_OPTIONS);
                    recognizer.process(InputImage.fromBitmap(bitmap, 0))
                            .addOnSuccessListener(result -> {
                                String text = rowsFromText(result);
                                recognizer.close();
                                deliverOcr(callbackId, text, null);
                            })
                            .addOnFailureListener(e -> {
                                recognizer.close();
                                deliverOcr(callbackId, null,
                                        "Phone OCR failed: " + e.getMessage());
                            });
                } catch (Exception e) {
                    deliverOcr(callbackId, null, "Phone OCR failed: " + e.getMessage());
                }
            }).start();
        }

        private void deliverOcr(final String callbackId, final String text,
                                final String error) {
            runOnUiThread(() -> {
                String js = (error == null)
                        ? "window.__ocrResult && window.__ocrResult("
                                + jsString(callbackId) + "," + jsString(text) + ");"
                        : "window.__ocrError && window.__ocrError("
                                + jsString(callbackId) + "," + jsString(error) + ");";
                webView.evaluateJavascript(js, null);
            });
        }

        /** Group recognized lines into rows by vertical overlap. */
        private String rowsFromText(Text result) {
            class Line {
                final String text; final Rect box;
                Line(String t, Rect b) { text = t; box = b; }
            }
            List<Line> lines = new ArrayList<>();
            for (Text.TextBlock block : result.getTextBlocks()) {
                for (Text.Line line : block.getLines()) {
                    Rect box = line.getBoundingBox();
                    if (box != null && !line.getText().trim().isEmpty()) {
                        lines.add(new Line(line.getText().trim(), box));
                    }
                }
            }
            if (lines.isEmpty()) return result.getText();
            Collections.sort(lines, (a, b) -> {
                int dy = a.box.centerY() - b.box.centerY();
                return dy != 0 ? dy : a.box.left - b.box.left;
            });
            StringBuilder out = new StringBuilder();
            List<Line> row = new ArrayList<>();
            int rowCenterY = Integer.MIN_VALUE;
            int rowHeight = 0;
            for (Line line : lines) {
                int tolerance = Math.max(8, (int) (Math.max(rowHeight, line.box.height()) * 0.6));
                if (!row.isEmpty() && Math.abs(line.box.centerY() - rowCenterY) > tolerance) {
                    Collections.sort(row, (a, b) -> a.box.left - b.box.left);
                    for (int i = 0; i < row.size(); i++) {
                        if (i > 0) out.append(' ');
                        out.append(row.get(i).text);
                    }
                    out.append('\n');
                    row.clear();
                    rowHeight = 0;
                }
                row.add(line);
                rowCenterY = line.box.centerY();
                rowHeight = Math.max(rowHeight, line.box.height());
            }
            Collections.sort(row, (a, b) -> a.box.left - b.box.left);
            for (int i = 0; i < row.size(); i++) {
                if (i > 0) out.append(' ');
                out.append(row.get(i).text);
            }
            return out.toString();
        }

    private void saveToDownloads(String filename, String mimeType, byte[] bytes)
            throws Exception {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            ContentValues values = new ContentValues();
            values.put(MediaStore.Downloads.DISPLAY_NAME, filename);
            values.put(MediaStore.Downloads.MIME_TYPE, mimeType);
            values.put(MediaStore.Downloads.RELATIVE_PATH,
                    Environment.DIRECTORY_DOWNLOADS + "/PRtoProcurement");
            Uri uri = getContentResolver().insert(
                    MediaStore.Downloads.EXTERNAL_CONTENT_URI, values);
            if (uri == null) throw new Exception("Could not create file in Downloads");
            try (OutputStream out = getContentResolver().openOutputStream(uri)) {
                if (out == null) throw new Exception("Could not open file for writing");
                out.write(bytes);
            }
        } else {
            File dir = new File(
                    Environment.getExternalStoragePublicDirectory(
                            Environment.DIRECTORY_DOWNLOADS), "PRtoProcurement");
            if (!dir.exists() && !dir.mkdirs()) {
                dir = getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS);
            }
            try (FileOutputStream out = new FileOutputStream(new File(dir, filename))) {
                out.write(bytes);
            }
        }
    }
}
