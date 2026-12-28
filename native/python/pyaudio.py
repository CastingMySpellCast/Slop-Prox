"""The part of PyAudio the Proxmark3 scripts use, playing through Android's AAudio.

Only output streams exist, fed by a callback or by write().

SPDX-License-Identifier: GPL-3.0-or-later
"""

import ctypes
import threading

paFloat32 = 1
paInt32 = 2
paInt16 = 8

paContinue = 0
paComplete = 1
paAbort = 2

# PortAudio format -> (AAudio format, bytes per sample)
_FORMATS = {paInt16: (1, 2), paFloat32: (2, 4)}

_library = None


def _aaudio():
    global _library
    if _library is None:
        lib = ctypes.CDLL("libaaudio.so")
        pointer = ctypes.c_void_p
        lib.AAudio_createStreamBuilder.argtypes = [ctypes.POINTER(pointer)]
        for name in ("setFormat", "setChannelCount", "setSampleRate"):
            function = getattr(lib, "AAudioStreamBuilder_" + name)
            function.argtypes = [pointer, ctypes.c_int32]
            function.restype = None
        lib.AAudioStreamBuilder_openStream.argtypes = [pointer, ctypes.POINTER(pointer)]
        lib.AAudioStreamBuilder_delete.argtypes = [pointer]
        for name in ("requestStart", "requestStop", "close"):
            getattr(lib, "AAudioStream_" + name).argtypes = [pointer]
        lib.AAudioStream_write.argtypes = [pointer, ctypes.c_char_p, ctypes.c_int32, ctypes.c_int64]
        _library = lib
    return _library


def _check(result, what):
    if result < 0:
        raise OSError(f"AAudio {what} failed ({result})")
    return result


class Stream:
    def __init__(self, format, channels, rate, output=False, stream_callback=None,
                 frames_per_buffer=256, start=True, **_ignored):
        if not output or format not in _FORMATS:
            raise ValueError("only paFloat32 and paInt16 output streams are available on Android")
        aaudio_format, sample_size = _FORMATS[format]
        self._frame_size = sample_size * channels
        self._frames = max(64, int(frames_per_buffer or 256))
        self._callback = stream_callback
        self._thread = None
        self._running = threading.Event()

        lib = _aaudio()
        builder = ctypes.c_void_p()
        _check(lib.AAudio_createStreamBuilder(ctypes.byref(builder)), "createStreamBuilder")
        lib.AAudioStreamBuilder_setFormat(builder, aaudio_format)
        lib.AAudioStreamBuilder_setChannelCount(builder, channels)
        lib.AAudioStreamBuilder_setSampleRate(builder, int(rate))
        self._stream = ctypes.c_void_p()
        try:
            _check(lib.AAudioStreamBuilder_openStream(builder, ctypes.byref(self._stream)), "openStream")
        finally:
            lib.AAudioStreamBuilder_delete(builder)
        if start:
            self.start_stream()

    def write(self, data, num_frames=None):
        lib = _aaudio()
        data = bytes(data)
        frames = num_frames or len(data) // self._frame_size
        offset = 0
        while frames > 0 and self._stream:
            written = _check(lib.AAudioStream_write(self._stream, data[offset:], frames, 100_000_000), "write")
            offset += written * self._frame_size
            frames -= written

    def _pump(self):
        while self._running.is_set():
            data, flag = self._callback(None, self._frames, {}, 0)
            if data:
                self.write(data)
            if flag != paContinue:
                break

    def start_stream(self):
        if self._running.is_set() or not self._stream:
            return
        self._running.set()
        _check(_aaudio().AAudioStream_requestStart(self._stream), "requestStart")
        if self._callback:
            self._thread = threading.Thread(target=self._pump, daemon=True)
            self._thread.start()

    def stop_stream(self):
        if not self._running.is_set():
            return
        self._running.clear()
        if self._thread and self._thread is not threading.current_thread():
            self._thread.join(timeout=1)
        if self._stream:
            _aaudio().AAudioStream_requestStop(self._stream)

    def is_active(self):
        return self._running.is_set() and (self._thread is None or self._thread.is_alive())

    def is_stopped(self):
        return not self.is_active()

    def close(self):
        self.stop_stream()
        if self._stream:
            _aaudio().AAudioStream_close(self._stream)
            self._stream = None


class PyAudio:
    def __init__(self):
        self._streams = []

    def open(self, rate, channels, format, output=False, stream_callback=None, **kwargs):
        stream = Stream(format=format, channels=channels, rate=rate, output=output,
                        stream_callback=stream_callback, **kwargs)
        self._streams.append(stream)
        return stream

    def terminate(self):
        for stream in self._streams:
            stream.close()
        self._streams = []
