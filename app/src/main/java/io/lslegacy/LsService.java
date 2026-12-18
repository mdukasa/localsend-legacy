package io.lslegacy;

import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.SharedPreferences;
import android.net.ConnectivityManager;
import android.net.wifi.WifiManager;
import android.os.Build;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.net.Uri;
import android.os.PowerManager;
import android.os.SystemClock;
import android.util.Log;

import org.json.JSONException;
import org.json.JSONObject;

import java.io.IOException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import io.lslegacy.net.MiniHttpServer;

/** Keeps the HTTP server and multicast discovery running while the app is in the background. */
public class LsService extends Service {
    private static final String TAG = "LsService";
    private static final int NOTIF_RUNNING = 1;
    private static final int NOTIF_INCOMING = 2;
    private static final int NOTIF_TRANSFER = 3;

    interface Listener {
        void onStateChanged();

        void onIncoming(Receiver.IncomingRequest req);

        void onMessage(Device from, String text);

        void onLog(String line);

        /** A transfer started, moved on or ended; read {@link #sending()} and {@link #receiving()}. */
        void onTransfer();

        void onSendDone(boolean ok, String message);

        /** The user stopped the app from its notification. */
        void onQuit();

        /** A receiver wants a PIN; call {@link LsService#retryWithPin} with what the user enters. */
        void onPinRequired(PinRetry retry, boolean wrong);
    }

    /** A send refused for want of a PIN, kept so it can be sent again with one. */
    static final class PinRetry {
        final Device device;
        final List<Uri> uris;
        final String text;

        PinRetry(Device device, List<Uri> uris, String text) {
            this.device = device;
            this.uris = uris;
            this.text = text;
        }
    }

    private static final String ACTION_STOP = "io.lslegacy.STOP";

    private static LsService instance;

    static LsService get() {
        return instance;
    }

    private final Handler main = new Handler(Looper.getMainLooper());
    private final Map<String, Device> devices = new LinkedHashMap<String, Device>();
    private final List<String> log = new ArrayList<String>();
    private Listener listener;
    private SharedPreferences prefs;
    private volatile Identity identity;
    private volatile String status = "Starting…";
    private volatile MiniHttpServer server;
    private volatile Discovery discovery;
    private Favorites favorites;
    private Receiver receiver;
    private Sender activeSender;
    private volatile Transfer sending;
    private volatile Transfer receiving;
    private long lastTransferPost;
    private WifiManager.MulticastLock multicastLock;
    private WifiManager.WifiLock wifiLock;
    private PowerManager.WakeLock wakeLock;
    private long lastProgressNotif;

    private final BroadcastReceiver netReceiver = new BroadcastReceiver() {
        @Override public void onReceive(Context context, Intent intent) {
            if (discovery != null && Util.localIp(LsService.this) != null) {
                discovery.rejoin();
                discovery.announce();
            }
            stateChanged();
        }
    };

    @Override public void onCreate() {
        super.onCreate();
        instance = this;
        prefs = getSharedPreferences("settings", MODE_PRIVATE);
        favorites = new Favorites(prefs);
        WifiManager wm = (WifiManager) getApplicationContext().getSystemService(WIFI_SERVICE);
        multicastLock = wm.createMulticastLock("localsend");
        multicastLock.setReferenceCounted(false);
        multicastLock.acquire();
        wifiLock = wm.createWifiLock(WifiManager.WIFI_MODE_FULL, "localsend");
        wifiLock.setReferenceCounted(false);
        wifiLock.acquire();
        wakeLock = ((PowerManager) getSystemService(POWER_SERVICE)).newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "localsend");
        wakeLock.setReferenceCounted(false);

        PendingIntent stop = PendingIntent.getService(this, 2,
                new Intent(this, LsService.class).setAction(ACTION_STOP), PendingIntent.FLAG_UPDATE_CURRENT);
        startForeground(NOTIF_RUNNING, Notifs.running(this, getString(R.string.app_name),
                "Ready to receive" + (Build.VERSION.SDK_INT >= 16 ? "" : " · Menu › Quit to stop"), openApp(), stop));
        registerReceiver(netReceiver, new IntentFilter(ConnectivityManager.CONNECTIVITY_ACTION));

        new Thread(new Runnable() {
            @Override public void run() {
                init();
            }
        }, "ls-init").start();
    }

    private void init() {
        try {
            setStatus("Creating device identity…");
            identity = Identity.loadOrCreate(prefs);
            receiver = new Receiver(this);
            // Fields are set only once each part is running: the connectivity receiver and ready()
            // read them from other threads.
            server = startServer();
            Discovery d = new Discovery(this);
            d.start();
            discovery = d;
            d.announce();
            probeFavorites();
            setStatus("Ready");
        } catch (Exception e) {
            Log.e(TAG, "startup failed", e);
            setStatus("Startup failed: " + e.getMessage());
        }
    }

    /** Retries briefly: right after an update or restart the old process may still hold the port. */
    private MiniHttpServer startServer() throws IOException, InterruptedException {
        for (int attempt = 1; ; attempt++) {
            MiniHttpServer s = new MiniHttpServer(receiver);
            try {
                s.start(Protocol.PORT);
                return s;
            } catch (IOException e) {
                s.stop();
                if (attempt == 5) throw e;
                setStatus("Waiting for port " + Protocol.PORT + "…");
                Thread.sleep(1000);
            }
        }
    }

    @Override public int onStartCommand(Intent intent, int flags, int startId) {
        if (intent != null && ACTION_STOP.equals(intent.getAction())) {
            quit();
            return START_NOT_STICKY;
        }
        return START_STICKY;
    }

    /** The notification's Stop button, or swiping it away: end any transfer, close the app and stop. */
    private void quit() {
        Log.i(TAG, "stopped from the notification");
        cancel(sending);
        cancel(receiving);
        if (listener != null) listener.onQuit();
        stopSelf();
    }

    @Override public void onDestroy() {
        instance = null;
        unregisterReceiver(netReceiver);
        if (discovery != null) discovery.stop();
        if (server != null) server.stop();
        if (multicastLock.isHeld()) multicastLock.release();
        if (wifiLock.isHeld()) wifiLock.release();
        if (wakeLock.isHeld()) wakeLock.release();
        stopForeground(true);
        super.onDestroy();
    }

    @Override public IBinder onBind(Intent intent) {
        return null;
    }

    // ---- state for the UI ----

    void setListener(Listener l) {
        listener = l;
    }

    Identity identity() {
        return identity;
    }

    String status() {
        return status;
    }

    boolean ready() {
        return identity != null && server != null;
    }

    String alias() {
        String a = prefs.getString("alias", null);
        return a != null && a.trim().length() > 0 ? a.trim() : Build.MODEL;
    }

    boolean autoAccept() {
        return prefs.getBoolean("auto_accept", false);
    }

    /** LocalSend's "Save to history" setting, on by default. */
    boolean saveHistory() {
        return prefs.getBoolean("save_history", true);
    }

    /** LocalSend's "Require PIN" for receiving; null when off. */
    String receivePin() {
        String p = prefs.getString("receive_pin", null);
        return p != null && p.length() > 0 ? p : null;
    }

    void saveSettings(String alias, boolean autoAccept, boolean saveHistory, String pin) {
        if (pin != null && pin.length() == 0) pin = null;
        String old = receivePin();
        if (old == null ? pin != null : !old.equals(pin)) {
            if (receiver != null) receiver.clearPinAttempts();
        }
        prefs.edit().putString("alias", alias).putBoolean("auto_accept", autoAccept)
                .putBoolean("save_history", saveHistory).putString("receive_pin", pin).commit();
        if (discovery != null) discovery.announce();
        stateChanged();
    }

    /** Favourites first (found or not), then the other devices found, in the order they were found. */
    List<Device> devices() {
        List<Device> out = new ArrayList<Device>();
        List<Device> others = new ArrayList<Device>();
        synchronized (devices) {
            for (Device fav : favorites.all()) {
                Device seen = devices.get(fav.key());
                if (seen == null) seen = devices.get(fav.ip); // a favourite saved without a fingerprint
                out.add(seen != null ? seen : fav);
            }
            for (Device d : devices.values()) if (!out.contains(d)) others.add(d);
        }
        out.addAll(others);
        return out;
    }

    void setFavorite(Device d, boolean on) {
        if (on) favorites.add(d);
        else favorites.remove(d);
        synchronized (devices) {
            Device seen = devices.get(d.key());
            if (seen != null) seen.favorite = on;
        }
        stateChanged();
    }

    interface FoundCallback {
        /** On the main thread; null if nothing answered. */
        void onResult(Device d);
    }

    /** "Add by IP": registers with one address directly, for networks where discovery can't see the peer. */
    void probeAddress(final String ip, final int port, final FoundCallback cb) {
        new Thread(new Runnable() {
            @Override public void run() {
                Discovery disc = discovery;
                final Device d = disc != null ? disc.probeAddress(ip, port) : null;
                main.post(new Runnable() {
                    @Override public void run() {
                        cb.onResult(d);
                    }
                });
            }
        }, "ls-probe").start();
    }

    /** Favourites may sit outside the subnet scan, or ignore multicast: ask each one directly. */
    private void probeFavorites() {
        final List<Device> favs = favorites.all();
        if (favs.isEmpty()) return;
        new Thread(new Runnable() {
            @Override public void run() {
                for (Device f : favs) {
                    Discovery disc = discovery;
                    if (disc == null) return;
                    disc.probeAddress(f.ip, f.port);
                }
            }
        }, "ls-favorites").start();
    }

    List<String> log() {
        synchronized (log) {
            return new ArrayList<String>(log);
        }
    }

    Receiver.IncomingRequest pendingRequest() {
        return receiver != null ? receiver.pendingRequest() : null;
    }

    void refresh() {
        synchronized (devices) {
            devices.clear();
        }
        stateChanged();
        if (discovery != null) {
            discovery.rejoin();
            discovery.announce();
            probeFavorites();
        }
    }

    void scan(final Runnable done) {
        if (discovery == null) return;
        setStatus("Scanning network…");
        discovery.scanSubnet(new Runnable() {
            @Override public void run() {
                setStatus("Ready");
                if (done != null) main.post(done);
            }
        });
    }

    /** Own device info. {@code network} adds port/protocol, used in announcements and register/prepare bodies. */
    JSONObject infoJson(boolean network) {
        JSONObject o = new JSONObject();
        try {
            o.put("alias", alias());
            o.put("version", Protocol.VERSION);
            o.put("deviceModel", Build.MODEL);
            o.put("deviceType", "mobile");
            o.put("fingerprint", identity != null ? identity.fingerprint : "");
            if (network) {
                o.put("port", Protocol.PORT);
                // We serve plain HTTP; peers connect to us the way we announce.
                o.put("protocol", "http");
            }
            o.put("download", false);
        } catch (JSONException e) {
            throw new AssertionError(e);
        }
        return o;
    }

    Transfer sending() {
        return sending;
    }

    Transfer receiving() {
        return receiving;
    }

    // ---- sending ----

    /** Returns false if a send is already running. */
    boolean sendFiles(Device d, List<Uri> uris) {
        return sendFiles(d, uris, null);
    }

    private boolean sendFiles(Device d, List<Uri> uris, String pin) {
        if (sending != null) return false;
        acquireWake();
        newSender(d, pin).sendFiles(d, uris, sendCallback(new PinRetry(d, uris, null)));
        return true;
    }

    boolean sendText(Device d, String text) {
        return sendText(d, text, null);
    }

    private boolean sendText(Device d, String text, String pin) {
        if (sending != null) return false;
        newSender(d, pin).sendText(d, text, sendCallback(new PinRetry(d, null, text)));
        return true;
    }

    /** Sends again what a receiver refused for want of a PIN. Returns false if another send is running. */
    boolean retryWithPin(PinRetry r, String pin) {
        return r.text != null ? sendText(r.device, r.text, pin) : sendFiles(r.device, r.uris, pin);
    }

    private Sender newSender(Device d, String pin) {
        sending = new Transfer(true, d.alias);
        transferChanged(true);
        activeSender = new Sender(this, pin);
        return activeSender;
    }

    private Sender.Callback sendCallback(final PinRetry retry) {
        final Transfer t = sending;
        return new Sender.Callback() {
            @Override public void onPinRequired(final boolean wrong) {
                main.post(new Runnable() {
                    @Override public void run() {
                        if (listener != null) listener.onPinRequired(retry, wrong);
                    }
                });
            }

            @Override public void onFile(String name, int index, int count) {
                t.file = name;
                t.fileIndex = index;
                t.fileCount = count;
                transferChanged(true);
            }

            @Override public void onProgress(long sent, long total) {
                t.total = total;
                t.progress(sent);
                transferChanged(false);
            }

            @Override public void onDone(final boolean ok, final String message) {
                if (sending == t) sending = null;
                releaseWake();
                addLog(message);
                transferChanged(true);
                main.post(new Runnable() {
                    @Override public void run() {
                        if (listener != null) listener.onSendDone(ok, message);
                    }
                });
            }
        };
    }

    void cancel(Transfer t) {
        if (t == null) return;
        if (t == sending && activeSender != null) activeSender.cancel();
        if (t == receiving && receiver != null) receiver.cancelByUser();
    }

    private void acquireWake() {
        if (!wakeLock.isHeld()) wakeLock.acquire();
    }

    /** Keeps the lock while a transfer in the other direction is still running. */
    private void releaseWake() {
        if (sending == null && receiving == null && wakeLock.isHeld()) wakeLock.release();
    }

    // ---- callbacks from Discovery / Receiver (any thread) ----

    void onDeviceFound(Device d) {
        if (d.fingerprint == null && d.alias == null) return;
        synchronized (devices) {
            Device old = devices.remove(d.key());
            // Some bodies (e.g. prepare-upload info) carry no port/protocol; keep what we learned before.
            if (old != null && !d.hasNetwork) {
                d.port = old.port;
                d.https = old.https;
            }
            d.favorite = favorites.contains(d);
            devices.put(d.key(), d);
        }
        if (d.favorite) favorites.seen(d);
        stateChanged();
    }

    void onIncoming(final Receiver.IncomingRequest req) {
        String what = req.files.size() == 1 ? req.files.get(0).fileName : req.files.size() + " files";
        notify(NOTIF_INCOMING, Notifs.build(this, req.sender.alias + " wants to send " + what,
                Util.formatSize(req.totalBytes) + " · tap to answer", openApp(), false, true, 0, 0));
        main.post(new Runnable() {
            @Override public void run() {
                if (listener != null) listener.onIncoming(req);
            }
        });
    }

    void clearIncomingNotification() {
        notifyMgr().cancel(NOTIF_INCOMING);
    }

    void onMessage(final Device from, final String text) {
        addLog("Message from " + from.alias + ": " + text);
        if (saveHistory()) History.addMessage(this, from.alias, text);
        notify(NOTIF_INCOMING, Notifs.build(this, "Message from " + from.alias, text, openHistory(), false, true, 0, 0));
        main.post(new Runnable() {
            @Override public void run() {
                if (listener != null) listener.onMessage(from, text);
            }
        });
    }

    void onTransferStarted(Receiver.Session s) {
        acquireWake();
        addLog("Receiving " + s.files.size() + " file(s) from " + s.sender.alias);
        Transfer t = new Transfer(false, s.sender.alias);
        t.total = s.totalBytes;
        t.fileCount = s.files.size();
        receiving = t;
        transferChanged(true);
        onTransferProgress(s, null, 0, 0);
    }

    void onTransferProgress(Receiver.Session s, String file, int index, long received) {
        Transfer t = receiving;
        if (t != null) {
            boolean next = file != null && index != t.fileIndex;
            if (next) {
                t.file = file;
                t.fileIndex = index;
            }
            t.progress(received);
            transferChanged(next);
        }
        long now = System.currentTimeMillis();
        if (received > 0 && now - lastProgressNotif < 1000) return;
        lastProgressNotif = now;
        int pct = s.totalBytes > 0 ? (int) (received * 100 / s.totalBytes) : 0;
        notify(NOTIF_TRANSFER, Notifs.build(this, "Receiving from " + s.sender.alias,
                Util.formatSize(received) + " of " + Util.formatSize(s.totalBytes), openApp(), true, false, 100, pct));
    }

    /** One file of a session has been saved and checked. */
    void onFileReceived(Device from, String type, java.io.File saved) {
        if (saveHistory()) History.addFile(this, from.alias, type, saved);
    }

    void onTransferFinished(Receiver.Session s, boolean ok) {
        endReceiving();
        notifyMgr().cancel(NOTIF_TRANSFER);
        String msg = ok ? "Received " + s.files.size() + " file(s) from " + s.sender.alias + " → Download/LocalSend"
                : "Transfer from " + s.sender.alias + " was cancelled";
        addLog(msg);
        notify(NOTIF_INCOMING, Notifs.build(this, ok ? "Transfer complete" : "Transfer cancelled", msg,
                ok && saveHistory() ? openHistory() : openApp(), false, ok, 0, 0));
    }

    void onTransferFailed(Receiver.Session s, String why) {
        endReceiving();
        notifyMgr().cancel(NOTIF_TRANSFER);
        String msg = "Couldn't receive from " + s.sender.alias + ": " + why;
        addLog(msg);
        notify(NOTIF_INCOMING, Notifs.build(this, "Transfer failed", msg, openApp(), false, true, 0, 0));
    }

    /** Files were refused before asking the user, because they couldn't be saved anyway. */
    void onRefused(Device from, String why) {
        String msg = "Refused files from " + from.alias + ": " + why;
        addLog(msg);
        notify(NOTIF_INCOMING, Notifs.build(this, "Can't receive files", msg, openApp(), false, true, 0, 0));
    }

    private void endReceiving() {
        receiving = null;
        releaseWake();
        transferChanged(true);
    }

    /** Tells the UI about progress at most 4 times a second: each redraw costs ~10 ms on an ARMv6 phone. */
    private void transferChanged(boolean now) {
        synchronized (this) {
            long t = SystemClock.elapsedRealtime();
            if (!now && t - lastTransferPost < 250) return;
            lastTransferPost = t;
        }
        main.post(new Runnable() {
            @Override public void run() {
                if (listener != null) listener.onTransfer();
            }
        });
    }

    void addLog(final String line) {
        synchronized (log) {
            log.add(0, line);
            while (log.size() > 30) log.remove(log.size() - 1);
        }
        main.post(new Runnable() {
            @Override public void run() {
                if (listener != null) listener.onLog(line);
            }
        });
    }

    private void setStatus(String s) {
        status = s;
        stateChanged();
    }

    private void stateChanged() {
        main.post(new Runnable() {
            @Override public void run() {
                if (listener != null) listener.onStateChanged();
            }
        });
    }

    private NotificationManager notifyMgr() {
        return (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
    }

    /**
     * Posts a notification, never letting a failure reach the caller: these run inside transfer handlers,
     * and some ROMs throw here (e.g. Android 4.1 without VIBRATE for a vibrating notification).
     */
    private void notify(int id, android.app.Notification n) {
        try {
            notifyMgr().notify(id, n);
        } catch (RuntimeException e) {
            Log.w(TAG, "notification " + id + " failed", e);
        }
    }

    /** Opens the history over the main screen, so Back from it lands in the app rather than the launcher. */
    private PendingIntent openHistory() {
        Intent history = new Intent(this, HistoryActivity.class);
        if (Build.VERSION.SDK_INT < 11) {
            return PendingIntent.getActivity(this, 1, history.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                    PendingIntent.FLAG_UPDATE_CURRENT);
        }
        Intent main = new Intent(this, MainActivity.class)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TASK);
        return pendingActivities(new Intent[]{main, history});
    }

    @android.annotation.TargetApi(11)
    private PendingIntent pendingActivities(Intent[] intents) {
        return PendingIntent.getActivities(this, 1, intents, PendingIntent.FLAG_UPDATE_CURRENT);
    }

    private PendingIntent openApp() {
        Intent i = new Intent(this, MainActivity.class).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP);
        return PendingIntent.getActivity(this, 0, i, PendingIntent.FLAG_UPDATE_CURRENT);
    }
}
