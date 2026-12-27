#pragma once

#include <ifaddrs.h>
#include <net/if.h>
#include <netinet/in.h>
#include <sys/ioctl.h>
#include <sys/socket.h>
#include <unistd.h>

#include <cstring>
#include <string>
#include <vector>

#include "../../../src/server/shared/Networking/SupervisedListenerProtocol.h"

// The game ports listen on one address: this device only, or, if the owner
// chose so, one private address this device has in a local network right now.
namespace companion_lan {

struct Interface {
    std::string name;
    in_addr_t address = 0;
    unsigned int flags = 0;
};

// Wi-Fi, hotspot, cable and USB or Bluetooth sharing. Mobile data and VPN
// interfaces can have private addresses as well, but lead somewhere else.
inline bool local_network_name(const std::string& name)
{
    static const char* const kKnown[] = {
        "wlan", "swlan", "softap", "ap", "wifi", "eth", "rndis", "usb", "ncm",
        "bt-pan", "bnep"
    };
    for (const char* known : kKnown) {
        size_t length = std::strlen(known);
        if (name.compare(0, length, known) == 0 &&
            name.find_first_not_of("0123456789_", length) == std::string::npos)
            return true;
    }
    return false;
}

// Empty if the address may be used, else the reason.
inline std::string judge(const std::vector<Interface>& interfaces,
                         in_addr_t address)
{
    const Interface* found = nullptr;
    for (const Interface& item : interfaces) {
        if (item.address != address)
            continue;
        if (found)
            return "LAN_ADDRESS_AMBIGUOUS";
        found = &item;
    }
    if (!found)
        return "LAN_ADDRESS_MISSING";
    if (!(found->flags & IFF_UP) ||
        (found->flags & (IFF_LOOPBACK | IFF_POINTOPOINT)) ||
        !local_network_name(found->name))
        return "LAN_INTERFACE_REFUSED";
    return "";
}

// Apps may get the list below without flags; then the interface is asked. It
// is refused if that does not tell them either.
inline unsigned int interface_flags(const std::string& name,
                                    unsigned int listed)
{
    ifreq request {};
    if (listed != 0 || name.size() >= sizeof(request.ifr_name))
        return listed;
    std::memcpy(request.ifr_name, name.c_str(), name.size() + 1);
    int fd = ::socket(AF_INET, SOCK_DGRAM | SOCK_CLOEXEC, 0);
    if (fd < 0)
        return 0;
    bool known = ::ioctl(fd, SIOCGIFFLAGS, &request) == 0;
    ::close(fd);
    return known ? static_cast<unsigned short>(request.ifr_flags) : 0;
}

inline std::string check_address(const std::string& text)
{
    in_addr address {};
    if (!loa_listener::ParseListenerAddress(text, address))
        return "LAN_ADDRESS_INVALID";
    if ((ntohl(address.s_addr) >> 24) == 127)
        return "";
    ifaddrs* list = nullptr;
    if (::getifaddrs(&list) != 0)
        return "LAN_INTERFACES_UNREADABLE";
    std::vector<Interface> interfaces;
    for (ifaddrs* item = list; item; item = item->ifa_next) {
        if (!item->ifa_addr || !item->ifa_name ||
            item->ifa_addr->sa_family != AF_INET)
            continue;
        interfaces.push_back({
            item->ifa_name,
            reinterpret_cast<const sockaddr_in*>(item->ifa_addr)->sin_addr.s_addr,
            interface_flags(item->ifa_name, item->ifa_flags)});
    }
    ::freeifaddrs(list);
    return judge(interfaces, address.s_addr);
}

} // namespace companion_lan
