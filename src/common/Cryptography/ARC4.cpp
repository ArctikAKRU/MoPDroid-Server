/*
* This file is part of the Pandaria 5.4.8 Project. See THANKS file for Copyright information
*
* This program is free software; you can redistribute it and/or modify it
* under the terms of the GNU General Public License as published by the
* Free Software Foundation; either version 2 of the License, or (at your
* option) any later version.
*
* This program is distributed in the hope that it will be useful, but WITHOUT
* ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or
* FITNESS FOR A PARTICULAR PURPOSE. See the GNU General Public License for
* more details.
*
* You should have received a copy of the GNU General Public License along
* with this program. If not, see <http://www.gnu.org/licenses/>.
*/

#include "ARC4.h"
#include "Errors.h"

#include <utility>

Trinity::Crypto::ARC4::ARC4() : _x(0), _y(0), _initialized(false)
{
    for (size_t i = 0; i < _state.size(); ++i)
        _state[i] = static_cast<uint8>(i);
}

Trinity::Crypto::ARC4::~ARC4()
{
}

void Trinity::Crypto::ARC4::Init(uint8 const* seed, size_t len)
{
    ASSERT(seed != nullptr);
    ASSERT(len > 0 && len <= _state.size());

    for (size_t i = 0; i < _state.size(); ++i)
        _state[i] = static_cast<uint8>(i);

    uint32 j = 0;
    for (size_t i = 0; i < _state.size(); ++i)
    {
        j = (j + _state[i] + seed[i % len]) & 0xFF;
        std::swap(_state[i], _state[j]);
    }

    _x = 0;
    _y = 0;
    _initialized = true;
}

void Trinity::Crypto::ARC4::UpdateData(uint8* data, size_t len)
{
    ASSERT(_initialized);
    ASSERT(data != nullptr || len == 0);

    uint32 x = _x;
    uint32 y = _y;
    for (size_t i = 0; i < len; ++i)
    {
        x = (x + 1) & 0xFF;
        y = (y + _state[x]) & 0xFF;
        std::swap(_state[x], _state[y]);
        uint8 key = _state[(_state[x] + _state[y]) & 0xFF];
        data[i] ^= key;
    }
    _x = static_cast<uint8>(x);
    _y = static_cast<uint8>(y);
}
