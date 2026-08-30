package org.webshell.ssh;

import java.net.InetAddress;
import java.net.UnknownHostException;

/** CIDR 匹配（IPv4/IPv6 均按字节前缀比较） */
public final class IpCidr {

    private final byte[] network;
    private final int prefixBits;
    private final String raw;

    private IpCidr(byte[] network, int prefixBits, String raw) {
        this.network = network;
        this.prefixBits = prefixBits;
        this.raw = raw;
    }

    public static IpCidr parse(String cidr) {
        String[] parts = cidr.split("/", 2);
        try {
            byte[] addr = InetAddress.getByName(parts[0].trim()).getAddress();
            int bits = parts.length > 1 ? Integer.parseInt(parts[1].trim()) : addr.length * 8;
            if (bits < 0 || bits > addr.length * 8) throw new IllegalArgumentException("前缀长度非法");
            return new IpCidr(mask(addr, bits), bits, cidr);
        } catch (UnknownHostException | NumberFormatException e) {
            throw new IllegalArgumentException("非法 CIDR: " + cidr);
        }
    }

    private static byte[] mask(byte[] addr, int bits) {
        byte[] out = addr.clone();
        int fullBytes = bits / 8;
        int remBits = bits % 8;
        for (int i = fullBytes + (remBits > 0 ? 1 : 0); i < out.length; i++) out[i] = 0;
        if (remBits > 0) out[fullBytes] = (byte) (out[fullBytes] & (0xFF << (8 - remBits)));
        return out;
    }

    public boolean matches(InetAddress address) {
        byte[] a = address.getAddress();
        if (a.length != network.length) return false;
        byte[] masked = mask(a, prefixBits);
        return java.util.Arrays.equals(masked, network);
    }

    @Override
    public String toString() { return raw; }
}
