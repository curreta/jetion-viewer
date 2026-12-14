package com.curreta.jetion;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.net.ConnectivityManager;
import android.net.InetAddresses;
import android.net.IpPrefix;
import android.net.LinkProperties;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.net.NetworkRequest;
import android.net.RouteInfo;
import android.os.Build;
import android.os.SystemClock;
import android.util.Log;

import java.io.IOException;
import java.io.InputStream;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.util.Objects;

/**
 * Single-use foreground camera connection. Requires INTERNET and ACCESS_NETWORK_STATE.
 * The owner must close it when leaving the foreground. UI work must be posted to the
 * UI thread, which must ignore callbacks from obsolete sessions (including after close).
 */
public final class CameraSession implements AutoCloseable {
    /** Both callbacks run on the session worker, not the UI thread. Return promptly. */
    public interface Listener {
        /** Receives a decoded preview and the corresponding original, unsampled JPEG. */
        void onFrame(Bitmap bitmap, byte[] originalJpeg);

        /** Called once after a started session stops, including on failure or cancellation. */
        void onEnded();
    }

    private static final int PORT = 7060;
    private static final String TAG = "Jetion-camera";
    private static final int ROUTE_TIMEOUT_MS = 5000;
    private static final int CONNECT_TIMEOUT_MS = 5000;
    private static final int FRAME_TIMEOUT_MS = 5000;
    private static final int MAX_SOURCE_SIDE = 8192;
    private static final long MAX_SOURCE_PIXELS = 32_000_000;
    private static final long MAX_PREVIEW_PIXELS = 2_073_600;

    private final Object lock = new Object();
    private final ConnectivityManager connectivity;
    private final InetSocketAddress endpoint;
    private final Listener listener;
    private volatile boolean stopped;
    // Guarded by lock.
    private boolean started;
    private boolean registered;
    private Network selected;
    private Socket socket;

    private final ConnectivityManager.NetworkCallback callback =
            new ConnectivityManager.NetworkCallback() {
                @Override
                public void onLinkPropertiesChanged(Network network, LinkProperties properties) {
                    boolean direct = hasDirectRoute(properties);
                    synchronized (lock) {
                        if (stopped) {
                            return;
                        }
                        if (selected == null && direct) {
                            selected = network;
                            lock.notifyAll();
                        }
                    }
                    if (!direct) {
                        stop(network);
                    }
                }

                @Override
                public void onLost(Network network) {
                    stop(network);
                }
            };

    public CameraSession(Context context, String numericIpv4, Listener listener) {
        InetAddress address = InetAddresses.parseNumericAddress(numericIpv4);
        if (!(address instanceof Inet4Address) || numericIpv4.indexOf(':') >= 0) {
            throw new IllegalArgumentException("Expected a numeric IPv4 camera address");
        }
        endpoint = new InetSocketAddress(address, PORT);
        connectivity = Objects.requireNonNull(context.getSystemService(ConnectivityManager.class));
        this.listener = Objects.requireNonNull(listener);
    }

    /** Starts once. A closed or already started session cannot be started. */
    public void start() {
        synchronized (lock) {
            if (started || stopped) {
                throw new IllegalStateException("CameraSession is single-use");
            }
            started = true;
            new Thread(this::run, TAG).start();
        }
    }

    /** Cancels without waiting for the worker; callbacks already in flight may still arrive. */
    @Override
    public void close() {
        stop(null);
    }

    private void stop(Network onlyIfSelected) {
        Socket toClose;
        boolean unregister;
        synchronized (lock) {
            if (stopped || (onlyIfSelected != null && !onlyIfSelected.equals(selected))) {
                return;
            }
            stopped = true;
            toClose = socket;
            socket = null;
            unregister = registered;
            registered = false;
            lock.notifyAll();
        }
        try {
            if (toClose != null) {
                toClose.close();
            }
        } catch (IOException ignored) {
            // Still release the network callback.
        } finally {
            if (unregister) {
                connectivity.unregisterNetworkCallback(callback);
            }
        }
    }

    private boolean hasDirectRoute(LinkProperties properties) {
        int bestPrefixLength = -1;
        boolean direct = false;
        for (RouteInfo route : properties.getRoutes()) {
            IpPrefix prefix = route.getDestination();
            int length = prefix.getPrefixLength();
            if (!(prefix.getAddress() instanceof Inet4Address)
                    || length < bestPrefixLength || !prefix.contains(endpoint.getAddress())) {
                continue;
            }
            boolean candidate = length > 0 && !route.hasGateway()
                    && (Build.VERSION.SDK_INT < 33 || route.getType() == RouteInfo.RTN_UNICAST);
            // Fail closed if an equally specific route might send traffic via a gateway.
            direct = length > bestPrefixLength ? candidate : direct && candidate;
            bestPrefixLength = length;
        }
        return direct;
    }

    private Network awaitNetwork() throws InterruptedException {
        NetworkRequest.Builder request = new NetworkRequest.Builder();
        if (Build.VERSION.SDK_INT >= 30) {
            request.clearCapabilities();
        } else {
            request.removeCapability(NetworkCapabilities.NET_CAPABILITY_NOT_RESTRICTED)
                    .removeCapability(NetworkCapabilities.NET_CAPABILITY_TRUSTED);
        }
        request.addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
                .addCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN);

        long deadline = SystemClock.elapsedRealtime() + ROUTE_TIMEOUT_MS;
        if (stopped) {
            return null;
        }
        try {
            connectivity.registerNetworkCallback(request.build(), callback);
        } catch (RuntimeException failure) {
            // Android can throw for missing permission or an exhausted callback quota.
            Log.w(TAG, "Could not register Wi-Fi callback", failure);
            return null;
        }
        synchronized (lock) {
            if (!stopped) {
                registered = true;
                long left;
                while (!stopped && (left = deadline - SystemClock.elapsedRealtime()) > 0) {
                    if (selected != null) {
                        return selected;
                    }
                    lock.wait(left);
                }
                return null;
            }
        }
        // Cancellation (or network loss) raced with registration; stop could not unregister yet.
        connectivity.unregisterNetworkCallback(callback);
        return null;
    }

    private void run() {
        try {
            Network network = awaitNetwork();
            if (network == null || stopped) {
                return;
            }
            try (Socket connection = network.getSocketFactory().createSocket()) {
                synchronized (lock) {
                    if (stopped) {
                        return;
                    }
                    socket = connection;
                }
                connection.connect(endpoint, CONNECT_TIMEOUT_MS);
                new FrameReader().read(connection);
            }
        } catch (IOException | SecurityException ignored) {
            // Connection failure, timeout, cancellation, or missing permission ends the session.
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
        } finally {
            try {
                close();
            } finally {
                listener.onEnded();
            }
        }
    }

    private final class FrameReader {
        private long deadline = SystemClock.elapsedRealtime() + FRAME_TIMEOUT_MS;

        void read(Socket connection) throws IOException {
            InputStream input = connection.getInputStream();
            FrameParser parser = new FrameParser();
            byte[] buffer = new byte[64 * 1024];
            long left;
            while (!stopped && (left = remaining()) > 0) {
                connection.setSoTimeout((int) left);
                int count = input.read(buffer);
                if (stopped || remaining() <= 0) {
                    return;
                }
                if (count < 0) {
                    parser.finish(this::accept);
                    return;
                }
                parser.feed(buffer, count, this::accept);
            }
        }

        private long remaining() {
            return deadline - SystemClock.elapsedRealtime();
        }

        private void accept(byte[] jpeg) {
            if (stopped || remaining() <= 0) {
                return;
            }
            BitmapFactory.Options options = new BitmapFactory.Options();
            options.inJustDecodeBounds = true;
            BitmapFactory.decodeByteArray(jpeg, 0, jpeg.length, options);
            int width = options.outWidth;
            int height = options.outHeight;
            if (width <= 0 || height <= 0 || width > MAX_SOURCE_SIDE || height > MAX_SOURCE_SIDE
                    || (long) width * height > MAX_SOURCE_PIXELS
                    || !"image/jpeg".equals(options.outMimeType) || stopped || remaining() <= 0) {
                return;
            }

            int sample = 1;
            while ((long) ((width + sample - 1) / sample) * ((height + sample - 1) / sample)
                    > MAX_PREVIEW_PIXELS) {
                sample *= 2;
            }
            options.inJustDecodeBounds = false;
            options.inSampleSize = sample;
            options.inPreferredConfig = Bitmap.Config.ARGB_8888;
            Bitmap bitmap = BitmapFactory.decodeByteArray(jpeg, 0, jpeg.length, options);
            if (bitmap != null) {
                long now = SystemClock.elapsedRealtime();
                if (stopped || now >= deadline) {
                    bitmap.recycle();
                    return;
                }
                deadline = now + FRAME_TIMEOUT_MS;
                listener.onFrame(bitmap, jpeg);
            }
        }
    }
}
