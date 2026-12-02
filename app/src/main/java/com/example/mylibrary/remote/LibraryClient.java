package com.example.mylibrary.remote;

import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;

import com.example.mylibrary.BuildConfig;
import com.example.mylibrary.db.BookDatabase;
import com.example.mylibrary.db.Catalog;

import org.json.JSONException;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileNotFoundException;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.lang.ref.WeakReference;
import java.net.HttpURLConnection;
import java.net.MalformedURLException;
import java.net.URL;
import java.util.List;
import java.util.Locale;

/**
 * The only HTTP client. Screens never see the host: the base URL and the bearer
 * token come from {@link BuildConfig}. Debug is {@code http://10.0.2.2:8080}
 * with token {@code dev-library-token}. Release leaves both empty and this
 * class does not open a socket.
 *
 * <p>Library API calls are {@code GET /index}, {@code GET /files/<remote_key>},
 * {@code POST /works}, and {@code POST /works/<remote_id>/editions}.
 * Each sends {@code Authorization: Bearer <token>}. Redirects are off. Loopback
 * ({@code 127.0.0.1}, {@code localhost}) is refused for those calls. A debug
 * build also refuses any library API endpoint other than
 * {@code http://10.0.2.2:8080}. The upload body is {@code multipart/form-data}
 * with a {@code file} part. A 2xx body is one work object. A non-2xx or a drop
 * does not write the catalog. There is no {@code /v1} prefix.</p>
 *
 * <p>The file response is a temporary URL, not the bytes. The byte GET does not
 * send the library token. In a debug build a loopback host in that URL is
 * rewritten to {@code 10.0.2.2} so the emulator does not fetch itself. The URL
 * is never logged.</p>
 */
public final class LibraryClient {

    private static final String TAG = "LibraryClient";
    /** Cold-start probe. Does not write the catalog. The live server has no /v1 prefix. */
    private static final String PATH_INDEX = "/index";
    /** Emulator alias of the development machine. Debug allows nothing else. */
    private static final String DEBUG_HOST = "10.0.2.2";
    private static final int DEBUG_PORT = 8080;
    private static final int CONNECT_TIMEOUT_MS = 15000;
    private static final int READ_TIMEOUT_MS = 30000;
    /** Read timeout for {@code POST /works} and {@code POST …/editions} only. */
    private static final int UPLOAD_READ_TIMEOUT_MS = 120000;

    /** No check yet in this process. */
    public static final int STATUS_IDLE = 0;
    /** The index request is in flight. */
    public static final int STATUS_CONNECTING = 1;
    /** The server answered 2xx. */
    public static final int STATUS_CONNECTED = 2;
    /** No HTTP response (timeout, reset, refused host). */
    public static final int STATUS_FAILED = 3;
    /** The server answered, and the code was not 2xx. {@code httpCode} is that code. */
    public static final int STATUS_HTTP = 4;

    /** Told on the main thread. The client does not keep the screen. */
    public interface Listener {
        void onConnectionStatus(int status, int httpCode);
    }

    /**
     * Test seam for the index body. When set, {@link #receiveIndex} does not
     * open a socket. {@link #fetch} throws for a dropped connection.
     */
    public interface IndexBodySource {
        IndexFetch fetch(String path) throws IOException;
    }

    /** One index HTTP result. {@code code} outside 2xx leaves the catalog alone. */
    public static final class IndexFetch {
        public final int code;
        public final String body;

        public IndexFetch(int code, String body) {
            this.code = code;
            this.body = body;
        }
    }

    static volatile IndexBodySource indexBodySource;

    /**
     * Test seam for a book upload. When set, {@link #upload} does not open a
     * socket. {@code code} and {@code body} are the same shape as an index fetch.
     */
    public interface UploadSource {
        IndexFetch upload(String path, File file, String fileName, String[][] textParts)
                throws IOException;
    }

    static volatile UploadSource uploadSource;

    private static final Object SYNC = new Object();
    private static boolean syncRunning;

    /** True while {@link #receiveIndex} has not finished. Tests wait on this. */
    static boolean syncInFlight() {
        synchronized (SYNC) {
            return syncRunning;
        }
    }

    private static volatile int lastStatus = STATUS_IDLE;
    private static volatile int lastHttpCode;
    private static volatile WeakReference<Listener> listenerRef =
            new WeakReference<Listener>(null);

    private LibraryClient() {}

    /** The screen that should show {@link #lastStatus()}. Replaces the previous one. */
    public static void bind(Listener listener) {
        listenerRef = new WeakReference<Listener>(listener);
    }

    public static boolean isConfigured() {
        return configured();
    }

    public static int lastStatus() {
        return lastStatus;
    }

    public static int lastHttpCode() {
        return lastHttpCode;
    }

    /**
     * Cold start of a configured build: {@code GET /index} off the UI thread.
     * Does not write the catalog. Release (empty URL or token) returns immediately.
     * Robolectric shares the debug BuildConfig, so unit tests do not open a socket.
     */
    public static void prefetchIndex() {
        if (!configured() || runningUnderRobolectric()) return;
        deliver(STATUS_CONNECTING, 0);
        new Thread(new Runnable() {
            @Override public void run() {
                URL url = null;
                try {
                    url = endpoint(PATH_INDEX);
                    int code = get(url);
                    if (code >= 200 && code < 300) {
                        Log.i(TAG, "GET " + PATH_INDEX + " -> " + code);
                        deliver(STATUS_CONNECTED, code);
                    } else {
                        Log.w(TAG, "GET " + PATH_INDEX + " -> " + code);
                        deliver(STATUS_HTTP, code);
                    }
                } catch (IOException e) {
                    Log.w(TAG, "GET " + PATH_INDEX + " failed", e);
                    deliver(STATUS_FAILED, 0);
                }
            }
        }, "library-index").start();
    }

    /**
     * One index receive. A second call while the first is still running does
     * nothing and does not apply a second payload. {@code since} is the highest
     * local revision among works with a remote id; when there is none the query
     * is omitted. A drop or a non-2xx leaves the catalog and that cursor alone.
     * One catalog announce happens inside {@link Catalog#applyRemoteIndex}, after
     * the whole payload is applied. Does not download file bytes.
     *
     * @return false when this call did not start a receive
     */
    public static boolean receiveIndex(final Catalog catalog) {
        if (catalog == null) return false;
        if (indexBodySource == null && (!configured() || runningUnderRobolectric())) {
            return false;
        }
        synchronized (SYNC) {
            if (syncRunning) return false;
            syncRunning = true;
        }
        deliver(STATUS_CONNECTING, 0);
        final long since = catalog.maxRemoteRevision();
        new Thread(new Runnable() {
            @Override public void run() {
                String path = since >= 0 ? "/index?since=" + since : "/index";
                try {
                    IndexFetch fetched;
                    if (indexBodySource != null) {
                        fetched = indexBodySource.fetch(path);
                        if (fetched == null) throw new IOException("empty index");
                    } else {
                        URL url = endpoint(path);
                        fetched = getResponse(url);
                    }
                    if (fetched.code < 200 || fetched.code >= 300) {
                        Log.w(TAG, "GET " + path + " -> " + fetched.code);
                        deliver(STATUS_HTTP, fetched.code);
                        return;
                    }
                    Log.i(TAG, "GET " + path + " -> " + fetched.code);
                    List<BookDatabase.RemoteWork> works = IndexParser.parseIndex(fetched.body);
                    catalog.applyRemoteIndex(works);
                    deliver(STATUS_CONNECTED, fetched.code);
                } catch (IOException e) {
                    Log.w(TAG, "GET " + path + " failed", e);
                    deliver(STATUS_FAILED, 0);
                } catch (JSONException e) {
                    Log.w(TAG, "GET " + path + " was not applied", e);
                    deliver(STATUS_FAILED, 0);
                } catch (RuntimeException e) {
                    Log.w(TAG, "GET " + path + " was not applied", e);
                    deliver(STATUS_FAILED, 0);
                } finally {
                    synchronized (SYNC) {
                        syncRunning = false;
                    }
                }
            }
        }, "library-sync").start();
        return true;
    }

    /**
     * Writes one {@code multipart/form-data} body: the {@code file} part, then
     * each name/value row in {@code textParts}. The file is streamed. A null or
     * empty {@code textParts} writes only the file. Text values are UTF-8.
     */
    static void writeMultipart(OutputStream out, String boundary, String fileName,
            File file, String[][] textParts) throws IOException {
        out.write(fileHeaderBytes(boundary, fileName));
        writeFile(out, file);
        out.write(tailBytes(boundary, textParts));
    }

    /**
     * {@code POST} of one book file. A seam answers without a socket. Without a
     * seam, Robolectric and an unconfigured build throw before
     * {@code openConnection}. A 2xx body is one work object. A non-2xx returns
     * null and does not touch the catalog. Broken JSON on a 2xx throws
     * {@link JSONException}.
     */
    static BookDatabase.RemoteWork upload(String path, File file, String fileName,
            String[][] textParts) throws IOException, JSONException {
        IndexFetch fetched;
        if (uploadSource != null) {
            fetched = uploadSource.upload(path, file, fileName, textParts);
            if (fetched == null) throw new IOException("empty upload");
        } else if (runningUnderRobolectric() || !configured()) {
            throw new IOException(runningUnderRobolectric()
                    ? "unit test must not open a socket"
                    : "library server is not configured");
        } else {
            fetched = postUpload(path, file, fileName, textParts);
        }
        if (fetched.code < 200 || fetched.code >= 300) {
            Log.w(TAG, "POST " + path + " -> " + fetched.code);
            return null;
        }
        Log.i(TAG, "POST " + path + " -> " + fetched.code);
        return IndexParser.parseWork(fetched.body);
    }

    /**
     * Downloads the bytes for {@code remoteKey} into {@code dest} via a sibling
     * {@code .tmp} file. The library token is sent only to {@code /files/}. The
     * temporary URL is not logged. A 404 or any other failure throws and leaves
     * no partial file.
     */
    static void downloadTo(String remoteKey, File dest) throws IOException {
        if (!isSafeRemoteKey(remoteKey)) {
            throw new IOException("remote key is not a single file name");
        }
        if (runningUnderRobolectric()) {
            throw new IOException("unit test must not open a socket");
        }
        String link = requestFileUrl(remoteKey);
        URL raw;
        try {
            raw = new URL(link);
        } catch (MalformedURLException e) {
            throw new IOException("file url is malformed", e);
        }
        URL url = rewriteFileHost(raw);
        if (raw.getHost() != null && url.getHost() != null
                && !raw.getHost().equalsIgnoreCase(url.getHost())) {
            Log.i(TAG, "rewrote loopback host for " + remoteKey);
        }
        streamTo(url, dest);
    }

    /**
     * One path segment with an extension, no slash. Used as the on-disk name,
     * so {@code ..} and anything {@link File} would treat as a parent are refused.
     */
    public static boolean isSafeRemoteKey(String key) {
        if (key == null || key.length() == 0 || key.length() > 200) return false;
        if (key.indexOf('/') >= 0 || key.indexOf('\\') >= 0) return false;
        if (key.indexOf('?') >= 0 || key.indexOf('#') >= 0) return false;
        if (".".equals(key) || "..".equals(key)) return false;
        int dot = key.lastIndexOf('.');
        if (dot <= 0 || dot >= key.length() - 1) return false;
        return key.equals(new File(key).getName());
    }

    /** Debug: localhost and 127.0.0.1 become 10.0.2.2. Port and query stay. */
    static URL rewriteFileHost(URL url) throws IOException {
        if (url == null) throw new IOException("no file url");
        if (!BuildConfig.DEBUG) return url;
        String host = url.getHost();
        if (host == null) return url;
        String lowered = host.toLowerCase(Locale.US);
        if (!"localhost".equals(lowered) && !"127.0.0.1".equals(lowered)) return url;
        String file = url.getFile();
        if (file == null || file.length() == 0) file = "/";
        int port = url.getPort();
        try {
            if (port == -1) return new URL(url.getProtocol(), DEBUG_HOST, file);
            return new URL(url.getProtocol(), DEBUG_HOST, port, file);
        } catch (MalformedURLException e) {
            throw new IOException("file url is malformed", e);
        }
    }

    private static String requestFileUrl(String remoteKey) throws IOException {
        URL url = endpoint("/files/" + remoteKey);
        HttpURLConnection conn = open(url);
        try {
            int code = conn.getResponseCode();
            Log.i(TAG, "GET /files/" + remoteKey + " -> " + code);
            if (code == 404) throw new FileNotFoundException(remoteKey);
            if (code < 200 || code >= 300) throw new IOException("HTTP " + code);
            String body = readString(conn.getInputStream());
            try {
                return IndexParser.parseFileUrl(body);
            } catch (JSONException e) {
                throw new IOException("file link was not json", e);
            }
        } finally {
            conn.disconnect();
        }
    }

    private static void streamTo(URL url, File dest) throws IOException {
        String protocol = url.getProtocol();
        if (!"http".equals(protocol) && !"https".equals(protocol)) {
            throw new IOException("file url scheme is not http");
        }
        HttpURLConnection conn = openWithoutAuth(url);
        File tmp = new File(dest.getParentFile(), dest.getName() + ".tmp");
        InputStream in = null;
        FileOutputStream out = null;
        boolean written = false;
        try {
            int code = conn.getResponseCode();
            if (code == 404) throw new FileNotFoundException(dest.getName());
            if (code < 200 || code >= 300) throw new IOException("HTTP " + code);
            in = conn.getInputStream();
            out = new FileOutputStream(tmp);
            byte[] buf = new byte[8192];
            int n;
            while ((n = in.read(buf)) != -1) {
                out.write(buf, 0, n);
            }
            out.flush();
            try {
                out.getFD().sync();
            } catch (IOException ignored) {
                // The rename below still publishes only a finished file.
            }
            written = true;
        } finally {
            if (out != null) {
                try {
                    out.close();
                } catch (IOException ignored) {
                }
            }
            if (in != null) {
                try {
                    in.close();
                } catch (IOException ignored) {
                }
            }
            conn.disconnect();
            if (!written && tmp.exists()) tmp.delete();
        }
        publish(tmp, dest);
    }

    static void publish(File tmp, File dest) throws IOException {
        if (dest.exists() && !dest.delete()) {
            tmp.delete();
            throw new IOException("could not replace " + dest.getName());
        }
        if (!tmp.renameTo(dest)) {
            tmp.delete();
            throw new IOException("could not rename " + dest.getName());
        }
    }

    private static void deliver(final int status, final int httpCode) {
        lastStatus = status;
        lastHttpCode = httpCode;
        if (Looper.myLooper() == Looper.getMainLooper()) {
            notifyListener();
            return;
        }
        new Handler(Looper.getMainLooper()).post(new Runnable() {
            @Override public void run() {
                notifyListener();
            }
        });
    }

    private static void notifyListener() {
        Listener listener = listenerRef.get();
        if (listener != null) {
            listener.onConnectionStatus(lastStatus, lastHttpCode);
        }
    }

    private static boolean configured() {
        return text(BuildConfig.API_BASE_URL) && text(BuildConfig.API_TOKEN);
    }

    private static boolean text(String value) {
        return value != null && value.length() > 0;
    }

    /** True when this process is a Robolectric unit test, not an emulator build. */
    static boolean runningUnderRobolectric() {
        String fp = Build.FINGERPRINT;
        if (fp != null && fp.toLowerCase(Locale.US).indexOf("robolectric") >= 0) {
            return true;
        }
        try {
            Class.forName("org.robolectric.Robolectric");
            return true;
        } catch (ClassNotFoundException e) {
            return false;
        } catch (Throwable t) {
            // The test class is on the classpath but failed to initialize.
            // Still a unit test: do not open a socket.
            return true;
        }
    }

    /**
     * Blocking {@code GET}. Caller is a background thread. Returns the status
     * code after the body has been discarded.
     */
    private static int get(URL url) throws IOException {
        HttpURLConnection conn = open(url);
        try {
            int code = conn.getResponseCode();
            InputStream in = code >= 200 && code < 300
                    ? conn.getInputStream() : conn.getErrorStream();
            drain(in);
            return code;
        } finally {
            conn.disconnect();
        }
    }

    private static IndexFetch getResponse(URL url) throws IOException {
        HttpURLConnection conn = open(url);
        try {
            int code = conn.getResponseCode();
            InputStream in = code >= 200 && code < 300
                    ? conn.getInputStream() : conn.getErrorStream();
            return new IndexFetch(code, readString(in));
        } finally {
            conn.disconnect();
        }
    }

    /**
     * Blocking {@code POST}. The boundary is ASCII plus a timestamp and is not
     * checked against the file bytes. The file is streamed in 8192-byte chunks.
     * Read timeout is {@link #UPLOAD_READ_TIMEOUT_MS}; connect timeout stays
     * {@link #CONNECT_TIMEOUT_MS}.
     */
    private static IndexFetch postUpload(String path, File file, String fileName,
            String[][] textParts) throws IOException {
        URL url = endpoint(path);
        String boundary = "----NeoLibrary" + System.currentTimeMillis();
        byte[] head = fileHeaderBytes(boundary, fileName);
        byte[] tail = tailBytes(boundary, textParts);
        long length = (long) head.length + file.length() + (long) tail.length;
        HttpURLConnection conn = (HttpURLConnection) url.openConnection();
        try {
            conn.setConnectTimeout(CONNECT_TIMEOUT_MS);
            conn.setReadTimeout(UPLOAD_READ_TIMEOUT_MS);
            conn.setInstanceFollowRedirects(false);
            conn.setRequestMethod("POST");
            conn.setDoOutput(true);
            conn.setRequestProperty("Authorization", "Bearer " + BuildConfig.API_TOKEN);
            conn.setRequestProperty("Content-Type",
                    "multipart/form-data; boundary=" + boundary);
            conn.setFixedLengthStreamingMode(length);
            OutputStream out = conn.getOutputStream();
            try {
                writeMultipart(out, boundary, fileName, file, textParts);
            } finally {
                out.close();
            }
            int code = conn.getResponseCode();
            InputStream in = code >= 200 && code < 300
                    ? conn.getInputStream() : conn.getErrorStream();
            return new IndexFetch(code, readString(in));
        } finally {
            conn.disconnect();
        }
    }

    private static byte[] fileHeaderBytes(String boundary, String fileName) throws IOException {
        StringBuilder sb = new StringBuilder();
        sb.append("--").append(boundary).append("\r\n");
        sb.append("Content-Disposition: form-data; name=\"file\"; filename=\"");
        sb.append(fileName).append("\"\r\n");
        sb.append("Content-Type: application/octet-stream\r\n\r\n");
        return sb.toString().getBytes("UTF-8");
    }

    private static byte[] tailBytes(String boundary, String[][] textParts) throws IOException {
        StringBuilder sb = new StringBuilder();
        sb.append("\r\n");
        if (textParts != null) {
            for (int i = 0; i < textParts.length; i++) {
                String[] part = textParts[i];
                if (part == null || part.length < 2 || part[0] == null) continue;
                sb.append("--").append(boundary).append("\r\n");
                sb.append("Content-Disposition: form-data; name=\"");
                sb.append(part[0]).append("\"\r\n");
                sb.append("Content-Type: text/plain; charset=UTF-8\r\n\r\n");
                if (part[1] != null) sb.append(part[1]);
                sb.append("\r\n");
            }
        }
        sb.append("--").append(boundary).append("--\r\n");
        return sb.toString().getBytes("UTF-8");
    }

    /** Streams {@code file} in 8192-byte chunks. Does not buffer the whole file. */
    private static void writeFile(OutputStream out, File file) throws IOException {
        FileInputStream in = new FileInputStream(file);
        try {
            byte[] buf = new byte[8192];
            int n;
            while ((n = in.read(buf)) != -1) {
                out.write(buf, 0, n);
            }
        } finally {
            in.close();
        }
    }

    /** One library API connection. {@code url} is the BuildConfig base plus an allowed path. */
    private static HttpURLConnection open(URL url) throws IOException {
        HttpURLConnection conn = (HttpURLConnection) url.openConnection();
        conn.setConnectTimeout(CONNECT_TIMEOUT_MS);
        conn.setReadTimeout(READ_TIMEOUT_MS);
        conn.setInstanceFollowRedirects(false);
        conn.setRequestMethod("GET");
        conn.setRequestProperty("Authorization", "Bearer " + BuildConfig.API_TOKEN);
        return conn;
    }

    /** The temporary file URL. No library token, no redirects. */
    private static HttpURLConnection openWithoutAuth(URL url) throws IOException {
        HttpURLConnection conn = (HttpURLConnection) url.openConnection();
        conn.setConnectTimeout(CONNECT_TIMEOUT_MS);
        conn.setReadTimeout(READ_TIMEOUT_MS);
        conn.setInstanceFollowRedirects(false);
        conn.setRequestMethod("GET");
        return conn;
    }

    static URL endpoint(String path) throws IOException {
        if (!configured()) {
            throw new IOException("library server is not configured");
        }
        if (!allowedApiPath(path)) {
            throw new IOException("library path is not allowed");
        }
        String base = BuildConfig.API_BASE_URL;
        while (base.endsWith("/")) {
            base = base.substring(0, base.length() - 1);
        }
        URL url;
        try {
            url = new URL(base + path);
        } catch (MalformedURLException e) {
            throw new IOException("library URL is malformed", e);
        }
        String host = url.getHost();
        if (isLoopback(host)) {
            throw new IOException("library client refuses loopback");
        }
        if (BuildConfig.DEBUG) {
            int port = url.getPort();
            if (!"http".equals(url.getProtocol())
                    || !DEBUG_HOST.equals(host)
                    || port != DEBUG_PORT) {
                throw new IOException("debug library client refuses "
                        + url.getProtocol() + "://" + host + ":" + port);
            }
        }
        return url;
    }

    static boolean allowedApiPath(String path) {
        if (path == null) return false;
        if (path.indexOf("://") >= 0 || path.indexOf('\\') >= 0 || path.indexOf('#') >= 0) {
            return false;
        }
        if ("/index".equals(path)) return true;
        if (path.startsWith("/index?")) {
            return allowedSinceQuery(path.substring("/index?".length()));
        }
        if (path.startsWith("/files/")) {
            return isSafeRemoteKey(path.substring("/files/".length()));
        }
        if ("/works".equals(path)) return true;
        return allowedEditionPath(path);
    }

    /**
     * {@code /works/<segment>/editions}. The segment is 1..80 characters from
     * {@code [A-Za-z0-9_-]}. A slash, {@code ..}, or a dot is not a segment.
     */
    private static boolean allowedEditionPath(String path) {
        String prefix = "/works/";
        String suffix = "/editions";
        if (!path.startsWith(prefix) || !path.endsWith(suffix)) return false;
        if (path.length() <= prefix.length() + suffix.length()) return false;
        String segment = path.substring(prefix.length(), path.length() - suffix.length());
        if (segment.length() == 0 || segment.length() > 80) return false;
        for (int i = 0; i < segment.length(); i++) {
            char c = segment.charAt(i);
            boolean ok = (c >= 'A' && c <= 'Z')
                    || (c >= 'a' && c <= 'z')
                    || (c >= '0' && c <= '9')
                    || c == '_' || c == '-';
            if (!ok) return false;
        }
        return true;
    }

    private static boolean allowedSinceQuery(String query) {
        if (!query.startsWith("since=")) return false;
        String number = query.substring("since=".length());
        if (number.length() == 0 || number.length() > 18) return false;
        for (int i = 0; i < number.length(); i++) {
            char c = number.charAt(i);
            if (c < '0' || c > '9') return false;
        }
        return true;
    }

    private static boolean isLoopback(String host) {
        if (host == null || host.length() == 0) return true;
        String h = host.toLowerCase(Locale.US);
        return "localhost".equals(h) || "127.0.0.1".equals(h) || "::1".equals(h);
    }

    /** Read and drop the body so the connection can finish. Does not keep the bytes. */
    private static void drain(InputStream in) throws IOException {
        if (in == null) return;
        byte[] buf = new byte[8192];
        try {
            while (in.read(buf) != -1) {
                // discarded
            }
        } finally {
            in.close();
        }
    }

    private static String readString(InputStream in) throws IOException {
        if (in == null) return "";
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] buf = new byte[8192];
        try {
            int n;
            while ((n = in.read(buf)) != -1) out.write(buf, 0, n);
        } finally {
            in.close();
        }
        return new String(out.toByteArray(), "UTF-8");
    }
}
