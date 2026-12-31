package com.phonelink.app.sync;

import java.net.Inet4Address;
import java.net.InetAddress;

/** The server only answers phones on a local network, hotspot or Tailscale. Anything from the public internet is refused. */
public final class NetCheck {
    private NetCheck() {}

    public static boolean isPrivatePeer(String remote) {
        if (remote == null) return false;
        String s = remote.trim();
        if (s.startsWith("/")) s = s.substring(1);
        int pct = s.indexOf('%');
        if (pct >= 0) s = s.substring(0, pct);
        // literal addresses only (never let getByName do a DNS lookup)
        boolean v4 = s.matches("\\d{1,3}(\\.\\d{1,3}){3}");
        boolean v6 = s.indexOf(':') >= 0 && s.matches("[0-9a-fA-F:.]+");
        if (!v4 && !v6) return false;
        try {
            InetAddress a = InetAddress.getByName(s);
            if (a.isLoopbackAddress() || a.isLinkLocalAddress() || a.isSiteLocalAddress()) return true;
            byte[] b = a.getAddress();
            if (a instanceof Inet4Address) {
                int b0 = b[0] & 0xff, b1 = b[1] & 0xff;
                return b0 == 100 && b1 >= 64 && b1 <= 127;       // 100.64.0.0/10: Tailscale / carrier-grade NAT
            }
            return (b[0] & 0xfe) == 0xfc;                        // fc00::/7: unique local (Tailscale IPv6)
        } catch (Exception e) {
            return false;
        }
    }
}
