package com.foldlink.bridge;

import android.net.LocalSocket;
import android.net.LocalSocketAddress;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Ultra-low-latency direct LAN TCP bridge running on the Android phone under ADB shell (UID 2000).
 *
 * Eliminates ADB TLSv1.3 stop-and-wait (A_WRTE / A_OKAY) multiplexing by bridging each scrcpy
 * LocalSocket channel (video, control, audio) onto its own dedicated raw LAN TCP socket with
 * TCP_NODELAY + IPTOS_LOWDELAY (Wi-Fi WMM low-latency queue) and authenticated via a one-time
 * 128-bit session token passed over the authenticated ADB channel.
 */
public final class DirectBridge {

    private static final int ACCEPT_TIMEOUT_MS = 10_000;
    private static final int TOKEN_READ_TIMEOUT_MS = 2_500;
    private static final int LOCAL_CONNECT_TIMEOUT_MS = 7_000;
    private static final int IPTOS_LOWDELAY = 0x10;

    private static final AtomicBoolean SHUTTING_DOWN = new AtomicBoolean(false);
    private static final List<AutoCloseable> ACTIVE_CLOSABLES = new CopyOnWriteArrayList<>();

    public static void main(String[] args) {
        if (args.length < 3) {
            System.err.println("Usage: DirectBridge <scidHex> <tokenHex> <channelCount>");
            System.exit(2);
            return;
        }
        final String scidHex = args[0].trim();
        final byte[] expectedToken = args[1].trim().getBytes(StandardCharsets.US_ASCII);
        final int channelCount;
        try {
            channelCount = Math.max(1, Math.min(4, Integer.parseInt(args[2].trim())));
        } catch (NumberFormatException e) {
            System.err.println("Invalid channelCount");
            System.exit(2);
            return;
        }

        startStdinWatchdog();

        final List<Thread> pumpThreads = new ArrayList<>();
        ServerSocket server = null;
        try {
            server = new ServerSocket(0);
            server.setReuseAddress(true);
            server.setSoTimeout(ACCEPT_TIMEOUT_MS);
            server.setPerformancePreferences(0, 2, 1);
            ACTIVE_CLOSABLES.add(server);

            int boundPort = server.getLocalPort();
            System.out.println("FOLDLINK_BRIDGE_PORT=" + boundPort);
            System.out.flush();

            int accepted = 0;
            int rejected = 0;
            while (accepted < channelCount && !SHUTTING_DOWN.get()) {
                Socket tcp = server.accept();
                if (!verifyToken(tcp, expectedToken)) {
                    closeQuietly(tcp);
                    rejected++;
                    if (rejected >= 8) {
                        break;
                    }
                    continue;
                }

                final int channelIdx = accepted;
                accepted++;
                configureTcpSocket(tcp, channelIdx == 0);
                ACTIVE_CLOSABLES.add(tcp);

                LocalSocket local = connectLocalScrcpy(scidHex);
                ACTIVE_CLOSABLES.add(local);

                final int localToTcpBuf = (channelIdx == 0) ? 65_536 : 8_192;
                final int tcpToLocalBuf = 8_192;

                Thread tOut = new Thread(
                        () -> pump(local, tcp, true, localToTcpBuf),
                        "FLBridge-Out-" + channelIdx
                );
                tOut.setPriority(Thread.MAX_PRIORITY);
                tOut.start();
                pumpThreads.add(tOut);

                // Channel 0 (video or audio-only) is phone->host only; control channels are bidirectional
                if (channelIdx > 0) {
                    Thread tIn = new Thread(
                            () -> pump(local, tcp, false, tcpToLocalBuf),
                            "FLBridge-In-" + channelIdx
                    );
                    tIn.setPriority(Thread.MAX_PRIORITY);
                    tIn.start();
                    pumpThreads.add(tIn);
                }
            }
        } catch (Throwable t) {
            if (!SHUTTING_DOWN.get()) {
                System.err.println("FOLDLINK_BRIDGE_ERR=" + t.getMessage());
                System.err.flush();
            }
        } finally {
            closeQuietly(server);
        }

        for (Thread t : pumpThreads) {
            try {
                t.join();
            } catch (InterruptedException ignored) {
                break;
            }
        }
        shutdownAll();
    }

    private static void startStdinWatchdog() {
        Thread watchdog = new Thread(() -> {
            try {
                while (System.in.read() != -1) {
                    // Drain any keepalive bytes until parent ADB shell closes
                }
            } catch (Throwable ignored) {
            }
            shutdownAll();
            Runtime.getRuntime().halt(0);
        }, "FLBridge-Watchdog");
        watchdog.setDaemon(true);
        watchdog.start();
    }

    private static boolean verifyToken(Socket socket, byte[] expected) {
        try {
            socket.setSoTimeout(TOKEN_READ_TIMEOUT_MS);
            InputStream in = socket.getInputStream();
            byte[] got = new byte[expected.length];
            int off = 0;
            while (off < got.length) {
                int n = in.read(got, off, got.length - off);
                if (n < 0) return false;
                off += n;
            }
            int diff = 0;
            for (int i = 0; i < expected.length; i++) {
                diff |= (got[i] ^ expected[i]);
            }
            return diff == 0;
        } catch (Throwable ignored) {
            return false;
        }
    }

    private static void configureTcpSocket(Socket socket, boolean isMediaStream) {
        try {
            socket.setSoTimeout(0);
            socket.setTcpNoDelay(true);
            socket.setKeepAlive(true);
            socket.setTrafficClass(IPTOS_LOWDELAY);
            socket.setPerformancePreferences(0, 2, 1);
            if (isMediaStream) {
                socket.setSendBufferSize(256 * 1024);
                socket.setReceiveBufferSize(32 * 1024);
            } else {
                socket.setSendBufferSize(32 * 1024);
                socket.setReceiveBufferSize(32 * 1024);
            }
        } catch (Throwable ignored) {
        }
    }

    private static LocalSocket connectLocalScrcpy(String scidHex) throws IOException {
        LocalSocketAddress addr = new LocalSocketAddress(
                "scrcpy_" + scidHex,
                LocalSocketAddress.Namespace.ABSTRACT
        );
        long deadline = System.currentTimeMillis() + LOCAL_CONNECT_TIMEOUT_MS;
        IOException lastErr = null;
        while (System.currentTimeMillis() < deadline && !SHUTTING_DOWN.get()) {
            LocalSocket sock = new LocalSocket();
            try {
                sock.connect(addr);
                return sock;
            } catch (IOException e) {
                lastErr = e;
                closeQuietly(sock);
                try {
                    Thread.sleep(25);
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                    throw new IOException("Interrupted waiting for scrcpy local socket");
                }
            }
        }
        throw (lastErr != null) ? lastErr : new IOException("Timeout connecting to scrcpy_" + scidHex);
    }

    private static void pump(LocalSocket local, Socket tcp, boolean localToTcp, int bufferSize) {
        byte[] buf = new byte[bufferSize];
        try {
            InputStream in = localToTcp ? local.getInputStream() : tcp.getInputStream();
            OutputStream out = localToTcp ? tcp.getOutputStream() : local.getOutputStream();
            while (!SHUTTING_DOWN.get()) {
                int n = in.read(buf);
                if (n < 0) break;
                if (n > 0) {
                    out.write(buf, 0, n);
                    // Flush immediately on control packets and small bursts for minimum latency
                    if (!localToTcp || n < bufferSize) {
                        out.flush();
                    }
                }
            }
        } catch (Throwable ignored) {
        } finally {
            closeQuietly(local);
            closeQuietly(tcp);
        }
    }

    private static void shutdownAll() {
        if (!SHUTTING_DOWN.compareAndSet(false, true)) return;
        for (AutoCloseable c : ACTIVE_CLOSABLES) {
            closeQuietly(c);
        }
        ACTIVE_CLOSABLES.clear();
    }

    private static void closeQuietly(AutoCloseable c) {
        if (c == null) return;
        try {
            c.close();
        } catch (Throwable ignored) {
        }
    }
}
