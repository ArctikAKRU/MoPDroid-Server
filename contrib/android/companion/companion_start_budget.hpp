// Time limits of one server start, shared by the supervisor and the backend.
// CompanionSettings.startBudgetSeconds() has to use the same numbers.
#pragma once

#include <algorithm>

namespace companion_start_budget {

// Upper limit of a whole start; a configuration that needs more is refused.
constexpr long long kLimitSeconds = 3270;
// Loading the world may take this much longer than startup_timeout, over all
// attempts of a start together, as long as it makes progress.
constexpr long long kWorldLoadSeconds = 1500;

inline long long attempts_seconds(long long startup_timeout,
                                  long long restart_attempts,
                                  long long restart_backoff)
{
    return startup_timeout * (restart_attempts + 1) +
           restart_backoff * restart_attempts;
}

// The supervisor gives up after this long and reports why.
inline long long start_seconds(long long startup_timeout,
                               long long restart_attempts,
                               long long restart_backoff,
                               long long world_load = kWorldLoadSeconds)
{
    long long base = attempts_seconds(startup_timeout, restart_attempts,
                                      restart_backoff);
    return base + std::max(0LL, std::min(world_load, kLimitSeconds - base));
}

// Whoever waits for the supervisor waits longer than that, so its reason is
// not replaced by a plain timeout: it still has to stop three processes.
inline long long wait_seconds(long long startup_timeout,
                              long long restart_attempts,
                              long long restart_backoff,
                              long long shutdown_timeout)
{
    return start_seconds(startup_timeout, restart_attempts, restart_backoff) +
           3 * shutdown_timeout + 30;
}

}  // namespace companion_start_budget
