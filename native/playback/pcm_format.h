// SPDX-License-Identifier: AGPL-3.0-or-later
#pragma once
#include <cstdint>

namespace coda {
struct PcmFormat {
    int rate, channels, mask, code;
    bool exclusive;

    constexpr bool valid() const {
        if (!exclusive) return rate == 48000 && channels == 2 && mask == 3 && code == -32;
        if (rate < 8000 || rate > 768000 || channels < 1 || channels > 8 ||
            mask <= 0 || mask > 0x3ffff) return false;
        int speakers = 0;
        for (int bits = mask; bits != 0; bits &= bits - 1) ++speakers;
        return speakers == channels && (code == 16 || code == 24 || code == 32 || code == 2432 || code == -32);
    }
    constexpr bool floating() const { return code == -32; }
    constexpr int bits() const { return code == 16 || code == 24 ? code : 32; }
    constexpr int validBits() const { return code == 2432 ? 24 : bits(); }
    constexpr int stride() const { return channels * (bits() / 8); }
    constexpr bool legacy() const {
        return validBits() == bits() && ((channels == 1 && mask == 4) || (channels == 2 && mask == 3));
    }

    // Convert an aligned frame count to nearest 100-ns units. GetBufferSize
    // returns frames for the requested format, including at 44.1 kHz.
    constexpr int64_t duration(uint32_t frames) const { return (10000000LL * frames + rate / 2) / rate; }
};
}
