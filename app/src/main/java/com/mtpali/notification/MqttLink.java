package com.mtpali.notification;

import java.io.*;
import java.net.*;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;
import javax.net.ssl.*;

/**
 * One MQTT 3.1.1 TLS connection. Deliberately narrow profile: one exact subscription,
 * QoS 1, one in-flight outbound packet and an application-owned durable outbox.
 * No per-second read timeout, wake lock, periodic job or second publishing socket.
 */
final class MqttLink {
    interface Events {
        void ready();
        boolean received(String ciphertext);
        void failed(String reason);
    }

    private static final int TIMEOUT = 15000;
    private static final ScheduledThreadPoolExecutor TIMER = new ScheduledThreadPoolExecutor(2);
    static { TIMER.setRemoveOnCancelPolicy(true); }
    private final Events events;
    private final String subscription;
    private final int keepAlive;
    private final AtomicBoolean closed = new AtomicBoolean();
    private final Object writeLock = new Object();
    private volatile Socket raw;
    private volatile OutputStream output;
    private volatile boolean ready;
    private volatile long lastWrite;
    private volatile boolean pingOutstanding;
    private static final java.util.concurrent.atomic.AtomicLong PINGS = new java.util.concurrent.atomic.AtomicLong();
    static long pingCount() { return PINGS.get(); }
    private volatile ScheduledFuture<?> timer;
    private volatile Pending pending;
    private int sequence = 1;

    private static final class Pending {
        final int id;
        final CountDownLatch done = new CountDownLatch(1);
        volatile boolean accepted;
        Pending(int id) { this.id = id; }
    }

    MqttLink(String subscription, int keepAlive, Events events) {
        this.events = events;
        this.subscription = subscription;
        this.keepAlive = keepAlive;
    }

    boolean isReady() { return ready && !closed.get(); }

    // Only the service's single background reader invokes this blocking method.
    void run(String host, int port, String clientId, String user, String password) {
        if (closed.get()) return;
        try (Socket tcp = new Socket()) {
            raw = tcp;
            if (closed.get()) return;
            tcp.connect(new InetSocketAddress(host, port), TIMEOUT);
            tcp.setSoTimeout(TIMEOUT);
            SSLSocketFactory factory = (SSLSocketFactory) SSLSocketFactory.getDefault();
            try (SSLSocket tls = (SSLSocket) factory.createSocket(tcp, host, port, true)) {
                SSLParameters params = tls.getSSLParameters();
                params.setEndpointIdentificationAlgorithm("HTTPS");
                tls.setSSLParameters(params);
                tls.setSoTimeout(TIMEOUT);
                tls.startHandshake();
                output = tls.getOutputStream();
                DataInputStream input = new DataInputStream(new BufferedInputStream(tls.getInputStream()));
                write(0x10, connectBody(clientId, user, password, keepAlive));
                if (input.readUnsignedByte() != 0x20) throw new IOException("CONNACK expected");
                byte[] ack = readBody(input);
                if (ack.length != 2 || (ack[0] & 0xfe) != 0) throw new IOException("CONNACK");
                if (ack[1] != 0) {
                    fail(ack[1] == 4 || ack[1] == 5 ? "Check MQTT username and password" : "MQTT connection refused");
                    return;
                }
                ByteArrayOutputStream body = new ByteArrayOutputStream();
                number(body, 1);
                field(body, subscription);
                body.write(1);
                write(0x82, body.toByteArray());
                // A resumed persistent session can deliver a PUBLISH before SUBACK.
                while (!closed.get()) {
                    int type = input.readUnsignedByte();
                    byte[] data = readBody(input);
                    if (type == 0x90 && !ready) {
                        if (data.length != 3 || id(data) != 1 || data[2] != 1) {
                            fail("MQTT needs subscribe permission at QoS 1");
                            return;
                        }
                        tls.setSoTimeout(0);
                        ready = true;
                        schedule(keepAlive * 800L);
                        events.ready();
                    } else if (type == 0x40 && data.length == 2) {
                        Pending p = pending;
                        if (p != null && id(data) == p.id) {
                            p.accepted = true;
                            p.done.countDown();
                        }
                    } else if (type == 0xd0 && data.length == 0) {
                        pong();
                    } else if ((type & 0xf0) == 0x30) {
                        incoming(type, data);
                    } else throw new IOException("Unexpected MQTT packet");
                }
            }
        } catch (SSLException e) {
            fail("MQTT TLS error; check certificate, host and clock");
        } catch (UnknownHostException e) {
            fail("MQTT host lookup failed");
        } catch (Exception e) {
            fail("MQTT connection interrupted; check network and port");
        } finally { close(); }
    }

    private void incoming(int type, byte[] data) throws IOException {
        int qos = (type >> 1) & 3;
        if (qos > 1) throw new IOException("QoS");
        DataInputStream in = new DataInputStream(new ByteArrayInputStream(data));
        int size = in.readUnsignedShort();
        if (size > in.available()) throw new IOException("Topic");
        byte[] name = new byte[size];
        in.readFully(name);
        int packetId = qos == 1 ? in.readUnsignedShort() : 0;
        if (qos == 1 && packetId == 0) throw new IOException("Packet ID");
        // Ignore retained commands, including broker state left by a previous session.
        if ((type & 1) == 0 && subscription.equals(new String(name, StandardCharsets.UTF_8))
                && in.available() > 0 && in.available() <= 1800) {
            String payload = new String(data, data.length - in.available(), in.available(), StandardCharsets.US_ASCII);
            if (!events.received(payload)) throw new IOException("Delivery unavailable");
        }
        if (qos == 1) write(0x40, new byte[] {(byte)(packetId >> 8), (byte)packetId});
    }

    // Called on the existing outbox executor. A completed write alone never clears a row.
    private final Object publishLock = new Object();
    boolean publish(String topic, String encrypted) {
        synchronized (publishLock) { return publishOnce(topic, encrypted); }
    }

    private boolean publishOnce(String topic, String encrypted) {
        if (!isReady() || encrypted.isEmpty() || encrypted.length() > 1800) return false;
        sequence = sequence == 65535 ? 2 : sequence + 1;
        Pending p = new Pending(sequence);
        pending = p;
        try {
            ByteArrayOutputStream b = new ByteArrayOutputStream();
            field(b, topic);
            number(b, sequence);
            byte[] bytes = encrypted.getBytes(StandardCharsets.US_ASCII);
            b.write(bytes, 0, bytes.length);
            write(0x32, b.toByteArray());
            if (p.done.await(TIMEOUT, TimeUnit.MILLISECONDS) && p.accepted) return true;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } catch (IOException ignored) {
            // The same encrypted row will be retried after reconnect.
        } finally { pending = null; }
        fail("MQTT publish unconfirmed");
        return false;
    }

    private static long now() { return System.nanoTime() / 1000000L; }
    private synchronized void pong() {
        if (!pingOutstanding) return;
        pingOutstanding = false;
        if (timer != null) timer.cancel(false);
        schedule(keepAlive * 800L);
    }
    private void schedule(long ms) {
        if (!closed.get()) timer = TIMER.schedule(this::heartbeat, Math.max(1L, ms), TimeUnit.MILLISECONDS);
    }
    private synchronized void heartbeat() {
        if (!isReady()) return;
        if (pingOutstanding) { fail("MQTT keepalive timed out"); return; }
        long remaining = keepAlive * 800L - (now() - lastWrite);
        if (remaining > 0) { schedule(remaining); return; }
        try {
            pingOutstanding = true;
            write(0xc0, new byte[0]);
            PINGS.incrementAndGet();
            schedule(TIMEOUT);
        } catch (IOException e) { fail("MQTT connection interrupted"); }
    }

    private void write(int type, byte[] body) throws IOException {
        synchronized (writeLock) {
            if (closed.get()) throw new EOFException();
            ByteArrayOutputStream packet = new ByteArrayOutputStream();
            packet.write(type);
            int n = body.length;
            do {
                int digit = n % 128;
                n /= 128;
                packet.write(n == 0 ? digit : digit | 128);
            } while (n > 0);
            packet.write(body, 0, body.length);
            ScheduledFuture<?> watchdog = TIMER.schedule(() -> fail("MQTT write timed out"), TIMEOUT, TimeUnit.MILLISECONDS);
            try {
                output.write(packet.toByteArray());
                output.flush();
                lastWrite = now();
            } finally { watchdog.cancel(false); }
        }
    }

    void close() { fail(null); }
    private void fail(String reason) {
        if (!closed.compareAndSet(false, true)) return;
        ready = false;
        ScheduledFuture<?> task = timer;
        if (task != null) task.cancel(false);
        Pending p = pending;
        if (p != null) p.done.countDown();
        Socket tcp = raw;
        if (tcp != null) TIMER.execute(() -> { try { tcp.close(); } catch (IOException ignored) {} });
        if (reason != null) events.failed(reason);
    }

    static byte[] readBody(DataInputStream input) throws IOException {
        int length = 0;
        for (int shift = 0; shift <= 7; shift += 7) {
            int b = input.readUnsignedByte();
            length |= (b & 127) << shift;
            if ((b & 128) == 0 && length <= 2048) {
                byte[] data = new byte[length];
                input.readFully(data);
                return data;
            }
        }
        throw new IOException("Oversized MQTT packet");
    }

    static byte[] connectBody(String clientId, String user, String password, int keepAlive) {
        ByteArrayOutputStream b = new ByteArrayOutputStream();
        field(b, "MQTT");
        b.write(4);
        b.write(0xc0); // username + password, persistent session, no will
        number(b, keepAlive);
        field(b, clientId);
        field(b, user);
        field(b, password);
        return b.toByteArray();
    }
    private static void field(ByteArrayOutputStream b, String value) {
        byte[] bytes = value.getBytes(StandardCharsets.UTF_8);
        if (bytes.length > 1024) throw new IllegalArgumentException("MQTT field size");
        number(b, bytes.length);
        b.write(bytes, 0, bytes.length);
    }
    private static int id(byte[] bytes) { return ((bytes[0] & 255) << 8) | (bytes[1] & 255); }
    private static void number(ByteArrayOutputStream b, int n) { b.write(n >> 8); b.write(n); }
}
