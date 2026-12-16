package dev.codex.xiaobu;

import android.content.Context;
import android.net.ConnectivityManager;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.net.NetworkRequest;
import java.io.IOException;
import java.net.HttpURLConnection;
import java.net.Proxy;
import java.net.ProxySelector;
import java.net.SocketAddress;
import java.net.URI;
import java.net.URL;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;

/** Process-local direct routing. Never changes the device VPN or proxy settings. */
final class DirectNetwork {
    private static volatile ConnectivityManager manager;
    private static final AtomicBoolean installed = new AtomicBoolean();
    private static final AtomicBoolean callbackStarted = new AtomicBoolean();
    private static final ConcurrentHashMap<Network, NetworkCapabilities> knownNetworks = new ConcurrentHashMap<>();
    private static Network bound;

    static void install(Context context) {
        installAsync(context);
    }

    static void installAsync(Context context) {
        if (context == null) return;
        Context app = context.getApplicationContext();
        if (app == null) app = context;
        final ConnectivityManager cm = (ConnectivityManager) app.getSystemService(Context.CONNECTIVITY_SERVICE);
        if (cm == null) return;
        manager = cm;
        if (installed.compareAndSet(false, true)) {
            try {
                ProxySelector.setDefault(new ProxySelector() {
                    @Override public List<Proxy> select(URI uri) { return Collections.singletonList(Proxy.NO_PROXY); }
                    @Override public void connectFailed(URI uri, SocketAddress address, IOException error) { }
                });
            } catch (Throwable error) {
                android.util.Log.w("XiaobuDirectNetwork", "proxy selector unavailable: " + error.getClass().getSimpleName());
            }
        }
        if (callbackStarted.compareAndSet(false, true)) {
            Thread worker = new Thread(new Runnable() {
                @Override public void run() {
                    registerAndBind(cm);
                }
            }, "XiaobuDirectNetwork");
            worker.setDaemon(true);
            worker.start();
        }
    }

    private static void registerAndBind(ConnectivityManager cm) {
        try {
            cm.registerNetworkCallback(new NetworkRequest.Builder()
                    .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                    .addCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN).build(),
                    new ConnectivityManager.NetworkCallback() {
                        @Override public void onAvailable(Network n) {
                            NetworkCapabilities caps = cm.getNetworkCapabilities(n);
                            if (caps != null) knownNetworks.put(n, caps);
                            bind();
                        }
                        @Override public void onCapabilitiesChanged(Network n, NetworkCapabilities c) {
                            if (c != null) knownNetworks.put(n, c);
                            bind();
                        }
                        @Override public void onLost(Network n) {
                            knownNetworks.remove(n);
                            bind();
                        }
                    });
            bind();
        } catch (Throwable error) {
            android.util.Log.w("XiaobuDirectNetwork", "direct routing unavailable: " + error.getClass().getSimpleName());
        }
    }

    private static boolean isPhysicalDirect(NetworkCapabilities c) {
        return c != null
                && c.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)
                && c.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                && (c.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)
                || c.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR)
                || c.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET));
    }

    private static Network physicalOrNull() {
        ConnectivityManager cm = manager;
        if (cm == null) return null;
        Network fallback = null;
        if (!knownNetworks.isEmpty()) {
            for (Map.Entry<Network, NetworkCapabilities> entry : knownNetworks.entrySet()) {
                NetworkCapabilities c = entry.getValue();
                if (!isPhysicalDirect(c)) continue;
                if (c.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)) return entry.getKey();
                fallback = entry.getKey();
            }
            if (fallback != null) return fallback;
        }
        for (Network n : cm.getAllNetworks()) {
            NetworkCapabilities c = cm.getNetworkCapabilities(n);
            if (!isPhysicalDirect(c)) continue;
            knownNetworks.put(n, c);
            if (c.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)) return n;
            fallback = n;
        }
        return fallback;
    }

    private static Network physical() throws IOException {
        ConnectivityManager cm = manager;
        if (cm == null) throw new IOException("Direct network not initialized");
        Network n = physicalOrNull();
        if (n != null) return n;
        throw new IOException("No direct Wi-Fi or mobile network");
    }

    private static synchronized void bind() {
        ConnectivityManager cm = manager;
        if (cm == null) return;
        try {
            Network n = physicalOrNull();
            if (n == null) {
                if (bound != null) {
                    cm.bindProcessToNetwork(null);
                    bound = null;
                    android.util.Log.i("XiaobuDirectNetwork", "cleared stale physical network binding");
                }
                return;
            }
            if (n.equals(bound)) return;
            if (!cm.bindProcessToNetwork(n)) throw new IOException("Direct binding denied");
            bound = n;
            android.util.Log.i("XiaobuDirectNetwork", "process bound to physical network=" + n);
        } catch (Throwable error) {
            android.util.Log.w("XiaobuDirectNetwork", "physical network binding failed: " + error.getClass().getSimpleName());
        }
    }

    static HttpURLConnection open(URL url) throws IOException {
        Network n = physical();
        android.util.Log.i("XiaobuDirectNetwork", "direct request network=" + n + " host=" + url.getHost());
        return (HttpURLConnection) n.openConnection(url, Proxy.NO_PROXY);
    }
}
