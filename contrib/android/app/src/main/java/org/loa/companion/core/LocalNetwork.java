package org.loa.companion.core;

import java.io.IOException;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.NetworkInterface;
import java.net.SocketException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Enumeration;
import java.util.List;

/**
 * The addresses at which others in the same local network reach this phone.
 * The helpers check the same again before the server starts, see
 * companion_lan.hpp; this side is for choosing and for telling why not.
 */
public final class LocalNetwork {
    /** This device only. */
    public static final String THIS_DEVICE = "127.0.0.1";

    /** One IPv4 address of one network interface. */
    public static final class Found {
        public final String address;
        final String name;
        final boolean usable;

        public Found(String address, String name, boolean usable) {
            this.address = address;
            this.name = name;
            this.usable = usable;
        }

        /** What the owner knows it as. */
        public String label() {
            switch (stem(name)) {
                case "wlan": case "wifi": return "Wi-Fi";
                case "swlan": case "softap": case "ap": return "hotspot";
                case "bt-pan": case "bnep": return "Bluetooth";
                case "eth": return "network cable";
                default: return "USB";
            }
        }
    }

    /**
     * Wi-Fi, hotspot, cable, USB and Bluetooth sharing. Mobile data and VPN
     * can have private addresses as well, but lead somewhere else.
     */
    private static final String[] NAMES = {
        "wlan", "swlan", "softap", "ap", "wifi", "eth", "rndis", "usb", "ncm",
        "bt-pan", "bnep"
    };

    private LocalNetwork() {
    }

    /** The name without its number, or empty if it is none of the known. */
    static String stem(String name) {
        for (String known : NAMES) {
            if (name.startsWith(known) &&
                    name.substring(known.length()).matches("[0-9_]*")) {
                return known;
            }
        }
        return "";
    }

    /** This device or an address of a private network, as it is spelled. */
    public static boolean allowed(String address) {
        return THIS_DEVICE.equals(address) || problem(address).isEmpty();
    }

    /** Why it cannot be an address in a local network, or empty. */
    public static String problem(String text) {
        String[] parts = text == null ? new String[0] : text.split("\\.", -1);
        int[] numbers = new int[4];
        boolean numeric = parts.length == 4;
        for (int i = 0; numeric && i < 4; i++) {
            numeric = parts[i].matches("0|[1-9][0-9]{0,2}") &&
                    Integer.parseInt(parts[i]) < 256;
            numbers[i] = numeric ? Integer.parseInt(parts[i]) : 0;
        }
        if (!numeric) {
            return "Write the address as four numbers from 0 to 255 with " +
                    "dots, like 192.168.1.20.";
        }
        if (numbers[0] == 127) {
            return "This address means the device itself. Choose \"This " +
                    "device only\" for that.";
        }
        if (numbers[0] == 10 || (numbers[0] == 192 && numbers[1] == 168) ||
                (numbers[0] == 172 && numbers[1] >= 16 && numbers[1] < 32)) {
            return "";
        }
        return "Only addresses of a private network are possible: 10.x.x.x, " +
                "172.16.x.x to 172.31.x.x or 192.168.x.x. The server is not " +
                "offered on the internet.";
    }

    /** All IPv4 addresses this phone has at the moment. */
    public static List<Found> read() throws IOException {
        List<Found> found = new ArrayList<>();
        try {
            Enumeration<NetworkInterface> all =
                    NetworkInterface.getNetworkInterfaces();
            while (all != null && all.hasMoreElements()) {
                NetworkInterface item = all.nextElement();
                boolean usable = item.isUp() && !item.isLoopback() &&
                        !item.isPointToPoint() &&
                        !stem(item.getName()).isEmpty();
                for (InetAddress address : Collections.list(
                        item.getInetAddresses())) {
                    if (address instanceof Inet4Address) {
                        found.add(new Found(address.getHostAddress(),
                                item.getName(), usable));
                    }
                }
            }
        } catch (SocketException exc) {
            throw new IOException("LAN_INTERFACES_UNREADABLE", exc);
        }
        return found;
    }

    /** Those that others can use to reach this phone. */
    public static List<Found> choices(List<Found> all) {
        List<Found> choices = new ArrayList<>();
        for (Found one : all) {
            if (one.usable && problem(one.address).isEmpty() &&
                    refusal(all, one.address).isEmpty()) {
                choices.add(one);
            }
        }
        return choices;
    }

    /** Why the server cannot be offered at this address now, or empty. */
    public static String refusal(List<Found> all, String address) {
        if (THIS_DEVICE.equals(address)) {
            return "";
        }
        Found match = null;
        for (Found one : all) {
            if (one.address.equals(address)) {
                if (match != null) {
                    return "LAN_ADDRESS_AMBIGUOUS";
                }
                match = one;
            }
        }
        if (match == null) {
            return "LAN_ADDRESS_MISSING";
        }
        return match.usable ? "" : "LAN_INTERFACE_REFUSED";
    }
}
