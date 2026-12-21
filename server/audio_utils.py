"""Audio resampling (PCM16 S16LE) and WebSocket/TLS utilities."""
from __future__ import annotations

import array
import inspect
import ssl
import sys
from typing import Dict, Optional

try:
    import certifi
except ImportError:
    certifi = None


def create_tls_context() -> ssl.SSLContext:
    """Return an SSLContext with reliable CA roots on macOS/Linux."""
    if certifi is not None:
        return ssl.create_default_context(cafile=certifi.where())
    return ssl.create_default_context()


def resample_pcm16_mono(pcm_bytes: bytes, src_rate: int, dst_rate: int) -> bytes:
    """Fast linear-interpolation resampler for signed 16-bit little-endian mono PCM.

    Uses standard-library `array('h')` so there is zero numpy dependency and
    sub-millisecond latency on 20ms-100ms chunks.
    """
    if not pcm_bytes or src_rate == dst_rate:
        return pcm_bytes

    # Ensure even byte length
    usable = len(pcm_bytes) - (len(pcm_bytes) % 2)
    if usable <= 0:
        return b""

    src = array.array("h")
    src.frombytes(pcm_bytes[:usable])
    if sys.byteorder == "big":
        src.byteswap()

    n_src = len(src)
    if n_src == 0:
        return b""
    if n_src == 1:
        n_dst = max(1, int(round(dst_rate / src_rate)))
        dst = array.array("h", [src[0]] * n_dst)
        if sys.byteorder == "big":
            dst.byteswap()
        return dst.tobytes()

    ratio = src_rate / float(dst_rate)
    n_dst = max(1, int(round(n_src * dst_rate / float(src_rate))))
    dst = array.array("h", [0] * n_dst)
    last_idx = n_src - 1

    for i in range(n_dst):
        pos = i * ratio
        idx = int(pos)
        if idx >= last_idx:
            dst[i] = src[last_idx]
        else:
            frac = pos - idx
            val = src[idx] + (src[idx + 1] - src[idx]) * frac
            if val > 32767:
                val = 32767
            elif val < -32768:
                val = -32768
            dst[i] = int(val)

    if sys.byteorder == "big":
        dst.byteswap()
    return dst.tobytes()


def pcm16_duration_ms(pcm_bytes: bytes, sample_rate: int) -> float:
    if not pcm_bytes or sample_rate <= 0:
        return 0.0
    samples = len(pcm_bytes) // 2
    return (samples * 1000.0) / float(sample_rate)


def build_ws_connect_kwargs(
    headers: Optional[Dict[str, str]] = None,
    ssl_context: Optional[ssl.SSLContext] = None,
    max_size: int = 16 * 1024 * 1024,
) -> Dict[str, object]:
    """Compatibility helper supporting both websockets>=14 (`additional_headers`)
    and older websockets (`extra_headers`)."""
    import websockets

    sig = inspect.signature(websockets.connect)
    kwargs: Dict[str, object] = {
        "max_size": max_size,
        "ping_interval": 25,
        "ping_timeout": 20,
    }
    if ssl_context is not None:
        kwargs["ssl"] = ssl_context
    if headers:
        if "additional_headers" in sig.parameters:
            kwargs["additional_headers"] = headers
        else:
            kwargs["extra_headers"] = headers
    return kwargs
