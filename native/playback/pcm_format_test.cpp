// SPDX-License-Identifier: AGPL-3.0-or-later
#include "pcm_format.h"

using coda::PcmFormat;
constexpr PcmFormat shared{48000, 2, 3, -32, false};
static_assert(shared.valid() && shared.legacy() && shared.floating() && shared.stride() == 8);
static_assert(!PcmFormat{44100, 2, 3, -32, false}.valid());
static_assert(!PcmFormat{48000, 2, 3, 32, false}.valid());
constexpr PcmFormat mono{44100, 1, 4, 16, true};
static_assert(mono.valid() && mono.legacy() && mono.stride() == 2);
static_assert(mono.duration(441) == 100000 && mono.duration(128) == 29025);
constexpr PcmFormat packed{96000, 2, 3, 24, true};
static_assert(packed.valid() && packed.legacy() && packed.stride() == 6 && packed.validBits() == 24);
constexpr PcmFormat padded{96000, 2, 3, 2432, true};
static_assert(padded.valid() && !padded.legacy() && padded.stride() == 8);
static_assert(padded.validBits() == 24 && padded.bits() == 32 && !padded.floating());
constexpr PcmFormat surround{192000, 6, 0x3f, 32, true};
static_assert(surround.valid() && !surround.legacy() && surround.stride() == 24);
static_assert(PcmFormat{768000, 8, 0x63f, 32, true}.valid());
static_assert(!PcmFormat{0, 2, 3, 16, true}.valid());
static_assert(!PcmFormat{768001, 2, 3, 16, true}.valid());
static_assert(!PcmFormat{48000, 2, 4, 16, true}.valid());
static_assert(!PcmFormat{48000, 9, 511, 16, true}.valid());
static_assert(!PcmFormat{48000, 2, 3, 64, true}.valid());
static_assert(!PcmFormat{48000, 1, 0x40000, 16, true}.valid());
