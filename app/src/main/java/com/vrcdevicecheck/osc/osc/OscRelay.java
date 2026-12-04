package com.vrcdevicecheck.osc.osc;

import android.content.Context;

import com.vrcdevicecheck.osc.R;
import com.vrcdevicecheck.osc.util.LocaleHelper;

import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.SocketAddress;
import java.util.concurrent.atomic.AtomicLong;

/**
 * 「允许其他 OSC 软件发送」的接收端。
 *
 * 逻辑参照 VOR（VRChat OSC Router）的 route_main：
 *   1. 绑定一个本地 UDP 端口（默认 9001），任何外部 OSC 软件把包发到这里；
 *   2. 收到一个包就原样转发给配置的目标（VRChat 的 IP:9000），不改内容、不重新编码；
 *   3. 目标不通过时直接丢弃，不缓存历史包，避免把旧数据灌进 VRChat。
 *
 * 与 VOR 的差异：VOR 是多应用多端口广播路由，这里只需要一条上行链路，
 * 所以用单个接收线程 + 单个发送 socket，收到即转发。
 *
 * 注意：一个 DatagramSocket 不能同时接收和发送，所以接收与发送各用一个 socket。
 */
public final class OscRelay {

    /** 默认接收端口；VRChat 自己占 9000，转发端用 9001 就不会冲突 */
    public static final int DEFAULT_PORT = 9001;
    /** 单个 UDP 包最大 64KB，实际 OSC 很少超过 1500 */
    private static final int BUFFER_SIZE = 65535;

    public interface Listener {
        void onRelayEvent(boolean ok, String detail);
    }

    private static volatile OscRelay instance;

    private Thread worker;
    private DatagramSocket listenSocket;
    private DatagramSocket sendSocket;
    private volatile boolean running;
    private int boundPort;
    private final AtomicLong received = new AtomicLong();
    private final AtomicLong forwarded = new AtomicLong();

    private OscRelay() {
    }

    public static synchronized OscRelay get() {
        if (instance == null) instance = new OscRelay();
        return instance;
    }

    public boolean isRunning() {
        return running;
    }

    public int getBoundPort() {
        return boundPort;
    }

    public long getReceivedCount() {
        return received.get();
    }

    public long getForwardedCount() {
        return forwarded.get();
    }

    /**
     * 开始监听。两个端口任一非法、或绑定失败都会返回 false，caller 负责提示。
     *
     * @param listenPort 本机接收端口（其他 OSC 软件发到这里）
     * @param targetIp   转发目标（VRChat 所在设备）
     * @param targetPort 转发目标端口（VRChat 的 OSC 输入端口，默认 9000）
     */
    public synchronized boolean start(Context context, int listenPort, String targetIp,
                                      int targetPort, final Listener listener) {
        stop();
        if (listenPort < 1024 || listenPort > 65535) {
            notify(listener, false, LocaleHelper.str(context, R.string.relay_err_bad_port, listenPort));
            return false;
        }
        if (targetIp == null || targetIp.trim().isEmpty()) {
            notify(listener, false, LocaleHelper.str(context, R.string.relay_err_no_target));
            return false;
        }
        final InetAddress target;
        try {
            target = InetAddress.getByName(targetIp.trim());
        } catch (Throwable t) {
            notify(listener, false, LocaleHelper.str(context, R.string.relay_err_bad_target,
                    targetIp));
            return false;
        }
        try {
            listenSocket = new DatagramSocket(null);
            listenSocket.setReuseAddress(true);
            listenSocket.bind(new InetSocketAddress(listenPort));
            listenSocket.setSoTimeout(1000);
            sendSocket = new DatagramSocket();
        } catch (Throwable t) {
            closeQuietly();
            notify(listener, false, LocaleHelper.str(context, R.string.relay_err_bind,
                    listenPort, safeMessage(t)));
            return false;
        }

        boundPort = listenPort;
        running = true;
        final SocketAddress destination = new InetSocketAddress(target, targetPort);
        worker = new Thread(new Runnable() {
            @Override
            public void run() {
                relayLoop(destination, targetPort, listener);
            }
        }, "vrcdi-osc-relay");
        worker.setPriority(Thread.NORM_PRIORITY - 1);
        worker.start();
        notify(listener, true, LocaleHelper.str(context, R.string.relay_started, listenPort));
        return true;
    }

    private void relayLoop(SocketAddress destination, int targetPort, Listener listener) {
        byte[] buffer = new byte[BUFFER_SIZE];
        while (running) {
            try {
                DatagramPacket packet = new DatagramPacket(buffer, buffer.length);
                listenSocket.receive(packet);
                if (packet.getLength() <= 0) continue;
                received.incrementAndGet();

                // 原样转发：不解析、不重新编码，保持字节完全一致
                DatagramPacket out = new DatagramPacket(
                        packet.getData(), packet.getOffset(), packet.getLength(), destination);
                sendSocket.send(out);
                forwarded.incrementAndGet();
            } catch (java.net.SocketTimeoutException e) {
                // 正常：只是 1 秒内没有包，回去检查 running
            } catch (Throwable t) {
                if (!running) break;
                notify(listener, false, LocaleHelper.str(null, R.string.relay_err_forward,
                        targetPort, safeMessage(t)));
                // 发送失败不退出循环，等下一个包
            }
        }
    }

    public synchronized void stop() {
        running = false;
        if (worker != null) {
            worker.interrupt();
            worker = null;
        }
        closeQuietly();
        boundPort = 0;
    }

    private void closeQuietly() {
        try {
            if (listenSocket != null) listenSocket.close();
        } catch (Throwable ignored) {
            // 忽略
        }
        try {
            if (sendSocket != null) sendSocket.close();
        } catch (Throwable ignored) {
            // 忽略
        }
        listenSocket = null;
        sendSocket = null;
    }

    private static void notify(Listener listener, boolean ok, String detail) {
        if (listener == null) return;
        try {
            listener.onRelayEvent(ok, detail);
        } catch (Throwable ignored) {
            // 回调异常不影响转发
        }
    }

    private static String safeMessage(Throwable t) {
        String message = t == null ? null : t.getMessage();
        return message == null || message.isEmpty()
                ? (t == null ? "" : t.getClass().getSimpleName()) : message;
    }
}
