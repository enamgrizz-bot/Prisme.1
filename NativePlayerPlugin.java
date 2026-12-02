package com.prisme.player;

import android.app.Activity;
import android.app.PictureInPictureParams;
import android.content.Intent;
import android.graphics.Color;
import android.net.Uri;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.util.Rational;
import android.view.View;
import android.view.ViewGroup;
import android.webkit.WebView;

import com.getcapacitor.JSArray;
import com.getcapacitor.JSObject;
import com.getcapacitor.Plugin;
import com.getcapacitor.PluginCall;
import com.getcapacitor.PluginMethod;
import com.getcapacitor.annotation.CapacitorPlugin;

import org.videolan.libvlc.LibVLC;
import org.videolan.libvlc.Media;
import org.videolan.libvlc.MediaPlayer;
import org.videolan.libvlc.interfaces.IMedia;
import org.videolan.libvlc.util.VLCVideoLayout;

/**
 * Moteur de lecture avancé (LibVLC, le moteur de VLC) : AVI, WMV, FLV, MKV, DTS, pistes audio
 * et sous-titres intégrés, mini-lecteur (image dans l'image) et son en arrière-plan.
 * La vidéo est affichée derrière la page web (transparente) qui sert d'interface.
 */
@CapacitorPlugin(name = "NativePlayer")
public class NativePlayerPlugin extends Plugin {

    private static NativePlayerPlugin inst;

    private LibVLC libVLC;
    private MediaPlayer mp;
    private VLCVideoLayout layout;
    private final Handler ui = new Handler(Looper.getMainLooper());
    private boolean ended = false;
    private boolean inPip = false;
    private String leaveMode = "pause";
    private int vw = 0;
    private int vh = 0;

    private final Runnable ticker = new Runnable() {
        @Override
        public void run() {
            emitState();
            if (mp != null) ui.postDelayed(this, 250);
        }
    };

    @Override
    public void load() {
        inst = this;
    }

    private void onUi(Runnable r) {
        getActivity().runOnUiThread(r);
    }

    /* ------------------------------------------------------------------ */
    /* Création du lecteur                                                 */
    /* ------------------------------------------------------------------ */

    private void ensurePlayer() {
        if (mp != null) return;
        libVLC = new LibVLC(getContext());
        mp = new MediaPlayer(libVLC);
        layout = new VLCVideoLayout(getContext());
        WebView web = getBridge().getWebView();
        ViewGroup parent = (ViewGroup) web.getParent();
        parent.addView(layout, 0, new ViewGroup.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        web.setBackgroundColor(Color.TRANSPARENT);
        mp.attachViews(layout, null, true, false);
        mp.setEventListener(new MediaPlayer.EventListener() {
            @Override
            public void onEvent(MediaPlayer.Event e) {
                onVlc(e);
            }
        });
    }

    private void onVlc(MediaPlayer.Event e) {
        switch (e.type) {
            case MediaPlayer.Event.EndReached:
                ended = true;
                emitState();
                break;
            case MediaPlayer.Event.EncounteredError:
                notifyListeners("error", new JSObject());
                break;
            case MediaPlayer.Event.Playing:
                ended = false;
                refreshSize();
                emitState();
                break;
            case MediaPlayer.Event.ESAdded:
                refreshSize();
                break;
            case MediaPlayer.Event.Paused:
            case MediaPlayer.Event.Stopped:
                emitState();
                break;
            default:
                break;
        }
    }

    private void refreshSize() {
        try {
            IMedia.VideoTrack t = mp.getCurrentVideoTrack();
            if (t != null && t.width > 0 && t.height > 0) {
                vw = t.width;
                vh = t.height;
            }
        } catch (Throwable ignored) {
        }
    }

    private void emitState() {
        if (mp == null) return;
        JSObject o = new JSObject();
        o.put("t", mp.getTime());
        o.put("d", mp.getLength());
        o.put("playing", mp.isPlaying());
        o.put("ended", ended);
        o.put("w", vw);
        o.put("h", vh);
        notifyListeners("state", o);
    }

    /* ------------------------------------------------------------------ */
    /* Commandes                                                           */
    /* ------------------------------------------------------------------ */

    @PluginMethod
    public void status(PluginCall call) {
        try {
            Class.forName("org.videolan.libvlc.LibVLC");
            JSObject o = new JSObject();
            o.put("ok", true);
            call.resolve(o);
        } catch (Throwable t) {
            call.reject("absent");
        }
    }

    @PluginMethod
    public void open(final PluginCall call) {
        final String url = call.getString("url");
        final int start = call.getInt("start", 0);
        final double rate = call.getDouble("rate", 1.0);
        if (url == null) {
            call.reject("url");
            return;
        }
        onUi(new Runnable() {
            @Override
            public void run() {
                try {
                    ensurePlayer();
                    layout.setVisibility(View.VISIBLE);
                    Media m = new Media(libVLC, Uri.parse(url));
                    m.setHWDecoderEnabled(true, false);
                    if (start > 0) m.addOption(":start-time=" + (start / 1000.0));
                    mp.setMedia(m);
                    m.release();
                    ended = false;
                    vw = 0;
                    vh = 0;
                    mp.setRate((float) rate);
                    mp.play();
                    ui.removeCallbacks(ticker);
                    ui.post(ticker);
                    if ("audio".equals(leaveMode)) startService();
                    call.resolve();
                } catch (Throwable t) {
                    call.reject("vlc");
                }
            }
        });
    }

    @PluginMethod
    public void play(final PluginCall call) {
        onUi(new Runnable() {
            @Override
            public void run() {
                if (mp != null) {
                    ended = false;
                    mp.play();
                }
                call.resolve();
            }
        });
    }

    @PluginMethod
    public void pause(final PluginCall call) {
        onUi(new Runnable() {
            @Override
            public void run() {
                if (mp != null) mp.pause();
                call.resolve();
            }
        });
    }

    @PluginMethod
    public void stop(final PluginCall call) {
        onUi(new Runnable() {
            @Override
            public void run() {
                ui.removeCallbacks(ticker);
                if (mp != null) {
                    mp.stop();
                    layout.setVisibility(View.GONE);
                }
                stopService();
                call.resolve();
            }
        });
    }

    @PluginMethod
    public void seek(final PluginCall call) {
        final double ms = call.getDouble("ms", 0.0);
        onUi(new Runnable() {
            @Override
            public void run() {
                if (mp != null) {
                    if (ended) {
                        ended = false;
                        mp.play();
                    }
                    mp.setTime((long) ms);
                }
                call.resolve();
            }
        });
    }

    @PluginMethod
    public void setRate(final PluginCall call) {
        final double rate = call.getDouble("rate", 1.0);
        onUi(new Runnable() {
            @Override
            public void run() {
                if (mp != null) mp.setRate((float) rate);
                call.resolve();
            }
        });
    }

    @PluginMethod
    public void setVolume(final PluginCall call) {
        final int vol = call.getInt("vol", 100);
        onUi(new Runnable() {
            @Override
            public void run() {
                if (mp != null) mp.setVolume(vol);
                call.resolve();
            }
        });
    }

    @PluginMethod
    public void setScale(final PluginCall call) {
        final String mode = call.getString("mode", "contain");
        onUi(new Runnable() {
            @Override
            public void run() {
                if (mp != null) {
                    MediaPlayer.ScaleType t = MediaPlayer.ScaleType.SURFACE_BEST_FIT;
                    if ("fill".equals(mode)) t = MediaPlayer.ScaleType.SURFACE_FILL;
                    if ("cover".equals(mode)) t = MediaPlayer.ScaleType.SURFACE_FIT_SCREEN;
                    mp.setVideoScale(t);
                }
                call.resolve();
            }
        });
    }

    @PluginMethod
    public void show(final PluginCall call) {
        final boolean visible = Boolean.TRUE.equals(call.getBoolean("visible", false));
        onUi(new Runnable() {
            @Override
            public void run() {
                if (layout != null) layout.setVisibility(visible ? View.VISIBLE : View.GONE);
                call.resolve();
            }
        });
    }

    /* ------------------------------------------------------------------ */
    /* Pistes audio et sous-titres intégrés                                */
    /* ------------------------------------------------------------------ */

    private JSArray describe(MediaPlayer.TrackDescription[] list) {
        JSArray a = new JSArray();
        if (list != null) {
            for (MediaPlayer.TrackDescription d : list) {
                JSObject x = new JSObject();
                x.put("id", d.id);
                x.put("name", d.name);
                a.put(x);
            }
        }
        return a;
    }

    @PluginMethod
    public void getTracks(final PluginCall call) {
        onUi(new Runnable() {
            @Override
            public void run() {
                JSObject o = new JSObject();
                try {
                    if (mp != null) {
                        o.put("audio", describe(mp.getAudioTracks()));
                        o.put("spu", describe(mp.getSpuTracks()));
                        o.put("a", mp.getAudioTrack());
                        o.put("s", mp.getSpuTrack());
                    }
                } catch (Throwable ignored) {
                }
                call.resolve(o);
            }
        });
    }

    @PluginMethod
    public void setAudioTrack(final PluginCall call) {
        final int id = call.getInt("id", -1);
        onUi(new Runnable() {
            @Override
            public void run() {
                if (mp != null) mp.setAudioTrack(id);
                call.resolve();
            }
        });
    }

    @PluginMethod
    public void setSpuTrack(final PluginCall call) {
        final int id = call.getInt("id", -1);
        onUi(new Runnable() {
            @Override
            public void run() {
                if (mp != null) mp.setSpuTrack(id);
                call.resolve();
            }
        });
    }

    /* ------------------------------------------------------------------ */
    /* Mini-lecteur, arrière-plan                                          */
    /* ------------------------------------------------------------------ */

    private boolean enterPipNow() {
        if (Build.VERSION.SDK_INT < 26) return false;
        try {
            int w = vw > 0 ? vw : 16;
            int h = vh > 0 ? vh : 9;
            double r = Math.max(0.42, Math.min(2.38, (double) w / h));
            PictureInPictureParams p = new PictureInPictureParams.Builder()
                .setAspectRatio(new Rational((int) Math.round(r * 1000), 1000)).build();
            return getActivity().enterPictureInPictureMode(p);
        } catch (Throwable t) {
            return false;
        }
    }

    @PluginMethod
    public void enterPip(final PluginCall call) {
        onUi(new Runnable() {
            @Override
            public void run() {
                if (enterPipNow()) call.resolve();
                else call.reject("pip");
            }
        });
    }

    @PluginMethod
    public void setLeaveMode(PluginCall call) {
        leaveMode = call.getString("mode", "pause");
        if ("audio".equals(leaveMode) && mp != null && mp.isPlaying()) startService();
        if (!"audio".equals(leaveMode)) stopService();
        call.resolve();
    }

    private void startService() {
        try {
            Intent i = new Intent(getContext(), PlaybackService.class);
            if (Build.VERSION.SDK_INT >= 26) getContext().startForegroundService(i);
            else getContext().startService(i);
        } catch (Throwable ignored) {
        }
    }

    private void stopService() {
        try {
            getContext().stopService(new Intent(getContext(), PlaybackService.class));
        } catch (Throwable ignored) {
        }
    }

    /** Appelé par MainActivity quand l'utilisateur quitte l'application (bouton Accueil). */
    static void onLeaveHint() {
        NativePlayerPlugin p = inst;
        if (p != null && "pip".equals(p.leaveMode) && p.mp != null && p.mp.isPlaying()) p.enterPipNow();
    }

    /** Appelé par MainActivity à l'entrée/sortie du mini-lecteur. */
    static void onPip(boolean on) {
        NativePlayerPlugin p = inst;
        if (p == null) return;
        p.inPip = on;
        JSObject o = new JSObject();
        o.put("on", on);
        p.notifyListeners("pip", o);
    }

    @Override
    protected void handleOnStop() {
        super.handleOnStop();
        if (mp != null && !inPip && !"audio".equals(leaveMode)) mp.pause();
    }

    @Override
    protected void handleOnDestroy() {
        super.handleOnDestroy();
        stopService();
        ui.removeCallbacks(ticker);
        try {
            if (mp != null) mp.release();
            if (libVLC != null) libVLC.release();
        } catch (Throwable ignored) {
        }
        mp = null;
        libVLC = null;
    }
}
