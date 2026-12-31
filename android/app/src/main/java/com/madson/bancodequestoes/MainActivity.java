package com.madson.bancodequestoes;

import android.Manifest;
import android.app.Activity;
import android.app.DownloadManager;
import android.content.ContentValues;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Environment;
import android.provider.MediaStore;
import android.util.Base64;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.webkit.CookieManager;
import android.webkit.DownloadListener;
import android.webkit.JavascriptInterface;
import android.webkit.URLUtil;
import android.webkit.ValueCallback;
import android.webkit.PermissionRequest;
import android.webkit.WebChromeClient;
import android.webkit.WebResourceError;
import android.webkit.WebResourceRequest;
import android.webkit.WebResourceResponse;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.Button;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.Toast;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.util.Map;

/**
 * Banco de Questões em APK: uma WebView em tela cheia abrindo o site
 * hospedado no GitHub Pages. O progresso fica no localStorage da WebView
 * (DOM storage ligado), o save pode ser baixado para Downloads e carregado
 * de volta pelo seletor de arquivos, igualzinho ao site no navegador.
 */
public class MainActivity extends Activity {

    private static final String SITE_URL = "https://madsonxp.github.io/banco-de-quest-es-/";
    private static final String SITE_HOST = "madsonxp.github.io";
    private static final String SITE_PATH = "/banco-de-quest-es-/";
    private static final String OFFLINE_PAGE_FILE = "pagina-offline.html";
    private static final int FILE_CHOOSER_REQUEST = 1001;
    private static final int STORAGE_PERMISSION_REQUEST = 1002;
    private static final int CAMERA_PERMISSION_REQUEST = 1003;

    private WebView webView;
    private LinearLayout errorLayout;
    private ValueCallback<Uri[]> filePathCallback;
    private boolean updating;
    private PermissionRequest pendingCameraRequest;
    // Serializa leitura/escrita da cópia offline (interceptação roda em
    // thread de fundo).
    private final Object offlinePageLock = new Object();

    // Download de blob: aguardando permissão de armazenamento (Android <= 9).
    private String pendingFilename;
    private byte[] pendingBytes;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);

        FrameLayout root = new FrameLayout(this);

        webView = new WebView(this);
        root.addView(webView, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT));


        errorLayout = buildErrorLayout();
        errorLayout.setVisibility(View.GONE);
        root.addView(errorLayout, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT));

        setContentView(root);
        configureWebView();

        if (savedInstanceState != null) {
            webView.restoreState(savedInstanceState);
        } else {
            webView.loadUrl(SITE_URL);
        }
    }

    private void configureWebView() {
        WebSettings settings = webView.getSettings();
        settings.setJavaScriptEnabled(true);
        // O progresso do app vive no localStorage: sem DOM storage ele some.
        settings.setDomStorageEnabled(true);
        settings.setDatabaseEnabled(true);
        // Cache HTTP normal para os recursos; a página em si abre offline
        // pela cópia guardada na interceptação do documento principal.
        settings.setCacheMode(WebSettings.LOAD_DEFAULT);
        settings.setLoadWithOverviewMode(true);
        settings.setUseWideViewPort(true);
        settings.setSupportZoom(false);
        settings.setMediaPlaybackRequiresUserGesture(false);
        settings.setMixedContentMode(WebSettings.MIXED_CONTENT_NEVER_ALLOW);

        CookieManager.getInstance().setAcceptCookie(true);
        CookieManager.getInstance().setAcceptThirdPartyCookies(webView, true);

        // Ponte para o download do save (blob:) chegar ao Android.
        webView.addJavascriptInterface(new SaveBridge(), "AndroidSave");

        webView.setWebViewClient(new WebViewClient() {
            @Override
            public WebResourceResponse shouldInterceptRequest(
                    WebView view, WebResourceRequest request) {
                // Só o documento principal: os demais recursos (questões,
                // versao-app.json) o próprio app já trata offline via
                // IndexedDB, e interceptá-los poderia quebrar o Atualizar.
                if (!isMainDocumentRequest(request)) {
                    return null;
                }
                return loadMainDocument(request);
            }

            @Override
            public boolean shouldOverrideUrlLoading(WebView view, WebResourceRequest request) {
                Uri url = request.getUrl();
                String scheme = url.getScheme();
                if ("http".equals(scheme) || "https".equals(scheme)) {
                    if (SITE_HOST.equals(url.getHost())) {
                        return false; // fica dentro do app
                    }
                    // Link para fora do site abre no navegador.
                    try {
                        startActivity(new Intent(Intent.ACTION_VIEW, url));
                    } catch (Exception ignored) {
                    }
                    return true;
                }
                return true;
            }

            @Override
            public void onPageFinished(WebView view, String url) {
                super.onPageFinished(view, url);
                injectBlobDownloadHook(view);
                if (updating) {
                    updating = false;
                    // Volta ao cache normal para abrir rápido nas próximas vezes.
                    view.getSettings().setCacheMode(WebSettings.LOAD_DEFAULT);
                    toast("Atualizado");
                }
            }

            @Override
            public void onReceivedError(WebView view, WebResourceRequest request,
                                        WebResourceError error) {
                super.onReceivedError(view, request, error);
                if (request.isForMainFrame()) {
                    showError();
                }
            }
        });

        webView.setWebChromeClient(new WebChromeClient() {
            @Override
            public void onPermissionRequest(PermissionRequest request) {
                // Correção por QR: a página pede a câmera (getUserMedia).
                boolean wantsVideo = false;
                for (String r : request.getResources()) {
                    if (PermissionRequest.RESOURCE_VIDEO_CAPTURE.equals(r)) wantsVideo = true;
                }
                if (!wantsVideo) { request.deny(); return; }
                if (checkSelfPermission(Manifest.permission.CAMERA)
                        == PackageManager.PERMISSION_GRANTED) {
                    request.grant(new String[]{PermissionRequest.RESOURCE_VIDEO_CAPTURE});
                } else {
                    pendingCameraRequest = request;
                    requestPermissions(new String[]{Manifest.permission.CAMERA},
                            CAMERA_PERMISSION_REQUEST);
                }
            }

            @Override
            public boolean onShowFileChooser(WebView view,
                                             ValueCallback<Uri[]> callback,
                                             FileChooserParams params) {
                // Botão "Carregar save": abre o seletor de arquivos do Android.
                if (filePathCallback != null) {
                    filePathCallback.onReceiveValue(null);
                }
                filePathCallback = callback;
                Intent intent = params.createIntent();
                try {
                    startActivityForResult(intent, FILE_CHOOSER_REQUEST);
                } catch (Exception e) {
                    filePathCallback = null;
                    Toast.makeText(MainActivity.this,
                            "Não foi possível abrir o seletor de arquivos.",
                            Toast.LENGTH_LONG).show();
                    return false;
                }
                return true;
            }
        });

        webView.setDownloadListener(new DownloadListener() {
            @Override
            public void onDownloadStart(String url, String userAgent,
                                        String contentDisposition, String mimeType,
                                        long contentLength) {
                if (url != null && url.startsWith("blob:")) {
                    // A WebView não baixa blob: sozinha; busca o conteúdo via JS.
                    fetchBlobAsBase64(url, "banco-de-questoes-save.json");
                    return;
                }
                String filename = URLUtil.guessFileName(url, contentDisposition, mimeType);
                try {
                    DownloadManager.Request request =
                            new DownloadManager.Request(Uri.parse(url));
                    request.setMimeType(mimeType);
                    request.setNotificationVisibility(
                            DownloadManager.Request.VISIBILITY_VISIBLE_NOTIFY_COMPLETED);
                    request.setDestinationInExternalPublicDir(
                            Environment.DIRECTORY_DOWNLOADS, filename);
                    DownloadManager manager =
                            (DownloadManager) getSystemService(DOWNLOAD_SERVICE);
                    if (manager != null) {
                        manager.enqueue(request);
                        toast("Baixando " + filename + " para Downloads…");
                    }
                } catch (Exception e) {
                    toast("Não foi possível baixar o arquivo.");
                }
            }
        });
    }

    private boolean isMainDocumentRequest(WebResourceRequest request) {
        if (request == null || !request.isForMainFrame()) {
            return false;
        }
        if (!"GET".equalsIgnoreCase(request.getMethod())) {
            return false;
        }
        Uri url = request.getUrl();
        if (url == null || !"https".equals(url.getScheme())
                || !SITE_HOST.equals(url.getHost())) {
            return false;
        }
        String path = url.getPath();
        return SITE_PATH.equals(path) || (SITE_PATH + "index.html").equals(path);
    }

    /**
     * Documento principal com cópia offline: online, baixa a página da
     * rede, guarda uma cópia no armazenamento interno do app e serve essa
     * resposta; sem rede, serve a cópia guardada. A URL continua sendo a
     * do site (mesma origem), então localStorage/IndexedDB — progresso e
     * questões — são os mesmos de sempre. Sem cópia e sem rede, retorna
     * null e o fluxo normal mostra a tela de erro existente.
     * Roda em thread de fundo: nada de UI aqui.
     */
    private WebResourceResponse loadMainDocument(WebResourceRequest request) {
        byte[] fresh = downloadMainDocument(request);
        if (fresh != null && fresh.length > 0) {
            saveOfflinePage(fresh);
            return htmlResponse(fresh);
        }
        byte[] saved = readOfflinePage();
        if (saved != null && saved.length > 0) {
            return htmlResponse(saved);
        }
        return null;
    }

    private byte[] downloadMainDocument(WebResourceRequest request) {
        HttpURLConnection connection = null;
        try {
            URL url = new URL(request.getUrl().toString());
            connection = (HttpURLConnection) url.openConnection();
            connection.setConnectTimeout(8000);
            connection.setReadTimeout(8000);
            connection.setInstanceFollowRedirects(true);
            connection.setRequestProperty("Accept", "text/html");
            Map<String, String> headers = request.getRequestHeaders();
            if (headers != null) {
                String userAgent = headers.get("User-Agent");
                if (userAgent != null && !userAgent.isEmpty()) {
                    connection.setRequestProperty("User-Agent", userAgent);
                }
            }
            if (connection.getResponseCode() != HttpURLConnection.HTTP_OK) {
                return null;
            }
            try (InputStream in = connection.getInputStream()) {
                return readAllBytes(in);
            }
        } catch (Exception e) {
            // Sem rede ou erro de leitura: quem chama cai para a cópia.
            return null;
        } finally {
            if (connection != null) {
                connection.disconnect();
            }
        }
    }

    private void saveOfflinePage(byte[] bytes) {
        synchronized (offlinePageLock) {
            File target = new File(getFilesDir(), OFFLINE_PAGE_FILE);
            File temp = new File(getFilesDir(), OFFLINE_PAGE_FILE + ".tmp");
            try (FileOutputStream out = new FileOutputStream(temp)) {
                out.write(bytes);
            } catch (Exception e) {
                temp.delete();
                return;
            }
            // Troca atômica: nunca fica uma cópia pela metade se o app
            // fechar no meio da gravação.
            if (!temp.renameTo(target)) {
                temp.delete();
            }
        }
    }

    private byte[] readOfflinePage() {
        synchronized (offlinePageLock) {
            File file = new File(getFilesDir(), OFFLINE_PAGE_FILE);
            if (!file.isFile() || file.length() == 0) {
                return null;
            }
            try (InputStream in = new FileInputStream(file)) {
                return readAllBytes(in);
            } catch (Exception e) {
                return null;
            }
        }
    }

    private byte[] readAllBytes(InputStream in) throws java.io.IOException {
        ByteArrayOutputStream buffer = new ByteArrayOutputStream();
        byte[] chunk = new byte[16384];
        int read;
        while ((read = in.read(chunk)) != -1) {
            buffer.write(chunk, 0, read);
        }
        return buffer.toByteArray();
    }

    private WebResourceResponse htmlResponse(byte[] bytes) {
        return new WebResourceResponse(
                "text/html", "UTF-8", new ByteArrayInputStream(bytes));
    }

    /**
     * Intercepta cliques em links de download blob: (é assim que o botão
     * Salvar gera o banco-de-questoes-save.json) e entrega o conteúdo ao
     * Android pela ponte, para gravar em Downloads.
     */
    private void injectBlobDownloadHook(WebView view) {
        String script =
                "(function(){"
                + "if(window.__bqDownloadHook)return;"
                + "window.__bqDownloadHook=true;"
                + "document.addEventListener('click',function(e){"
                + "var a=e.target.closest?e.target.closest('a[download]'):null;"
                + "if(!a||!a.href||a.href.indexOf('blob:')!==0)return;"
                + "e.preventDefault();"
                + "var name=a.getAttribute('download')||'banco-de-questoes-save.json';"
                + "fetch(a.href).then(function(r){return r.blob();})"
                + ".then(function(b){var reader=new FileReader();"
                + "reader.onloadend=function(){"
                + "var data=String(reader.result);"
                + "var base64=data.substring(data.indexOf(',')+1);"
                + "AndroidSave.saveBase64(name,base64);};"
                + "reader.readAsDataURL(b);})"
                + ".catch(function(){AndroidSave.saveFailed();});"
                + "},true);"
                + "})();";
        view.evaluateJavascript(script, null);
    }

    private void fetchBlobAsBase64(String blobUrl, String filename) {
        String script =
                "(function(){"
                + "fetch('" + blobUrl + "').then(function(r){return r.blob();})"
                + ".then(function(b){var reader=new FileReader();"
                + "reader.onloadend=function(){"
                + "var data=String(reader.result);"
                + "var base64=data.substring(data.indexOf(',')+1);"
                + "AndroidSave.saveBase64('" + filename + "',base64);};"
                + "reader.readAsDataURL(b);})"
                + ".catch(function(){AndroidSave.saveFailed();});"
                + "})();";
        webView.evaluateJavascript(script, null);
    }

    /** Ponte chamada pelo JavaScript da página. */
    private class SaveBridge {
        @JavascriptInterface
        public void saveBase64(String filename, String base64) {
            final String safeName = sanitizeFilename(filename);
            final byte[] bytes;
            try {
                bytes = Base64.decode(base64, Base64.DEFAULT);
            } catch (Exception e) {
                runOnUiThread(() -> toast("Não foi possível salvar o arquivo."));
                return;
            }
            runOnUiThread(() -> writeToDownloads(safeName, bytes));
        }

        @JavascriptInterface
        public int versaoApp() {
            return 5;
        }

        @JavascriptInterface
        public void atualizar() {
            runOnUiThread(() -> updateApp());
        }

        @JavascriptInterface
        public void saveFailed() {
            runOnUiThread(() -> toast("Não foi possível salvar o arquivo."));
        }
    }

    private String sanitizeFilename(String filename) {
        if (filename == null || filename.trim().isEmpty()) {
            return "banco-de-questoes-save.json";
        }
        String name = filename.replaceAll("[\\\\/:*?\"<>|]", "_").trim();
        return name.isEmpty() ? "banco-de-questoes-save.json" : name;
    }

    private void writeToDownloads(String filename, byte[] bytes) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            // Android 10+: grava em Downloads via MediaStore, sem permissão,
            // e o arquivo sobrevive a desinstalar o app.
            try {
                // Sobrescreve o save anterior em vez de acumular cópias (1), (2)...
                try {
                    getContentResolver().delete(
                            MediaStore.Downloads.EXTERNAL_CONTENT_URI,
                            MediaStore.Downloads.DISPLAY_NAME + "=?",
                            new String[]{filename});
                } catch (Exception ignored) {
                    // Se não der para apagar o antigo, grava mesmo assim.
                }
                ContentValues values = new ContentValues();
                values.put(MediaStore.Downloads.DISPLAY_NAME, filename);
                // MIME pela extensão: com application/json fixo o Android
                // renomeava lista.pdf para lista.pdf.json.
                String lower = filename.toLowerCase(java.util.Locale.ROOT);
                String mime = lower.endsWith(".pdf") ? "application/pdf"
                        : lower.endsWith(".html") ? "text/html"
                        : "application/json";
                values.put(MediaStore.Downloads.MIME_TYPE, mime);
                values.put(MediaStore.Downloads.RELATIVE_PATH,
                        Environment.DIRECTORY_DOWNLOADS);
                Uri uri = getContentResolver().insert(
                        MediaStore.Downloads.EXTERNAL_CONTENT_URI, values);
                if (uri == null) {
                    throw new IllegalStateException("insert retornou null");
                }
                try (OutputStream out = getContentResolver().openOutputStream(uri)) {
                    if (out == null) {
                        throw new IllegalStateException("sem stream de saída");
                    }
                    out.write(bytes);
                }
                toast("Save gravado em Downloads: " + filename);
            } catch (Exception e) {
                toast("Não foi possível gravar em Downloads.");
            }
            return;
        }

        // Android 9 ou mais antigo: precisa da permissão de armazenamento.
        if (checkSelfPermission(Manifest.permission.WRITE_EXTERNAL_STORAGE)
                != PackageManager.PERMISSION_GRANTED) {
            pendingFilename = filename;
            pendingBytes = bytes;
            requestPermissions(
                    new String[]{Manifest.permission.WRITE_EXTERNAL_STORAGE},
                    STORAGE_PERMISSION_REQUEST);
            return;
        }
        writeToLegacyDownloads(filename, bytes);
    }

    private void writeToLegacyDownloads(String filename, byte[] bytes) {
        try {
            File dir = Environment.getExternalStoragePublicDirectory(
                    Environment.DIRECTORY_DOWNLOADS);
            if (!dir.exists()) {
                dir.mkdirs();
            }
            File file = new File(dir, filename);
            try (FileOutputStream out = new FileOutputStream(file)) {
                out.write(bytes);
            }
            toast("Save gravado em Downloads: " + filename);
        } catch (Exception e) {
            toast("Não foi possível gravar em Downloads.");
        }
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, String[] permissions,
                                           int[] grantResults) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);
        if (requestCode == STORAGE_PERMISSION_REQUEST
                && pendingFilename != null && pendingBytes != null) {
            if (grantResults.length > 0
                    && grantResults[0] == PackageManager.PERMISSION_GRANTED) {
                writeToLegacyDownloads(pendingFilename, pendingBytes);
            } else {
                toast("Sem permissão, não deu para gravar o save em Downloads.");
            }
            pendingFilename = null;
            pendingBytes = null;
        }
        if (requestCode == CAMERA_PERMISSION_REQUEST && pendingCameraRequest != null) {
            if (grantResults.length > 0
                    && grantResults[0] == PackageManager.PERMISSION_GRANTED) {
                pendingCameraRequest.grant(
                        new String[]{PermissionRequest.RESOURCE_VIDEO_CAPTURE});
            } else {
                pendingCameraRequest.deny();
                toast("Sem permissão de câmera, use a foto da galeria.");
            }
            pendingCameraRequest = null;
        }
    }

    /**
     * Chamado pelo botão "Atualizar" do cabeçalho do site (ponte JS):
     * busca a versão mais nova sem reinstalar o APK e sem botão flutuando
     * sobre a tela.
     */
    private void updateApp() {
        updating = true;
        toast("Atualizando…");
        // Sem clearCache: a cópia offline da página fica guardada e é
        // renovada pela interceptação ao carregar online; o localStorage
        // (progresso, gráfico, simulado pausado) também não é apagado.
        // LOAD_NO_CACHE faz esta carga buscar tudo novo da rede.
        webView.getSettings().setCacheMode(WebSettings.LOAD_NO_CACHE);
        errorLayout.setVisibility(View.GONE);
        webView.setVisibility(View.VISIBLE);
        webView.loadUrl(SITE_URL);
    }

    private LinearLayout buildErrorLayout() {
        LinearLayout layout = new LinearLayout(this);
        layout.setOrientation(LinearLayout.VERTICAL);
        layout.setGravity(Gravity.CENTER);
        int padding = (int) (24 * getResources().getDisplayMetrics().density);
        layout.setPadding(padding, padding, padding, padding);
        layout.setBackgroundColor(0xFFEEF3F1);

        TextView title = new TextView(this);
        title.setText("Sem conexão por aqui");
        title.setTextSize(20);
        title.setTextColor(0xFF14201C);
        title.setGravity(Gravity.CENTER);
        layout.addView(title);

        TextView message = new TextView(this);
        message.setText("Não foi possível carregar o Banco de Questões.\n"
                + "Confira a internet e tente de novo — seu progresso "
                + "continua guardado no celular.");
        message.setTextSize(15);
        message.setTextColor(0xFF5D6F68);
        message.setGravity(Gravity.CENTER);
        LinearLayout.LayoutParams messageParams = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT);
        messageParams.topMargin = padding / 2;
        messageParams.bottomMargin = padding;
        layout.addView(message, messageParams);

        Button retry = new Button(this);
        retry.setText("Tentar de novo");
        retry.setOnClickListener(v -> {
            errorLayout.setVisibility(View.GONE);
            webView.setVisibility(View.VISIBLE);
            webView.reload();
        });
        layout.addView(retry);
        return layout;
    }

    private void showError() {
        webView.setVisibility(View.GONE);
        errorLayout.setVisibility(View.VISIBLE);
    }

    private void toast(String text) {
        Toast.makeText(this, text, Toast.LENGTH_LONG).show();
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode == FILE_CHOOSER_REQUEST && filePathCallback != null) {
            Uri[] results = WebChromeClient.FileChooserParams.parseResult(resultCode, data);
            filePathCallback.onReceiveValue(results);
            filePathCallback = null;
        }
    }

    @Override
    public void onBackPressed() {
        if (errorLayout.getVisibility() == View.VISIBLE) {
            super.onBackPressed();
        } else if (webView.canGoBack()) {
            webView.goBack();
        } else {
            super.onBackPressed();
        }
    }

    @Override
    protected void onSaveInstanceState(Bundle outState) {
        super.onSaveInstanceState(outState);
        webView.saveState(outState);
    }

    @Override
    protected void onPause() {
        webView.onPause();
        super.onPause();
    }

    @Override
    protected void onResume() {
        super.onResume();
        webView.onResume();
    }

    @Override
    protected void onDestroy() {
        if (webView != null) {
            webView.destroy();
        }
        super.onDestroy();
    }
}
