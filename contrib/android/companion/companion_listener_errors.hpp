#pragma once

#include <string>

namespace loa_listener_errors {

inline std::string reason_code(std::string const& error)
{
    static char const* const kKnown[] = {
        "LISTENER_SOCKET_FAILED", "LISTENER_OPTION_FAILED",
        "LISTENER_BIND_FAILED", "LISTENER_LISTEN_FAILED",
        "INVALID_FD", "BAD_EXPECTED_ADDRESS", "BAD_EXPECTED_PORT",
        "NOT_SOCKET", "NOT_TCP_AF_INET", "NOT_STREAM",
        "NOT_TCP_PROTOCOL", "NOT_LISTENING", "REUSEPORT_UNREADABLE",
        "REUSEPORT_SET", "GETSOCKNAME_FAILED", "WRONG_BOUND_FAMILY",
        "NON_LOOPBACK_BIND", "WRONG_PORT", "SOCKET_IDENTITY_UNAVAILABLE",
        "WRONG_BOUND_ADDRESS", "LISTENER_ADDRESS_MISSING",
    };
    for (char const* known : kKnown) {
        if (error != known)
            continue;
        std::string code = error;
        if (code.rfind("LISTENER_", 0) == 0)
            code.erase(0, std::string("LISTENER_").size());
        return code;
    }
    return "BIND_FAILED";
}

inline std::string failure_code(std::string const& role,
                                std::string const& error)
{
    return role + "_LISTENER_" + reason_code(error);
}

} // namespace loa_listener_errors
