package org.wulingcluster.hub.music.online;

import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.ServiceConnection;
import android.content.pm.ApplicationInfo;
import android.os.Binder;
import android.os.Build;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.IBinder;
import android.os.Looper;
import android.os.Parcel;
import android.os.RemoteException;
import android.os.SystemClock;
import android.util.Log;

import org.wulingcluster.sdk.L31MusicSnapshot;

import dalvik.system.PathClassLoader;

/**
 * Read-only client for the head unit's built-in media centre. It binds directly to the system
 * package and sends only registration and @Get reads; it never sends transport, source or focus
 * commands and does not require a third-party launcher or a shared signature.
 */
public final class VendorMediaCenterClient {
    private static final String TAG = "VendorMediaCenter";
    private static final String PKG = "com.sgmw.local.media";
    private static final String ACTION = "com.sgmw.media.service.MediaCenterService";
    private static final String DESC = "com.sgmw.ipcsdk.IService";
    private static final String CLIENT = "com.sgmw.ipcsdk.IClient";
    private static final String BASE = "mediacentercontroller/MediaCenterService/";
    private static final String TOKEN = "cluster-hub-reader-" + System.nanoTime();

    public interface Listener { void onState(VendorMediaState state); }

    private final Context appContext;
    private final Listener listener;
    private final Object lock = new Object();
    private HandlerThread thread;
    private Handler handler;
    private ClassLoader dataLoader;
    private IBinder service;
    private boolean bound;
    private boolean started;
    private String title = "";
    private String artist = "";
    private String album = "";
    private String mediaId = "";
    private String coverUrl = "";
    private long durationMs;
    private long positionMs;
    private float speed = 1f;
    private long positionCapturedElapsedMs;
    private int playbackState;
    private String source = "";
    private String lyricLine = "";
    private long revision;

    public VendorMediaCenterClient(Context context, Listener listener) {
        this.appContext = context.getApplicationContext();
        this.listener = listener;
    }

    public void start() {
        synchronized (lock) {
            if (started) return;
            started = true;
            thread = new HandlerThread("ClusterVendorMedia");
            thread.start();
            handler = new Handler(thread.getLooper());
        }
        try {
            ApplicationInfo ai = appContext.getPackageManager().getApplicationInfo(PKG, 0);
            dataLoader = new PathClassLoader(ai.sourceDir, ClassLoader.getSystemClassLoader().getParent());
        } catch (Throwable t) {
            Log.w(TAG, "Media centre classes unavailable", t);
            publish();
            return;
        }
        final Intent intent = new Intent().setPackage(PKG).setAction(ACTION);
        try {
            boolean ok = appContext.bindService(intent, connection, Context.BIND_AUTO_CREATE);
            synchronized (lock) { bound = ok; }
            if (!ok) publish();
        } catch (Throwable t) {
            Log.w(TAG, "Media centre bind failed", t);
        }
    }

    public void refreshNow() {
        IBinder s;
        synchronized (lock) { s = service; }
        if (s == null) return;
        Handler h = handler;
        if (h != null) h.post(() -> queryAll(s));
    }

    public void stop() {
        IBinder s;
        synchronized (lock) {
            if (!started) return;
            started = false;
            clearMediaLocked();
            s = service;
            service = null;
            if (bound) {
                bound = false;
                try { appContext.unbindService(connection); } catch (Throwable ignored) {}
            }
        }
        if (s != null) s = null;
        HandlerThread t;
        synchronized (lock) {
            t = thread;
            thread = null;
            handler = null;
        }
        if (t != null) t.quitSafely();
    }

    private final ServiceConnection connection = new ServiceConnection() {
        @Override public void onServiceConnected(ComponentName name, IBinder binder) {
            synchronized (lock) {
                if (!started) return;
                service = binder;
            }
            Handler h = handler;
            if (h != null) h.post(() -> {
                register(binder);
                queryAll(binder);
            });
        }
        @Override public void onServiceDisconnected(ComponentName name) {
            disconnected();
        }
        @Override public void onBindingDied(ComponentName name) {
            disconnected();
        }
        @Override public void onNullBinding(ComponentName name) {
            Log.w(TAG, "Media centre returned a null binder");
        }
    };

    private void clearMediaLocked() {
        title = ""; artist = ""; album = ""; mediaId = ""; coverUrl = ""; lyricLine = "";
        durationMs = 0L; positionMs = 0L; positionCapturedElapsedMs = 0L; playbackState = 0;
        speed = 1f;
        revision++;
    }

    private void disconnected() {
        synchronized (lock) {
            service = null;
            clearMediaLocked();
        }
        publish();
    }

    private final Binder callback = new Binder() {
        @Override protected boolean onTransact(int code, Parcel data, Parcel reply, int flags) throws RemoteException {
            if (code != 1 && code != 2) return super.onTransact(code, data, reply, flags);
            try {
                data.enforceInterface(CLIENT);
                String topic = code == 2 ? data.readString() : "";
                int nonnull = data.readInt();
                Parsed parsed = nonnull != 0 ? readResponse(data) : null;
                if (parsed != null) consume(topic == null ? "" : topic, parsed);
            } catch (Throwable t) {
                Log.w(TAG, "Media centre callback parse failed", t);
            }
            if (reply != null) reply.writeNoException();
            return true;
        }
    };

    private void register(IBinder binder) {
        Parcel p = Parcel.obtain();
        Parcel r = Parcel.obtain();
        try {
            p.writeInterfaceToken(DESC);
            p.writeString(TOKEN);
            p.writeStrongBinder(callback);
            binder.transact(2, p, r, 0);
            r.readException();
        } catch (Throwable t) {
            Log.w(TAG, "Media centre registration failed", t);
        } finally { p.recycle(); r.recycle(); }
    }

    private void queryAll(IBinder binder) {
        // Source changes reset the cached track, so read the source before populating it.
        query(binder, "getSource");
        query(binder, "getCurrentMediaInfo");
        query(binder, "getCurrentPlayState");
    }

    private void query(IBinder binder, String method) {
        Parcel p = Parcel.obtain();
        Parcel r = Parcel.obtain();
        try {
            p.writeInterfaceToken(DESC);
            p.writeInt(1);
            p.writeString(null);
            p.writeInt(0);
            // Android 9 encodes the media centre's boolean field as a Parcel int.
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                p.writeBoolean(false);
            } else {
                p.writeInt(0);
            }
            p.writeDouble(0.0);
            p.writeLong(0L);
            p.writeString(TOKEN);
            p.writeString(BASE + method);
            p.writeString(null);
            p.writeString(String.class.getName());
            binder.transact(4, p, r, 0);
            r.readException();
            if (r.readInt() != 0) {
                Parsed parsed = readResponse(r);
                consume(BASE + method, parsed);
            }
        } catch (Throwable t) {
            Log.w(TAG, "Media centre read failed: " + method, t);
        } finally { p.recycle(); r.recycle(); }
    }

    private static final class Parsed {
        String dataStr;
        String url;
        String version;
        int code = -1;
        String msg = "";
        String className = "";
        Object parcel;
    }

    private Parsed readResponse(Parcel p) throws Exception {
        Parsed x = new Parsed();
        x.dataStr = p.readString();
        p.readInt();
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            p.readBoolean();
        } else {
            p.readInt();
        }
        p.readDouble();
        p.readLong();
        x.url = p.readString();
        x.version = p.readString();
        x.code = p.readInt();
        x.msg = p.readString();
        x.className = p.readString();
        if (x.className != null && !x.className.equals(String.class.getName())) {
            try { x.parcel = p.readParcelable(dataLoader); } catch (Throwable t) { Log.w(TAG, "Parcelable read: " + x.className, t); }
        }
        p.readString();
        p.readString();
        return x;
    }

    private static Object invoke(Object obj, String name) {
        if (obj == null) return null;
        try { return obj.getClass().getMethod(name).invoke(obj); } catch (Throwable ignored) { return null; }
    }

    private static String str(Object obj, String name) {
        Object v = invoke(obj, name);
        return v == null ? "" : String.valueOf(v).trim();
    }

    private void consume(String topic, Parsed p) {
        String lower = topic.toLowerCase(java.util.Locale.ROOT);
        boolean changedMetadata = false;
        boolean changedState = false;
        if (lower.endsWith("getcurrentmediainfo") || lower.endsWith("metadatachange")) {
            if (p.parcel != null) {
                String nextTitle = str(p.parcel, "getTitle");
                if (nextTitle.isEmpty()) nextTitle = str(p.parcel, "getDisplayTitle");
                if (!nextTitle.isEmpty() && !nextTitle.equals("null")) {
                    String nextArtist = nonNullText(str(p.parcel, "getArtist"));
                    String nextAlbum = nonNullText(str(p.parcel, "getAlbum"));
                    String nextId = nonNullText(str(p.parcel, "getMediaId"));
                    String u = str(p.parcel, "getUrl");
                    String nextCover = (u.startsWith("http://") || u.startsWith("https://")) ? u : "";
                    long nextDurationMs = longVal(p.parcel, "getDuration");
                    synchronized (lock) {
                        boolean trackChanged = !nextTitle.equals(title) || !nextArtist.equals(artist)
                                || !nextAlbum.equals(album) || !nextId.equals(mediaId) || durationMs != nextDurationMs;
                        changedMetadata = trackChanged || !nextCover.equals(coverUrl);
                        if (changedMetadata) {
                            title = nextTitle;
                            artist = nextArtist;
                            album = nextAlbum;
                            mediaId = nextId;
                            coverUrl = nextCover;
                            durationMs = nextDurationMs;
                            if (trackChanged) lyricLine = "";
                            revision++;
                        }
                    }
                }
            }
        } else if (lower.endsWith("getcurrentplaystate") || lower.endsWith("playstatechange")) {
            if (p.parcel != null) {
                long state = longVal(p.parcel, "getState");
                long pos = longVal(p.parcel, "getPosition");
                float sp = floatVal(p.parcel, "getPlaybackSpeed");
                synchronized (lock) {
                    if (state != L31MusicSnapshot.PLAYBACK_PLAYING && playbackState == state
                            && positionMs == Math.max(0L, pos) && speed == sp) return;
                    playbackState = (int) state;
                    positionMs = Math.max(0L, pos);
                    speed = sp;
                    positionCapturedElapsedMs = SystemClock.elapsedRealtime();
                    revision++;
                }
                changedState = true;
            }
        } else if (lower.endsWith("getsource") || lower.endsWith("sourcechange")) {
            String next = nonNullText(p.dataStr);
            synchronized (lock) {
                if (!next.equals(source)) {
                    source = next;
                    clearMediaLocked();
                    changedMetadata = true;
                }
            }
        } else if (lower.endsWith("lrcchange")) {
            if (p.dataStr != null) {
                String line = p.dataStr.replace("\r", "").replace("\n", " ").trim();
                if (line.length() > 200) line = line.substring(0, 200);
                synchronized (lock) {
                    if (!line.equals(lyricLine)) { lyricLine = line; revision++; changedState = true; }
                }
            }
        }
        if (changedMetadata || changedState) publish();
    }

    private static long longVal(Object obj, String name) {
        Object v = invoke(obj, name);
        return v instanceof Number ? ((Number) v).longValue() : 0L;
    }

    private static float floatVal(Object obj, String name) {
        Object v = invoke(obj, name);
        return v instanceof Number ? ((Number) v).floatValue() : 1f;
    }

    private static String nonNullText(String s) { return s == null || s.equals("null") ? "" : s; }

    private void publish() {
        VendorMediaState copy;
        synchronized (lock) {
            if (!started) return;
            copy = new VendorMediaState(title, artist, album, mediaId, coverUrl, durationMs, playbackState,
                positionMs, speed, positionCapturedElapsedMs, source, lyricLine, revision);
        }
        Handler h = handler;
        if (h != null) h.post(() -> { if (started) listener.onState(copy); });
        else listener.onState(copy);
    }
}
