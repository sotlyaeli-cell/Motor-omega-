package com.arias.sonavia;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.SharedPreferences;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.media.AudioAttributes;
import android.media.AudioFocusRequest;
import android.media.AudioManager;
import android.media.MediaMetadata;
import android.media.session.MediaSession;
import android.media.session.PlaybackState;
import android.net.Uri;
import android.os.Build;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;

import androidx.media3.common.MediaItem;
import androidx.media3.common.PlaybackException;
import androidx.media3.common.Player;
import androidx.media3.exoplayer.ExoPlayer;

import com.arias.alfamusic.AlfaHls;
import com.arias.alfamusic.CazadorRoute;
import com.arias.extractoromega.OmegaDownloader;
import com.arias.extractoromega.OmegaExtractor;
import com.arias.extractoromega.OmegaLibrary;
import com.arias.extractoromega.OmegaMotor;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Random;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Sonavia 0.4: app nueva de prueba del MOTOR OMEGA UNICO.
 * Alfa y Redivider no se tocan. Principales solo las rutas que
 * funcionan: HLS IOS_PRODUCER, clasica IOS_PRODUCER, VISIONOS segun
 * memoria local, HLS VISIONOS ultimo recurso, WEB_REMIX cazador
 * respaldo final. Las puertas HLS paralelo x2 y Cazador se enchufan
 * desde la capa probada de Alfa sin duplicar logica.
 */
public final class SonaviaService extends Service {
    public interface Listener { void onState(); }
    public static SonaviaService instance;
    public static Listener listener;

    public static final OmegaMotor motor = new OmegaMotor();
    private static boolean motorReady;

    public static synchronized void initMotor(Context ctx) {
        if (motorReady) return;
        motorReady = true;
        final SharedPreferences p = ctx.getSharedPreferences(
                "sonavia", Context.MODE_PRIVATE);
        motor.extractor().setStateStore(new OmegaExtractor.StateStore() {
            public String load() { return p.getString("omega_state", ""); }
            public void save(String s) {
                p.edit().putString("omega_state", s).apply();
            }
        });
        motor.setMotorStateStore(new OmegaExtractor.StateStore() {
            public String load() { return p.getString("motor_state", ""); }
            public void save(String s) {
                p.edit().putString("motor_state", s).apply();
            }
        });
        String lib = p.getString("library", "");
        if (!lib.isEmpty()) {
            try { motor.library().restore(lib); } catch (Exception ignored) { }
        }
        // Puerta HLS paralelo x2 de Alfa, con escalon 233 de emergencia.
        motor.setHlsDownloader((masterUrl, origin, saver, dest, progress,
                token, userAgent) -> {
            AlfaHls.Progress ap = (done, total, sd, st) -> {
                if (progress != null) progress.onProgress(done, total);
            };
            AlfaHls.Result r;
            try {
                r = AlfaHls.download(masterUrl, origin, saver, dest, ap,
                        token, userAgent);
            } catch (AlfaHls.StallException stall) {
                if (saver) throw stall;
                r = AlfaHls.download(masterUrl, origin, true, dest, ap,
                        token, userAgent);
            }
            OmegaMotor.Outcome o = new OmegaMotor.Outcome();
            o.file = r.file; o.bytes = r.bytes; o.complete = r.complete;
            o.cancelled = r.cancelled; o.segmentsDone = r.segmentsDone;
            o.segments = r.segments;
            o.detail = "HLS " + origin + " itag " + r.itag + " "
                    + r.segmentsDone + "/" + r.segments + " segmentos";
            return o;
        });
        // Puerta del Cazador: ejecutor WebView probado en Alfa.
        final Context app = ctx.getApplicationContext();
        motor.setHunterDoor(new OmegaMotor.HunterDoor() {
            public OmegaExtractor.Audio resolveWebRemix(String videoId,
                    OmegaExtractor.Diag diag) throws Exception {
                return CazadorRoute.resolve(app, videoId,
                        OmegaExtractor.Quality.AAC, diag, null);
            }
            public OmegaMotor.Recipe currentRecipe() {
                return new OmegaMotor.Recipe(CazadorRoute.playerVersion,
                        CazadorRoute.recipeWords, CazadorRoute.nVerified,
                        CazadorRoute.rehunted);
            }
        });
        new Thread(() -> motor.refreshWebContext(false), "sonavia-web")
                .start();
    }

    public final List<OmegaExtractor.Item> queue = new ArrayList<>();
    public int index = -1;
    public OmegaExtractor.Item current;
    public boolean playing, loading, shuffle;
    public int repeat; // 0 no, 1 todo, 2 una
    public String status = "Elige una canción para empezar";
    public String lastBranch = "—";
    public int preparePercent = -1;

    private ExoPlayer player;
    private MediaSession session;
    private AudioManager audioManager;
    private AudioFocusRequest focusRequest;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final ExecutorService work = Executors.newSingleThreadExecutor();
    private final ExecutorService preloadWork =
            Executors.newSingleThreadExecutor();
    private SharedPreferences prefs;
    private int generation;
    private OmegaDownloader.SimpleCancelToken cancelToken;
    private Bitmap cover;
    private final Random random = new Random();

    private final BroadcastReceiver noisy = new BroadcastReceiver() {
        @Override public void onReceive(Context c, Intent i) { pause(); }
    };

    private final Runnable ticker = new Runnable() {
        @Override public void run() {
            if (player != null && current != null && playing) {
                long pos = player.getCurrentPosition();
                long dur = player.getDuration();
                if (dur > 0) motor.library().savePosition(
                        current.id, (int) pos, (int) dur);
            }
            notifyState();
            main.postDelayed(this, 1000);
        }
    };

    @Override public void onCreate() {
        super.onCreate();
        instance = this;
        initMotor(this);
        prefs = getSharedPreferences("sonavia", MODE_PRIVATE);
        audioManager = getSystemService(AudioManager.class);
        player = new ExoPlayer.Builder(this).build();
        player.setWakeMode(androidx.media3.common.C.WAKE_MODE_NETWORK);
        player.addListener(new Player.Listener() {
            @Override public void onPlaybackStateChanged(int state) {
                if (state == Player.STATE_ENDED) onEnded();
                if (state == Player.STATE_READY) {
                    loading = false;
                    playing = player.getPlayWhenReady();
                    status = "Sonando · " + lastBranch;
                    notifyState(); updateNotification();
                }
            }
            @Override public void onIsPlayingChanged(boolean isPlaying) {
                playing = isPlaying;
                notifyState(); updateNotification();
            }
            @Override public void onPlayerError(PlaybackException error) {
                loading = false; playing = false;
                status = "Error de reproducción: "
                        + error.getErrorCodeName();
                notifyState(); updateNotification();
            }
        });
        session = new MediaSession(this, "Sonavia");
        session.setCallback(new MediaSession.Callback() {
            @Override public void onPlay() { resume(); }
            @Override public void onPause() { pause(); }
            @Override public void onSkipToNext() { next(); }
            @Override public void onSkipToPrevious() { previous(); }
            @Override public void onSeekTo(long pos) { seekTo(pos); }
            @Override public void onStop() { pause(); }
        });
        session.setActive(true);
        NotificationManager nm = getSystemService(NotificationManager.class);
        nm.createNotificationChannel(new NotificationChannel("sonavia_play",
                "Reproducción Sonavia", NotificationManager.IMPORTANCE_LOW));
        registerReceiver(noisy,
                new IntentFilter(AudioManager.ACTION_AUDIO_BECOMING_NOISY));
        main.post(ticker);
    }

    @Override public int onStartCommand(Intent intent, int flags, int id) {
        if (intent != null && intent.getAction() != null) {
            switch (intent.getAction()) {
                case "play": resume(); break;
                case "pause": pause(); break;
                case "next": next(); break;
                case "prev": previous(); break;
                default: break;
            }
        }
        return START_STICKY;
    }

    @Override public IBinder onBind(Intent intent) { return null; }

    @Override public void onDestroy() {
        main.removeCallbacks(ticker);
        try { unregisterReceiver(noisy); } catch (Exception ignored) { }
        if (player != null) player.release();
        if (session != null) session.release();
        instance = null;
        super.onDestroy();
    }

    public OmegaLibrary library() { return motor.library(); }

    public synchronized void persistLibrary() {
        if (prefs == null)
            prefs = getSharedPreferences("sonavia", MODE_PRIVATE);
        prefs.edit().putString("library", motor.library().serialize())
                .apply();
    }

    public File cacheDir() {
        File d = new File(getCacheDir(), "audio");
        d.mkdirs();
        return d;
    }

    public File downloadsDir() {
        File d = new File(getFilesDir(), "descargas");
        d.mkdirs();
        return d;
    }

    public File cacheFile(OmegaExtractor.Item item) {
        return new File(cacheDir(), SonaviaLogic.cacheName(item.id));
    }

    public File downloadFile(OmegaExtractor.Item item) {
        return new File(downloadsDir(), SonaviaLogic.cacheName(item.id));
    }

    public boolean isDownloaded(OmegaExtractor.Item item) {
        File f = downloadFile(item);
        return f.exists() && f.length() > 0;
    }

    public List<OmegaExtractor.Item> downloadedItems() {
        List<OmegaExtractor.Item> out = new ArrayList<>();
        File[] files = downloadsDir().listFiles();
        if (files == null) return out;
        for (File f : files) {
            if (!f.getName().endsWith(".audio")) continue;
            OmegaExtractor.Item it = OmegaDownloader.readMetadata(f);
            if (it != null && it.playable()) out.add(it);
        }
        return out;
    }

    public synchronized void playQueue(List<OmegaExtractor.Item> items,
            int startAt) {
        queue.clear();
        for (OmegaExtractor.Item it : items)
            if (it != null && it.playable()) queue.add(it);
        if (queue.isEmpty()) return;
        playAt(Math.max(0, Math.min(startAt, queue.size() - 1)));
    }

    public synchronized void playAt(final int at) {
        if (at < 0 || at >= queue.size()) return;
        index = at;
        current = queue.get(at);
        final int gen = ++generation;
        if (cancelToken != null) cancelToken.cancel();
        cancelToken = new OmegaDownloader.SimpleCancelToken();
        final OmegaDownloader.SimpleCancelToken token = cancelToken;
        loading = true; playing = false; preparePercent = -1;
        status = "Preparando «" + current.title + "»…";
        motor.library().record(current);
        persistLibrary();
        notifyState(); updateNotification();
        try { startForeground(7, buildNotification()); }
        catch (Exception ignored) { /* la seleccion no muere por esto */ }
        loadCover(current);
        final OmegaExtractor.Item item = current;
        work.execute(() -> {
            try {
                File dest = cacheFile(item);
                File dl = downloadFile(item);
                OmegaMotor.Outcome outcome = null;
                if (dl.exists() && dl.length() > 0) {
                    dest = dl;
                    lastBranch = "Descarga sin red";
                } else if (dest.exists() && dest.length() > 1_000_000) {
                    lastBranch = "Caché completa";
                } else {
                    outcome = motor.download(item.id,
                            OmegaExtractor.Quality.AAC, dest,
                            (done, total) -> {
                                preparePercent = total > 0
                                        ? (int) Math.min(99, done * 100 / total)
                                        : -1;
                                main.post(this::notifyState);
                            }, token, line -> { });
                    if (gen != generation || token.cancelled()) return;
                    lastBranch = SonaviaLogic.branchLabel(outcome.branch);
                    if (!outcome.survived()) {
                        final OmegaMotor.Outcome dead = outcome;
                        main.post(() -> {
                            if (gen != generation) return;
                            loading = false;
                            status = "No entregó audio: "
                                    + dead.failure + " · "
                                    + dead.detail;
                            notifyState(); updateNotification();
                        });
                        return;
                    }
                }
                final File playFile = dest;
                main.post(() -> {
                    if (gen != generation) return;
                    requestFocus();
                    player.setMediaItem(MediaItem.fromUri(
                            Uri.fromFile(playFile)));
                    player.prepare();
                    int resume = motor.library().positionFor(item.id);
                    if (resume > 3000) player.seekTo(resume);
                    player.play();
                    playing = true; loading = false; preparePercent = -1;
                    status = "Sonando · " + lastBranch;
                    notifyState(); updateNotification();
                    preloadNext();
                });
            } catch (Exception e) {
                main.post(() -> {
                    if (gen != generation) return;
                    loading = false;
                    status = "Error: " + e.getMessage();
                    notifyState(); updateNotification();
                });
            }
        });
    }

    private void preloadNext() {
        int nxt = peekNextIndex();
        if (nxt < 0 || nxt == index) return;
        final OmegaExtractor.Item item = queue.get(nxt);
        preloadWork.execute(() -> {
            try {
                File dest = cacheFile(item);
                if (downloadFile(item).exists()
                        || (dest.exists() && dest.length() > 1_000_000))
                    return;
                motor.download(item.id, OmegaExtractor.Quality.AAC, dest,
                        null, new OmegaDownloader.SimpleCancelToken(),
                        line -> { });
            } catch (Exception ignored) { }
        });
    }

    private int peekNextIndex() {
        if (queue.isEmpty()) return -1;
        if (shuffle && queue.size() > 1) {
            int n;
            do { n = random.nextInt(queue.size()); } while (n == index);
            return n;
        }
        if (index + 1 < queue.size()) return index + 1;
        return repeat == 1 ? 0 : -1;
    }

    private void onEnded() {
        if (current != null) motor.library().clearPosition(current.id);
        persistLibrary();
        if (repeat == 2 && index >= 0) { playAt(index); return; }
        int nxt = peekNextIndex();
        if (nxt >= 0) playAt(nxt);
        else {
            playing = false; status = "Fin de la cola";
            notifyState(); updateNotification();
        }
    }

    public synchronized void next() {
        int nxt = peekNextIndex();
        if (nxt >= 0) playAt(nxt);
    }

    public synchronized void previous() {
        if (player != null && player.getCurrentPosition() > 4000) {
            player.seekTo(0); return;
        }
        if (index > 0) playAt(index - 1);
    }

    public void pause() {
        if (player != null) player.pause();
        playing = false;
        notifyState(); updateNotification();
    }

    public void resume() {
        if (current == null) return;
        requestFocus();
        if (player != null) player.play();
        playing = true;
        try { startForeground(7, buildNotification()); }
        catch (Exception ignored) { }
        notifyState(); updateNotification();
    }

    public void toggle() { if (playing) pause(); else resume(); }

    public void seekTo(long ms) {
        if (player != null) player.seekTo(ms);
    }

    public long positionMs() {
        return player == null ? 0 : Math.max(0, player.getCurrentPosition());
    }

    public long durationMs() {
        long d = player == null ? 0 : player.getDuration();
        return SonaviaLogic.effectiveDurationMs(d < 0 ? 0 : d,
                current == null ? null : current.duration);
    }

    public void downloadCurrent() {
        if (current != null) downloadItem(current);
    }

    public void downloadItem(final OmegaExtractor.Item item) {
        work.execute(() -> {
            try {
                File dl = downloadFile(item);
                if (dl.exists() && dl.length() > 0) {
                    main.post(() -> { status = "Ya está descargada"; notifyState(); });
                    return;
                }
                File cache = cacheFile(item);
                if (cache.exists() && cache.length() > 1_000_000) {
                    copy(cache, dl);
                } else {
                    OmegaMotor.Outcome o = motor.download(item.id,
                            OmegaExtractor.Quality.AAC, dl, null,
                            new OmegaDownloader.SimpleCancelToken(),
                            line -> { });
                    if (!o.survived()) throw new Exception(
                            "descarga no completa: " + o.failure);
                }
                OmegaDownloader.saveMetadata(dl, item, "audio/mp4",
                        dl.length());
                main.post(() -> {
                    status = "Descargada: «" + item.title + "»";
                    notifyState();
                });
            } catch (Exception e) {
                main.post(() -> {
                    status = "Descarga falló: " + e.getMessage();
                    notifyState();
                });
            }
        });
    }

    private static void copy(File from, File to) throws Exception {
        try (InputStream in = new FileInputStream(from);
             FileOutputStream out = new FileOutputStream(to)) {
            byte[] buf = new byte[65536];
            int n;
            while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
        }
    }

    private void requestFocus() {
        if (audioManager == null) return;
        if (Build.VERSION.SDK_INT >= 26) {
            if (focusRequest == null) {
                focusRequest = new AudioFocusRequest.Builder(
                        AudioManager.AUDIOFOCUS_GAIN)
                        .setAudioAttributes(new AudioAttributes.Builder()
                                .setUsage(AudioAttributes.USAGE_MEDIA)
                                .setContentType(
                                        AudioAttributes.CONTENT_TYPE_MUSIC)
                                .build())
                        .setOnAudioFocusChangeListener(change -> {
                            if (change == AudioManager.AUDIOFOCUS_LOSS
                                    || change
                                    == AudioManager.AUDIOFOCUS_LOSS_TRANSIENT)
                                pause();
                        })
                        .build();
            }
            audioManager.requestAudioFocus(focusRequest);
        }
    }

    private void loadCover(OmegaExtractor.Item item) {
        cover = null;
        if (item.thumb == null || item.thumb.isEmpty()) return;
        final String url = item.thumb;
        new Thread(() -> {
            try {
                HttpURLConnection c = (HttpURLConnection)
                        new URL(url).openConnection();
                c.setConnectTimeout(6000); c.setReadTimeout(6000);
                try (InputStream in = c.getInputStream()) {
                    Bitmap b = BitmapFactory.decodeStream(in);
                    if (b != null) {
                        cover = b;
                        main.post(this::updateNotification);
                    }
                }
            } catch (Exception ignored) { }
        }, "sonavia-cover").start();
    }

    public String diagnostics() {
        StringBuilder b = new StringBuilder();
        b.append("Sonavia 0.4 · diagnóstico\n");
        b.append("Estado: ").append(status).append("\n");
        b.append("Seleccionada: ").append(current == null ? "—"
                : current.title).append(" · cola ").append(queue.size())
                .append(" · índice ").append(index).append("\n");
        b.append("Rama última: ").append(lastBranch).append("\n\n");
        b.append(motor.diagnosticsText());
        return b.toString();
    }

    void notifyState() {
        Listener l = listener;
        if (l != null) l.onState();
    }

    private PendingIntent actionIntent(String action, int code) {
        Intent i = new Intent(this, SonaviaService.class)
                .setAction(action);
        return PendingIntent.getService(this, code, i,
                PendingIntent.FLAG_UPDATE_CURRENT
                        | PendingIntent.FLAG_IMMUTABLE);
    }

    private Notification buildNotification() {
        Intent open = new Intent(this, MainActivity.class);
        PendingIntent openPi = PendingIntent.getActivity(this, 0, open,
                PendingIntent.FLAG_UPDATE_CURRENT
                        | PendingIntent.FLAG_IMMUTABLE);
        String title = current == null ? "Sonavia" : current.title;
        String sub = current == null ? status
                : (current.subtitle == null ? "" : current.subtitle);
        Notification.Builder b = new Notification.Builder(this,
                "sonavia_play")
                .setSmallIcon(android.R.drawable.ic_media_play)
                .setContentTitle(title)
                .setContentText(sub)
                .setContentIntent(openPi)
                .setVisibility(Notification.VISIBILITY_PUBLIC)
                .setOngoing(playing)
                .addAction(android.R.drawable.ic_media_previous,
                        "Anterior", actionIntent("prev", 1))
                .addAction(playing
                                ? android.R.drawable.ic_media_pause
                                : android.R.drawable.ic_media_play,
                        playing ? "Pausar" : "Reproducir",
                        actionIntent(playing ? "pause" : "play", 2))
                .addAction(android.R.drawable.ic_media_next,
                        "Siguiente", actionIntent("next", 3));
        if (cover != null) b.setLargeIcon(cover);
        b.setStyle(new Notification.MediaStyle()
                .setMediaSession(session.getSessionToken())
                .setShowActionsInCompactView(0, 1, 2));
        return b.build();
    }

    private void updateNotification() {
        if (session != null && current != null) {
            MediaMetadata.Builder md = new MediaMetadata.Builder()
                    .putString(MediaMetadata.METADATA_KEY_TITLE,
                            current.title)
                    .putString(MediaMetadata.METADATA_KEY_ARTIST,
                            current.subtitle == null ? "" : current.subtitle)
                    .putLong(MediaMetadata.METADATA_KEY_DURATION,
                            durationMs());
            if (cover != null)
                md.putBitmap(MediaMetadata.METADATA_KEY_ALBUM_ART, cover);
            session.setMetadata(md.build());
            session.setPlaybackState(new PlaybackState.Builder()
                    .setActions(PlaybackState.ACTION_PLAY
                            | PlaybackState.ACTION_PAUSE
                            | PlaybackState.ACTION_SKIP_TO_NEXT
                            | PlaybackState.ACTION_SKIP_TO_PREVIOUS
                            | PlaybackState.ACTION_SEEK_TO)
                    .setState(playing ? PlaybackState.STATE_PLAYING
                                    : loading
                                    ? PlaybackState.STATE_BUFFERING
                                    : PlaybackState.STATE_PAUSED,
                            positionMs(), playing ? 1f : 0f)
                    .build());
        }
        NotificationManager nm = getSystemService(NotificationManager.class);
        if (nm != null && current != null)
            nm.notify(7, buildNotification());
    }

    public List<OmegaExtractor.Item> queueSnapshot() {
        return new ArrayList<>(queue);
    }

    public void playNextInQueue(OmegaExtractor.Item item) {
        if (item == null || !item.playable()) return;
        queue.add(Math.min(index + 1, queue.size()), item);
        status = "Sonará siguiente: «" + item.title + "»";
        notifyState();
    }

    public void shuffleQueue() {
        if (queue.size() < 3) return;
        OmegaExtractor.Item cur = current;
        Collections.shuffle(queue, random);
        if (cur != null) {
            queue.remove(cur);
            queue.add(0, cur);
            index = 0;
        }
        notifyState();
    }
}
