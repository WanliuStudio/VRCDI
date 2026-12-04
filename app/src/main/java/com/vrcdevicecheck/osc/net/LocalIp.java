package com.vrcdevicecheck.osc.net;

import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.NetworkInterface;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Enumeration;
import java.util.List;

/** 本机局域网地址：界面上的「本机 IP」和扫描都从这里取，避免两套逻辑不一致。 */
public final class LocalIp {

    private LocalIp() {
    }

    /** 优先 wlan / eth 接口的 site-local IPv4；取不到返回 null */
    public static InetAddress primary() {
        InetAddress fallback = null;
        try {
            Enumeration<NetworkInterface> interfaces = NetworkInterface.getNetworkInterfaces();
            if (interfaces == null) return null;
            while (interfaces.hasMoreElements()) {
                NetworkInterface nif = interfaces.nextElement();
                if (!nif.isUp() || nif.isLoopback()) continue;
                String name = nif.getName() == null ? ""
                        : nif.getName().toLowerCase(java.util.Locale.US);
                Enumeration<InetAddress> addresses = nif.getInetAddresses();
                while (addresses.hasMoreElements()) {
                    InetAddress address = addresses.nextElement();
                    if (!(address instanceof Inet4Address)) continue;
                    if (!address.isSiteLocalAddress()) continue;
                    if (name.startsWith("wlan") || name.startsWith("eth")) return address;
                    if (fallback == null) fallback = address;
                }
            }
        } catch (Throwable ignored) {
            // 取不到就返回 null
        }
        return fallback;
    }

    /** 本机所有 site-local IPv4，去重后返回 */
    public static List<String> all() {
        List<String> result = new ArrayList<>();
        try {
            Enumeration<NetworkInterface> interfaces = NetworkInterface.getNetworkInterfaces();
            while (interfaces != null && interfaces.hasMoreElements()) {
                NetworkInterface nif = interfaces.nextElement();
                if (!nif.isUp() || nif.isLoopback()) continue;
                Enumeration<InetAddress> addresses = nif.getInetAddresses();
                while (addresses.hasMoreElements()) {
                    InetAddress address = addresses.nextElement();
                    if (!(address instanceof Inet4Address)) continue;
                    if (!address.isSiteLocalAddress()) continue;
                    String host = address.getHostAddress();
                    if (host != null && !result.contains(host)) result.add(host);
                }
            }
        } catch (Throwable ignored) {
            // 忽略
        }
        Collections.sort(result);
        return result;
    }
}
