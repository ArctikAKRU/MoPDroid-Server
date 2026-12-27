// The server's own choice of the address a client gets for the world.
// Arguments: the address in the realm list, then the addresses of clients.
#include "Realm.h"
#include <boost/asio/ip/tcp.hpp>
#include <iostream>

int main(int argc, char** argv)
{
    using boost::asio::ip::address;
    using boost::asio::ip::make_address;
    Realm realm;
    realm.ExternalAddress.reset(new address(make_address(argv[1])));
    realm.LocalAddress.reset(new address(make_address(argv[1])));
    realm.LocalSubnetMask.reset(new address(make_address("255.255.255.0")));
    realm.Port = 8085;
    for (int i = 2; i < argc; ++i)
        std::cout << realm.GetAddressForClient(make_address(argv[i])) << "\n";
}
