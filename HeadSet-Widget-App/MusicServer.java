import com.sun.net.httpserver.Headers;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpHandler;
import com.sun.net.httpserver.HttpServer;

import java.awt.AWTException;
import java.awt.Image;
import java.awt.MenuItem;
import java.awt.PopupMenu;
import java.awt.SystemTray;
import java.awt.Toolkit;
import java.awt.TrayIcon;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.PrintWriter;
import java.io.RandomAccessFile;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.NetworkInterface;
import java.net.ServerSocket;
import java.net.SocketException;
import java.net.URI;
import java.net.URLDecoder;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

/**
 * HeadSet Player backend. No dependencies, needs JDK 17+.
 *
 *   java MusicServer.java [port] [musicDir] [publicDir]
 *
 * GET  /api/tracks        -> JSON list of songs found in musicDir (rescanned on every call)
 * POST /api/upload        -> multipart/form-data upload; saves audio files to musicDir
 * GET  /audio/{id}        -> the audio file, with HTTP Range support (seeking + mobile)
 * GET  /cover/{id}        -> cover image next to the song (same name, or cover/folder.jpg)
 * GET  /...               -> static front end from publicDir
 */
public class MusicServer {

    static final Set<String> AUDIO = Set.of("mp3", "m4a", "aac", "wav", "ogg", "oga", "opus", "flac", "webm");
    static final List<String> IMAGE_EXT = List.of("jpg", "jpeg", "png", "webp");
    static final Map<String, String> MIME = Map.ofEntries(
            Map.entry("mp3",  "audio/mpeg"),  Map.entry("m4a",  "audio/mp4"),   Map.entry("aac", "audio/aac"),
            Map.entry("wav",  "audio/wav"),   Map.entry("ogg",  "audio/ogg"),   Map.entry("oga", "audio/ogg"),
            Map.entry("opus", "audio/ogg"),   Map.entry("flac", "audio/flac"),  Map.entry("webm","audio/webm"),
            Map.entry("jpg",  "image/jpeg"),  Map.entry("jpeg", "image/jpeg"),  Map.entry("png", "image/png"),
            Map.entry("webp", "image/webp"),  Map.entry("svg",  "image/svg+xml"),Map.entry("ico","image/x-icon"),
            Map.entry("html", "text/html; charset=utf-8"),
            Map.entry("css",  "text/css; charset=utf-8"),
            Map.entry("js",   "text/javascript; charset=utf-8"),
            Map.entry("json", "application/json; charset=utf-8"),
            Map.entry("webmanifest", "application/manifest+json; charset=utf-8"));

    record Track(String id, String title, String artist, String albumArtist, String album, Path file, boolean cover) {}
    record AudioTags(String title, String artist, String albumArtist, String album, byte[] coverBytes, String coverMime) {}
    static final class MetaEntry {
        String title = "";
        String artist = "";
        String albumArtist = "";
        String album = "";
        String coverFile = "";
        boolean lookedUp = false;
    }

    static Path musicDir;
    static Path publicDir;
    static volatile List<Track> trackCache;
    static volatile long trackCacheKey = Long.MIN_VALUE;
    static final ConcurrentHashMap<String, MetaEntry> metaCache = new ConcurrentHashMap<>();
    static final Set<String> lookupInFlight = ConcurrentHashMap.newKeySet();
    static volatile boolean metaLoaded = false;
    static final ExecutorService lookupExecutor = Executors.newFixedThreadPool(2);
    static final HttpClient httpClient = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(4))
            .followRedirects(HttpClient.Redirect.NORMAL)
            .build();

    public static void main(String[] args) throws Exception {
        // ---- Resolve directories first so the lock file lives beside the jar ----
        Path root = findRoot();
        musicDir = (args.length > 1 ? Path.of(args[1]) : root.resolve("music")).toAbsolutePath().normalize();
        publicDir = (args.length > 2 ? Path.of(args[2]) : root.resolve("public")).toAbsolutePath().normalize();
        Files.createDirectories(musicDir);

        // ---- Single-instance lock + port discovery ----
        // The lock file stores the port the running instance is on.
        Path lockFile = root.resolve(".headset.lock");
        Path startupLockFile = root.resolve(".headset.startup.lock");
        int port = args.length > 0 ? Integer.parseInt(args[0]) : 8080;

        try (FileChannel startupCh = FileChannel.open(startupLockFile,
                StandardOpenOption.CREATE, StandardOpenOption.WRITE);
             FileLock startupGuard = startupCh.lock()) {

            // Check if another instance is already running by trying to read the lock file
            if (Files.exists(lockFile)) {
                try {
                    String stored = Files.readString(lockFile).trim();
                    int runningPort = Integer.parseInt(stored);
                    // Try to connect — if it succeeds, just focus/open the browser and exit
                    try (ServerSocket probe = new ServerSocket()) {
                        probe.setReuseAddress(false);
                        probe.bind(new InetSocketAddress(runningPort), 1);
                        // Bind succeeded → old process is dead, ignore the lock
                        Files.deleteIfExists(lockFile);
                    } catch (IOException alreadyBound) {
                        System.out.println("HeadSet is already running on port " + runningPort + " — focusing window.");
                        launchUi("http://localhost:" + runningPort);
                        return;   // <-- exit this new instance cleanly
                    }
                } catch (Exception ignoredLockParseError) {
                    Files.deleteIfExists(lockFile);
                }
            }

            // ---- Find a free port (8080, 8081, … 8099) ----
            int actualPort = findFreePort(port, port + 20);
            if (actualPort < 0) {
                System.err.println("No free port found in range " + port + "-" + (port + 20));
                System.exit(1);
            }

            // Write lock file so the next launch can re-use our port
            Files.writeString(lockFile, String.valueOf(actualPort),
                    StandardOpenOption.CREATE, StandardOpenOption.TRUNCATE_EXISTING);
            // Delete lock on clean exit
            lockFile.toFile().deleteOnExit();

            // ---- Start HTTP server ----
            HttpServer server = HttpServer.create(new InetSocketAddress(actualPort), 0);
            server.createContext("/api/tracks",       safe(MusicServer::tracks));
            server.createContext("/api/upload",       MusicServer::upload);
            server.createContext("/api/open-desktop", safe(MusicServer::openDesktop));
            server.createContext("/audio/",           safe(MusicServer::audio));
            server.createContext("/cover/",           safe(MusicServer::cover));
            server.createContext("/",                 safe(MusicServer::staticFile));
            server.setExecutor(Executors.newFixedThreadPool(8));
            server.start();

            System.out.println("HeadSet Player running");
            System.out.println("  Music folder : " + musicDir);
            System.out.println("  Web files    : " + publicDir
                    + (Files.isRegularFile(publicDir.resolve("index.html")) ? "" : "   <-- index.html NOT FOUND"));
            System.out.println("  This device  : http://localhost:" + actualPort);
            for (String ip : lanAddresses()) System.out.println("  Phone/other  : http://" + ip + ":" + actualPort);

            // ---- System tray icon (lets user quit cleanly) ----
            installTrayIcon(server, lockFile, actualPort);

            // ---- Open browser ----
            launchUi("http://localhost:" + actualPort);
        }
    }

    /**
     * Finds the folder that contains public/index.html, so it works no matter which working
     * directory the IDE uses: tries the current directory and the folder the program was
     * started from, going up through parents and also checking direct sub-folders.
     */
    static Path findRoot() {
        List<Path> starts = new ArrayList<>();
        starts.add(Path.of("").toAbsolutePath());
        try {
            starts.add(Path.of(MusicServer.class.getProtectionDomain().getCodeSource().getLocation().toURI()));
        } catch (Exception ignored) { }
        for (Path start : starts) {
            for (Path p = start; p != null; p = p.getParent()) {
                if (Files.isRegularFile(p.resolve("public").resolve("index.html"))) return p;
            }
            try (Stream<Path> kids = Files.list(start)) {
                for (Path k : (Iterable<Path>) kids.filter(Files::isDirectory)::iterator) {
                    if (Files.isRegularFile(k.resolve("public").resolve("index.html"))) return k;
                }
            } catch (IOException | RuntimeException ignored) { }
        }
        return Path.of("").toAbsolutePath();
    }

    // ---------------------------------------------------------------- open browser

    /** Opens the default browser to the given URL. Best-effort — silently ignores failures. */
    static void openBrowser(String url) {
        try { Thread.sleep(400); } catch (InterruptedException ignored) {} // let the server bind first
        try {
            // java.awt.Desktop works on most desktop JDKs
            if (java.awt.Desktop.isDesktopSupported()) {
                java.awt.Desktop.getDesktop().browse(java.net.URI.create(url));
                return;
            }
        } catch (Exception ignored) {}
        // Fallback: OS-specific command
        String os = System.getProperty("os.name", "").toLowerCase();
        try {
            if (os.contains("win"))   Runtime.getRuntime().exec(new String[]{"rundll32", "url.dll,FileProtocolHandler", url});
            else if (os.contains("mac")) Runtime.getRuntime().exec(new String[]{"open", url});
            else                         Runtime.getRuntime().exec(new String[]{"xdg-open", url});
        } catch (Exception ignored) {}
    }

    /** Widget mode launches Microsoft Edge or Google Chrome in a compact app window.
     *  This retains normal browser mode when HEADSET_WIDGET is not enabled. */
    static void launchUi(String url) {
        if ("1".equals(System.getenv("HEADSET_NO_LAUNCH"))) return;
        if (!"1".equals(System.getenv("HEADSET_WIDGET"))) { openBrowser(url); return; }
        String os = System.getProperty("os.name", "").toLowerCase();
        if (os.contains("win")) {
            if (focusExistingWidgetWindow()) return;
            String[] candidates = {
                System.getenv("PROGRAMFILES(X86)") + "\\Microsoft\\Edge\\Application\\msedge.exe",
                System.getenv("PROGRAMFILES") + "\\Microsoft\\Edge\\Application\\msedge.exe",
                System.getenv("LOCALAPPDATA") + "\\Microsoft\\Edge\\Application\\msedge.exe",
                System.getenv("PROGRAMFILES") + "\\Google\\Chrome\\Application\\chrome.exe",
                System.getenv("PROGRAMFILES(X86)") + "\\Google\\Chrome\\Application\\chrome.exe",
                System.getenv("LOCALAPPDATA") + "\\Google\\Chrome\\Application\\chrome.exe"
            };
            String localApp = System.getenv("LOCALAPPDATA");
            String profileDir = (localApp != null && !localApp.isBlank())
                    ? localApp + "\\HeadSet\\widget-profile"
                    : System.getProperty("java.io.tmpdir") + "\\headset-widget-profile";
            for (String location : candidates) {
                if (java.nio.file.Files.isRegularFile(java.nio.file.Path.of(location))) {
                    try {
                        new ProcessBuilder(location,
                                "--app=" + url + (url.contains("?") ? "&" : "?") + "widget=1",
                                "--user-data-dir=" + profileDir,
                                "--window-size=420,640",
                                "--window-position=80,60").start();
                        stripMaximizeButton();
                        return;
                    } catch (IOException ignored) {}
                }
            }
        }
        // If no app-capable browser is available, fall back to the regular browser.
        openBrowser(url);
    }

    /** If a HeadSet widget window is already open, bring it to the foreground instead of opening another. */
    static boolean focusExistingWidgetWindow() {
        String script = """
                $code = @'
                using System;
                using System.Diagnostics;
                using System.Text;
                using System.Runtime.InteropServices;
                public class HeadSetFocus {
                  public delegate bool EnumProc(IntPtr h, IntPtr l);
                  [DllImport("user32.dll")] public static extern bool EnumWindows(EnumProc cb, IntPtr l);
                  [DllImport("user32.dll")] public static extern bool IsWindowVisible(IntPtr h);
                  [DllImport("user32.dll")] public static extern int GetWindowText(IntPtr h, StringBuilder s, int n);
                  [DllImport("user32.dll")] public static extern bool IsIconic(IntPtr h);
                  [DllImport("user32.dll")] public static extern bool ShowWindow(IntPtr h, int cmd);
                  [DllImport("user32.dll")] public static extern bool SetForegroundWindow(IntPtr h);
                  [DllImport("user32.dll")] public static extern uint GetWindowThreadProcessId(IntPtr h, out uint pid);
                  public static bool Focus() {
                    IntPtr target = IntPtr.Zero;
                    EnumWindows((h, l) => {
                      if (!IsWindowVisible(h)) return true;
                      var sb = new StringBuilder(512);
                      GetWindowText(h, sb, sb.Capacity);
                      if (sb.ToString().IndexOf("HeadSet", StringComparison.OrdinalIgnoreCase) < 0) return true;
                      uint pid;
                      GetWindowThreadProcessId(h, out pid);
                      try {
                        string p = Process.GetProcessById((int)pid).ProcessName;
                        if (!p.Equals("msedge", StringComparison.OrdinalIgnoreCase) && !p.Equals("chrome", StringComparison.OrdinalIgnoreCase)) return true;
                      } catch { return true; }
                      target = h;
                      return false;
                    }, IntPtr.Zero);
                    if (target == IntPtr.Zero) return false;
                    if (IsIconic(target)) ShowWindow(target, 9);
                    SetForegroundWindow(target);
                    return true;
                  }
                }
                '@
                Add-Type -TypeDefinition $code -ErrorAction SilentlyContinue
                if ([HeadSetFocus]::Focus()) { exit 0 } else { exit 1 }
                """;
        try {
            Process p = new ProcessBuilder("powershell.exe", "-NoProfile", "-ExecutionPolicy", "Bypass", "-Command", "-")
                    .redirectErrorStream(true)
                    .start();
            p.getOutputStream().write(script.getBytes(StandardCharsets.UTF_8));
            p.getOutputStream().close();
            return p.waitFor() == 0;
        } catch (Exception ignored) {
            return false;
        }
    }

    /**
     * The widget opens in an app window. Edge and Chrome still draw a maximize button there,
     * which turns the widget into a full window. This removes that button and restores the
     * compact size if the window was left maximized.
     */
    static void stripMaximizeButton() {
        String script = """
                $code = @'
                using System;
                using System.Diagnostics;
                using System.Text;
                using System.Runtime.InteropServices;
                public class HeadSetWin {
                  public delegate bool EnumProc(IntPtr h, IntPtr l);
                  [DllImport("user32.dll")] public static extern bool EnumWindows(EnumProc cb, IntPtr l);
                  [DllImport("user32.dll")] public static extern bool IsWindowVisible(IntPtr h);
                  [DllImport("user32.dll")] public static extern int GetWindowText(IntPtr h, StringBuilder s, int n);
                  [DllImport("user32.dll")] public static extern int GetWindowLong(IntPtr h, int i);
                  [DllImport("user32.dll")] public static extern int SetWindowLong(IntPtr h, int i, int v);
                  [DllImport("user32.dll")] public static extern bool SetWindowPos(IntPtr h, IntPtr after, int x, int y, int cx, int cy, uint flags);
                  [DllImport("user32.dll")] public static extern bool IsZoomed(IntPtr h);
                  [DllImport("user32.dll")] public static extern bool ShowWindow(IntPtr h, int cmd);
                  [DllImport("user32.dll")] public static extern bool GetWindowRect(IntPtr h, out RECT r);
                  [DllImport("user32.dll")] public static extern uint GetWindowThreadProcessId(IntPtr h, out uint pid);
                  [StructLayout(LayoutKind.Sequential)] public struct RECT { public int Left, Top, Right, Bottom; }
                  public static bool Strip() {
                    bool found = false;
                    EnumWindows((h, l) => {
                      if (!IsWindowVisible(h)) return true;
                      var sb = new StringBuilder(512);
                      GetWindowText(h, sb, sb.Capacity);
                      if (sb.ToString().IndexOf("HeadSet", StringComparison.OrdinalIgnoreCase) < 0) return true;
                      uint pid;
                      GetWindowThreadProcessId(h, out pid);
                      try {
                        string p = Process.GetProcessById((int)pid).ProcessName;
                        if (!p.Equals("msedge", StringComparison.OrdinalIgnoreCase) && !p.Equals("chrome", StringComparison.OrdinalIgnoreCase)) return true;
                      } catch { return true; }
                      found = true;
                      RECT r;
                      if (IsZoomed(h)) {
                        ShowWindow(h, 9);
                        SetWindowPos(h, IntPtr.Zero, 80, 60, 420, 640, 4 | 32);
                      } else if (GetWindowRect(h, out r) && ((r.Right - r.Left) > 460 || (r.Bottom - r.Top) > 680)) {
                        SetWindowPos(h, IntPtr.Zero, r.Left, r.Top, 420, 640, 4 | 32);
                      }
                      int style = GetWindowLong(h, -16);
                      int next = style & ~0x00010000 & ~0x00020000 & ~0x00040000;
                      if (next != style) {
                        SetWindowLong(h, -16, next);
                        SetWindowPos(h, IntPtr.Zero, 0, 0, 0, 0, 1 | 2 | 4 | 16 | 32);
                      }
                      return true;
                    }, IntPtr.Zero);
                    return found;
                  }
                }
                '@
                Add-Type -TypeDefinition $code -ErrorAction SilentlyContinue
                $seen = $false
                for ($i = 0; $i -lt 40; $i++) {
                  try { if ([HeadSetWin]::Strip()) { $seen = $true; break } } catch {}
                  Start-Sleep -Milliseconds 250
                }
                while ($seen) {
                  Start-Sleep -Milliseconds 300
                  try { if (-not [HeadSetWin]::Strip()) { break } } catch { break }
                }
                """;
        try {
            Process p = new ProcessBuilder("powershell.exe", "-NoProfile", "-ExecutionPolicy", "Bypass", "-Command", "-")
                    .redirectErrorStream(true)
                    .start();
            p.getOutputStream().write(script.getBytes(StandardCharsets.UTF_8));
            p.getOutputStream().close();
        } catch (IOException ignored) {}
    }

    static void openDesktop(HttpExchange ex) throws IOException {
        new Thread(() -> {
            try {
                Path root = findRoot();
                Path exe = root.resolve("HeadSet.exe");
                if (Files.isRegularFile(exe)) {
                    new ProcessBuilder(exe.toString(), "--desktop").directory(root.toFile()).start();
                } else {
                    Path runBat = root.resolve("run.bat");
                    if (Files.isRegularFile(runBat)) {
                        new ProcessBuilder("cmd.exe", "/c", runBat.toString(), "desktop").directory(root.toFile()).start();
                    }
                }
            } catch (Exception ignored) {}
        }).start();
        byte[] ok = "{\"status\":\"ok\"}".getBytes(StandardCharsets.UTF_8);
        ex.getResponseHeaders().set("Content-Type", "application/json");
        ex.sendResponseHeaders(200, ok.length);
        try (OutputStream os = ex.getResponseBody()) { os.write(ok); }
    }

    // ---------------------------------------------------------------- port helper

    /** Returns the first free TCP port in [start, end), or -1 if none available. */
    static int findFreePort(int start, int end) {
        for (int p = start; p < end; p++) {
            try (ServerSocket s = new ServerSocket()) {
                s.setReuseAddress(false);
                s.bind(new InetSocketAddress(p), 1);
                return p;   // bind succeeded → port is free
            } catch (IOException ignored) { /* port taken, try next */ }
        }
        return -1;
    }

    // ---------------------------------------------------------------- system tray

    /**
     * Installs a system-tray icon with an "Open Player" and "Quit" menu.
     * Falls back gracefully if the system tray is unavailable (e.g. headless).
     */
    static void installTrayIcon(HttpServer server, Path lockFile, int port) {
        try {
            if (java.awt.GraphicsEnvironment.isHeadless() || !SystemTray.isSupported()) return;
            // Draw a simple headset icon programmatically
            java.awt.image.BufferedImage img =
                    new java.awt.image.BufferedImage(32, 32, java.awt.image.BufferedImage.TYPE_INT_ARGB);
            java.awt.Graphics2D g = img.createGraphics();
            g.setRenderingHint(java.awt.RenderingHints.KEY_ANTIALIASING, java.awt.RenderingHints.VALUE_ANTIALIAS_ON);
            g.setColor(new java.awt.Color(124, 111, 205));
            g.fillOval(0, 0, 31, 31);
            g.setColor(java.awt.Color.WHITE);
            g.setStroke(new java.awt.BasicStroke(2.5f, java.awt.BasicStroke.CAP_ROUND, java.awt.BasicStroke.JOIN_ROUND));
            g.drawArc(7, 4, 18, 14, 0, 180);
            g.fillRoundRect(4, 15, 5, 8, 2, 2);
            g.fillRoundRect(23, 15, 5, 8, 2, 2);
            g.dispose();

            String tip = "HeadSet Player — http://localhost:" + port;
            TrayIcon trayIcon = new TrayIcon(img, tip);
            trayIcon.setImageAutoSize(true);

            PopupMenu menu = new PopupMenu();
            MenuItem openItem = new MenuItem("Open Player");
            MenuItem quitItem = new MenuItem("Quit HeadSet");
            menu.add(openItem);
            menu.addSeparator();
            menu.add(quitItem);
            trayIcon.setPopupMenu(menu);

            openItem.addActionListener(e -> launchUi("http://localhost:" + port));
            trayIcon.addActionListener(e -> launchUi("http://localhost:" + port)); // double-click

            quitItem.addActionListener(e -> {
                server.stop(1);
                try { Files.deleteIfExists(lockFile); } catch (IOException ignored) {}
                SystemTray.getSystemTray().remove(trayIcon);
                System.exit(0);
            });

            SystemTray.getSystemTray().add(trayIcon);
            trayIcon.displayMessage("HeadSet Player", "Running at http://localhost:" + port, TrayIcon.MessageType.INFO);
        } catch (Throwable e) {
            System.out.println("  (System tray unavailable — close this window to quit)");
        }
    }

    // ---------------------------------------------------------------- handlers

    static void tracks(HttpExchange ex) throws IOException {
        StringBuilder sb = new StringBuilder("[");
        boolean first = true;
        for (Track t : scan()) {
            if (!first) sb.append(',');
            first = false;
            sb.append("{\"id\":").append(json(t.id()))
              .append(",\"title\":").append(json(t.title()))
              .append(",\"artist\":").append(json(t.artist()))
              .append(",\"albumArtist\":").append(json(t.albumArtist()))
              .append(",\"album\":").append(json(t.album()))
              .append(",\"cover\":").append(t.cover()).append('}');
        }
        sb.append(']');
        ex.getResponseHeaders().set("Cache-Control", "no-store");
        send(ex, 200, MIME.get("json"), sb.toString().getBytes(StandardCharsets.UTF_8));
    }

    /**
     * Accepts a raw binary POST of a single audio file.
     * The filename is passed in the X-Filename header (URL-encoded).
     * The front-end may also send a multipart request; here we handle the simpler raw-body approach.
     *
     * Usage from JavaScript:
     *   fetch('/api/upload', { method: 'POST', headers: {'X-Filename': encodeURIComponent(file.name)}, body: file })
     */
    static void upload(HttpExchange ex) throws IOException {
        addCors(ex);
        if ("OPTIONS".equals(ex.getRequestMethod())) { ex.sendResponseHeaders(204, -1); ex.close(); return; }
        if (!"POST".equals(ex.getRequestMethod())) {
            ex.getResponseHeaders().set("Allow", "POST, OPTIONS");
            ex.sendResponseHeaders(405, -1); ex.close(); return;
        }
        try {
            String rawName = ex.getRequestHeaders().getFirst("X-Filename");
            if (rawName == null || rawName.isBlank()) rawName = "upload.mp3";
            String fileName;
            try {
                fileName = URLDecoder.decode(rawName, StandardCharsets.UTF_8);
            } catch (Exception e) {
                fileName = rawName;
            }
            fileName = fileName.replaceAll("[/\\\\:*?\"<>|]", "_").trim(); // sanitize
            if (fileName.isEmpty()) fileName = "upload.mp3";

            String ext = ext(Path.of(fileName));
            if (!AUDIO.contains(ext)) {
                send(ex, 415, MIME.get("json"), ("{\"error\":\"Unsupported audio format\"}").getBytes(StandardCharsets.UTF_8));
                return;
            }

            Files.createDirectories(musicDir);
            Path dest = musicDir.resolve(fileName).normalize();
            if (!dest.startsWith(musicDir)) {
                send(ex, 400, MIME.get("json"), ("{\"error\":\"Invalid destination path\"}").getBytes(StandardCharsets.UTF_8));
                return;
            }

            try (InputStream in = ex.getRequestBody();
                 OutputStream out = Files.newOutputStream(dest, StandardOpenOption.CREATE, StandardOpenOption.TRUNCATE_EXISTING)) {
                byte[] buf = new byte[64 * 1024];
                int n;
                while ((n = in.read(buf)) != -1) {
                    out.write(buf, 0, n);
                }
            }

            String rel = musicDir.relativize(dest).toString().replace('\\', '/');
            String trackId = Base64.getUrlEncoder().withoutPadding().encodeToString(rel.getBytes(StandardCharsets.UTF_8));
            ensureMetaLoaded();
            identifyAndCache(dest, rel, trackId, true);
            trackCache = null;
            trackCacheKey = Long.MIN_VALUE;
            Track identified = toTrack(dest);

            byte[] resp = ("{\"ok\":true,\"file\":" + json(fileName)
                    + ",\"id\":" + json(trackId)
                    + ",\"title\":" + json(identified.title())
                    + ",\"artist\":" + json(identified.artist())
                    + ",\"albumArtist\":" + json(identified.albumArtist())
                    + ",\"album\":" + json(identified.album())
                    + ",\"cover\":" + identified.cover() + "}").getBytes(StandardCharsets.UTF_8);
            send(ex, 200, MIME.get("json"), resp);
        } catch (Exception e) {
            e.printStackTrace();
            try { send(ex, 500, MIME.get("json"), "{\"error\":\"server error\"}".getBytes(StandardCharsets.UTF_8)); } catch (IOException ignored) {}
        } finally {
            ex.close();
        }
    }

    static void audio(HttpExchange ex) throws IOException {
        Path file = resolve(ex.getRequestURI().getPath().substring("/audio/".length()));
        if (file == null) { ex.sendResponseHeaders(404, -1); return; }
        addCors(ex);
        serveFile(ex, file, MIME.get(ext(file)));
    }

    static void cover(HttpExchange ex) throws IOException {
        Path song = resolve(ex.getRequestURI().getPath().substring("/cover/".length()));
        if (song == null) { ex.sendResponseHeaders(404, -1); return; }
        Path img = findCoverFile(song);
        if (img != null) {
            ex.getResponseHeaders().set("Cache-Control", "public, max-age=3600");
            serveFile(ex, img, MIME.getOrDefault(ext(img), "image/jpeg"));
            return;
        }
        AudioTags tags = readAudioTags(song);
        if (tags.coverBytes() != null && tags.coverBytes().length > 0) {
            ex.getResponseHeaders().set("Cache-Control", "public, max-age=3600");
            send(ex, 200, tags.coverMime() != null ? tags.coverMime() : "image/jpeg", tags.coverBytes());
            return;
        }
        ex.sendResponseHeaders(404, -1);
    }

    static void staticFile(HttpExchange ex) throws IOException {
        String path = ex.getRequestURI().getPath();
        if (path.equals("/")) path = "/index.html";
        Path f = publicDir.resolve(path.substring(1)).normalize();
        if (!f.startsWith(publicDir) || !Files.isRegularFile(f)) {
            String msg = "<h2>404 — file not found</h2><p>Server is looking for web files in:<br><code>" + publicDir
                    + "</code></p><p>That must be the <b>neon-player/public</b> folder (it contains index.html). "
                    + "Start the server from the neon-player folder, or pass the folder as the 3rd argument.</p>";
            send(ex, 404, MIME.get("html"), msg.getBytes(StandardCharsets.UTF_8));
            return;
        }
        ex.getResponseHeaders().set("Cache-Control", "no-cache");
        serveFile(ex, f, MIME.getOrDefault(ext(f), "application/octet-stream"));
    }

    // ------------------------------------------------------------ file serving

    /** Serves a file and honours "Range: bytes=a-b" so browsers can seek and mobile players can stream. */
    static void serveFile(HttpExchange ex, Path file, String mime) throws IOException {
        long size = Files.size(file);
        Headers h = ex.getResponseHeaders();
        h.set("Content-Type", mime);
        h.set("Accept-Ranges", "bytes");

        long start = 0, end = size - 1;
        int status = 200;
        String range = ex.getRequestHeaders().getFirst("Range");
        if (range != null && range.startsWith("bytes=")) {
            try {
                String[] p = range.substring(6).split("-", 2);
                if (p[0].isEmpty()) {
                    start = Math.max(0, size - Long.parseLong(p[1]));
                } else {
                    start = Long.parseLong(p[0]);
                    if (p.length > 1 && !p[1].isBlank()) end = Math.min(end, Long.parseLong(p[1]));
                }
                if (start > end || start >= size) {
                    h.set("Content-Range", "bytes */" + size);
                    ex.sendResponseHeaders(416, -1);
                    return;
                }
                status = 206;
                h.set("Content-Range", "bytes " + start + "-" + end + "/" + size);
            } catch (NumberFormatException e) {
                start = 0; end = size - 1; status = 200;
            }
        }

        long length = end - start + 1;
        if ("HEAD".equals(ex.getRequestMethod())) { ex.sendResponseHeaders(status, -1); return; }
        ex.sendResponseHeaders(status, length);
        try (OutputStream os = ex.getResponseBody(); RandomAccessFile raf = new RandomAccessFile(file.toFile(), "r")) {
            raf.seek(start);
            byte[] buf = new byte[64 * 1024];
            long left = length;
            while (left > 0) {
                int n = raf.read(buf, 0, (int) Math.min(buf.length, left));
                if (n < 0) break;
                os.write(buf, 0, n);
                left -= n;
            }
        } catch (IOException clientClosed) {
            // browser cancelled request (normal when seeking or skipping)
        }
    }

    static void send(HttpExchange ex, int status, String type, byte[] body) throws IOException {
        ex.getResponseHeaders().set("Content-Type", type);
        addCors(ex);
        if ("HEAD".equals(ex.getRequestMethod())) { ex.sendResponseHeaders(status, -1); return; }
        ex.sendResponseHeaders(status, body.length);
        try (OutputStream os = ex.getResponseBody()) { os.write(body); }
    }

    static void addCors(HttpExchange ex) {
        ex.getResponseHeaders().set("Access-Control-Allow-Origin",  "*");
        ex.getResponseHeaders().set("Access-Control-Allow-Headers", "X-Filename, Content-Type");
        ex.getResponseHeaders().set("Access-Control-Allow-Methods", "GET, HEAD, POST, OPTIONS");
    }

    static HttpHandler safe(HttpHandler inner) {
        return ex -> {
            try {
                String m = ex.getRequestMethod();
                if (!m.equals("GET") && !m.equals("HEAD")) {
                    ex.getResponseHeaders().set("Allow", "GET, HEAD");
                    ex.sendResponseHeaders(405, -1);
                    return;
                }
                inner.handle(ex);
            } catch (Exception e) {
                try { ex.sendResponseHeaders(500, -1); } catch (IOException ignored) { }
            } finally {
                ex.close();
            }
        };
    }

    // ----------------------------------------------------------------- library

    static Path cacheDir() { return musicDir.resolve(".headset-cache"); }
    static Path coverCacheDir() { return cacheDir().resolve("covers"); }
    static Path metaCacheFile() { return cacheDir().resolve("metadata.json"); }

    static boolean isCachePath(Path p) {
        for (Path part : musicDir.relativize(p)) {
            if (".headset-cache".equals(part.toString())) return true;
        }
        return false;
    }

    /** Cheap fingerprint of the music folder so the track list is rebuilt only when files change. */
    static long libraryKey() throws IOException {
        long key = 17;
        try (Stream<Path> s = Files.walk(musicDir)) {
            for (Path p : (Iterable<Path>) s::iterator) {
                if (!Files.isRegularFile(p) || isCachePath(p)) continue;
                String e = ext(p);
                if (!AUDIO.contains(e) && !IMAGE_EXT.contains(e)) continue;
                key = key * 31 + p.toString().hashCode();
                key = key * 31 + Long.hashCode(Files.size(p));
                key = key * 31 + Long.hashCode(Files.getLastModifiedTime(p).toMillis());
            }
        }
        return key;
    }

    static List<Track> scan() throws IOException {
        ensureMetaLoaded();
        long key = libraryKey();
        List<Track> cached = trackCache;
        if (cached != null && key == trackCacheKey) return cached;
        synchronized (MusicServer.class) {
            if (trackCache != null && key == trackCacheKey) return trackCache;
            try (Stream<Path> s = Files.walk(musicDir)) {
                trackCache = s.filter(Files::isRegularFile)
                        .filter(p -> !isCachePath(p))
                        .filter(p -> AUDIO.contains(ext(p)))
                        .sorted()
                        .map(MusicServer::toTrack)
                        .toList();
            }
            trackCacheKey = key;
            return trackCache;
        }
    }

    static Track toTrack(Path p) {
        String rel = musicDir.relativize(p).toString().replace('\\', '/');
        String id  = Base64.getUrlEncoder().withoutPadding().encodeToString(rel.getBytes(StandardCharsets.UTF_8));
        String name = baseName(p);
        String fileArtist = "", fileTitle = name;
        int sep = name.indexOf(" - ");
        if (sep > 0) { fileArtist = name.substring(0, sep).trim(); fileTitle = name.substring(sep + 3).trim(); }
        else {
            int tilde = name.indexOf(" ~ ");
            if (tilde > 0) { fileArtist = name.substring(0, tilde).trim(); fileTitle = name.substring(tilde + 3).trim(); }
        }

        AudioTags tags = readAudioTags(p);
        MetaEntry meta = metaCache.get(rel);

        String title       = firstNonBlank(tags.title(),       meta != null ? meta.title : "",       fileTitle);
        String artist      = firstNonBlank(tags.artist(),      meta != null ? meta.artist : "",      fileArtist);
        String albumArtist = firstNonBlank(tags.albumArtist(), meta != null ? meta.albumArtist : "", artist);
        String album       = firstNonBlank(tags.album(),       meta != null ? meta.album : "",       "");

        boolean hasFileCover = findCoverFile(p, id) != null;
        boolean hasEmbedded  = tags.coverBytes() != null && tags.coverBytes().length > 0;
        boolean hasCover     = hasFileCover || hasEmbedded;

        if (!hasCover || albumArtist.isBlank() || album.isBlank()) {
            if (meta == null || !meta.lookedUp) {
                scheduleLookup(p, rel, id);
            }
        }
        return new Track(id, title, artist, albumArtist, album, p, hasCover);
    }

    static String firstNonBlank(String... values) {
        for (String v : values) {
            if (v != null && !v.isBlank()) return v.trim();
        }
        return "";
    }

    /** song.mp3 -> song.jpg|png|webp, cover.* / folder.* in same directory, or cached artwork. */
    static Path findCoverFile(Path song) {
        String rel = musicDir.relativize(song).toString().replace('\\', '/');
        String id  = Base64.getUrlEncoder().withoutPadding().encodeToString(rel.getBytes(StandardCharsets.UTF_8));
        return findCoverFile(song, id);
    }

    static Path findCoverFile(Path song, String id) {
        Path dir = song.getParent();
        for (String base : List.of(baseName(song), "cover", "folder")) {
            for (String e : IMAGE_EXT) {
                Path c = dir.resolve(base + "." + e);
                if (Files.isRegularFile(c)) return c;
            }
        }
        MetaEntry meta = metaCache.get(musicDir.relativize(song).toString().replace('\\', '/'));
        if (meta != null && !meta.coverFile.isBlank()) {
            Path c = coverCacheDir().resolve(meta.coverFile).normalize();
            if (c.startsWith(coverCacheDir()) && Files.isRegularFile(c)) return c;
        }
        for (String e : IMAGE_EXT) {
            Path c = coverCacheDir().resolve(id + "." + e);
            if (Files.isRegularFile(c)) return c;
        }
        return null;
    }

    // ----------------------------------------------------------------- auto-identification & cache

    static void scheduleLookup(Path song, String rel, String id) {
        if (!lookupInFlight.add(rel)) return;
        lookupExecutor.submit(() -> {
            try {
                if (identifyAndCache(song, rel, id, false)) {
                    trackCache = null;
                    trackCacheKey = Long.MIN_VALUE;
                }
            } finally {
                lookupInFlight.remove(rel);
            }
        });
    }

    static boolean identifyAndCache(Path song, String rel, String id, boolean force) {
        MetaEntry existing = metaCache.get(rel);
        if (!force && existing != null && existing.lookedUp) return false;

        AudioTags tags = readAudioTags(song);
        boolean hasFileCover = findCoverFile(song, id) != null;
        boolean hasEmbedded  = tags.coverBytes() != null && tags.coverBytes().length > 0;
        boolean needCover    = !hasFileCover && !hasEmbedded;
        boolean needMeta     = tags.artist().isBlank() || tags.albumArtist().isBlank() || tags.album().isBlank();
        if (!needCover && !needMeta) {
            MetaEntry done = existing != null ? existing : new MetaEntry();
            done.lookedUp = true;
            metaCache.put(rel, done);
            saveMetaCache();
            return false;
        }

        String query = buildSearchQuery(song, tags);
        if (query.isBlank()) {
            MetaEntry done = existing != null ? existing : new MetaEntry();
            done.lookedUp = true;
            metaCache.put(rel, done);
            saveMetaCache();
            return false;
        }

        MetaEntry entry = existing != null ? existing : new MetaEntry();
        entry.lookedUp = true;
        boolean updated = false;

        try {
            String url = "https://itunes.apple.com/search?term="
                    + URLEncoder.encode(query, StandardCharsets.UTF_8)
                    + "&media=music&entity=song&limit=5";
            HttpRequest req = HttpRequest.newBuilder(URI.create(url))
                    .timeout(Duration.ofSeconds(5))
                    .header("User-Agent", "HeadSetPlayer/1.0")
                    .GET()
                    .build();
            HttpResponse<String> resp = httpClient.send(req, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
            if (resp.statusCode() == 200) {
                Map<String, String> match = pickBestItunesMatch(resp.body(), query);
                if (match != null) {
                    String trackName   = match.getOrDefault("trackName", "");
                    String artistName  = match.getOrDefault("artistName", "");
                    String albumArtist = match.getOrDefault("collectionArtistName", "");
                    if (albumArtist.isBlank()) albumArtist = artistName;
                    String albumName   = match.getOrDefault("collectionName", "");
                    String artUrl      = match.getOrDefault("artworkUrl100", "");

                    if (tags.title().isBlank() && !trackName.isBlank()) { entry.title = trackName; updated = true; }
                    if (tags.artist().isBlank() && !artistName.isBlank()) { entry.artist = artistName; updated = true; }
                    if (tags.albumArtist().isBlank() && !albumArtist.isBlank()) { entry.albumArtist = albumArtist; updated = true; }
                    if (tags.album().isBlank() && !albumName.isBlank()) { entry.album = albumName; updated = true; }

                    if (needCover && !artUrl.isBlank()) {
                        String hiRes = artUrl.replaceAll("\\d+x\\d+bb", "600x600bb");
                        String saved = downloadCover(hiRes, id);
                        if (saved == null && !hiRes.equals(artUrl)) saved = downloadCover(artUrl, id);
                        if (saved != null) {
                            entry.coverFile = saved;
                            updated = true;
                        }
                    }
                }
            }
        } catch (Exception ignored) {
            // Offline or API timeout: still mark lookedUp for this session, or leave retryable on next run if needed
        }

        metaCache.put(rel, entry);
        saveMetaCache();
        return updated;
    }

    static String buildSearchQuery(Path song, AudioTags tags) {
        String artist = tags.artist();
        String title  = tags.title();
        if (!artist.isBlank() && !title.isBlank()) {
            return cleanQueryText(artist + " " + title);
        }
        String name = baseName(song);
        name = name.replace(" ~ ", " ").replace(" - ", " ");
        return cleanQueryText(name);
    }

    static String cleanQueryText(String raw) {
        if (raw == null) return "";
        String s = raw;
        s = s.replaceAll("\\[[^\\]]*\\]", " ");
        s = s.replaceAll("(?i)\\((official\\s*(audio|video|music\\s*video|lyric\\s*video|visualizer)|lyrics?|audio|hd|4k|hq|explicit|remastered[^)]*)\\)", " ");
        s = s.replaceAll("(?i)\\b(ft\\.?|feat\\.?)\\s+", " ");
        s = s.replace('_', ' ').replace('~', ' ');
        s = s.replaceAll("\\s+", " ").trim();
        return s;
    }

    static String downloadCover(String imageUrl, String id) {
        try {
            HttpRequest req = HttpRequest.newBuilder(URI.create(imageUrl))
                    .timeout(Duration.ofSeconds(5))
                    .header("User-Agent", "HeadSetPlayer/1.0")
                    .GET()
                    .build();
            HttpResponse<byte[]> resp = httpClient.send(req, HttpResponse.BodyHandlers.ofByteArray());
            if (resp.statusCode() != 200 || resp.body() == null || resp.body().length < 256) return null;
            byte[] bytes = resp.body();
            String mime = detectImageMime(bytes, resp.headers().firstValue("Content-Type").orElse("image/jpeg"));
            String ext = "image/png".equals(mime) ? "png" : "image/webp".equals(mime) ? "webp" : "jpg";
            Files.createDirectories(coverCacheDir());
            String fileName = id + "." + ext;
            Files.write(coverCacheDir().resolve(fileName), bytes,
                    StandardOpenOption.CREATE, StandardOpenOption.TRUNCATE_EXISTING);
            return fileName;
        } catch (Exception e) {
            return null;
        }
    }

    static Map<String, String> pickBestItunesMatch(String jsonBody, String query) {
        int idx = jsonBody.indexOf("\"results\"");
        if (idx < 0) return null;
        int arrStart = jsonBody.indexOf('[', idx);
        if (arrStart < 0) return null;
        List<Map<String, String>> items = parseJsonObjectsInArray(jsonBody, arrStart);
        if (items.isEmpty()) return null;

        String[] tokens = query.toLowerCase(Locale.ROOT).split("\\s+");
        Map<String, String> best = items.get(0);
        int bestScore = -1;
        for (Map<String, String> item : items) {
            String hay = (item.getOrDefault("trackName", "") + " "
                    + item.getOrDefault("artistName", "") + " "
                    + item.getOrDefault("collectionName", "")).toLowerCase(Locale.ROOT);
            int score = 0;
            for (String tok : tokens) {
                if (tok.length() >= 2 && hay.contains(tok)) score++;
            }
            if (!item.getOrDefault("artworkUrl100", "").isBlank()) score += 1;
            if (score > bestScore) {
                bestScore = score;
                best = item;
            }
        }
        return best;
    }

    static List<Map<String, String>> parseJsonObjectsInArray(String s, int arrStart) {
        List<Map<String, String>> out = new ArrayList<>();
        int i = arrStart + 1, n = s.length();
        while (i < n) {
            char c = s.charAt(i);
            if (c == ']') break;
            if (c == '{') {
                int end = findMatchingBrace(s, i);
                if (end < 0) break;
                out.add(parseFlatJsonObject(s.substring(i, end + 1)));
                i = end + 1;
            } else {
                i++;
            }
        }
        return out;
    }

    static int findMatchingBrace(String s, int openIdx) {
        int depth = 0;
        boolean inStr = false;
        for (int i = openIdx; i < s.length(); i++) {
            char c = s.charAt(i);
            if (inStr) {
                if (c == '\\') i++;
                else if (c == '"') inStr = false;
            } else {
                if (c == '"') inStr = true;
                else if (c == '{') depth++;
                else if (c == '}') {
                    depth--;
                    if (depth == 0) return i;
                }
            }
        }
        return -1;
    }

    static Map<String, String> parseFlatJsonObject(String obj) {
        Map<String, String> map = new HashMap<>();
        Pattern p = Pattern.compile("\"((?:\\\\.|[^\"\\\\])*)\"\\s*:\\s*(?:\"((?:\\\\.|[^\"\\\\])*)\"|(true|false|null|-?\\d+(?:\\.\\d+)?))");
        Matcher m = p.matcher(obj);
        while (m.find()) {
            String k = unescapeJson(m.group(1));
            String v = m.group(2) != null ? unescapeJson(m.group(2)) : m.group(3);
            if (v != null && !"null".equals(v)) map.put(k, v);
        }
        return map;
    }

    static String unescapeJson(String s) {
        StringBuilder sb = new StringBuilder(s.length());
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c == '\\' && i + 1 < s.length()) {
                char n = s.charAt(++i);
                switch (n) {
                    case '"' -> sb.append('"');
                    case '\\' -> sb.append('\\');
                    case '/' -> sb.append('/');
                    case 'n' -> sb.append('\n');
                    case 'r' -> sb.append('\r');
                    case 't' -> sb.append('\t');
                    case 'u' -> {
                        if (i + 4 < s.length()) {
                            try {
                                sb.append((char) Integer.parseInt(s.substring(i + 1, i + 5), 16));
                                i += 4;
                            } catch (NumberFormatException ignored) {}
                        }
                    }
                    default -> sb.append(n);
                }
            } else {
                sb.append(c);
            }
        }
        return sb.toString();
    }

    static void ensureMetaLoaded() {
        if (metaLoaded) return;
        synchronized (metaCache) {
            if (metaLoaded) return;
            Path file = metaCacheFile();
            if (Files.isRegularFile(file)) {
                try {
                    String content = Files.readString(file, StandardCharsets.UTF_8);
                    int i = 0, n = content.length();
                    while (i < n) {
                        int q1 = content.indexOf('"', i);
                        if (q1 < 0) break;
                        int q2 = findStringEnd(content, q1);
                        if (q2 < 0) break;
                        String key = unescapeJson(content.substring(q1 + 1, q2));
                        int colon = content.indexOf(':', q2 + 1);
                        if (colon < 0) break;
                        int objStart = content.indexOf('{', colon + 1);
                        if (objStart < 0) break;
                        int objEnd = findMatchingBrace(content, objStart);
                        if (objEnd < 0) break;
                        Map<String, String> fields = parseFlatJsonObject(content.substring(objStart, objEnd + 1));
                        MetaEntry e = new MetaEntry();
                        e.title = fields.getOrDefault("title", "");
                        e.artist = fields.getOrDefault("artist", "");
                        e.albumArtist = fields.getOrDefault("albumArtist", "");
                        e.album = fields.getOrDefault("album", "");
                        e.coverFile = fields.getOrDefault("coverFile", "");
                        e.lookedUp = "true".equals(fields.get("lookedUp"));
                        metaCache.put(key, e);
                        i = objEnd + 1;
                    }
                } catch (Exception ignored) {}
            }
            metaLoaded = true;
        }
    }

    static int findStringEnd(String s, int openQuote) {
        for (int i = openQuote + 1; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c == '\\') i++;
            else if (c == '"') return i;
        }
        return -1;
    }

    static void saveMetaCache() {
        synchronized (metaCache) {
            try {
                Files.createDirectories(cacheDir());
                StringBuilder sb = new StringBuilder("{\n");
                boolean first = true;
                for (Map.Entry<String, MetaEntry> entry : metaCache.entrySet()) {
                    if (!first) sb.append(",\n");
                    first = false;
                    MetaEntry v = entry.getValue();
                    sb.append("  ").append(json(entry.getKey())).append(": {")
                      .append("\"title\":").append(json(v.title))
                      .append(",\"artist\":").append(json(v.artist))
                      .append(",\"albumArtist\":").append(json(v.albumArtist))
                      .append(",\"album\":").append(json(v.album))
                      .append(",\"coverFile\":").append(json(v.coverFile))
                      .append(",\"lookedUp\":").append(v.lookedUp)
                      .append('}');
                }
                sb.append("\n}\n");
                Files.writeString(metaCacheFile(), sb.toString(), StandardCharsets.UTF_8,
                        StandardOpenOption.CREATE, StandardOpenOption.TRUNCATE_EXISTING);
            } catch (IOException ignored) {}
        }
    }

    // ----------------------------------------------------------------- embedded audio tag & artwork parser

    static AudioTags readAudioTags(Path file) {
        String e = ext(file);
        try {
            if ("mp3".equals(e)) return readMp3Tags(file);
            if ("m4a".equals(e) || "aac".equals(e)) return readMp4Tags(file);
            if ("flac".equals(e)) return readFlacTags(file);
        } catch (Exception ignored) {}
        return new AudioTags("", "", "", "", null, null);
    }

    static AudioTags readMp3Tags(Path file) throws IOException {
        String title = "", artist = "", albumArtist = "", album = "";
        byte[] coverBytes = null;
        String coverMime = null;

        try (RandomAccessFile raf = new RandomAccessFile(file.toFile(), "r")) {
            if (raf.length() < 10) return new AudioTags("", "", "", "", null, null);
            byte[] hdr = new byte[10];
            raf.readFully(hdr);
            if (hdr[0] != 'I' || hdr[1] != 'D' || hdr[2] != '3') {
                return new AudioTags("", "", "", "", null, null);
            }
            int major = hdr[3] & 0xFF;
            int flags = hdr[5] & 0xFF;
            int tagSize = syncsafeInt(hdr, 6);
            if (major < 2 || major > 4 || tagSize <= 0) {
                return new AudioTags("", "", "", "", null, null);
            }
            int readLen = (int) Math.min(tagSize, Math.min(16 * 1024 * 1024, raf.length() - 10));
            byte[] tag = new byte[readLen];
            raf.readFully(tag);
            if (major < 4 && (flags & 0x80) != 0) {
                tag = undoUnsync(tag);
            }

            int pos = 0;
            if ((flags & 0x40) != 0 && tag.length >= 4) {
                int extSize = major == 4 ? syncsafeInt(tag, 0) : bigEndianInt(tag, 0);
                pos += (major == 4 ? extSize : extSize + 4);
            }

            while (pos < tag.length) {
                String frameId;
                int frameSize;
                int frameFlags = 0;
                int headerLen;
                if (major == 2) {
                    if (pos + 6 > tag.length) break;
                    if (tag[pos] == 0) break;
                    frameId = new String(tag, pos, 3, StandardCharsets.ISO_8859_1);
                    frameSize = ((tag[pos + 3] & 0xFF) << 16) | ((tag[pos + 4] & 0xFF) << 8) | (tag[pos + 5] & 0xFF);
                    headerLen = 6;
                } else {
                    if (pos + 10 > tag.length) break;
                    if (tag[pos] == 0) break;
                    frameId = new String(tag, pos, 4, StandardCharsets.ISO_8859_1);
                    frameSize = major == 4 ? syncsafeInt(tag, pos + 4) : bigEndianInt(tag, pos + 4);
                    frameFlags = ((tag[pos + 8] & 0xFF) << 8) | (tag[pos + 9] & 0xFF);
                    headerLen = 10;
                }
                if (frameSize <= 0 || pos + headerLen + frameSize > tag.length) break;

                byte[] data = Arrays.copyOfRange(tag, pos + headerLen, pos + headerLen + frameSize);
                if (major == 4 && (frameFlags & 0x0002) != 0) {
                    data = undoUnsync(data);
                }

                switch (frameId) {
                    case "TIT2", "TT2" -> title = decodeId3Text(data);
                    case "TPE1", "TP1" -> artist = decodeId3Text(data);
                    case "TPE2", "TP2" -> albumArtist = decodeId3Text(data);
                    case "TALB", "TAL" -> album = decodeId3Text(data);
                    case "APIC", "PIC" -> {
                        if (coverBytes == null && data.length > 4) {
                            byte[] img = extractId3Picture(data, "PIC".equals(frameId));
                            if (img != null && img.length > 32) {
                                coverBytes = img;
                                coverMime = detectImageMime(img, "image/jpeg");
                            }
                        }
                    }
                    default -> {}
                }
                pos += headerLen + frameSize;
            }
        }
        return new AudioTags(title, artist, albumArtist, album, coverBytes, coverMime);
    }

    static int syncsafeInt(byte[] b, int o) {
        return ((b[o] & 0x7F) << 21) | ((b[o + 1] & 0x7F) << 14) | ((b[o + 2] & 0x7F) << 7) | (b[o + 3] & 0x7F);
    }

    static int bigEndianInt(byte[] b, int o) {
        return ((b[o] & 0xFF) << 24) | ((b[o + 1] & 0xFF) << 16) | ((b[o + 2] & 0xFF) << 8) | (b[o + 3] & 0xFF);
    }

    static byte[] undoUnsync(byte[] in) {
        byte[] out = new byte[in.length];
        int j = 0;
        for (int i = 0; i < in.length; i++) {
            out[j++] = in[i];
            if ((in[i] & 0xFF) == 0xFF && i + 1 < in.length && in[i + 1] == 0x00) {
                i++;
            }
        }
        return Arrays.copyOf(out, j);
    }

    static String decodeId3Text(byte[] data) {
        if (data.length <= 1) return "";
        int enc = data[0] & 0xFF;
        Charset cs = switch (enc) {
            case 1 -> StandardCharsets.UTF_16;
            case 2 -> StandardCharsets.UTF_16BE;
            case 3 -> StandardCharsets.UTF_8;
            default -> StandardCharsets.ISO_8859_1;
        };
        String s = new String(data, 1, data.length - 1, cs);
        int nul = s.indexOf('\0');
        if (nul >= 0) s = s.substring(0, nul);
        return s.trim();
    }

    static byte[] extractId3Picture(byte[] data, boolean isV22) {
        int enc = data[0] & 0xFF;
        int pos = 1;
        if (isV22) {
            pos += 3; // 3-char image format e.g. JPG/PNG
        } else {
            while (pos < data.length && data[pos] != 0) pos++;
            pos++; // skip null terminator of MIME
        }
        if (pos >= data.length) return null;
        pos++; // skip picture type byte
        if (enc == 1 || enc == 2) {
            while (pos + 1 < data.length && !(data[pos] == 0 && data[pos + 1] == 0)) pos += 2;
            pos += 2;
        } else {
            while (pos < data.length && data[pos] != 0) pos++;
            pos++;
        }
        if (pos >= data.length) return null;
        return Arrays.copyOfRange(data, pos, data.length);
    }

    static AudioTags readMp4Tags(Path file) throws IOException {
        String title = "", artist = "", albumArtist = "", album = "";
        byte[] coverBytes = null;
        String coverMime = null;
        try (RandomAccessFile raf = new RandomAccessFile(file.toFile(), "r")) {
            long len = raf.length();
            long[] ilst = findMp4Box(raf, 0, len, List.of("moov", "udta", "meta", "ilst"), 0);
            if (ilst == null) return new AudioTags("", "", "", "", null, null);
            long pos = ilst[0], end = ilst[1];
            byte[] hdr = new byte[8];
            while (pos + 8 <= end) {
                raf.seek(pos);
                raf.readFully(hdr);
                long size = Integer.toUnsignedLong(bigEndianInt(hdr, 0));
                if (size < 8 || pos + size > end) break;
                String atom = new String(hdr, 4, 4, StandardCharsets.ISO_8859_1);
                byte[] val = readMp4DataAtom(raf, pos + 8, pos + size);
                if (val != null) {
                    switch (atom) {
                        case "\u00A9nam" -> title = new String(val, StandardCharsets.UTF_8).trim();
                        case "\u00A9ART" -> artist = new String(val, StandardCharsets.UTF_8).trim();
                        case "aART" -> albumArtist = new String(val, StandardCharsets.UTF_8).trim();
                        case "\u00A9alb" -> album = new String(val, StandardCharsets.UTF_8).trim();
                        case "covr" -> {
                            if (coverBytes == null && val.length > 32) {
                                coverBytes = val;
                                coverMime = detectImageMime(val, "image/jpeg");
                            }
                        }
                        default -> {}
                    }
                }
                pos += size;
            }
        }
        return new AudioTags(title, artist, albumArtist, album, coverBytes, coverMime);
    }

    static long[] findMp4Box(RandomAccessFile raf, long start, long end, List<String> path, int depth) throws IOException {
        if (depth >= path.size()) return new long[]{start, end};
        String target = path.get(depth);
        long pos = start;
        byte[] hdr = new byte[8];
        while (pos + 8 <= end) {
            raf.seek(pos);
            raf.readFully(hdr);
            long size = Integer.toUnsignedLong(bigEndianInt(hdr, 0));
            if (size < 8 || pos + size > end) break;
            String atom = new String(hdr, 4, 4, StandardCharsets.ISO_8859_1);
            if (target.equals(atom)) {
                long childStart = pos + 8 + ("meta".equals(atom) ? 4 : 0);
                return findMp4Box(raf, childStart, pos + size, path, depth + 1);
            }
            pos += size;
        }
        return null;
    }

    static byte[] readMp4DataAtom(RandomAccessFile raf, long start, long end) throws IOException {
        long pos = start;
        byte[] hdr = new byte[8];
        while (pos + 8 <= end) {
            raf.seek(pos);
            raf.readFully(hdr);
            long size = Integer.toUnsignedLong(bigEndianInt(hdr, 0));
            if (size < 16 || pos + size > end) break;
            String atom = new String(hdr, 4, 4, StandardCharsets.ISO_8859_1);
            if ("data".equals(atom)) {
                int payloadLen = (int) Math.min(size - 16, 16 * 1024 * 1024);
                byte[] out = new byte[payloadLen];
                raf.seek(pos + 16);
                raf.readFully(out);
                return out;
            }
            pos += size;
        }
        return null;
    }

    static AudioTags readFlacTags(Path file) throws IOException {
        String title = "", artist = "", albumArtist = "", album = "";
        byte[] coverBytes = null;
        String coverMime = null;
        try (RandomAccessFile raf = new RandomAccessFile(file.toFile(), "r")) {
            byte[] magic = new byte[4];
            if (raf.length() < 8) return new AudioTags("", "", "", "", null, null);
            raf.readFully(magic);
            if (!"fLaC".equals(new String(magic, StandardCharsets.ISO_8859_1))) {
                return new AudioTags("", "", "", "", null, null);
            }
            boolean last = false;
            byte[] bh = new byte[4];
            while (!last && raf.getFilePointer() + 4 <= raf.length()) {
                raf.readFully(bh);
                last = (bh[0] & 0x80) != 0;
                int type = bh[0] & 0x7F;
                int len = ((bh[1] & 0xFF) << 16) | ((bh[2] & 0xFF) << 8) | (bh[3] & 0xFF);
                if (len <= 0 || len > 16 * 1024 * 1024 || raf.getFilePointer() + len > raf.length()) break;
                if (type == 4) {
                    byte[] blk = new byte[len];
                    raf.readFully(blk);
                    ByteBuffer bb = ByteBuffer.wrap(blk).order(ByteOrder.LITTLE_ENDIAN);
                    int vLen = bb.getInt();
                    if (vLen >= 0 && bb.remaining() >= vLen + 4) {
                        bb.position(bb.position() + vLen);
                        int count = bb.getInt();
                        for (int i = 0; i < count && bb.remaining() >= 4; i++) {
                            int cLen = bb.getInt();
                            if (cLen < 0 || bb.remaining() < cLen) break;
                            byte[] cb = new byte[cLen];
                            bb.get(cb);
                            String kv = new String(cb, StandardCharsets.UTF_8);
                            int eq = kv.indexOf('=');
                            if (eq > 0) {
                                String k = kv.substring(0, eq).toUpperCase(Locale.ROOT);
                                String v = kv.substring(eq + 1).trim();
                                switch (k) {
                                    case "TITLE" -> title = v;
                                    case "ARTIST" -> artist = v;
                                    case "ALBUMARTIST", "ALBUM ARTIST" -> albumArtist = v;
                                    case "ALBUM" -> album = v;
                                    default -> {}
                                }
                            }
                        }
                    }
                } else if (type == 6 && coverBytes == null) {
                    byte[] blk = new byte[len];
                    raf.readFully(blk);
                    ByteBuffer bb = ByteBuffer.wrap(blk).order(ByteOrder.BIG_ENDIAN);
                    if (bb.remaining() >= 32) {
                        bb.getInt(); // picture type
                        int mimeLen = bb.getInt();
                        if (mimeLen >= 0 && bb.remaining() >= mimeLen + 4) {
                            bb.position(bb.position() + mimeLen);
                            int descLen = bb.getInt();
                            if (descLen >= 0 && bb.remaining() >= descLen + 20) {
                                bb.position(bb.position() + descLen + 16);
                                int picLen = bb.getInt();
                                if (picLen > 32 && bb.remaining() >= picLen) {
                                    coverBytes = new byte[picLen];
                                    bb.get(coverBytes);
                                    coverMime = detectImageMime(coverBytes, "image/jpeg");
                                }
                            }
                        }
                    }
                } else {
                    raf.seek(raf.getFilePointer() + len);
                }
            }
        }
        return new AudioTags(title, artist, albumArtist, album, coverBytes, coverMime);
    }

    static String detectImageMime(byte[] b, String fallback) {
        if (b.length >= 3 && (b[0] & 0xFF) == 0xFF && (b[1] & 0xFF) == 0xD8 && (b[2] & 0xFF) == 0xFF) return "image/jpeg";
        if (b.length >= 4 && (b[0] & 0xFF) == 0x89 && b[1] == 'P' && b[2] == 'N' && b[3] == 'G') return "image/png";
        if (b.length >= 12 && b[0] == 'R' && b[1] == 'I' && b[2] == 'F' && b[3] == 'F'
                && b[8] == 'W' && b[9] == 'E' && b[10] == 'B' && b[11] == 'P') return "image/webp";
        return fallback;
    }

    /** Turns an id from the URL back into a file, refusing anything outside the music folder. */
    static Path resolve(String id) {
        try {
            String rel = new String(Base64.getUrlDecoder().decode(id), StandardCharsets.UTF_8);
            Path p     = musicDir.resolve(rel).normalize();
            return p.startsWith(musicDir) && Files.isRegularFile(p) && AUDIO.contains(ext(p)) ? p : null;
        } catch (IllegalArgumentException e) {
            return null;
        }
    }

    // ----------------------------------------------------------------- helpers

    static String ext(Path p) {
        String n = p.getFileName().toString();
        int d = n.lastIndexOf('.');
        return d < 0 ? "" : n.substring(d + 1).toLowerCase();
    }

    static String baseName(Path p) {
        String n = p.getFileName().toString();
        int d = n.lastIndexOf('.');
        return d > 0 ? n.substring(0, d) : n;
    }

    static String json(String s) {
        StringBuilder b = new StringBuilder("\"");
        for (char c : s.toCharArray()) {
            switch (c) {
                case '"'  -> b.append("\\\"");
                case '\\' -> b.append("\\\\");
                case '\n' -> b.append("\\n");
                case '\r' -> b.append("\\r");
                case '\t' -> b.append("\\t");
                default   -> { if (c < 0x20) b.append(String.format("\\u%04x", (int) c)); else b.append(c); }
            }
        }
        return b.append('"').toString();
    }

    static List<String> lanAddresses() {
        List<String> out = new ArrayList<>();
        try {
            for (NetworkInterface ni : Collections.list(NetworkInterface.getNetworkInterfaces())) {
                if (!ni.isUp() || ni.isLoopback()) continue;
                for (InetAddress a : Collections.list(ni.getInetAddresses()))
                    if (a instanceof Inet4Address && a.isSiteLocalAddress()) out.add(a.getHostAddress());
            }
        } catch (SocketException ignored) { }
        return out;
    }
}
