package dev.mark.utvremote;

import android.app.Activity;
import android.content.Intent;
import android.content.SharedPreferences;
import android.graphics.Color;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.View;
import android.view.WindowManager;
import android.widget.*;
import androidx.media3.common.C;
import androidx.media3.common.AudioAttributes;
import androidx.media3.common.MediaItem;
import androidx.media3.common.MimeTypes;
import androidx.media3.common.PlaybackException;
import androidx.media3.common.Player;
import androidx.media3.exoplayer.DefaultRenderersFactory;
import androidx.media3.exoplayer.ExoPlayer;
import androidx.media3.exoplayer.hls.HlsMediaSource;
import androidx.media3.ui.PlayerView;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

@androidx.annotation.OptIn(markerClass = androidx.media3.common.util.UnstableApi.class)
public final class PlaybackActivity extends Activity {
    private static final String PLAYBACK_HINT = "OK — пауза / пуск     ← → — перемотка     ↓ — управление     Menu — ещё     Назад — скрыть / каталог";
    private static final String DIALOG_HINT = "Стрелки — выбор     OK — нажать кнопку     Назад — каталог";
    private static final long LOAD_TIMEOUT_MS = 60_000;
    private static final long CREDITS_MS = 120_000, MIN_CREDITS_EPISODE_MS = 10 * 60_000L;
    private boolean leftInCredits;
    private final ExecutorService network = Executors.newSingleThreadExecutor();
    private HttpRequests streamRequest;
    private HttpRequests playbackRequests;
    private Runnable loadTimeout;
    private final Handler handler = new Handler(Looper.getMainLooper());
    private PlayerView playerView;
    private ExoPlayer player;
    private SharedPreferences prefs;
    private WatchState watch;
    private Button quality, cancelNext, pauseButton;
    private LinearLayout transport;
    private TextView timeline;
    private PlayerTimeline timebar;
    private TextView durationText;
    private SeekPreview seekPreview;
    private boolean seeking, seekWasPlaying, dialogOpen, firstFrameRendered;
    private boolean consumingCancelKey;
    private EpisodePicker episodePicker;
    private android.app.AlertDialog playerDialog;
    private View pressedButton;
    private long seekTarget;
    private final int[] timelineLocation = new int[2], previewParentLocation = new int[2];
    private long displayedPosition = -1, displayedDuration = -1;
    private final Runnable hideTransport = () -> {
        if (player != null && player.getPlayWhenReady() && !seeking && !dialogOpen) hideTransport();
    };
    private final Runnable progressTick = new Runnable() {
        @Override public void run() {
            updateTimeline();
            if (resumed && transport.getVisibility() == View.VISIBLE && !seeking) handler.postDelayed(this, 500);
        }
    };
    private TextView countdown;
    private boolean autoCancelled, launchingNext;
    private int secondsLeft;
    private long nextDeadline;
    private Runnable nextTick;
    private Show show;
    private List<CatalogRepository.Episode> catalog;
    private LinearLayout messagePanel, endPanel;
    private TextView status, heading, hint;
    private Button retry, diagnostics, officialSite;
    private String episodeUrl, title, nextUrl, nextTitle;
    private int generation;
    private boolean active, resumed, pausedByLifecycle, completed;
    private long resumePosition;
    private boolean playWhenReady = true;
    private final Runnable saveTick = new Runnable() {
        @Override public void run() { savePosition(); if (active) handler.postDelayed(this, 5000); }
    };

    @Override public void onCreate(Bundle state) {
        super.onCreate(state); TvUi.fullscreen(this);
        prefs = getSharedPreferences("watch", MODE_PRIVATE);
        watch = new WatchState(prefs);
        episodeUrl = getIntent().getStringExtra("url");
        title = getIntent().getStringExtra("title");
        nextUrl = getIntent().getStringExtra("nextUrl");
        nextTitle = getIntent().getStringExtra("nextTitle");
        show = Show.fromUrl(episodeUrl);
        if (show == null || show.episodeId(episodeUrl) == null) { finish(); return; }
        catalog = watch.cachedCatalog(show);
        if (title == null) title = watch.title(show, episodeUrl);
        if (show.episodeId(nextUrl) == null) nextUrl = null;
        if (nextUrl == null) {
            CatalogRepository.Episode next = adjacentEpisode(1);
            if (next != null) {
                nextUrl = next.url;
                nextTitle = show.title + " · " + next.title();
            }
        }
        resumePosition = Math.max(0, prefs.getLong("position:" + episodeUrl, 0));
        if (state != null) {
            resumePosition = Math.max(0, state.getLong("position", resumePosition));
            playWhenReady = state.getBoolean("playWhenReady", true);
            completed = state.getBoolean("completed", false);
            autoCancelled = state.getBoolean("autoCancelled", false);
        }
        buildScreen();
    }

    private int dp(int value) { return TvUi.dp(this, value); }
    private void buildScreen() {
        FrameLayout root = new FrameLayout(this); root.setBackgroundColor(Color.BLACK);
        playerView = new PlayerView(this); playerView.setId(View.generateViewId());
        playerView.setUseController(false);
        playerView.setShowBuffering(PlayerView.SHOW_BUFFERING_WHEN_PLAYING);
        root.addView(playerView, new FrameLayout.LayoutParams(-1, -1));
        String caption=title;
        int split=caption.indexOf(" · ");
        if(split>=0)caption=caption.substring(0,split)+"\n"+caption.substring(split+3);
        android.text.SpannableString styled=new android.text.SpannableString(caption);
        int newline=caption.indexOf('\n');
        if(newline>=0)styled.setSpan(new android.text.style.RelativeSizeSpan(.72f),newline+1,caption.length(),0);
        heading = TvUi.text(this, "", 22, TvUi.TEXT);heading.setText(styled);
        android.graphics.drawable.Drawable logo=getDrawable(R.drawable.brand_mark);logo.setBounds(0,0,Math.round(dp(26)*logo.getIntrinsicWidth()/(float)Math.max(1,logo.getIntrinsicHeight())),dp(26));
        heading.setCompoundDrawables(logo,null,null,null);heading.setCompoundDrawablePadding(dp(14));
        heading.setPadding(dp(32), dp(20), dp(32), dp(20));
        TvUi.bold(heading); heading.setBackground(new android.graphics.drawable.GradientDrawable(android.graphics.drawable.GradientDrawable.Orientation.TOP_BOTTOM,new int[]{0xB3000000,0x00000000}));
        FrameLayout.LayoutParams titleLp = new FrameLayout.LayoutParams(-1, -2, Gravity.TOP);
        root.addView(heading, titleLp);
        hint = TvUi.text(this, DIALOG_HINT, 13, TvUi.MUTED);
        hint.setGravity(Gravity.CENTER); hint.setPadding(dp(16), dp(6), dp(16), dp(10));
        hint.setBackgroundColor(0xE6000000);
        root.addView(hint, new FrameLayout.LayoutParams(-1, dp(34), Gravity.BOTTOM));
        // Reserve space in the controls only; padding PlayerView shrinks the video itself.
        View controls = playerView.findViewById(androidx.media3.ui.R.id.exo_controller);
        if (controls != null) {
            FrameLayout.LayoutParams controlsLp = (FrameLayout.LayoutParams) controls.getLayoutParams();
            controlsLp.bottomMargin = dp(34); controls.setLayoutParams(controlsLp);
        }
        transport = new LinearLayout(this);transport.setOrientation(LinearLayout.VERTICAL);
        transport.setPadding(dp(28),dp(12),dp(28),dp(6));
        transport.setBackground(new android.graphics.drawable.GradientDrawable(android.graphics.drawable.GradientDrawable.Orientation.TOP_BOTTOM,new int[]{0x00000000,0xA6000000,0xF2000000}));
        FrameLayout bar=new FrameLayout(this);
        timeline=TvUi.text(this,"0:00",13,TvUi.TEXT);timeline.setGravity(Gravity.CENTER_VERTICAL);
        bar.addView(timeline,new FrameLayout.LayoutParams(dp(58),-1,Gravity.LEFT));
        durationText=TvUi.text(this,"—:—",13,TvUi.TEXT);durationText.setGravity(Gravity.RIGHT|Gravity.CENTER_VERTICAL);
        bar.addView(durationText,new FrameLayout.LayoutParams(dp(68),-1,Gravity.RIGHT));
        timebar=new PlayerTimeline(this);
        FrameLayout.LayoutParams track=new FrameLayout.LayoutParams(-1,-1);track.leftMargin=dp(60);track.rightMargin=dp(72);bar.addView(timebar,track);
        transport.addView(bar,new LinearLayout.LayoutParams(-1,dp(32)));
        FrameLayout buttons=new FrameLayout(this);
        Button episodes=textAction("Серии",()->chooseEpisode());
        buttons.addView(episodes,new FrameLayout.LayoutParams(dp(112),dp(48),Gravity.LEFT|Gravity.CENTER_VERTICAL));
        quality=textAction("Качество · Авто",()->chooseQuality());
        buttons.addView(quality,new FrameLayout.LayoutParams(dp(174),dp(48),Gravity.RIGHT|Gravity.CENTER_VERTICAL));
        LinearLayout central=new LinearLayout(this);central.setGravity(Gravity.CENTER_VERTICAL);
        Button back10=new PlayerControlButton(this,PlayerControlButton.BACK);back10.setText("Назад на 10 секунд");back10.setOnClickListener(v->moveSeek(-1,0));
        central.addView(back10,new LinearLayout.LayoutParams(dp(52),dp(52)));
        pauseButton=new PlayerControlButton(this,PlayerControlButton.PLAY);pauseButton.setText("Пауза");pauseButton.setOnClickListener(v->togglePlayback());
        LinearLayout.LayoutParams playLp=new LinearLayout.LayoutParams(dp(66),dp(66));playLp.leftMargin=dp(18);playLp.rightMargin=dp(18);central.addView(pauseButton,playLp);
        Button forward10=new PlayerControlButton(this,PlayerControlButton.FORWARD);forward10.setText("Вперёд на 10 секунд");forward10.setOnClickListener(v->moveSeek(1,0));central.addView(forward10,new LinearLayout.LayoutParams(dp(52),dp(52)));
        buttons.addView(central,new FrameLayout.LayoutParams(-2,-1,Gravity.CENTER));transport.addView(buttons,new LinearLayout.LayoutParams(-1,dp(78)));
        FrameLayout.LayoutParams transportLp=new FrameLayout.LayoutParams(-1,-2,Gravity.BOTTOM);transportLp.bottomMargin=dp(34);root.addView(transport,transportLp);transport.setVisibility(View.GONE);
        playerView.setFocusable(true);playerView.setFocusableInTouchMode(true);playerView.setNextFocusDownId(pauseButton.getId());
        View[] order={episodes,back10,pauseButton,forward10,quality};
        for(int i=0;i<order.length;i++){
            View button=order[i];if(button instanceof PlayerControlButton)button.setOnFocusChangeListener((v,f)->updateHint());button.setNextFocusUpId(playerView.getId());button.setNextFocusDownId(button.getId());
            button.setNextFocusLeftId(order[Math.max(0,i-1)].getId());button.setNextFocusRightId(order[Math.min(order.length-1,i+1)].getId());
        }
        seekPreview=new SeekPreview(this);
        root.addView(seekPreview.view,new FrameLayout.LayoutParams(dp(204),dp(126),Gravity.TOP|Gravity.LEFT));
        root.addOnLayoutChangeListener((v,l,t,r,b,ol,ot,or,ob)->{if(seeking)positionPreview();});
        playerView.setOnFocusChangeListener((v,f)->updateHint());
        messagePanel = new LinearLayout(this); messagePanel.setOrientation(LinearLayout.VERTICAL);
        messagePanel.setGravity(Gravity.CENTER); messagePanel.setPadding(dp(32), dp(24), dp(32), dp(24));
        messagePanel.setBackground(TvUi.shape(this, TvUi.PANEL, 0));
        status = TvUi.text(this, "Получаем видео…", 21, TvUi.TEXT); TvUi.bold(status); status.setGravity(Gravity.CENTER);
        messagePanel.addView(status, new LinearLayout.LayoutParams(-1, -2));
        retry = TvUi.button(this, "Попробовать снова"); retry.setVisibility(View.GONE);
        TvUi.primary(retry);
        retry.setOnClickListener(v -> startPlayback());
        LinearLayout.LayoutParams buttonLp = new LinearLayout.LayoutParams(dp(260), dp(48));
        buttonLp.topMargin = dp(20); messagePanel.addView(retry, buttonLp);
        officialSite = TvUi.button(this, "Смотреть на сайте Ю");
        officialSite.setVisibility(View.GONE);
        officialSite.setOnClickListener(v -> openOfficialEpisode());
        LinearLayout.LayoutParams siteLp = new LinearLayout.LayoutParams(dp(260), dp(44));
        siteLp.topMargin = dp(10); messagePanel.addView(officialSite, siteLp);
        diagnostics = TvUi.button(this, "Причина ошибки");
        diagnostics.setVisibility(View.GONE);
        diagnostics.setOnClickListener(v -> NetworkDiagnostics.show(this));
        LinearLayout.LayoutParams diagnosticLp = new LinearLayout.LayoutParams(dp(260), dp(44));
        diagnosticLp.topMargin = dp(10); messagePanel.addView(diagnostics, diagnosticLp);
        Button back = TvUi.button(this, "Вернуться к сериям"); back.setOnClickListener(v -> finish());
        LinearLayout.LayoutParams backLp = new LinearLayout.LayoutParams(dp(260), dp(48));
        backLp.topMargin = dp(10); messagePanel.addView(back, backLp);
        root.addView(messagePanel, new FrameLayout.LayoutParams(dp(600), -2, Gravity.CENTER));
        endPanel = new LinearLayout(this); endPanel.setOrientation(LinearLayout.VERTICAL);
        endPanel.setGravity(Gravity.CENTER); endPanel.setPadding(dp(32), dp(24), dp(32), dp(24));
        endPanel.setBackground(TvUi.shape(this, TvUi.PANEL, 0)); endPanel.setVisibility(View.GONE);
        TextView done = TvUi.text(this, "Выпуск закончился", 25, TvUi.TEXT); endPanel.addView(done);
        if (nextUrl != null) {
            Button next = TvUi.button(this, "Следующая серия");
            TvUi.primary(next);
            next.setOnClickListener(v -> openNext());
            endPanel.addView(next, new LinearLayout.LayoutParams(dp(260), dp(50)));
        }
        Button again = TvUi.button(this, "Смотреть сначала");
        again.setOnClickListener(v -> {
            cancelAutoNext(); releasePlayer(); completed = false; autoCancelled = false; resumePosition = 0; playWhenReady = true;
            startPlayback();
        });
        LinearLayout.LayoutParams againLp = new LinearLayout.LayoutParams(dp(260), dp(48));
        againLp.topMargin = dp(10); endPanel.addView(again, againLp);
        Button catalog = TvUi.button(this, "Вернуться к сериям"); catalog.setOnClickListener(v -> finish());
        LinearLayout.LayoutParams catalogLp = new LinearLayout.LayoutParams(dp(260), dp(48));
        catalogLp.topMargin = dp(10); endPanel.addView(catalog, catalogLp);
        countdown = TvUi.text(this, "", 14, TvUi.ACCENT); countdown.setGravity(Gravity.CENTER);
        LinearLayout.LayoutParams countLp = new LinearLayout.LayoutParams(-1, -2); countLp.topMargin = dp(12);
        endPanel.addView(countdown, countLp); countdown.setVisibility(View.GONE);
        cancelNext = TvUi.button(this, "Отменить автопереход"); cancelNext.setVisibility(View.GONE);
        cancelNext.setOnClickListener(v -> cancelAutoNext());
        endPanel.addView(cancelNext, new LinearLayout.LayoutParams(dp(300), dp(42)));
        root.addView(endPanel, new FrameLayout.LayoutParams(dp(470), -2, Gravity.CENTER));
        setContentView(root);
    }

    /** Fall back to the same official episode that already works in the TV's browser.
     *  Never pass an untrusted page or a direct media URL to another app. */
    private void openOfficialEpisode() {
        if (!CatalogRepository.isEpisodePage(episodeUrl)) return;
        Intent browser = new Intent(Intent.ACTION_VIEW, android.net.Uri.parse(episodeUrl));
        browser.addCategory(Intent.CATEGORY_BROWSABLE);
        try {
            startActivity(browser);
        } catch (android.content.ActivityNotFoundException | SecurityException ex) {
            android.widget.Toast.makeText(this,
                    "На телевизоре не удалось открыть браузер.", android.widget.Toast.LENGTH_LONG).show();
        }
    }

    private void startPlayback() {
        startPlayback(true);
    }

    private void startPlayback(boolean allowRetry) {
        cancelAutoNext();
        cancelSeek(); hideTransport();
        rememberPlayback();
        int request = ++generation;
        firstFrameRendered = false;
        cancelStreamLoad();
        closePlayerDialogs();
        HttpRequests requests = new HttpRequests();
        streamRequest = requests;
        releasePlayer(); endPanel.setVisibility(View.GONE);
        messagePanel.setVisibility(View.VISIBLE); retry.setVisibility(View.GONE);
        officialSite.setVisibility(View.GONE); diagnostics.setVisibility(View.GONE);
        status.setText(allowRetry ? "Получаем видео…" : "Повторно подключаемся к видео…");
        focusPanel(messagePanel); updateKeepScreenOn();
        watchForStall(request, allowRetry);
        network.execute(() -> {
            try {
                String stream = new CatalogRepository().resolveStream(episodeUrl, requests);
                runOnUiThread(() -> {
                    if (!isCurrentRequest(request)) return;
                    streamRequest = null;
                    try {
                        preparePlayer(stream, request, allowRetry);
                    } catch (RuntimeException ex) {
                        showLoadError("Плеер: ", ex);
                    }
                });
            } catch (Exception ex) {
                runOnUiThread(() -> {
                    if (isCurrentRequest(request)) showLoadError("Видео: ", ex);
                });
            }
        });
    }

    private void preparePlayer(String stream, int request, boolean allowRetry) {
        seekPreview.setSource(stream, episodeUrl);
        DefaultRenderersFactory renderers = new DefaultRenderersFactory(this).setEnableDecoderFallback(true);
        player = new ExoPlayer.Builder(this, renderers).setSeekBackIncrementMs(10000).setSeekForwardIncrementMs(10000)
                .setAudioAttributes(new AudioAttributes.Builder().setUsage(C.USAGE_MEDIA)
                        .setContentType(C.AUDIO_CONTENT_TYPE_MOVIE).build(), true)
                .setHandleAudioBecomingNoisy(true).build();
        playerView.setPlayer(player);
        player.addListener(new Player.Listener() {
            @Override public void onPlaybackStateChanged(int state) {
                if (!isCurrentRequest(request)) return;
                handlePlaybackState(state);
                if (state == Player.STATE_BUFFERING) watchForStall(request, allowRetry);
            }
            @Override public void onTracksChanged(androidx.media3.common.Tracks tracks) {
                if (isCurrentRequest(request)) applyQuality();
            }
            @Override public void onPlayWhenReadyChanged(boolean ready, int reason) {
                if (!isCurrentRequest(request)) return;
                updateTimeline();
                updateKeepScreenOn();
            }
            @Override public void onPlayerError(PlaybackException error) {
                // Release outside Media3's callback dispatch.
                handler.post(() -> handlePlayerError(error, request, allowRetry));
            }
            @Override public void onRenderedFirstFrame() {
                if (!isCurrentRequest(request)) return;
                firstFrameRendered = true;
                if (player.getPlaybackState() == Player.STATE_READY) {
                    stopLoadTimeout();
                    showVideo();
                }
            }
        });
        MediaItem item = new MediaItem.Builder().setUri(stream).setMimeType(MimeTypes.APPLICATION_M3U8).build();
        playbackRequests = new HttpRequests();
        player.setMediaSource(new HlsMediaSource.Factory(VideoHttp.factory(episodeUrl, false, playbackRequests))
                .createMediaSource(item), resumePosition);
        applyQuality();
        player.setPlayWhenReady(playWhenReady && !pausedByLifecycle);
        status.setText("Загружаем выпуск…");
        player.prepare();
        updateKeepScreenOn();
    }

    private boolean isCurrentRequest(int request) {
        return active && !isDestroyed() && !isFinishing() && request == generation;
    }

    private void watchForStall(int request, boolean allowRetry) {
        stopLoadTimeout();
        loadTimeout = () -> handlePlayerError(new PlaybackException("Превышено время загрузки выпуска.", null,
                PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_TIMEOUT), request, allowRetry);
        handler.postDelayed(loadTimeout, LOAD_TIMEOUT_MS);
    }

    private void stopLoadTimeout() {
        if (loadTimeout != null) handler.removeCallbacks(loadTimeout);
        loadTimeout = null;
    }

    private void cancelStreamLoad() {
        stopLoadTimeout();
        if (streamRequest != null) streamRequest.cancel();
        streamRequest = null;
    }

    private void handlePlayerError(PlaybackException error, int request, boolean allowRetry) {
        if (!isCurrentRequest(request)) return;
        if (allowRetry && NetworkDiagnostics.canRetryPlayback(error)) {
            startPlayback(false);
            return;
        }
        showLoadError("Плеер: ", error);
    }

    private void showLoadError(String stage, Throwable error) {
        NetworkDiagnostics.save(this, stage + title, error);
        showError(NetworkDiagnostics.playbackSummary(error));
    }

    private void handlePlaybackState(int state) {
        if (state == Player.STATE_READY && !completed) {
            if (player != null && hasOnlyUnsupportedVideo()) {
                int request = generation;
                handler.post(() -> {
                    if (isCurrentRequest(request) && player != null && hasOnlyUnsupportedVideo())
                        showLoadError("Плеер: ", new PlaybackException("Дорожка видео не поддерживается.", null,
                                PlaybackException.ERROR_CODE_DECODING_FORMAT_UNSUPPORTED));
                });
            } else if (player != null && (firstFrameRendered || !player.getCurrentTracks().containsType(C.TRACK_TYPE_VIDEO))) {
                stopLoadTimeout();
                showVideo();
            }
        } else if (state == Player.STATE_ENDED) {
            stopLoadTimeout();
            completed = true; resumePosition = 0; watch.mark(show, episodeUrl, true);
            showCompleted();
            ExoPlayer ended = player;
            handler.post(() -> { if (completed && player == ended) releasePlayer(); });
        }
        updateKeepScreenOn();
    }
    private boolean hasOnlyUnsupportedVideo() {
        androidx.media3.common.Tracks tracks = player.getCurrentTracks();
        return tracks.containsType(C.TRACK_TYPE_VIDEO) && !tracks.isTypeSelected(C.TRACK_TYPE_VIDEO)
                && !tracks.isTypeSupported(C.TRACK_TYPE_VIDEO);
    }
    private void showVideo() {
        if (completed || messagePanel.getVisibility() != View.VISIBLE || retry.getVisibility() == View.VISIBLE) return;
        watch.opened(show, episodeUrl);
        prefs.edit().putString(show.key("lastUrl"), episodeUrl).putString(show.key("lastTitle"), title).apply();
        hint.setText(PLAYBACK_HINT);
        messagePanel.setVisibility(View.GONE);
        playerView.requestFocus();
        showTransport(false);
        updateKeepScreenOn();
    }
    private void showCompleted() {
        cancelSeek(); hideTransport();
        closePlayerDialogs();
        messagePanel.setVisibility(View.GONE);
        endPanel.setVisibility(View.VISIBLE); focusPanel(endPanel); maybeAutoNext(); updateKeepScreenOn();
    }
    // Keep remote focus inside the visible dialog, including while Retry is hidden.
    private void focusPanel(LinearLayout panel) {
        cancelButtonPress();
        transport.setVisibility(View.GONE);
        quality.setVisibility(View.VISIBLE);
        heading.setVisibility(View.VISIBLE); hint.setVisibility(View.VISIBLE); hint.setText(DIALOG_HINT);
        List<View> buttons = new ArrayList<>();
        for (int i = 0; i < panel.getChildCount(); i++) {
            View child = panel.getChildAt(i);
            if (child instanceof Button && child.getVisibility() == View.VISIBLE) buttons.add(child);
        }
        for (int i = 0; i < buttons.size(); i++) {
            View button = buttons.get(i);
            button.setNextFocusLeftId(button.getId()); button.setNextFocusRightId(button.getId());
            button.setNextFocusUpId(buttons.get(Math.max(0, i - 1)).getId());
            button.setNextFocusDownId(buttons.get(Math.min(buttons.size() - 1, i + 1)).getId());
        }
        if (!buttons.isEmpty()) buttons.get(0).requestFocus();
    }
    private void updateKeepScreenOn() {
        boolean loading = messagePanel.getVisibility() == View.VISIBLE && retry.getVisibility() != View.VISIBLE;
        boolean watching = player != null && player.getPlayWhenReady()
                && (player.getPlaybackState() == Player.STATE_READY || player.getPlaybackState() == Player.STATE_BUFFERING);
        if (resumed && !completed && (loading || watching))
            getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        else getWindow().clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
    }
    private void showError(String text) {
        ++generation;
        cancelStreamLoad();
        cancelSeek(); hideTransport();
        rememberPlayback();
        closePlayerDialogs();
        releasePlayer();
        completed = false;
        endPanel.setVisibility(View.GONE);
        status.setText(text); messagePanel.setVisibility(View.VISIBLE);
        retry.setVisibility(View.VISIBLE); officialSite.setVisibility(View.VISIBLE);
        diagnostics.setVisibility(View.VISIBLE);
        focusPanel(messagePanel); updateKeepScreenOn();
    }
    private void rememberPlayback() {
        savePosition();
        if (player != null && !pausedByLifecycle && !completed && retry.getVisibility() != View.VISIBLE)
            playWhenReady = player.getPlayWhenReady();
    }
    private void savePosition() {
        if (player == null) return;
        int state = player.getPlaybackState();
        if (state == Player.STATE_IDLE && player.getPlayerError() == null) return;
        long position = Math.max(0, player.getCurrentPosition());
        long duration = player.getDuration();
        // A source failure before the timeline loads can report a placeholder position.
        if (state == Player.STATE_IDLE && duration == C.TIME_UNSET && position == 0) return;
        // A real end, or leaving during the final credits, counts as completed; pausing there still resumes.
        if (completed || leftInCredits || state == Player.STATE_ENDED) position = 0;
        else if (duration != C.TIME_UNSET && duration > 0) position = Math.min(position, duration);
        resumePosition = position;
        String positionKey = "position:" + episodeUrl, durationKey = "duration:" + episodeUrl;
        boolean durationChanged = duration != C.TIME_UNSET && duration > 0 && duration != prefs.getLong(durationKey, 0);
        if (position != prefs.getLong(positionKey, 0) || durationChanged) {
            SharedPreferences.Editor edit = prefs.edit().putLong(positionKey, position);
            if (durationChanged) edit.putLong(durationKey, duration);
            edit.apply();
        }
    }
    private void releasePlayer() {
        if (seekPreview != null) seekPreview.close();
        if (playbackRequests != null) {
            playbackRequests.cancel();
            playbackRequests = null;
        }
        if (player == null) return;
        ExoPlayer previous = player;
        player = null;
        playerView.setPlayer(null);
        previous.release();
    }
    @Override protected void onStart() {
        super.onStart(); if (playerView == null) return;
        active = true;
        if (completed) showCompleted(); else startPlayback();
        handler.postDelayed(saveTick, 5000);
    }
    @Override protected void onPause() {
        resumed = false;
        closePlayerDialogs();
        cancelAutoNext(); cancelSeek(); cancelButtonPress();
        handler.removeCallbacks(hideTransport); handler.removeCallbacks(progressTick);
        rememberPlayback(); pausedByLifecycle = true;
        if (player != null) player.pause();
        if (playerView != null) updateKeepScreenOn();
        super.onPause();
    }
    @Override protected void onResume() {
        super.onResume(); TvUi.fullscreen(this);
        pausedByLifecycle = false; resumed = true;
        if (player != null && !completed && retry.getVisibility() != View.VISIBLE) player.setPlayWhenReady(playWhenReady);
        if (playerView != null) { updateKeepScreenOn(); if (completed) maybeAutoNext();
            else if (player != null && messagePanel.getVisibility() != View.VISIBLE) showTransport(false); }
    }
    @Override protected void onStop() {
        active = false; ++generation;
        cancelStreamLoad();
        handler.removeCallbacks(progressTick); handler.removeCallbacks(hideTransport); handler.removeCallbacks(saveTick); savePosition(); releasePlayer(); super.onStop();
    }
    @Override protected void onSaveInstanceState(Bundle state) {
        cancelSeek(); rememberPlayback();
        state.putLong("position", resumePosition); state.putBoolean("playWhenReady", playWhenReady);
        state.putBoolean("completed", completed); state.putBoolean("autoCancelled", autoCancelled); super.onSaveInstanceState(state);
    }
    @Override protected void onDestroy() {
        cancelAutoNext(); cancelStreamLoad(); closePlayerDialogs(); releasePlayer();
        network.shutdownNow(); handler.removeCallbacksAndMessages(null); super.onDestroy();
    }
    @Override public void onBackPressed() {
        if (messagePanel == null || messagePanel.getVisibility() == View.VISIBLE || endPanel.getVisibility() == View.VISIBLE) { cancelAutoNext(); finish(); return; }
        if (seeking) { cancelSeek(); showTransport(false); return; }
        if (transport.getVisibility() == View.VISIBLE) { hideTransport(); return; }
        markWatchedIfInCredits(); savePosition(); finish();
    }
    /** Leaving the episode in its last minutes marks it watched; Home or pause keeps the exact position. */
    private void markWatchedIfInCredits() {
        if (player == null || completed || leftInCredits) return;
        long duration = player.getDuration(), position = Math.max(0, player.getCurrentPosition());
        if (duration == C.TIME_UNSET || duration < MIN_CREDITS_EPISODE_MS || position < duration * 9 / 10
                || duration - position > CREDITS_MS) return;
        leftInCredits = true;
        watch.mark(show, episodeUrl, true);
    }
    @Override public boolean dispatchKeyEvent(KeyEvent event) {
        int key = event.getKeyCode();
        boolean down = event.getAction() == KeyEvent.ACTION_DOWN;
        boolean ok = key == KeyEvent.KEYCODE_DPAD_CENTER || key == KeyEvent.KEYCODE_ENTER;
        if (consumingCancelKey && ok && (!down || event.getRepeatCount() > 0)) {
            if (!down) consumingCancelKey = false;
            return true;
        }
        if (down) consumingCancelKey = false;
        if (endPanel != null && endPanel.getVisibility() == View.VISIBLE && down && nextTick != null) {
            consumingCancelKey = getCurrentFocus() == cancelNext && ok;
            cancelAutoNext();
            if (consumingCancelKey) return true;
        }
        if (player == null || messagePanel.getVisibility() == View.VISIBLE || endPanel.getVisibility() == View.VISIBLE)
            return super.dispatchKeyEvent(event);
        if (key == KeyEvent.KEYCODE_BACK) {
            if(down)cancelButtonPress();
            if (!down) onBackPressed(); return true;
        }
        if (key == KeyEvent.KEYCODE_MENU) {
            if (down && event.getRepeatCount() == 0) { cancelButtonPress(); if (seeking) cancelSeek(); chooseActions(); }
            return true;
        }
        // Remote track keys switch episodes; openEpisode saves the current position first.
        if (key == KeyEvent.KEYCODE_MEDIA_NEXT || key == KeyEvent.KEYCODE_MEDIA_PREVIOUS) {
            if (down && event.getRepeatCount() == 0) {
                cancelButtonPress();
                if (key == KeyEvent.KEYCODE_MEDIA_NEXT) { if (nextUrl != null) openNext(); }
                else {
                    CatalogRepository.Episode previous = adjacentEpisode(-1);
                    if (previous != null) openEpisode(previous.url, show.title + " · " + previous.title());
                }
            }
            return true;
        }
        View focused = getWindow().getDecorView().findFocus();
        boolean onButton = focused instanceof Button;
        if (onButton && down) { handler.removeCallbacks(hideTransport); handler.postDelayed(hideTransport, 6000); }
        if (onButton && (key == KeyEvent.KEYCODE_DPAD_LEFT || key == KeyEvent.KEYCODE_DPAD_RIGHT)) {
            if (down) {
                cancelButtonPress();View target = focused.focusSearch(key == KeyEvent.KEYCODE_DPAD_LEFT ? View.FOCUS_LEFT : View.FOCUS_RIGHT);
                if (target != null) target.requestFocus();
            }
            return true;
        }
        if (key == KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE || key == KeyEvent.KEYCODE_MEDIA_PLAY || key == KeyEvent.KEYCODE_MEDIA_PAUSE) {
            if (down && event.getRepeatCount() == 0) {
                if (seeking) cancelSeek();
                if (key == KeyEvent.KEYCODE_MEDIA_PLAY) player.play();
                else if (key == KeyEvent.KEYCODE_MEDIA_PAUSE) player.pause();
                else togglePlayback();
                showTransport(false);
            }
            return true;
        }
        if (((key == KeyEvent.KEYCODE_DPAD_LEFT || key == KeyEvent.KEYCODE_DPAD_RIGHT) && !onButton)
                || key == KeyEvent.KEYCODE_MEDIA_REWIND || key == KeyEvent.KEYCODE_MEDIA_FAST_FORWARD) {
            if (down) moveSeek(key == KeyEvent.KEYCODE_DPAD_LEFT || key == KeyEvent.KEYCODE_MEDIA_REWIND ? -1 : 1, event.getRepeatCount());
            return true;
        }
        if ((key == KeyEvent.KEYCODE_DPAD_CENTER || key == KeyEvent.KEYCODE_ENTER) && onButton) {
            if(down&&event.getRepeatCount()==0){pressedButton=focused;focused.setPressed(true);}
            if(!down&&pressedButton!=null){View action=pressedButton;cancelButtonPress();if(!event.isCanceled()&&action==focused)action.performClick();}
            return true;
        }
        if (key == KeyEvent.KEYCODE_DPAD_CENTER || key == KeyEvent.KEYCODE_ENTER) {
            if (down && event.getRepeatCount() == 0) {
                if (seeking) confirmSeek(); else togglePlayback();
            }
            return true;
        }
        if (key == KeyEvent.KEYCODE_DPAD_DOWN || key == KeyEvent.KEYCODE_DPAD_UP) {
            if (down && !seeking) {
                if(key==KeyEvent.KEYCODE_DPAD_DOWN&&onButton){
                    if(event.getRepeatCount()==0){cancelButtonPress();chooseActions();}
                    return true;
                }
                cancelButtonPress();showTransport(false);
                if (key == KeyEvent.KEYCODE_DPAD_DOWN) pauseButton.requestFocus();
                else playerView.requestFocus();
            }
            return true;
        }
        return super.dispatchKeyEvent(event);
    }
    private Button textAction(String text,Runnable action){
        Button button=new Button(this);button.setId(View.generateViewId());button.setText(text);button.setAllCaps(false);button.setTextSize(15);button.setTextColor(TvUi.TEXT);
        button.setTypeface(getResources().getFont(R.font.onest_regular));button.setPadding(0,0,0,0);button.setStateListAnimator(null);button.setFocusable(true);button.setFocusableInTouchMode(true);
        button.setBackground(TvUi.shape(this,Color.TRANSPARENT,0));button.setOnFocusChangeListener((v,f)->{button.setBackground(TvUi.shape(this,Color.TRANSPARENT,f?TvUi.MAGENTA:0));updateHint();});
        button.setOnClickListener(v->action.run());return button;
    }
    private void positionPreview(){
        if(!seeking||timebar.getWidth()==0)return;
        View parent = (View) seekPreview.view.getParent();
        timebar.getLocationOnScreen(timelineLocation);
        parent.getLocationOnScreen(previewParentLocation);
        seekPreview.positionAt(timelineLocation[0] - previewParentLocation[0] + timebar.markerX(),
                timelineLocation[1] - previewParentLocation[1] + timebar.getHeight() / 2, parent.getWidth());
    }
    private void chooseActions(){
        if(player==null)return;
        List<String> labels=new ArrayList<>();List<Runnable> actions=new ArrayList<>();
        labels.add("Качество");actions.add(()->chooseQuality());
        labels.add("С начала");actions.add(()->{
            if (player == null) return;
            player.seekTo(0);player.play();showTransport(false);
        });
        CatalogRepository.Episode previous = adjacentEpisode(-1);
        if (previous != null) {
            labels.add("Предыдущая серия");
            actions.add(() -> openEpisode(previous.url, show.title + " · " + previous.title()));
        }
        if(nextUrl!=null){labels.add("Следующая серия");actions.add(()->openNext());}
        labels.add("Серии");actions.add(()->chooseEpisode());
        dialogOpen=true;showTransport(false);
        Runnable[] selectedAction={null};
        android.app.AlertDialog dialog=new android.app.AlertDialog.Builder(this).setTitle("Управление")
                .setItems(labels.toArray(new String[0]),(d,index)->{selectedAction[0]=actions.get(index);d.dismiss();}).setNegativeButton("Назад",null).create();
        playerDialog = dialog;
        dialog.setOnDismissListener(d -> {
            if (playerDialog != dialog) return;
            playerDialog = null;
            dialogOpen = false;
            if (!resumed || player == null || isFinishing()) return;
            showTransport(true);
            if (selectedAction[0] != null) selectedAction[0].run();
        });
        dialog.show();
    }
    private void updateHint(){
        if(hint==null||(messagePanel!=null&&messagePanel.getVisibility()==View.VISIBLE)||(endPanel!=null&&endPanel.getVisibility()==View.VISIBLE))return;
        boolean buttons=getWindow().getDecorView().findFocus() instanceof Button;
        hint.setText(seeking?"← → — выбрать момент · удержание — быстрее     OK — смотреть     Назад — отменить":
                buttons?"← → — выбор кнопки     OK — нажать     ↑ — к видео     ↓ — ещё     Назад — скрыть":PLAYBACK_HINT);
    }
    private void showTransport(boolean focus) {
        if (messagePanel.getVisibility() == View.VISIBLE || endPanel.getVisibility() == View.VISIBLE) return;
        transport.setVisibility(View.VISIBLE); heading.setVisibility(View.VISIBLE); hint.setVisibility(View.VISIBLE);
        updateHint();
        updateTimeline();
        if (focus) pauseButton.requestFocus();
        handler.removeCallbacks(progressTick);
        if (resumed && !seeking) handler.postDelayed(progressTick, 500);
        handler.removeCallbacks(hideTransport);
        if (player != null && player.getPlayWhenReady() && !seeking && !dialogOpen) handler.postDelayed(hideTransport, 4000);
    }
    private void cancelButtonPress(){if(pressedButton!=null){pressedButton.setPressed(false);pressedButton=null;}}
    private void hideTransport() {
        cancelButtonPress();handler.removeCallbacks(hideTransport);handler.removeCallbacks(progressTick);
        if (transport == null) return;
        transport.setVisibility(View.GONE); heading.setVisibility(View.GONE); hint.setVisibility(View.GONE);
        playerView.requestFocus();
    }
    private void togglePlayback() {
        if (player.getPlayWhenReady()) player.pause(); else player.play();
        showTransport(false); updateKeepScreenOn();
    }
    private void updateTimeline() {
        if (player == null || transport == null || transport.getVisibility() != View.VISIBLE) return;
        long duration = player.getDuration(), position = seeking ? seekTarget : player.getCurrentPosition();
        long current = Math.max(0, player.getCurrentPosition()) / 1000;
        if (current != displayedPosition) {
            displayedPosition = current;
            timeline.setText(time(current * 1000));
        }
        if (duration != displayedDuration) {
            displayedDuration = duration;
            durationText.setText(duration>0?time(duration):"—:—");
        }
        timebar.update(position,duration);
        String playLabel = player.getPlayWhenReady() ? "Пауза" : "Продолжить";
        if (!playLabel.contentEquals(pauseButton.getText())) pauseButton.setText(playLabel);
        if(seeking)positionPreview();
    }
    private void moveSeek(int direction, int repeats) {
        long duration = player.getDuration();
        if (duration <= 0 || !player.isCurrentMediaItemSeekable()) { showTransport(false); return; }
        if (!seeking) {
            seeking = true; seekTarget = player.getCurrentPosition();
            seekWasPlaying = player.getPlayWhenReady(); player.pause();
        }
        long step = repeats < 5 ? 10000 : repeats < 15 ? 30000 : 60000;
        seekTarget = Math.max(0, Math.min(Math.max(0, duration - 1000), seekTarget + direction * step));
        playerView.requestFocus(); showTransport(false); seekPreview.show(seekTarget); positionPreview(); updateKeepScreenOn();
    }
    private void confirmSeek() {
        if (!seeking) return;
        seeking = false; seekPreview.close(); player.seekTo(seekTarget); player.play(); showTransport(false); updateKeepScreenOn();
    }
    private void cancelSeek() {
        if (!seeking) return;
        seeking = false; seekPreview.close();
        if (player != null) player.setPlayWhenReady(seekWasPlaying);
    }
    private CatalogRepository.Episode adjacentEpisode(int offset) {
        for (int i = 0; i < catalog.size(); i++) {
            if (!episodeUrl.equals(catalog.get(i).url)) continue;
            int index = i + offset;
            return index >= 0 && index < catalog.size() ? catalog.get(index) : null;
        }
        return null;
    }
    private void chooseEpisode() {
        if(player == null || dialogOpen)return;
        cancelButtonPress();dialogOpen=true;showTransport(false);
        episodePicker=new EpisodePicker(this,show,episodeUrl,watch,url->openEpisode(url,watch.title(show,url)));
        EpisodePicker picker = episodePicker;
        picker.setOnDismissListener(d -> {
            if (episodePicker != picker) return;
            episodePicker = null;
            dialogOpen = false;
            if (resumed && player != null && !isFinishing()) showTransport(true);
        });
        episodePicker.show();
    }
    private void openEpisode(String url, String episodeTitle) {
        if (launchingNext || show.episodeId(url) == null) return;
        launchingNext = true;
        ++generation;
        cancelSeek();
        cancelAutoNext();
        markWatchedIfInCredits();
        savePosition();
        cancelStreamLoad();
        closePlayerDialogs();
        releasePlayer();
        startActivity(new Intent(this, PlaybackActivity.class).putExtra("url", url).putExtra("title", episodeTitle)); finish();
    }
    private void applyQuality() {
        int requested = prefs.getInt("quality", 0);
        if (player != null) VideoQuality.apply(player, requested);
        String label = "Качество · " + VideoQuality.label(player == null ? requested : VideoQuality.effective(player.getCurrentTracks(), requested));
        if (!label.contentEquals(quality.getText())) quality.setText(label);
    }
    private void chooseQuality() {
        if (player == null) return;
        java.util.List<Integer> values = new ArrayList<>(VideoQuality.available(player.getCurrentTracks()));
        String[] labels = new String[values.size()]; int selected = 0;
        int effective = VideoQuality.effective(player.getCurrentTracks(), prefs.getInt("quality", 0));
        for (int i = 0; i < values.size(); i++) {
            labels[i] = VideoQuality.label(values.get(i)); if (values.get(i) == effective) selected = i;
        }
        dialogOpen = true; showTransport(false);
        android.app.AlertDialog dialog = new android.app.AlertDialog.Builder(this).setTitle("Качество видео")
                .setSingleChoiceItems(labels, selected, (choice, index) -> {
                    prefs.edit().putInt("quality", values.get(index)).apply(); applyQuality(); choice.dismiss();
                }).setNegativeButton("Назад", null).create();
        playerDialog = dialog;
        dialog.setOnDismissListener(d -> {
            if (playerDialog != dialog) return;
            playerDialog = null;
            dialogOpen = false;
            if (resumed && player != null && !isFinishing()) showTransport(true);
        });
        dialog.show();
    }
    private void closePlayerDialogs() {
        if (episodePicker != null) {
            EpisodePicker picker = episodePicker;
            episodePicker = null;
            picker.dismiss();
        }
        if (playerDialog != null) {
            android.app.AlertDialog dialog = playerDialog;
            playerDialog = null;
            dialog.dismiss();
        }
        dialogOpen = false;
    }
    private void openNext() {
        if (launchingNext || show.episodeId(nextUrl) == null) return;
        openEpisode(nextUrl, nextTitle);
    }
    private void maybeAutoNext() {
        if (!active || !resumed || autoCancelled || nextTick != null || !prefs.getBoolean("autoNext", false)
                || show.episodeId(nextUrl) == null) return;
        secondsLeft = Math.max(5, Math.min(30, prefs.getInt("nextDelay", 10)));
        nextDeadline = android.os.SystemClock.uptimeMillis() + secondsLeft * 1000L;
        countdown.setVisibility(View.VISIBLE); cancelNext.setVisibility(View.VISIBLE);
        countdown.setText("Следующая серия через " + secondsLeft + " с");
        // Rebuild focus links so the newly visible Cancel button can be reached.
        focusPanel(endPanel);
        nextTick = () -> {
            if (!active || !resumed || !completed || endPanel.getVisibility() != View.VISIBLE) { cancelAutoNext(); return; }
            long remaining = nextDeadline - android.os.SystemClock.uptimeMillis();
            if (remaining <= 0) { openNext(); return; }
            secondsLeft = (int) ((remaining + 999) / 1000);
            countdown.setText("Следующая серия через " + secondsLeft + " с");
            handler.postAtTime(nextTick, Math.min(nextDeadline, android.os.SystemClock.uptimeMillis() + 1000));
        };
        handler.postDelayed(nextTick, 1000);
    }
    private void cancelAutoNext() {
        if (nextTick != null) { handler.removeCallbacks(nextTick); nextTick = null; autoCancelled = true; }
        if (countdown != null) countdown.setVisibility(View.GONE);
        if (cancelNext != null) {
            boolean wasVisible = cancelNext.getVisibility() == View.VISIBLE;
            View focused = getWindow().getDecorView().findFocus(); cancelNext.setPressed(false); cancelNext.setVisibility(View.GONE);
            if (wasVisible && endPanel != null && endPanel.getVisibility() == View.VISIBLE) {
                focusPanel(endPanel);
                if (focused != null && focused != cancelNext && focused.getVisibility() == View.VISIBLE) focused.requestFocus();
            }
        }
    }
    public static String time(long millis) {
        long seconds = Math.max(0, millis) / 1000;
        return seconds >= 3600 ? String.format(Locale.ROOT, "%d:%02d:%02d", seconds / 3600, seconds / 60 % 60, seconds % 60)
                : String.format(Locale.ROOT, "%d:%02d", seconds / 60, seconds % 60);
    }
}
