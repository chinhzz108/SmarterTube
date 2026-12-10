package com.liskovsoft.smartyoutubetv2.mobile.cast;

import android.content.Context;
import android.net.ConnectivityManager;
import android.os.Build;

import androidx.annotation.Nullable;
import androidx.annotation.RequiresApi;

import java.io.IOException;
import java.net.DatagramSocket;
import java.net.HttpURLConnection;
import java.net.URL;

/**
 * Finds the local network a TV can be on. Casting only works over Wi-Fi or Ethernet (SSDP is link-local
 * multicast), so the "Play on TV" entry is hidden when there is none, e.g. on mobile data only.
 *
 * <p>All API 21+/22+ {@code android.net.Network} references live inside nested {@code @RequiresApi}
 * helpers so Dalvik (API 17-19) never triggers {@code VerifyError} while verifying callers.
 */
final class CastNetwork {
    private CastNetwork() {}

    /** Opaque LAN handle (an {@code android.net.Network} on API 21+, or null on API < 21 / no LAN). */
    @Nullable
    static Object lanToken(Context context) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.LOLLIPOP) {
            return null;
        }
        return Api21.lan(context);
    }

    static boolean isAvailable(Context context) {
        return lanToken(context) != null;
    }

    static void bindDatagramSocket(@Nullable Object lanToken, DatagramSocket socket) throws IOException {
        if (lanToken != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP_MR1) {
            Api22.bindSocket(lanToken, socket);
        }
    }

    static HttpURLConnection openConnection(@Nullable Object lanToken, URL url) throws IOException {
        if (lanToken != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP) {
            return Api21.openConnection(lanToken, url);
        }
        return (HttpURLConnection) url.openConnection();
    }

    @RequiresApi(Build.VERSION_CODES.LOLLIPOP)
    private static final class Api21 {
        @SuppressWarnings("deprecation") // getAllNetworks: still the only call that works from API 21
        @Nullable
        static Object lan(Context context) {
            ConnectivityManager cm = (ConnectivityManager) context.getApplicationContext().getSystemService(Context.CONNECTIVITY_SERVICE);
            if (cm == null) {
                return null;
            }
            try {
                for (android.net.Network network : cm.getAllNetworks()) {
                    android.net.NetworkCapabilities caps = cm.getNetworkCapabilities(network);
                    if (caps != null
                            && (caps.hasTransport(android.net.NetworkCapabilities.TRANSPORT_WIFI)
                                    || caps.hasTransport(android.net.NetworkCapabilities.TRANSPORT_ETHERNET))
                            && !caps.hasTransport(android.net.NetworkCapabilities.TRANSPORT_VPN)) {
                        return network;
                    }
                }
            } catch (RuntimeException e) {
                // SecurityException on exotic ROMs: treat as "no network", the feature just stays hidden.
            }
            return null;
        }

        static HttpURLConnection openConnection(Object lanToken, URL url) throws IOException {
            return (HttpURLConnection) ((android.net.Network) lanToken).openConnection(url);
        }
    }

    @RequiresApi(Build.VERSION_CODES.LOLLIPOP_MR1)
    private static final class Api22 {
        static void bindSocket(Object lanToken, DatagramSocket socket) throws IOException {
            ((android.net.Network) lanToken).bindSocket(socket);
        }
    }
}
