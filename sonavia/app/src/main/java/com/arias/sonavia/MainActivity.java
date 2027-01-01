package com.arias.sonavia;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.Intent;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.text.TextUtils;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowInsets;
import android.widget.Button;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.HorizontalScrollView;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.SeekBar;
import android.widget.TextView;
import android.widget.Toast;

import com.arias.extractoromega.OmegaExtractor;
import com.arias.extractoromega.OmegaLibrary;

import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Sonavia 0.2 — cara comercial neón morado/cian aprobada por Arias,
 * motor OMEGA único por debajo. Sin promesas falsas en la cara:
 * nada de PRO, turbo ni generar canciones.
 */
public final class MainActivity extends Activity {
    static final int BG = 0xFF07030F;
    static final int CARD = 0xFF150A2E;
    static final int CARD2 = 0xFF1E1042;
    static final int PURPLE = 0xFFA855F7;
    static final int VIOLET = 0xFF7C3AED;
    static final int CYAN = 0xFF22D3EE;
    static final int TEXT = 0xFFF5F0FF;
    static final int MUTED = 0xFFB8A9D9;

    private final Handler main = new Handler(Looper.getMainLooper());
    private final ExecutorService work = Executors.newFixedThreadPool(3);
    private final Map<String, Bitmap> thumbCache = new HashMap<>();

    private LinearLayout content;
    private LinearLayout mini;
    private FrameLayout bigPlayer;
    private TextView statusText;
    private int tab; // 0 inicio, 1 buscar, 2 biblioteca
    private String searchFilter = "all";
    private LinearLayout searchResults;
    private int searchGeneration;
    private List<OmegaExtractor.Item> homeItems = new ArrayList<>();
    private List<OmegaExtractor.Section> homeSections = new ArrayList<>();
    private boolean homeLoading;
    private String lyricsText = "";
    private boolean showLyrics;
    // Reproductor grande: referencias vivas para refrescar solo lo
    // que cambia (barra/tiempos/estado) sin reconstruir la vista
    // cada segundo, que era lo que subía el scroll de la cola solo.
    private ScrollView bigScroll;
    private SeekBar bigSeek;
    private TextView bigPos;
    private TextView bigTotal;
    private TextView bigBranch;
    private Button bigPlay;
    private boolean bigSeeking;
    private String bigSignature = "";

    int dp(int v) {
        return Math.round(v * getResources().getDisplayMetrics().density);
    }

    SonaviaService svc() { return SonaviaService.instance; }

    /**
     * Selección explícita al tocar una fila o tarjeta. Antes el
     * toque dependía de que el servicio ya existiera y no daba
     * ninguna señal: si svc() era null, la canción no se
     * seleccionaba y nada lo decía. Ahora hay aviso inmediato,
     * arranque del servicio con reintento y cola construida desde
     * la canción tocada.
     */
    private void selectItem(OmegaExtractor.Item item,
            List<OmegaExtractor.Item> context) {
        switch (SonaviaLogic.tapAction(item)) {
            case PLAY: {
                toast("▶ " + item.title);
                List<OmegaExtractor.Item> queue =
                        SonaviaLogic.selectionQueue(context, item);
                int at = Math.max(0,
                        SonaviaLogic.indexOfSelected(queue, item));
                playQueueChecked(queue, at);
                break;
            }
            case BROWSE:
                openBrowse(item);
                break;
            default:
                toast("Este resultado no se puede reproducir");
                break;
        }
    }

    private void playQueueChecked(List<OmegaExtractor.Item> queue,
            int at) {
        if (svc() != null) {
            svc().playQueue(queue, at);
            openBig();
            return;
        }
        startService(new Intent(this, SonaviaService.class));
        main.postDelayed(() -> {
            if (svc() != null) {
                svc().playQueue(queue, at);
                openBig();
            } else {
                toast("El reproductor no arrancó; toca otra vez");
            }
        }, 700);
    }

    @Override protected void onCreate(Bundle saved) {
        super.onCreate(saved);
        SonaviaService.initMotor(this);
        startService(new Intent(this, SonaviaService.class));
        if (Build.VERSION.SDK_INT >= 33)
            requestPermissions(new String[]{
                    "android.permission.POST_NOTIFICATIONS"}, 1);
        buildUi();
        if (Build.VERSION.SDK_INT >= 33) {
            getOnBackInvokedDispatcher().registerOnBackInvokedCallback(
                    android.window.OnBackInvokedDispatcher
                            .PRIORITY_DEFAULT, () -> {
                        if (bigPlayer.getVisibility() == View.VISIBLE)
                            bigPlayer.setVisibility(View.GONE);
                        else finish();
                    });
        }
        SonaviaService.listener = () -> main.post(this::refreshPlayer);
        handleIntent(getIntent());
        loadHome();
        showTab(0);
    }

    @Override protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        handleIntent(intent);
    }

    @Override protected void onDestroy() {
        if (SonaviaService.listener != null) SonaviaService.listener = null;
        super.onDestroy();
    }

    private void handleIntent(Intent intent) {
        if (intent == null) return;
        String text = null;
        if (Intent.ACTION_VIEW.equals(intent.getAction())
                && intent.getData() != null)
            text = intent.getDataString();
        else if (Intent.ACTION_SEND.equals(intent.getAction()))
            text = intent.getStringExtra(Intent.EXTRA_TEXT);
        String id = SonaviaLogic.extractVideoId(text);
        if (id != null) {
            OmegaExtractor.Item it = new OmegaExtractor.Item();
            it.type = "song"; it.id = id; it.title = "Enlace compartido";
            main.postDelayed(() -> {
                if (svc() != null) {
                    List<OmegaExtractor.Item> q = new ArrayList<>();
                    q.add(it);
                    svc().playQueue(q, 0);
                }
            }, 600);
        }
    }

    // ---------- construcción de la cara ----------

    private GradientDrawable round(int color, int radius) {
        GradientDrawable g = new GradientDrawable();
        g.setColor(color);
        g.setCornerRadius(dp(radius));
        return g;
    }

    private GradientDrawable gradient(int a, int b, int radius) {
        GradientDrawable g = new GradientDrawable(
                GradientDrawable.Orientation.LEFT_RIGHT, new int[]{a, b});
        g.setCornerRadius(dp(radius));
        return g;
    }

    private TextView text(String s, int sp, int color, boolean bold) {
        TextView t = new TextView(this);
        t.setText(s);
        t.setTextSize(sp);
        t.setTextColor(color);
        if (bold) t.setTypeface(Typeface.DEFAULT_BOLD);
        return t;
    }

    private Button pill(String label, boolean active, View.OnClickListener c) {
        Button b = new Button(this);
        b.setText(label);
        b.setTextSize(13);
        b.setTextColor(active ? Color.WHITE : MUTED);
        b.setBackground(active ? gradient(VIOLET, PURPLE, 20)
                : round(CARD2, 20));
        b.setPadding(dp(14), dp(6), dp(14), dp(6));
        b.setOnClickListener(c);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, dp(38));
        lp.setMargins(0, 0, dp(8), 0);
        b.setLayoutParams(lp);
        return b;
    }

    private void buildUi() {
        FrameLayout root = new FrameLayout(this);
        root.setBackgroundColor(BG);
        LinearLayout col = new LinearLayout(this);
        col.setOrientation(LinearLayout.VERTICAL);
        root.addView(col, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT));

        // Encabezado
        LinearLayout head = new LinearLayout(this);
        head.setOrientation(LinearLayout.HORIZONTAL);
        head.setGravity(Gravity.CENTER_VERTICAL);
        head.setPadding(dp(16), dp(10), dp(16), dp(6));
        TextView logo = text("≋ Sonavia", 24, TEXT, true);
        head.addView(logo, new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1));
        Button gear = pill("⚙", false, v -> showSettings());
        head.addView(gear);
        col.addView(head);
        TextView slogan = text("La vía del sonido", 12, CYAN, false);
        slogan.setPadding(dp(18), 0, dp(16), dp(4));
        col.addView(slogan);

        statusText = text("", 12, MUTED, false);
        statusText.setPadding(dp(18), 0, dp(16), dp(4));
        statusText.setSingleLine(true);
        statusText.setEllipsize(TextUtils.TruncateAt.END);
        col.addView(statusText);

        ScrollView scroll = new ScrollView(this);
        content = new LinearLayout(this);
        content.setOrientation(LinearLayout.VERTICAL);
        content.setPadding(dp(16), dp(6), dp(16), dp(16));
        scroll.addView(content);
        col.addView(scroll, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1));

        mini = new LinearLayout(this);
        mini.setOrientation(LinearLayout.HORIZONTAL);
        mini.setGravity(Gravity.CENTER_VERTICAL);
        mini.setBackground(gradient(0xFF2A1060, 0xFF120A33, 16));
        mini.setPadding(dp(10), dp(8), dp(10), dp(8));
        LinearLayout.LayoutParams mlp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT);
        mlp.setMargins(dp(12), dp(4), dp(12), dp(6));
        mini.setLayoutParams(mlp);
        mini.setVisibility(View.GONE);
        col.addView(mini);

        // Pestañas
        LinearLayout tabs = new LinearLayout(this);
        tabs.setOrientation(LinearLayout.HORIZONTAL);
        tabs.setPadding(dp(12), dp(6), dp(12), dp(12));
        String[] names = {"Inicio", "Buscar", "Biblioteca"};
        for (int i = 0; i < 3; i++) {
            final int at = i;
            Button b = new Button(this);
            b.setText(names[i]);
            b.setTag("tab" + i);
            b.setOnClickListener(v -> showTab(at));
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                    0, dp(46), 1);
            lp.setMargins(dp(4), 0, dp(4), 0);
            b.setLayoutParams(lp);
            tabs.addView(b);
        }
        col.addView(tabs);
        root.setTag(tabs);

        bigPlayer = new FrameLayout(this);
        bigPlayer.setBackgroundColor(0xF207030F);
        bigPlayer.setVisibility(View.GONE);
        root.addView(bigPlayer, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT));

        root.setOnApplyWindowInsetsListener((v, insets) -> {
            int top = 0, bottom = 0;
            if (Build.VERSION.SDK_INT >= 30) {
                android.graphics.Insets bars = insets.getInsets(
                        WindowInsets.Type.systemBars());
                top = bars.top; bottom = bars.bottom;
            }
            col.setPadding(0, top, 0, bottom);
            return insets;
        });
        setContentView(root);
        refreshPlayer();
    }

    private void paintTabs() {
        View root = findViewById(android.R.id.content);
        LinearLayout tabs = null;
        // Las pestañas viven al final de la columna; se repintan por tag.
        for (int i = 0; i < 3; i++) {
            View b = root.findViewWithTag("tab" + i);
            if (b instanceof Button) {
                Button btn = (Button) b;
                boolean active = tab == i;
                btn.setTextColor(active ? Color.WHITE : MUTED);
                btn.setBackground(active ? gradient(VIOLET, CYAN, 14)
                        : round(CARD, 14));
                btn.setTextSize(14);
            }
        }
    }

    void showTab(int at) {
        tab = at;
        paintTabs();
        if (at == 0) showHome();
        else if (at == 1) showSearch(null);
        else showLibrary();
    }

    private void sectionTitle(String s) {
        TextView t = text(s, 18, TEXT, true);
        t.setPadding(0, dp(16), 0, dp(8));
        content.addView(t);
    }

    private void loadThumb(ImageView iv, String url) {
        if (url == null || url.isEmpty()) return;
        Bitmap cached = thumbCache.get(url);
        if (cached != null) { iv.setImageBitmap(cached); return; }
        iv.setBackground(gradient(VIOLET, CYAN, 10));
        work.execute(() -> {
            try {
                HttpURLConnection c = (HttpURLConnection)
                        new URL(url).openConnection();
                c.setConnectTimeout(6000); c.setReadTimeout(6000);
                try (InputStream in = c.getInputStream()) {
                    Bitmap b = BitmapFactory.decodeStream(in);
                    if (b != null) {
                        thumbCache.put(url, b);
                        main.post(() -> iv.setImageBitmap(b));
                    }
                }
            } catch (Exception ignored) { }
        });
    }

    private View itemRow(OmegaExtractor.Item item,
            List<OmegaExtractor.Item> context, int position) {
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setBackground(round(CARD, 14));
        row.setPadding(dp(10), dp(8), dp(10), dp(8));
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.setMargins(0, 0, 0, dp(8));
        row.setLayoutParams(lp);

        ImageView iv = new ImageView(this);
        iv.setScaleType(ImageView.ScaleType.CENTER_CROP);
        row.addView(iv, new LinearLayout.LayoutParams(dp(52), dp(52)));
        loadThumb(iv, item.thumb);

        LinearLayout texts = new LinearLayout(this);
        texts.setOrientation(LinearLayout.VERTICAL);
        texts.setPadding(dp(12), 0, dp(8), 0);
        TextView title = text(item.title == null ? "" : item.title,
                15, TEXT, true);
        title.setSingleLine(true);
        title.setEllipsize(TextUtils.TruncateAt.END);
        texts.addView(title);
        String sub = item.subtitle == null ? "" : item.subtitle;
        if (item.duration != null && !item.duration.isEmpty())
            sub = sub.isEmpty() ? item.duration
                    : sub + " · " + item.duration;
        if (item.type != null && !"song".equals(item.type))
            sub = (sub.isEmpty() ? "" : sub + " · ") + typeLabel(item.type);
        TextView st = text(sub, 12, MUTED, false);
        st.setSingleLine(true);
        st.setEllipsize(TextUtils.TruncateAt.END);
        texts.addView(st);
        row.addView(texts, new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1));

        if (item.playable()) {
            Button play = smallBtn("▶",
                    v -> selectItem(item, context));
            row.addView(play);
            Button fav = smallBtn(isFav(item) ? "♥" : "♡", v -> {
                toggleFav(item);
                ((Button) v).setText(isFav(item) ? "♥" : "♡");
            });
            row.addView(fav);
            Button more = smallBtn("⋯", v -> itemMenu(item));
            row.addView(more);
        }
        row.setClickable(true);
        row.setFocusable(true);
        View.OnClickListener tap = v -> selectItem(item, context);
        row.setOnClickListener(tap);
        texts.setOnClickListener(tap);
        iv.setOnClickListener(tap);
        return row;
    }

    private Button smallBtn(String label, View.OnClickListener c) {
        Button b = new Button(this);
        b.setText(label);
        b.setTextSize(16);
        b.setTextColor(CYAN);
        b.setBackground(round(CARD2, 12));
        b.setPadding(dp(8), dp(4), dp(8), dp(4));
        b.setOnClickListener(c);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, dp(40));
        lp.setMargins(dp(4), 0, 0, 0);
        b.setLayoutParams(lp);
        return b;
    }

    private String typeLabel(String type) {
        switch (type) {
            case "album": return "Álbum";
            case "artist": return "Artista";
            case "playlist": return "Playlist";
            case "video": return "Video";
            case "podcast": return "Podcast";
            case "episode": return "Episodio";
            default: return type;
        }
    }

    private boolean isFav(OmegaExtractor.Item item) {
        return item.id != null
                && SonaviaService.motor.library().isFavorite(item.id);
    }

    private void toggleFav(OmegaExtractor.Item item) {
        boolean now = SonaviaService.motor.library().toggleFavorite(item);
        if (svc() != null) svc().persistLibrary();
        toast(now ? "En favoritos" : "Fuera de favoritos");
    }

    private void itemMenu(OmegaExtractor.Item item) {
        List<String> options = new ArrayList<>();
        options.add("Sonar siguiente");
        options.add("Radio desde esta canción");
        options.add(isFav(item) ? "Quitar de favoritos" : "Añadir a favoritos");
        options.add("Añadir a playlist…");
        options.add(svc() != null && svc().isDownloaded(item)
                ? "Ya descargada" : "Descargar");
        new AlertDialog.Builder(this)
                .setTitle(item.title)
                .setItems(options.toArray(new String[0]), (d, which) -> {
                    if (svc() == null) return;
                    switch (which) {
                        case 0: svc().playNextInQueue(item); break;
                        case 1: startRadio(item); break;
                        case 2: toggleFav(item); showTab(tab); break;
                        case 3: addToPlaylistDialog(item); break;
                        case 4: svc().downloadItem(item); break;
                        default: break;
                    }
                })
                .show();
    }

    private void addToPlaylistDialog(OmegaExtractor.Item item) {
        OmegaLibrary lib = SonaviaService.motor.library();
        List<OmegaLibrary.Playlist> pls = lib.playlists();
        List<String> names = new ArrayList<>();
        for (OmegaLibrary.Playlist p : pls) names.add(p.name);
        names.add("+ Nueva playlist");
        new AlertDialog.Builder(this)
                .setTitle("Añadir a playlist")
                .setItems(names.toArray(new String[0]), (d, which) -> {
                    if (which == pls.size()) {
                        EditText input = new EditText(this);
                        input.setHint("Nombre de la playlist");
                        new AlertDialog.Builder(this)
                                .setTitle("Nueva playlist")
                                .setView(input)
                                .setPositiveButton("Crear", (dd, w) -> {
                                    String name = input.getText().toString()
                                            .trim();
                                    if (name.isEmpty()) name = "Mi playlist";
                                    OmegaLibrary.Playlist p =
                                            lib.createPlaylist(name);
                                    lib.addToPlaylist(p.id, item);
                                    if (svc() != null) svc().persistLibrary();
                                    toast("Añadida a " + name);
                                })
                                .setNegativeButton("Cancelar", null)
                                .show();
                    } else {
                        lib.addToPlaylist(pls.get(which).id, item);
                        if (svc() != null) svc().persistLibrary();
                        toast("Añadida a " + pls.get(which).name);
                    }
                })
                .show();
    }

    private void startRadio(OmegaExtractor.Item item) {
        toast("Armando radio…");
        work.execute(() -> {
            try {
                List<OmegaExtractor.Item> radio =
                        SonaviaService.motor.radioLong(item.id, 50);
                List<OmegaExtractor.Item> q = new ArrayList<>();
                q.add(item);
                for (OmegaExtractor.Item it : radio)
                    if (!it.id.equals(item.id)) q.add(it);
                main.post(() -> {
                    playQueueChecked(q, 0);
                });
            } catch (Exception e) {
                main.post(() -> toast("Radio falló: " + e.getMessage()));
            }
        });
    }

    private void toast(String s) {
        Toast.makeText(this, s, Toast.LENGTH_SHORT).show();
    }

    // ---------- Inicio ----------

    private void loadHome() {
        if (homeLoading) return;
        homeLoading = true;
        work.execute(() -> {
            try {
                OmegaExtractor.Page page = SonaviaService.motor.home();
                main.post(() -> {
                    homeItems = page.items;
                    homeSections = page.sections;
                    homeLoading = false;
                    if (tab == 0) showHome();
                });
            } catch (Exception e) {
                homeLoading = false;
                main.post(() -> {
                    if (tab == 0) showHome();
                });
            }
        });
    }

    private void showHome() {
        content.removeAllViews();
        Button searchBar = new Button(this);
        searchBar.setText("🔍  Busca tu música…");
        searchBar.setTextColor(MUTED);
        searchBar.setGravity(Gravity.CENTER_VERTICAL | Gravity.START);
        searchBar.setBackground(round(CARD, 24));
        searchBar.setPadding(dp(18), dp(10), dp(18), dp(10));
        searchBar.setOnClickListener(v -> showTab(1));
        content.addView(searchBar, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(50)));

        OmegaLibrary lib = SonaviaService.motor.library();
        List<OmegaExtractor.Item> recent = new ArrayList<>();
        for (OmegaLibrary.Entry e : lib.history()) {
            OmegaExtractor.Item it = new OmegaExtractor.Item();
            it.type = "song"; it.id = e.id; it.title = e.title;
            it.subtitle = e.subtitle; it.thumb = e.thumb;
            recent.add(it);
            if (recent.size() >= 10) break;
        }
        if (!recent.isEmpty()) {
            sectionTitle("Escuchado recientemente");
            content.addView(cardRail(recent));
        }

        List<OmegaExtractor.Item> paraTi =
                lib.recommend(homeItems, 12);
        if (!paraTi.isEmpty()) {
            sectionTitle("★ Para ti");
            content.addView(cardRail(paraTi));
        }

        if (homeItems.isEmpty() && homeSections.isEmpty()) {
            TextView t = text(homeLoading
                    ? "Cargando el catálogo…"
                    : "Sin catálogo por ahora. Busca una canción "
                    + "y Sonavia la hace sonar.", 14, MUTED, false);
            t.setPadding(0, dp(20), 0, 0);
            content.addView(t);
            return;
        }
        if (!homeSections.isEmpty()) {
            for (OmegaExtractor.Section s : homeSections) {
                if (s.items.isEmpty()) continue;
                sectionTitle(s.title == null || s.title.isEmpty()
                        ? "Explorar" : s.title);
                List<OmegaExtractor.Item> playable = playableOf(s.items);
                for (int i = 0; i < s.items.size(); i++)
                    content.addView(itemRow(s.items.get(i),
                            playable.isEmpty() ? s.items : playable,
                            Math.max(0, playable.indexOf(s.items.get(i)))));
            }
        } else {
            sectionTitle("Explorar");
            List<OmegaExtractor.Item> playable = playableOf(homeItems);
            for (int i = 0; i < homeItems.size(); i++)
                content.addView(itemRow(homeItems.get(i),
                        playable.isEmpty() ? homeItems : playable,
                        Math.max(0, playable.indexOf(homeItems.get(i)))));
        }
    }

    private List<OmegaExtractor.Item> playableOf(
            List<OmegaExtractor.Item> items) {
        List<OmegaExtractor.Item> out = new ArrayList<>();
        for (OmegaExtractor.Item it : items) if (it.playable()) out.add(it);
        return out;
    }

    private View cardRail(List<OmegaExtractor.Item> items) {
        HorizontalScrollView hsv = new HorizontalScrollView(this);
        hsv.setHorizontalScrollBarEnabled(false);
        LinearLayout rail = new LinearLayout(this);
        rail.setOrientation(LinearLayout.HORIZONTAL);
        for (int i = 0; i < items.size(); i++) {
            final OmegaExtractor.Item item = items.get(i);
            final int at = i;
            LinearLayout card = new LinearLayout(this);
            card.setOrientation(LinearLayout.VERTICAL);
            card.setBackground(round(CARD, 16));
            card.setPadding(dp(10), dp(10), dp(10), dp(10));
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                    dp(132), ViewGroup.LayoutParams.WRAP_CONTENT);
            lp.setMargins(0, 0, dp(10), 0);
            card.setLayoutParams(lp);
            ImageView iv = new ImageView(this);
            iv.setScaleType(ImageView.ScaleType.CENTER_CROP);
            card.addView(iv, new LinearLayout.LayoutParams(
                    dp(112), dp(112)));
            loadThumb(iv, item.thumb);
            TextView title = text(item.title == null ? "" : item.title,
                    13, TEXT, true);
            title.setSingleLine(true);
            title.setEllipsize(TextUtils.TruncateAt.END);
            title.setPadding(0, dp(8), 0, 0);
            card.addView(title);
            TextView sub = text(item.subtitle == null ? "" : item.subtitle,
                    11, MUTED, false);
            sub.setSingleLine(true);
            sub.setEllipsize(TextUtils.TruncateAt.END);
            card.addView(sub);
            card.setClickable(true);
            card.setOnClickListener(v -> selectItem(item, items));
            rail.addView(card);
        }
        hsv.addView(rail);
        return hsv;
    }

    // ---------- Buscar ----------

    private void showSearch(String preset) {
        content.removeAllViews();
        LinearLayout bar = new LinearLayout(this);
        bar.setOrientation(LinearLayout.HORIZONTAL);
        EditText input = new EditText(this);
        input.setHint("Canción, artista, álbum o enlace…");
        input.setTextColor(TEXT);
        input.setHintTextColor(MUTED);
        input.setBackground(round(CARD, 24));
        input.setPadding(dp(18), dp(10), dp(18), dp(10));
        input.setSingleLine(true);
        if (preset != null) input.setText(preset);
        bar.addView(input, new LinearLayout.LayoutParams(0, dp(50), 1));
        Button go = pill("Buscar", true,
                v -> doSearch(input.getText().toString().trim()));
        LinearLayout.LayoutParams glp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, dp(50));
        glp.setMargins(dp(8), 0, 0, 0);
        go.setLayoutParams(glp);
        bar.addView(go);
        content.addView(bar);
        input.setOnEditorActionListener((v, actionId, event) -> {
            doSearch(input.getText().toString().trim());
            return true;
        });

        LinearLayout filters = new LinearLayout(this);
        filters.setOrientation(LinearLayout.HORIZONTAL);
        filters.setPadding(0, dp(12), 0, dp(4));
        // Vocabulario del extractor: all/song/album/artist.
        // La 0.1 mandaba "" y plurales y todo volvia vacio.
        String[][] fs = {{"Todo", "all"}, {"Canciones", "song"},
                {"Álbumes", "album"}, {"Artistas", "artist"}};
        for (String[] f : fs) {
            filters.addView(pill(f[0], searchFilter.equals(f[1]), v -> {
                searchFilter = f[1];
                String q = input.getText().toString().trim();
                showSearch(q.isEmpty() ? null : q);
                if (!q.isEmpty()) doSearch(q);
            }));
        }
        content.addView(filters);

        // Contenedor unico de resultados: cada busqueda lo limpia,
        // asi no se apilan mensajes «Sin resultados» repetidos.
        searchResults = new LinearLayout(this);
        searchResults.setOrientation(LinearLayout.VERTICAL);
        content.addView(searchResults);

        OmegaLibrary lib = SonaviaService.motor.library();
        List<String> recents = lib.recentSearches();
        if (!recents.isEmpty()) {
            TextView head = text("Búsquedas recientes", 18, TEXT, true);
            head.setPadding(0, dp(16), 0, dp(8));
            searchResults.addView(head);
            for (String q : recents) {
                TextView t = text("↺  " + q, 14, MUTED, false);
                t.setPadding(dp(6), dp(8), dp(6), dp(8));
                t.setOnClickListener(v -> {
                    input.setText(q);
                    doSearch(q);
                });
                searchResults.addView(t);
            }
        }
    }

    private void doSearch(String query) {
        if (query.isEmpty()) return;
        String id = SonaviaLogic.extractVideoId(query);
        if (id != null && SonaviaLogic.isYouTubeLink(query)) {
            OmegaExtractor.Item it = new OmegaExtractor.Item();
            it.type = "song"; it.id = id; it.title = "Enlace pegado";
            List<OmegaExtractor.Item> q = new ArrayList<>();
            q.add(it);
            playQueueChecked(q, 0);
            return;
        }
        SonaviaService.motor.library().recordSearch(query);
        if (svc() != null) svc().persistLibrary();
        if (searchResults == null) { showSearch(query); }
        final LinearLayout box = searchResults;
        final int gen = ++searchGeneration;
        final String filter = searchFilter;
        box.removeAllViews();
        TextView loading = text("Buscando «" + query + "»…",
                14, MUTED, false);
        loading.setPadding(0, dp(16), 0, 0);
        box.addView(loading);
        work.execute(() -> {
            try {
                OmegaExtractor.Page page = SonaviaService.motor
                        .search(query, filter);
                main.post(() -> {
                    if (gen != searchGeneration || box != searchResults)
                        return;
                    box.removeAllViews();
                    if (page.items.isEmpty()) {
                        box.addView(text("Sin resultados para «"
                                + query + "»", 14, MUTED, false));
                        return;
                    }
                    TextView head = text("Resultados", 18, TEXT, true);
                    head.setPadding(0, dp(16), 0, dp(8));
                    box.addView(head);
                    List<OmegaExtractor.Item> playable =
                            playableOf(page.items);
                    for (int i = 0; i < page.items.size(); i++)
                        box.addView(itemRow(page.items.get(i),
                                playable.isEmpty() ? page.items : playable,
                                Math.max(0,
                                        playable.indexOf(page.items.get(i)))));
                });
            } catch (Exception e) {
                main.post(() -> {
                    if (gen != searchGeneration || box != searchResults)
                        return;
                    box.removeAllViews();
                    box.addView(text("La búsqueda falló: "
                            + e.getMessage(), 14, MUTED, false));
                });
            }
        });
    }

    // ---------- Álbum / artista / playlist del catálogo ----------

    private void openBrowse(OmegaExtractor.Item item) {
        content.removeAllViews();
        Button back = pill("← Volver", false, v -> showTab(tab));
        content.addView(back);
        TextView title = text(item.title == null ? "" : item.title,
                22, TEXT, true);
        title.setPadding(0, dp(14), 0, dp(2));
        content.addView(title);
        if (item.subtitle != null && !item.subtitle.isEmpty())
            content.addView(text(item.subtitle, 13, MUTED, false));
        TextView loading = text("Cargando…", 14, MUTED, false);
        loading.setPadding(0, dp(16), 0, 0);
        content.addView(loading);
        work.execute(() -> {
            try {
                OmegaExtractor.Page page = SonaviaService.motor
                        .extractor().browseAll(item.browseId, 100);
                main.post(() -> {
                    content.removeView(loading);
                    List<OmegaExtractor.Item> playable =
                            playableOf(page.items);
                    if (!playable.isEmpty()) {
                        LinearLayout actions = new LinearLayout(this);
                        actions.setOrientation(LinearLayout.HORIZONTAL);
                        actions.setPadding(0, dp(12), 0, dp(8));
                        actions.addView(pill("▶ Reproducir", true, v -> {
                            playQueueChecked(playable, 0);
                        }));
                        actions.addView(pill("⇄ Aleatorio", false, v -> {
                            List<OmegaExtractor.Item> copy =
                                    new ArrayList<>(playable);
                            java.util.Collections.shuffle(copy);
                            playQueueChecked(copy, 0);
                        }));
                        content.addView(actions);
                    }
                    sectionTitle("Canciones");
                    for (int i = 0; i < page.items.size(); i++)
                        content.addView(itemRow(page.items.get(i),
                                playable.isEmpty() ? page.items : playable,
                                Math.max(0,
                                        playable.indexOf(page.items.get(i)))));
                    if (page.items.isEmpty())
                        content.addView(text("Este álbum no entregó "
                                + "canciones.", 14, MUTED, false));
                });
            } catch (Exception e) {
                main.post(() -> {
                    content.removeView(loading);
                    content.addView(text("No se pudo abrir: "
                            + e.getMessage(), 14, MUTED, false));
                });
            }
        });
    }

    // ---------- Biblioteca ----------

    private void showLibrary() {
        content.removeAllViews();
        OmegaLibrary lib = SonaviaService.motor.library();

        sectionTitle("♥ Favoritos");
        List<OmegaExtractor.Item> favs = lib.favorites();
        if (favs.isEmpty())
            content.addView(text("Toca el corazón en una canción "
                    + "y vivirá aquí.", 13, MUTED, false));
        else for (int i = 0; i < favs.size(); i++)
            content.addView(itemRow(favs.get(i), favs, i));

        sectionTitle("Playlists");
        for (OmegaLibrary.Playlist p : lib.playlists()) {
            LinearLayout row = new LinearLayout(this);
            row.setOrientation(LinearLayout.HORIZONTAL);
            row.setGravity(Gravity.CENTER_VERTICAL);
            row.setBackground(round(CARD, 14));
            row.setPadding(dp(14), dp(12), dp(14), dp(12));
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT);
            lp.setMargins(0, 0, 0, dp(8));
            row.setLayoutParams(lp);
            TextView name = text(p.name + "  ·  " + p.items.size()
                    + " canciones", 15, TEXT, true);
            row.addView(name, new LinearLayout.LayoutParams(0,
                    ViewGroup.LayoutParams.WRAP_CONTENT, 1));
            row.setOnClickListener(v -> openPlaylist(p));
            content.addView(row);
        }
        content.addView(pill("+ Nueva playlist", false, v -> {
            EditText input = new EditText(this);
            input.setHint("Nombre");
            new AlertDialog.Builder(this)
                    .setTitle("Nueva playlist")
                    .setView(input)
                    .setPositiveButton("Crear", (d, w) -> {
                        String name = input.getText().toString().trim();
                        if (!name.isEmpty()) {
                            lib.createPlaylist(name);
                            if (svc() != null) svc().persistLibrary();
                            showLibrary();
                        }
                    })
                    .setNegativeButton("Cancelar", null)
                    .show();
        }));

        sectionTitle("⬇ Descargas");
        List<OmegaExtractor.Item> dls = svc() == null
                ? new ArrayList<>() : svc().downloadedItems();
        if (dls.isEmpty())
            content.addView(text("Descarga una canción y sonará "
                    + "sin red.", 13, MUTED, false));
        else for (int i = 0; i < dls.size(); i++)
            content.addView(itemRow(dls.get(i), dls, i));

        sectionTitle("Historial");
        List<OmegaExtractor.Item> hist = new ArrayList<>();
        for (OmegaLibrary.Entry e : lib.history()) {
            OmegaExtractor.Item it = new OmegaExtractor.Item();
            it.type = "song"; it.id = e.id; it.title = e.title;
            it.subtitle = e.subtitle; it.thumb = e.thumb;
            hist.add(it);
        }
        if (hist.isEmpty())
            content.addView(text("Lo que escuches quedará aquí.",
                    13, MUTED, false));
        else for (int i = 0; i < hist.size(); i++)
            content.addView(itemRow(hist.get(i), hist, i));

        sectionTitle("Ajustes");
        content.addView(pill("Diagnóstico y caminos", false,
                v -> showSettings()));
    }

    private void openPlaylist(OmegaLibrary.Playlist p) {
        content.removeAllViews();
        content.addView(pill("← Biblioteca", false, v -> showLibrary()));
        TextView title = text(p.name, 22, TEXT, true);
        title.setPadding(0, dp(14), 0, dp(8));
        content.addView(title);
        if (!p.items.isEmpty()) {
            LinearLayout actions = new LinearLayout(this);
            actions.setOrientation(LinearLayout.HORIZONTAL);
            actions.addView(pill("▶ Reproducir", true,
                    v -> playQueueChecked(p.items, 0)));
            actions.addView(pill("Borrar playlist", false, v -> {
                SonaviaService.motor.library().deletePlaylist(p.id);
                if (svc() != null) svc().persistLibrary();
                showLibrary();
            }));
            content.addView(actions);
        }
        for (int i = 0; i < p.items.size(); i++)
            content.addView(itemRow(p.items.get(i), p.items, i));
        if (p.items.isEmpty())
            content.addView(text("Playlist vacía. Añade canciones "
                    + "desde el menú ⋯.", 13, MUTED, false));
    }

    // ---------- Ajustes / diagnóstico escondido ----------

    private void showSettings() {
        String diag = svc() == null
                ? SonaviaService.motor.diagnosticsText()
                : svc().diagnostics();
        TextView tv = new TextView(this);
        tv.setText(diag);
        tv.setTextSize(12);
        tv.setTextColor(TEXT);
        tv.setPadding(dp(16), dp(12), dp(16), dp(12));
        ScrollView sv = new ScrollView(this);
        sv.addView(tv);
        new AlertDialog.Builder(this)
                .setTitle("Sonavia 0.4 · Ajustes")
                .setView(sv)
                .setPositiveButton("Copiar diagnóstico", (d, w) -> {
                    ClipboardManager cm = (ClipboardManager)
                            getSystemService(Context.CLIPBOARD_SERVICE);
                    cm.setPrimaryClip(ClipData.newPlainText(
                            "Sonavia diagnóstico", diag));
                    toast("Diagnóstico copiado");
                })
                .setNegativeButton("Cerrar", null)
                .show();
    }

    // ---------- Mini y reproductor grande ----------

    private void refreshPlayer() {
        SonaviaService s = svc();
        if (statusText != null)
            statusText.setText(s == null ? "" : s.status
                    + (s.preparePercent >= 0
                    ? " · " + s.preparePercent + "%" : ""));
        if (s == null || s.current == null) {
            mini.setVisibility(View.GONE);
            return;
        }
        mini.setVisibility(View.VISIBLE);
        mini.removeAllViews();
        ImageView iv = new ImageView(this);
        iv.setScaleType(ImageView.ScaleType.CENTER_CROP);
        mini.addView(iv, new LinearLayout.LayoutParams(dp(46), dp(46)));
        loadThumb(iv, s.current.thumb);
        LinearLayout texts = new LinearLayout(this);
        texts.setOrientation(LinearLayout.VERTICAL);
        texts.setPadding(dp(10), 0, dp(6), 0);
        TextView title = text(s.current.title, 14, TEXT, true);
        title.setSingleLine(true);
        title.setEllipsize(TextUtils.TruncateAt.END);
        texts.addView(title);
        TextView sub = text((s.current.subtitle == null
                ? "" : s.current.subtitle) + " · " + s.lastBranch,
                11, MUTED, false);
        sub.setSingleLine(true);
        sub.setEllipsize(TextUtils.TruncateAt.END);
        texts.addView(sub);
        mini.addView(texts, new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1));
        mini.addView(smallBtn(s.playing ? "❚❚" : "▶",
                v -> { if (svc() != null) svc().toggle(); }));
        mini.addView(smallBtn("⏭",
                v -> { if (svc() != null) svc().next(); }));
        mini.setOnClickListener(v -> openBig());
        if (bigPlayer.getVisibility() == View.VISIBLE) {
            if (bigSignature.equals(bigSignatureOf(s))) {
                updateBigDynamic(s);
            } else {
                buildBig();
            }
        }
    }

    /** Qué obliga a reconstruir el reproductor grande. */
    private String bigSignatureOf(SonaviaService s) {
        return s.current.key() + "|" + s.index + "|"
                + s.queueSnapshot().size() + "|" + showLyrics + "|"
                + lyricsText.length() + "|" + s.shuffle + "|"
                + s.repeat + "|" + isFav(s.current) + "|"
                + s.isDownloaded(s.current);
    }

    /** Refresco ligero: barra, tiempos, estado y play, sin tocar
     *  la lista ni la posición de scroll. */
    private void updateBigDynamic(SonaviaService s) {
        long dur = s.durationMs();
        if (bigSeek != null && !bigSeeking) {
            bigSeek.setMax(dur > 0 ? (int) dur : 1000);
            bigSeek.setProgress(
                    SonaviaLogic.seekProgress(s.positionMs(), dur));
        }
        if (bigPos != null)
            bigPos.setText(SonaviaLogic.formatMs(s.positionMs()));
        if (bigTotal != null)
            bigTotal.setText(SonaviaLogic.formatMs(dur));
        if (bigBranch != null)
            bigBranch.setText(s.status + (s.preparePercent >= 0
                    ? " · " + s.preparePercent + "%" : ""));
        if (bigPlay != null)
            bigPlay.setText(s.loading ? "…" : s.playing ? "❚❚" : "▶");
    }

    private void openBig() {
        bigPlayer.setVisibility(View.VISIBLE);
        buildBig();
    }

    private void buildBig() {
        SonaviaService s = svc();
        int keepScrollY = bigScroll == null ? 0 : bigScroll.getScrollY();
        bigPlayer.removeAllViews();
        if (s == null || s.current == null) {
            bigPlayer.setVisibility(View.GONE);
            bigSignature = "";
            return;
        }
        bigSignature = bigSignatureOf(s);
        ScrollView scroll = new ScrollView(this);
        bigScroll = scroll;
        LinearLayout col = new LinearLayout(this);
        col.setOrientation(LinearLayout.VERTICAL);
        col.setGravity(Gravity.CENTER_HORIZONTAL);
        col.setPadding(dp(22), dp(18), dp(22), dp(24));
        scroll.addView(col);
        bigPlayer.addView(scroll);

        LinearLayout top = new LinearLayout(this);
        top.setOrientation(LinearLayout.HORIZONTAL);
        top.setGravity(Gravity.CENTER_VERTICAL);
        Button close = pill("⌄ Cerrar", false,
                v -> bigPlayer.setVisibility(View.GONE));
        top.addView(close);
        TextView playing = text("Reproduciendo", 15, MUTED, true);
        playing.setGravity(Gravity.CENTER);
        top.addView(playing, new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1));
        top.addView(pill("⚙", false, v -> showSettings()));
        col.addView(top, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT));

        // Anillo de luz con portada dentro
        FrameLayout ring = new FrameLayout(this);
        GradientDrawable ringBg = new GradientDrawable();
        ringBg.setShape(GradientDrawable.OVAL);
        ringBg.setColor(0xFF120A33);
        ringBg.setStroke(dp(4), PURPLE);
        ring.setBackground(ringBg);
        ImageView cover = new ImageView(this);
        cover.setScaleType(ImageView.ScaleType.CENTER_CROP);
        FrameLayout.LayoutParams clp = new FrameLayout.LayoutParams(
                dp(248), dp(248), Gravity.CENTER);
        ring.addView(cover, clp);
        loadThumb(cover, s.current.thumb);
        LinearLayout.LayoutParams rlp = new LinearLayout.LayoutParams(
                dp(272), dp(272));
        rlp.setMargins(0, dp(18), 0, dp(16));
        col.addView(ring, rlp);

        TextView title = text(s.current.title, 24, TEXT, true);
        title.setGravity(Gravity.CENTER);
        col.addView(title);
        TextView artist = text(s.current.subtitle == null
                ? "" : s.current.subtitle, 15, CYAN, false);
        artist.setGravity(Gravity.CENTER);
        artist.setPadding(0, dp(4), 0, dp(6));
        col.addView(artist);
        TextView branch = text(s.status
                + (s.preparePercent >= 0
                ? " · " + s.preparePercent + "%" : ""), 12, MUTED, false);
        branch.setGravity(Gravity.CENTER);
        bigBranch = branch;
        col.addView(branch);

        SeekBar seek = new SeekBar(this);
        bigSeek = seek;
        long dur = s.durationMs();
        seek.setMax(dur > 0 ? (int) dur : 1000);
        seek.setProgress(
                SonaviaLogic.seekProgress(s.positionMs(), dur));
        seek.setOnSeekBarChangeListener(
                new SeekBar.OnSeekBarChangeListener() {
                    public void onProgressChanged(SeekBar sb, int p,
                            boolean fromUser) {
                        if (fromUser && bigPos != null)
                            bigPos.setText(SonaviaLogic.formatMs(p));
                    }
                    public void onStartTrackingTouch(SeekBar sb) {
                        bigSeeking = true;
                    }
                    public void onStopTrackingTouch(SeekBar sb) {
                        bigSeeking = false;
                        if (svc() != null) svc().seekTo(sb.getProgress());
                    }
                });
        LinearLayout.LayoutParams slp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT);
        slp.setMargins(0, dp(14), 0, 0);
        col.addView(seek, slp);
        LinearLayout times = new LinearLayout(this);
        times.setOrientation(LinearLayout.HORIZONTAL);
        TextView pos = text(SonaviaLogic.formatMs(s.positionMs()),
                12, MUTED, false);
        bigPos = pos;
        times.addView(pos, new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1));
        TextView total = text(SonaviaLogic.formatMs(dur),
                12, MUTED, false);
        bigTotal = total;
        times.addView(total);
        col.addView(times, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT));

        LinearLayout controls = new LinearLayout(this);
        controls.setOrientation(LinearLayout.HORIZONTAL);
        controls.setGravity(Gravity.CENTER);
        controls.setPadding(0, dp(10), 0, dp(6));
        controls.addView(smallBtn(s.shuffle ? "⇄●" : "⇄", v -> {
            if (svc() != null) {
                svc().shuffle = !svc().shuffle;
                toast(svc().shuffle ? "Aleatorio sí" : "Aleatorio no");
                buildBig();
            }
        }));
        controls.addView(smallBtn("⏮",
                v -> { if (svc() != null) svc().previous(); }));
        Button play = new Button(this);
        bigPlay = play;
        play.setText(s.loading ? "…" : s.playing ? "❚❚" : "▶");
        play.setTextSize(26);
        play.setTextColor(Color.WHITE);
        GradientDrawable playBg = new GradientDrawable();
        playBg.setShape(GradientDrawable.OVAL);
        playBg.setColors(new int[]{VIOLET, CYAN});
        play.setBackground(playBg);
        play.setOnClickListener(v -> { if (svc() != null) svc().toggle(); });
        LinearLayout.LayoutParams plp = new LinearLayout.LayoutParams(
                dp(78), dp(78));
        plp.setMargins(dp(10), 0, dp(10), 0);
        controls.addView(play, plp);
        controls.addView(smallBtn("⏭",
                v -> { if (svc() != null) svc().next(); }));
        controls.addView(smallBtn(s.repeat == 0 ? "↻"
                : s.repeat == 1 ? "↻●" : "↻¹", v -> {
            if (svc() != null) {
                svc().repeat = (svc().repeat + 1) % 3;
                toast(svc().repeat == 0 ? "Repetir no"
                        : svc().repeat == 1 ? "Repetir cola"
                        : "Repetir canción");
                buildBig();
            }
        }));
        col.addView(controls);

        LinearLayout actions = new LinearLayout(this);
        actions.setOrientation(LinearLayout.HORIZONTAL);
        actions.setGravity(Gravity.CENTER);
        actions.addView(pill(isFav(s.current) ? "♥ Favorito" : "♡ Favorito",
                false, v -> { toggleFav(s.current); buildBig(); }));
        actions.addView(pill(s.isDownloaded(s.current)
                ? "⬇ Descargada" : "⬇ Descargar", false,
                v -> { if (svc() != null) svc().downloadCurrent(); }));
        actions.addView(pill("Radio", false, v -> startRadio(s.current)));
        col.addView(actions);

        LinearLayout tabs2 = new LinearLayout(this);
        tabs2.setOrientation(LinearLayout.HORIZONTAL);
        tabs2.setGravity(Gravity.CENTER);
        tabs2.setPadding(0, dp(14), 0, dp(6));
        tabs2.addView(pill("Letra", showLyrics, v -> {
            showLyrics = true;
            loadLyrics();
            buildBig();
        }));
        tabs2.addView(pill("Cola", !showLyrics, v -> {
            showLyrics = false;
            buildBig();
        }));
        col.addView(tabs2);

        if (showLyrics) {
            TextView ly = text(lyricsText.isEmpty()
                    ? "Cargando letra…" : lyricsText, 14, TEXT, false);
            ly.setPadding(dp(8), dp(8), dp(8), dp(8));
            col.addView(ly, new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT));
        } else {
            List<OmegaExtractor.Item> q = s.queueSnapshot();
            for (int i = 0; i < q.size(); i++) {
                OmegaExtractor.Item it = q.get(i);
                TextView row = text((i == s.index ? "▶ " : (i + 1) + ". ")
                        + it.title + " — "
                        + (it.subtitle == null ? "" : it.subtitle),
                        13, i == s.index ? CYAN : MUTED, i == s.index);
                row.setSingleLine(true);
                row.setEllipsize(TextUtils.TruncateAt.END);
                row.setPadding(dp(8), dp(7), dp(8), dp(7));
                final int at = i;
                row.setOnClickListener(v -> {
                    if (svc() != null) svc().playAt(at);
                });
                col.addView(row, new LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT));
            }
        }
        if (keepScrollY > 0)
            scroll.post(() -> scroll.scrollTo(0, keepScrollY));
    }

    private void loadLyrics() {
        SonaviaService s = svc();
        if (s == null || s.current == null) return;
        final String id = s.current.id;
        lyricsText = "";
        work.execute(() -> {
            try {
                OmegaExtractor.Lyrics ly =
                        SonaviaService.motor.lyrics(id);
                main.post(() -> {
                    lyricsText = ly.text == null || ly.text.isEmpty()
                            ? "Sin letra para esta canción." : ly.text;
                    if (bigPlayer.getVisibility() == View.VISIBLE)
                        buildBig();
                });
            } catch (Exception e) {
                main.post(() -> {
                    lyricsText = "Letra no disponible: " + e.getMessage();
                    if (bigPlayer.getVisibility() == View.VISIBLE)
                        buildBig();
                });
            }
        });
    }

    @SuppressWarnings("deprecation")
    @android.annotation.SuppressLint("GestureBackNavigation")
    @Override public void onBackPressed() {
        if (bigPlayer.getVisibility() == View.VISIBLE) {
            bigPlayer.setVisibility(View.GONE);
            return;
        }
        super.onBackPressed();
    }
}
