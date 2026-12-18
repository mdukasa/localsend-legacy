package io.lslegacy;

import android.content.SharedPreferences;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.List;

/**
 * LocalSend's favourite devices: kept across restarts and shown even when discovery doesn't find them,
 * so a peer on a network that drops multicast can still be reached by its last known address.
 * Stored as a JSON array in the settings preferences.
 */
final class Favorites {
    private static final String KEY = "favorites";

    private final SharedPreferences prefs;
    private final List<Device> list = new ArrayList<Device>();

    Favorites(SharedPreferences prefs) {
        this.prefs = prefs;
        try {
            JSONArray a = new JSONArray(prefs.getString(KEY, "[]"));
            for (int i = 0; i < a.length(); i++) {
                JSONObject o = a.getJSONObject(i);
                Device d = Device.fromJson(o, o.getString("ip"));
                d.lastSeen = 0;
                d.favorite = true;
                list.add(d);
            }
        } catch (JSONException ignored) {
        }
    }

    synchronized List<Device> all() {
        List<Device> out = new ArrayList<Device>();
        for (Device d : list) out.add(d.copy());
        return out;
    }

    synchronized boolean contains(Device d) {
        return find(d) >= 0;
    }

    synchronized void add(Device d) {
        int i = find(d);
        Device c = d.copy();
        c.favorite = true;
        if (i >= 0) list.set(i, c);
        else list.add(c);
        save();
    }

    synchronized void remove(Device d) {
        int i = find(d);
        if (i < 0) return;
        list.remove(i);
        save();
    }

    /** A favourite was seen again; remember its new address so it can be reached when discovery can't find it. */
    synchronized void seen(Device d) {
        int i = find(d);
        if (i < 0) return;
        Device f = list.get(i);
        if (f.ip.equals(d.ip) && f.port == d.port && f.https == d.https && eq(f.alias, d.alias)) return;
        Device c = d.copy();
        c.favorite = true;
        if (!d.hasNetwork) { // prepare-upload bodies carry no port/protocol
            c.port = f.port;
            c.https = f.https;
        }
        list.set(i, c);
        save();
    }

    private int find(Device d) {
        for (int i = 0; i < list.size(); i++) {
            Device f = list.get(i);
            boolean hasFp = f.fingerprint != null && f.fingerprint.length() > 0;
            if (hasFp ? f.fingerprint.equalsIgnoreCase(d.fingerprint) : f.ip.equals(d.ip)) return i;
        }
        return -1;
    }

    private void save() {
        JSONArray a = new JSONArray();
        try {
            for (Device d : list) {
                JSONObject o = new JSONObject();
                o.put("ip", d.ip);
                o.put("port", d.port);
                o.put("protocol", d.https ? "https" : "http");
                o.put("alias", d.alias);
                o.put("fingerprint", d.fingerprint != null ? d.fingerprint : "");
                if (d.deviceModel != null) o.put("deviceModel", d.deviceModel);
                if (d.deviceType != null) o.put("deviceType", d.deviceType);
                a.put(o);
            }
        } catch (JSONException e) {
            throw new AssertionError(e);
        }
        prefs.edit().putString(KEY, a.toString()).commit();
    }

    private static boolean eq(String a, String b) {
        return a == null ? b == null : a.equals(b);
    }
}
