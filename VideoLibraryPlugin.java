package com.prisme.player;

import android.app.Activity;
import android.app.PendingIntent;
import android.content.ContentResolver;
import android.content.ContentUris;
import android.content.ComponentName;
import android.content.ContentValues;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ActivityInfo;
import android.database.Cursor;
import android.graphics.Bitmap;
import android.media.AudioManager;
import android.net.Uri;
import android.os.Build;
import android.os.Environment;
import android.os.ParcelFileDescriptor;
import android.provider.MediaStore;
import android.provider.OpenableColumns;
import android.provider.Settings;
import android.util.Base64;
import android.util.Size;
import android.view.Window;
import android.view.WindowManager;

import androidx.core.view.WindowCompat;
import androidx.core.view.WindowInsetsCompat;
import androidx.core.view.WindowInsetsControllerCompat;

import com.getcapacitor.JSArray;
import com.getcapacitor.JSObject;
import com.getcapacitor.PermissionState;
import com.getcapacitor.Plugin;
import com.getcapacitor.PluginCall;
import com.getcapacitor.PluginMethod;
import com.getcapacitor.annotation.CapacitorPlugin;
import com.getcapacitor.annotation.Permission;
import com.getcapacitor.annotation.PermissionCallback;

import java.io.ByteArrayOutputStream;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

@CapacitorPlugin(
    name = "VideoLibrary",
    requestCodes = { 4242 },
    permissions = {
        @Permission(alias = "video", strings = { "android.permission.READ_MEDIA_VIDEO" }),
        @Permission(alias = "legacy", strings = { "android.permission.READ_EXTERNAL_STORAGE" })
    }
)
public class VideoLibraryPlugin extends Plugin {

    private MediaServer server;
    private final Map<String, String> urls = new HashMap<>();
    private int counter = 0;
    private boolean launchDone = false;
    private static final int REQ_DELETE = 4242;
    private PluginCall pendingDelete;

    /* ------------------------------------------------------------------ */
    /* Diffusion locale (avance rapide possible)                           */
    /* ------------------------------------------------------------------ */

    private class UriSource implements MediaServer.Source {
        private final Uri uri;
        private long size = -2;

        UriSource(Uri uri) {
            this.uri = uri;
        }

        @Override
        public long length() throws IOException {
            if (size == -2) {
                try (ParcelFileDescriptor pfd = getContext().getContentResolver().openFileDescriptor(uri, "r")) {
                    size = pfd == null ? -1 : pfd.getStatSize();
                } catch (Exception e) {
                    throw new IOException(e);
                }
            }
            return size;
        }

        @Override
        public InputStream open(long offset) throws IOException {
            ParcelFileDescriptor pfd = getContext().getContentResolver().openFileDescriptor(uri, "r");
            if (pfd == null) throw new IOException("introuvable");
            FileInputStream in = new ParcelFileDescriptor.AutoCloseInputStream(pfd);
            if (offset > 0) in.getChannel().position(offset);
            return in;
        }

        @Override
        public String mime() {
            String t = getContext().getContentResolver().getType(uri);
            return t != null ? t : "video/mp4";
        }
    }

    private synchronized String streamUrl(Uri uri) {
        try {
            if (server == null) server = new MediaServer();
            if (!server.isRunning()) {
                server.start();
                urls.clear();
            }
            String key = uri.toString();
            String url = urls.get(key);
            if (url == null) {
                url = server.register("v" + (counter++), new UriSource(uri));
                urls.put(key, url);
            }
            return url;
        } catch (Exception e) {
            return null;
        }
    }

    /* ------------------------------------------------------------------ */
    /* Bibliothèque                                                        */
    /* ------------------------------------------------------------------ */

    private String alias() {
        return Build.VERSION.SDK_INT >= 33 ? "video" : "legacy";
    }

    @PluginMethod
    public void getVideos(PluginCall call) {
        if (getPermissionState(alias()) != PermissionState.GRANTED) {
            requestPermissionForAlias(alias(), call, "permissionCallback");
        } else {
            query(call);
        }
    }

    @PermissionCallback
    private void permissionCallback(PluginCall call) {
        if (getPermissionState(alias()) == PermissionState.GRANTED) {
            query(call);
        } else {
            call.reject("denied");
        }
    }

    private void query(PluginCall call) {
        Uri base = MediaStore.Video.Media.EXTERNAL_CONTENT_URI;
        List<String> cols = new ArrayList<>();
        cols.add(MediaStore.Video.Media._ID);
        cols.add(MediaStore.Video.Media.DISPLAY_NAME);
        cols.add(MediaStore.Video.Media.DURATION);
        cols.add(MediaStore.Video.Media.SIZE);
        cols.add(MediaStore.Video.Media.BUCKET_DISPLAY_NAME);
        cols.add(MediaStore.Video.Media.DATE_ADDED);
        cols.add(MediaStore.Video.Media.WIDTH);
        cols.add(MediaStore.Video.Media.HEIGHT);
        final boolean withPath = Build.VERSION.SDK_INT >= 29;
        if (withPath) cols.add(MediaStore.Video.Media.RELATIVE_PATH);
        JSArray arr = new JSArray();
        try (Cursor c = getContext().getContentResolver().query(
                base, cols.toArray(new String[0]), null, null, MediaStore.Video.Media.DATE_ADDED + " DESC")) {
            if (c != null) {
                while (c.moveToNext()) {
                    Uri uri = ContentUris.withAppendedId(base, c.getLong(0));
                    JSObject o = new JSObject();
                    o.put("name", c.getString(1));
                    o.put("duration", c.getLong(2));
                    o.put("size", c.getLong(3));
                    o.put("bucket", c.getString(4));
                    o.put("date", c.getLong(5));
                    o.put("w", c.getLong(6));
                    o.put("h", c.getLong(7));
                    if (withPath) o.put("path", c.getString(8));
                    o.put("uri", uri.toString());
                    String url = streamUrl(uri);
                    if (url != null) o.put("url", url);
                    arr.put(o);
                }
            }
        } catch (Exception e) {
            call.reject("query");
            return;
        }
        JSObject res = new JSObject();
        res.put("videos", arr);
        call.resolve(res);
    }

    @PluginMethod
    public void getThumbnail(PluginCall call) {
        String uriStr = call.getString("uri");
        if (uriStr == null) {
            call.reject("uri");
            return;
        }
        try {
            Uri uri = Uri.parse(uriStr);
            ContentResolver cr = getContext().getContentResolver();
            Bitmap bm;
            if (Build.VERSION.SDK_INT >= 29) {
                bm = cr.loadThumbnail(uri, new Size(320, 180), null);
            } else {
                bm = MediaStore.Video.Thumbnails.getThumbnail(
                    cr, ContentUris.parseId(uri), MediaStore.Video.Thumbnails.MINI_KIND, null);
            }
            if (bm == null) {
                call.reject("thumb");
                return;
            }
            ByteArrayOutputStream bo = new ByteArrayOutputStream();
            bm.compress(Bitmap.CompressFormat.JPEG, 70, bo);
            JSObject res = new JSObject();
            res.put("data", "data:image/jpeg;base64," + Base64.encodeToString(bo.toByteArray(), Base64.NO_WRAP));
            call.resolve(res);
        } catch (Exception e) {
            call.reject("thumb");
        }
    }

    /* ------------------------------------------------------------------ */
    /* Ouverture depuis une autre application (« Ouvrir avec Prisme »)     */
    /* ------------------------------------------------------------------ */

    private String nameOf(Uri u) {
        String name = null;
        if ("content".equals(u.getScheme())) {
            try (Cursor c = getContext().getContentResolver().query(
                    u, new String[] { OpenableColumns.DISPLAY_NAME }, null, null, null)) {
                if (c != null && c.moveToFirst()) name = c.getString(0);
            } catch (Exception ignored) {
            }
        }
        if (name == null) name = u.getLastPathSegment();
        return name;
    }

    private JSObject describe(Intent i) {
        if (i == null || !Intent.ACTION_VIEW.equals(i.getAction()) || i.getData() == null) return null;
        Uri u = i.getData();
        JSObject o = new JSObject();
        o.put("uri", u.toString());
        o.put("name", nameOf(u));
        String url = streamUrl(u);
        if (url != null) o.put("url", url);
        return o;
    }

    @PluginMethod
    public void getLaunchFile(PluginCall call) {
        JSObject res = new JSObject();
        if (!launchDone) {
            launchDone = true;
            JSObject f = describe(getActivity().getIntent());
            if (f != null) res = f;
        }
        call.resolve(res);
    }

    @Override
    protected void handleOnNewIntent(Intent intent) {
        super.handleOnNewIntent(intent);
        JSObject f = describe(intent);
        if (f != null) notifyListeners("openUri", f, true);
    }

    /* ------------------------------------------------------------------ */
    /* Plein écran immersif, écran allumé, réglages, captures              */
    /* ------------------------------------------------------------------ */

    private int orientationCode(String mode, boolean fullscreen) {
        if ("landscape".equals(mode)) {
            return fullscreen ? ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE : ActivityInfo.SCREEN_ORIENTATION_USER_LANDSCAPE;
        }
        if ("portrait".equals(mode)) return ActivityInfo.SCREEN_ORIENTATION_USER_PORTRAIT;
        return ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED;
    }

    @PluginMethod
    public void setOrientation(PluginCall call) {
        final String mode = call.getString("mode", "auto");
        final Activity a = getActivity();
        a.runOnUiThread(() -> {
            a.setRequestedOrientation(orientationCode(mode, false));
            call.resolve();
        });
    }

    @PluginMethod
    public void openWith(PluginCall call) {
        String uriStr = call.getString("uri");
        if (uriStr == null) {
            call.reject("uri");
            return;
        }
        try {
            Intent view = new Intent(Intent.ACTION_VIEW);
            view.setDataAndType(Uri.parse(uriStr), "video/*");
            view.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
            Intent chooser = Intent.createChooser(view, "Ouvrir avec");
            if (Build.VERSION.SDK_INT >= 24) {
                chooser.putExtra(Intent.EXTRA_EXCLUDE_COMPONENTS,
                    new ComponentName[] { new ComponentName(getContext(), getActivity().getClass()) });
            }
            chooser.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_GRANT_READ_URI_PERMISSION);
            getContext().startActivity(chooser);
            call.resolve();
        } catch (Exception e) {
            call.reject("open");
        }
    }

    @PluginMethod
    public void setFullscreen(PluginCall call) {
        final boolean on = Boolean.TRUE.equals(call.getBoolean("enabled", false));
        final String orientation = call.getString("orientation", "auto");
        final Activity a = getActivity();
        a.runOnUiThread(() -> {
            try {
                Window w = a.getWindow();
                WindowInsetsControllerCompat c = WindowCompat.getInsetsController(w, w.getDecorView());
                if (on) {
                    c.setSystemBarsBehavior(WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE);
                    c.hide(WindowInsetsCompat.Type.systemBars());
                    if (Build.VERSION.SDK_INT >= 28) {
                        WindowManager.LayoutParams lp = w.getAttributes();
                        lp.layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES;
                        w.setAttributes(lp);
                    }
                    a.setRequestedOrientation(orientationCode(orientation, true));
                } else {
                    c.show(WindowInsetsCompat.Type.systemBars());
                    if (Build.VERSION.SDK_INT >= 28) {
                        WindowManager.LayoutParams lp = w.getAttributes();
                        lp.layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_DEFAULT;
                        w.setAttributes(lp);
                    }
                    a.setRequestedOrientation(orientationCode(orientation, false));
                }
                call.resolve();
            } catch (Exception e) {
                call.reject("fullscreen");
            }
        });
    }

    @PluginMethod
    public void keepAwake(PluginCall call) {
        final boolean on = Boolean.TRUE.equals(call.getBoolean("enabled", false));
        final Activity a = getActivity();
        a.runOnUiThread(() -> {
            if (on) {
                a.getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
            } else {
                a.getWindow().clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
            }
            call.resolve();
        });
    }

    @PluginMethod
    public void openSettings(PluginCall call) {
        try {
            Intent i = new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS);
            i.setData(Uri.fromParts("package", getContext().getPackageName(), null));
            i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            getContext().startActivity(i);
            call.resolve();
        } catch (Exception e) {
            call.reject("settings");
        }
    }

    @PluginMethod
    public void saveImage(PluginCall call) {
        String data = call.getString("data");
        if (data == null || Build.VERSION.SDK_INT < 29) {
            call.reject("unsupported");
            return;
        }
        try {
            String mime = data.startsWith("data:image/png") ? "image/png" : "image/jpeg";
            byte[] bytes = Base64.decode(data.substring(data.indexOf(',') + 1), Base64.DEFAULT);
            ContentValues cv = new ContentValues();
            cv.put(MediaStore.Images.Media.DISPLAY_NAME,
                "Prisme_" + System.currentTimeMillis() + (mime.equals("image/png") ? ".png" : ".jpg"));
            cv.put(MediaStore.Images.Media.MIME_TYPE, mime);
            cv.put(MediaStore.Images.Media.RELATIVE_PATH, Environment.DIRECTORY_PICTURES + "/Prisme");
            Uri u = getContext().getContentResolver().insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, cv);
            if (u == null) {
                call.reject("save");
                return;
            }
            try (OutputStream os = getContext().getContentResolver().openOutputStream(u)) {
                os.write(bytes);
            }
            call.resolve();
        } catch (Exception e) {
            call.reject("save");
        }
    }

    /* ------------------------------------------------------------------ */
    /* Suppression, partage, luminosité, volume                            */
    /* ------------------------------------------------------------------ */

    @PluginMethod
    public void deleteVideos(PluginCall call) {
        JSArray arr = call.getArray("uris");
        if (arr == null || arr.length() == 0) {
            call.reject("uris");
            return;
        }
        List<Uri> uris = new ArrayList<>();
        try {
            for (int i = 0; i < arr.length(); i++) uris.add(Uri.parse(arr.getString(i)));
        } catch (Exception e) {
            call.reject("uris");
            return;
        }
        ContentResolver cr = getContext().getContentResolver();
        if (Build.VERSION.SDK_INT >= 30) {
            try {
                PendingIntent pi = MediaStore.createDeleteRequest(cr, uris);
                pendingDelete = call;
                getActivity().startIntentSenderForResult(pi.getIntentSender(), REQ_DELETE, null, 0, 0, 0);
            } catch (Exception e) {
                pendingDelete = null;
                call.reject("delete");
            }
            return;
        }
        try {
            for (Uri u : uris) cr.delete(u, null, null);
            call.resolve();
        } catch (SecurityException e) {
            call.reject("unsupported");
        } catch (Exception e) {
            call.reject("delete");
        }
    }

    @Override
    protected void handleOnActivityResult(int requestCode, int resultCode, Intent data) {
        super.handleOnActivityResult(requestCode, resultCode, data);
        if (requestCode == REQ_DELETE && pendingDelete != null) {
            PluginCall c = pendingDelete;
            pendingDelete = null;
            if (resultCode == Activity.RESULT_OK) {
                c.resolve();
            } else {
                c.reject("cancelled");
            }
        }
    }

    @PluginMethod
    public void shareVideo(PluginCall call) {
        String uriStr = call.getString("uri");
        if (uriStr == null) {
            call.reject("uri");
            return;
        }
        try {
            Intent send = new Intent(Intent.ACTION_SEND);
            send.setType("video/*");
            send.putExtra(Intent.EXTRA_STREAM, Uri.parse(uriStr));
            send.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
            Intent chooser = Intent.createChooser(send, "Partager la vidéo");
            chooser.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_GRANT_READ_URI_PERMISSION);
            getContext().startActivity(chooser);
            call.resolve();
        } catch (Exception e) {
            call.reject("share");
        }
    }

    @PluginMethod
    public void getBrightness(PluginCall call) {
        float b = getActivity().getWindow().getAttributes().screenBrightness;
        if (b < 0) {
            try {
                b = Settings.System.getInt(getContext().getContentResolver(), Settings.System.SCREEN_BRIGHTNESS) / 255f;
            } catch (Exception e) {
                b = 0.5f;
            }
        }
        JSObject res = new JSObject();
        res.put("value", (double) b);
        call.resolve(res);
    }

    @PluginMethod
    public void setBrightness(PluginCall call) {
        final Double value = call.getDouble("value", 0.5);
        final Activity a = getActivity();
        a.runOnUiThread(() -> {
            WindowManager.LayoutParams lp = a.getWindow().getAttributes();
            lp.screenBrightness = (float) Math.max(0.02, Math.min(1.0, value));
            a.getWindow().setAttributes(lp);
            call.resolve();
        });
    }

    @PluginMethod
    public void getVolume(PluginCall call) {
        AudioManager am = (AudioManager) getContext().getSystemService(Context.AUDIO_SERVICE);
        int max = am.getStreamMaxVolume(AudioManager.STREAM_MUSIC);
        JSObject res = new JSObject();
        res.put("value", max > 0 ? (double) am.getStreamVolume(AudioManager.STREAM_MUSIC) / max : 0.0);
        call.resolve(res);
    }

    @PluginMethod
    public void setVolume(PluginCall call) {
        Double value = call.getDouble("value", 0.5);
        AudioManager am = (AudioManager) getContext().getSystemService(Context.AUDIO_SERVICE);
        int max = am.getStreamMaxVolume(AudioManager.STREAM_MUSIC);
        am.setStreamVolume(AudioManager.STREAM_MUSIC, (int) Math.round(Math.max(0.0, Math.min(1.0, value)) * max), 0);
        call.resolve();
    }

    /* ------------------------------------------------------------------ */
    /* Enregistrement d'un film créé par le studio de montage               */
    /* ------------------------------------------------------------------ */

    private final Map<String, OutputStream> filmOuts = new HashMap<>();
    private final Map<String, Uri> filmUris = new HashMap<>();
    private int filmCounter = 0;

    @PluginMethod
    public void saveVideoBegin(PluginCall call) {
        String name = call.getString("name", "Film_Prisme.mp4");
        String mime = call.getString("mime", "video/mp4");
        if (Build.VERSION.SDK_INT < 29) {
            call.reject("unsupported");
            return;
        }
        try {
            ContentValues cv = new ContentValues();
            cv.put(MediaStore.Video.Media.DISPLAY_NAME, name);
            cv.put(MediaStore.Video.Media.MIME_TYPE, mime);
            cv.put(MediaStore.Video.Media.RELATIVE_PATH, Environment.DIRECTORY_MOVIES + "/Prisme");
            cv.put(MediaStore.Video.Media.IS_PENDING, 1);
            Uri u = getContext().getContentResolver().insert(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, cv);
            if (u == null) {
                call.reject("insert");
                return;
            }
            OutputStream os = getContext().getContentResolver().openOutputStream(u);
            String id;
            synchronized (filmOuts) {
                id = "f" + (filmCounter++);
                filmOuts.put(id, os);
                filmUris.put(id, u);
            }
            JSObject r = new JSObject();
            r.put("id", id);
            call.resolve(r);
        } catch (Exception e) {
            call.reject("begin");
        }
    }

    @PluginMethod
    public void saveVideoChunk(PluginCall call) {
        String id = call.getString("id");
        String data = call.getString("data");
        OutputStream os;
        synchronized (filmOuts) {
            os = filmOuts.get(id);
        }
        if (os == null || data == null) {
            call.reject("id");
            return;
        }
        try {
            os.write(Base64.decode(data, Base64.DEFAULT));
            call.resolve();
        } catch (Exception e) {
            call.reject("write");
        }
    }

    @PluginMethod
    public void saveVideoEnd(PluginCall call) {
        String id = call.getString("id");
        OutputStream os;
        Uri u;
        synchronized (filmOuts) {
            os = filmOuts.remove(id);
            u = filmUris.remove(id);
        }
        if (os == null || u == null) {
            call.reject("id");
            return;
        }
        try {
            os.close();
            ContentValues cv = new ContentValues();
            cv.put(MediaStore.Video.Media.IS_PENDING, 0);
            getContext().getContentResolver().update(u, cv, null, null);
            JSObject r = new JSObject();
            r.put("uri", u.toString());
            call.resolve(r);
        } catch (Exception e) {
            call.reject("end");
        }
    }
}
