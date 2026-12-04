package com.vrcdevicecheck.osc.net;

import android.content.Context;
import android.net.nsd.NsdManager;
import android.net.nsd.NsdServiceInfo;

import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

/**
 * 局域网扫描：找「开着 OSC 的 VRChat 电脑」，全部并发执行，尽量快。
 *
 * 三条路同时跑，谁先有结果就先显示（三条都是「正向证据」，不会误报）：
 *   1. 原始 mDNS PTR 查询 "_oscjson._tcp.local"：只看应答包的来源 IP。
 *      VRChat 只绑本机时广播里写 127.0.0.1，但应答仍从电脑的局域网地址发出；
 *   2. NsdManager 解析到的局域网地址（再做一次 TCP 确认）；
 *   3. 整个 /24 网段 TCP 9000 探测：VRChat 开了 OSC 会在 9000 提供 OSCQuery HTTP。
 *
 * 优化点（相比旧实现）：
 *   - 三条路径并行，不再串行等待；
 *   - mDNS 收到一个应答立即回调，不必等到超时；
 *   - TCP 探测线程数 32 → 64，超时 320ms，整段扫完通常 1 秒级；
 *   - 有结果就通过 callback 立刻回传，界面不用等全部结束。
 */
public final class LanScanner {

    /** VRChat OSCQuery HTTP 端口 */
    public static final int OSC_PORT = 9000;

    private static final int TCP_TIMEOUT_MS = 300;
    private static final int THREADS = 64;
    /** mDNS 最长等待；收到应答会提前结束 */
    private static final long MDNS_BUDGET_MS = 1500L;
    /** 整体上限，防止极端网络下一直不返回 */
    private static final long TOTAL_BUDGET_MS = 6000L;

    public interface Listener {
        void onProgress(int done, int total);
    }

    /** 每发现一台就回调一次，参数是当前全部结果 */
    public interface FoundCallback {
        void onFound(List<String> hosts);
    }

    private LanScanner() {
    }

    /** 同步扫描（兼容旧调用），返回去重排序后的结果 */
    public static List<String> scan(Context context, Listener listener) {
        return scan(context, listener, null);
    }

    /**
     * 同步扫描，但每发现一个新主机就调用一次 callback。
     * 必须在子线程调用。
     */
    public static List<String> scan(Context context, Listener listener, FoundCallback callback) {
        final long startedAt = System.currentTimeMillis();
        final Set<String> found = Collections.synchronizedSet(new LinkedHashSet<String>());
        InetAddress local = LocalIp.primary();
        final String selfIp = local == null ? null : local.getHostAddress();

        final FoundCallback emit = new FoundCallback() {
            @Override
            public void onFound(List<String> hosts) {
                if (callback == null) return;
                List<String> snapshot;
                synchronized (found) {
                    snapshot = new ArrayList<>(found);
                }
                callback.onFound(snapshot);
            }
        };

        Set<String> before = new LinkedHashSet<>();
        synchronized (found) {
            before.addAll(found);
        }

        final List<Thread> threads = new ArrayList<>();

        // 1) 原始 mDNS（收到应答提前结束）
        threads.add(new Thread(new Runnable() {
            @Override
            public void run() {
                for (String ip : mdnsAskOscQuery(selfIp)) {
                    if (add(found, ip)) {
                        emit.onFound(null);
                    }
                }
            }
        }, "lan-mdns"));

        // 2) NsdManager 补充
        if (context != null) {
            threads.add(new Thread(new Runnable() {
                @Override
                public void run() {
                    for (String ip : discoverOscQuery(context, selfIp)) {
                        if (add(found, ip)) {
                            emit.onFound(null);
                        }
                    }
                }
            }, "lan-nsd"));
        }

        // 3) 全段 TCP 探测
        if (local != null) {
            threads.add(new Thread(new Runnable() {
                @Override
                public void run() {
                    byte[] raw = local.getAddress();
                    String prefix = (raw[0] & 0xFF) + "." + (raw[1] & 0xFF) + "."
                            + (raw[2] & 0xFF) + ".";
                    List<String> targets = new ArrayList<>(254);
                    for (int i = 1; i <= 254; i++) {
                        String ip = prefix + i;
                        if (ip.equals(selfIp)) continue;
                        targets.add(ip);
                    }
                    tcpSweep(targets, found, emit);
                }
            }, "lan-tcp"));
        }

        for (Thread thread : threads) thread.start();
        for (Thread thread : threads) {
            long left = TOTAL_BUDGET_MS - (System.currentTimeMillis() - startedAt);
            try {
                thread.join(Math.max(200L, left));
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                break;
            }
        }

        List<String> result;
        synchronized (found) {
            result = new ArrayList<>(found);
        }
        Collections.sort(result, new Comparator<String>() {
            @Override
            public int compare(String a, String b) {
                return lastOctet(a) - lastOctet(b);
            }
        });
        return result;
    }

    private static boolean add(Set<String> set, String ip) {
        if (ip == null || ip.isEmpty()) return false;
        return set.add(ip);
    }

    /**
     * 直接发一条 mDNS PTR 查询 "_oscjson._tcp.local"，把应答包的来源地址当作候选。
     * 一旦收到第一个应答，再等 200ms 收集同批响应就结束。
     */
    private static List<String> mdnsAskOscQuery(String selfIp) {
        List<String> hosts = new ArrayList<>();
        DatagramSocket socket = null;
        try {
            socket = new DatagramSocket();
            socket.setSoTimeout(200);
            byte[] query = buildOscQueryPacket();
            InetAddress group = InetAddress.getByName("224.0.0.251");
            DatagramPacket request = new DatagramPacket(query, query.length, group, 5353);

            long deadline = System.currentTimeMillis() + MDNS_BUDGET_MS;
            long idleDeadline = 0;
            byte[] buffer = new byte[1500];
            int sent = 0;
            long nextSend = 0;
            while (System.currentTimeMillis() < deadline) {
                long now = System.currentTimeMillis();
                if (idleDeadline > 0 && now >= idleDeadline) break;
                if (sent < 2 && now >= nextSend) {
                    socket.send(request);
                    sent++;
                    nextSend = now + 500;
                }
                try {
                    DatagramPacket reply = new DatagramPacket(buffer, buffer.length);
                    socket.receive(reply);
                    String text = new String(reply.getData(), 0, reply.getLength(), "ISO-8859-1");
                    if (!text.toLowerCase(java.util.Locale.US).contains("_oscjson")) continue;
                    InetAddress source = reply.getAddress();
                    if (source == null) continue;
                    if (!(source instanceof Inet4Address)) continue;
                    if (source.isLoopbackAddress() || source.isLinkLocalAddress()) continue;
                    if (!source.isSiteLocalAddress()) continue;
                    String ip = source.getHostAddress();
                    if (selfIp != null && selfIp.equals(ip)) continue;
                    if (!hosts.contains(ip)) hosts.add(ip);
                    // 收到应答后再收集 300ms 就收工
                    if (idleDeadline == 0) idleDeadline = System.currentTimeMillis() + 300L;
                } catch (java.net.SocketTimeoutException e) {
                    // 没收到就继续
                }
            }
        } catch (Throwable ignored) {
            // 某些设备不允许 multicast 发送，忽略
        } finally {
            if (socket != null) {
                try {
                    socket.close();
                } catch (Throwable ignored) {
                    // 忽略
                }
            }
        }
        return hosts;
    }

    /** 构造 mDNS 查询：PTR "_oscjson._tcp.local"（QU 位，要求单播应答） */
    private static byte[] buildOscQueryPacket() {
        java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream();
        out.write(0);
        out.write(0);          // ID = 0
        out.write(0);
        out.write(0);          // flags = 0
        out.write(0);
        out.write(1);          // QDCOUNT = 1
        out.write(0);
        out.write(0);          // ANCOUNT
        out.write(0);
        out.write(0);          // NSCOUNT
        out.write(0);
        out.write(0);          // ARCOUNT
        writeDnsLabel(out, "_oscjson");
        writeDnsLabel(out, "_tcp");
        writeDnsLabel(out, "local");
        out.write(0);          // 名称结束
        out.write(0);
        out.write(12);         // QTYPE = PTR
        out.write(0x80);
        out.write(0x01);       // QCLASS = IN | 单播应答
        return out.toByteArray();
    }

    private static void writeDnsLabel(java.io.ByteArrayOutputStream out, String label) {
        out.write(label.length());
        for (int i = 0; i < label.length(); i++) {
            out.write(label.charAt(i));
        }
    }

    /** 通过 NsdManager 解析 _oscjson._tcp 服务；只接受局域网地址并做 TCP 确认 */
    private static List<String> discoverOscQuery(Context context, final String selfIp) {
        final List<String> hosts = Collections.synchronizedList(new ArrayList<String>());
        final NsdManager nsd = (NsdManager) context.getSystemService(Context.NSD_SERVICE);
        if (nsd == null) return hosts;

        final NsdManager.DiscoveryListener listener = new NsdManager.DiscoveryListener() {
            @Override
            public void onDiscoveryStarted(String serviceType) {
                // 忽略
            }

            @Override
            public void onServiceFound(final NsdServiceInfo serviceInfo) {
                try {
                    nsd.resolveService(serviceInfo, new NsdManager.ResolveListener() {
                        @Override
                        public void onResolveFailed(NsdServiceInfo info, int errorCode) {
                            // 解析失败就算了
                        }

                        @Override
                        public void onServiceResolved(NsdServiceInfo info) {
                            InetAddress address = info.getHost();
                            if (address == null) return;
                            if (address.isLoopbackAddress()) return;
                            if (address.isLinkLocalAddress()) return;
                            if (!address.isSiteLocalAddress()) return;

                            int port = info.getPort();
                            if (port <= 0) port = OSC_PORT;
                            String ip = address.getHostAddress();
                            if (selfIp != null && selfIp.equals(ip)) return;
                            if (tcpProbe(ip, port) && !hosts.contains(ip)) hosts.add(ip);
                        }
                    });
                } catch (Throwable ignored) {
                    // 某些设备并发 resolve 会抛异常，忽略即可
                }
            }

            @Override
            public void onServiceLost(NsdServiceInfo serviceInfo) {
                // 忽略
            }

            @Override
            public void onDiscoveryStopped(String serviceType) {
                // 忽略
            }

            @Override
            public void onStartDiscoveryFailed(String serviceType, int errorCode) {
                // 忽略
            }

            @Override
            public void onStopDiscoveryFailed(String serviceType, int errorCode) {
                // 忽略
            }
        };

        try {
            nsd.discoverServices("_oscjson._tcp", NsdManager.PROTOCOL_DNS_SD, listener);
        } catch (Throwable t) {
            return hosts;
        }
        try {
            Thread.sleep(MDNS_BUDGET_MS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        try {
            nsd.stopServiceDiscovery(listener);
        } catch (Throwable ignored) {
            // 忽略
        }
        return hosts;
    }

    /** 并发 TCP 探测 9000，命中的地址立即加入集合并回调 */
    private static void tcpSweep(List<String> targets, final Set<String> found,
                                 final FoundCallback emit) {
        final AtomicInteger done = new AtomicInteger();
        final int total = targets.size();
        final CountDownLatch latch = new CountDownLatch(total);
        final AtomicLong lastEmit = new AtomicLong(0);

        ExecutorService pool = Executors.newFixedThreadPool(THREADS);
        try {
            for (final String ip : targets) {
                pool.execute(new Runnable() {
                    @Override
                    public void run() {
                        try {
                            if (tcpProbe(ip, OSC_PORT)) {
                                if (add(found, ip)) {
                                    long now = System.currentTimeMillis();
                                    // 合并短时间内的多次回调，避免界面抖动
                                    if (now - lastEmit.get() > 120L) {
                                        lastEmit.set(now);
                                        emit.onFound(null);
                                    }
                                }
                            }
                        } finally {
                            done.incrementAndGet();
                            latch.countDown();
                        }
                    }
                });
            }
            try {
                latch.await(4, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        } finally {
            pool.shutdownNow();
        }
        emit.onFound(null);
    }

    private static boolean tcpProbe(String ip) {
        return tcpProbe(ip, OSC_PORT);
    }

    private static boolean tcpProbe(String ip, int port) {
        Socket socket = null;
        try {
            socket = new Socket();
            socket.connect(new InetSocketAddress(ip, port), TCP_TIMEOUT_MS);
            return true;
        } catch (Throwable t) {
            return false;
        } finally {
            if (socket != null) {
                try {
                    socket.close();
                } catch (Throwable ignored) {
                    // 忽略
                }
            }
        }
    }

    private static int lastOctet(String ip) {
        int index = ip.lastIndexOf('.');
        if (index < 0) return 0;
        try {
            return Integer.parseInt(ip.substring(index + 1));
        } catch (NumberFormatException e) {
            return 0;
        }
    }
}
