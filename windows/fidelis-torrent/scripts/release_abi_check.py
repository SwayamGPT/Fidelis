"""Checks the *release* library (built without the test-policy feature) through its C ABI:
the test-only loopback field is refused, production sessions start and stop, errors are readable."""
import ctypes, json, os, sys, tempfile

lib = ctypes.CDLL(sys.argv[1])
class FtBuf(ctypes.Structure):
    _fields_ = [("ptr", ctypes.POINTER(ctypes.c_uint8)), ("len", ctypes.c_size_t)]
lib.ft_session_new.argtypes = [ctypes.c_char_p, ctypes.c_char_p, ctypes.c_uint16, ctypes.c_char_p, ctypes.POINTER(ctypes.c_uint64)]
lib.ft_session_new.restype = ctypes.c_int32
lib.ft_shutdown.argtypes = [ctypes.c_uint64]; lib.ft_shutdown.restype = ctypes.c_int32
lib.ft_last_error_message.restype = FtBuf
lib.ft_buf_free.argtypes = [FtBuf]

def last_error():
    b = lib.ft_last_error_message()
    s = ctypes.string_at(b.ptr, b.len).decode() if b.ptr else ""
    lib.ft_buf_free(b)
    return s

d = tempfile.mkdtemp()
h = ctypes.c_uint64(7)
rc = lib.ft_session_new(os.path.join(d, "s").encode(), os.path.join(d, "p").encode(), 0,
                        json.dumps({"allow_loopback": True}).encode(), ctypes.byref(h))
assert rc == -3 and h.value == 0, (rc, h.value)
assert "test-only" in last_error()
rc = lib.ft_session_new(os.path.join(d, "s").encode(), os.path.join(d, "p").encode(), 0,
                        json.dumps({"dht": False}).encode(), ctypes.byref(h))
assert rc == 0 and h.value != 0, rc
assert lib.ft_shutdown(h) == 0
print("release ABI check: loopback field refused, production session OK")
