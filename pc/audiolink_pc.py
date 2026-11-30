"""AudioLink PC: captura el audio del sistema (WASAPI loopback) y lo envia por UDP al celular.

Protocolo (UDP, puerto 51515):
  celular -> PC : b'HELLO {"rate":48000,"ch":2,"ms":10}'  (se repite cada 1 s = keepalive)
  celular -> PC : b'DISCOVER'  -> PC responde b'HERE <nombre>'
  celular -> PC : b'BYE'
  PC -> celular : b'OK'  y paquetes de audio:  0x01 | seq (uint32 BE) | PCM int16 LE
"""
import json
import socket
import struct
import sys
import threading
import time

import numpy as np

PORT = 51515
TIMEOUT = 5.0
VALID_RATES = (8000, 16000, 24000, 32000, 44100, 48000)


class Resampler:
    """Remuestreo lineal con estado (continuo entre bloques)."""

    def __init__(self, in_rate, out_rate, ch):
        self.step = in_rate / out_rate
        self.buf = np.zeros((0, ch), dtype=np.float32)
        self.pos = 0.0
        self.ch = ch

    def process(self, x):
        self.buf = np.concatenate([self.buf, x])
        n = len(self.buf)
        if n < 2 or self.pos >= n - 1:
            return np.zeros((0, self.ch), dtype=np.float32)
        count = int(np.ceil((n - 1 - self.pos) / self.step))
        idx = self.pos + np.arange(count) * self.step
        i0 = idx.astype(np.int64)
        frac = (idx - i0).astype(np.float32)[:, None]
        out = self.buf[i0] * (1.0 - frac) + self.buf[i0 + 1] * frac
        newpos = self.pos + count * self.step
        drop = int(newpos)
        self.buf = self.buf[drop:]
        self.pos = newpos - drop
        return out


def list_loopbacks():
    import pyaudiowpatch as pyaudio
    pa = pyaudio.PyAudio()
    try:
        return [d["name"] for d in pa.get_loopback_device_info_generator()]
    finally:
        pa.terminate()


class Server:
    def __init__(self):
        self.pa = None
        self.pyaudio = None
        self.sock = None
        self.stream = None
        self.running = False
        self.client = None
        self.lock = threading.Lock()
        self.device_name = None  # None = salida predeterminada
        self.src_rate = 48000
        self.src_ch = 2
        self.src_fmt = "int16"
        self.status = "Detenido"

    # ---------- ciclo de vida ----------
    def start(self):
        import pyaudiowpatch as pyaudio
        self.pyaudio = pyaudio
        self.pa = pyaudio.PyAudio()
        s = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
        s.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
        s.bind(("0.0.0.0", PORT))
        s.settimeout(0.5)
        if sys.platform == "win32":
            try:  # evita ConnectionResetError al enviar a un puerto cerrado
                s.ioctl(socket.SIO_UDP_CONNRESET, False)
            except Exception:
                pass
        self.sock = s
        self.running = True
        self.status = f"Esperando al celular (puerto {PORT})"
        threading.Thread(target=self._net_loop, daemon=True).start()

    def stop(self):
        self.running = False
        self._drop_client()
        try:
            self.sock.close()
        except Exception:
            pass
        try:
            self.pa.terminate()
        except Exception:
            pass
        self.status = "Detenido"

    # ---------- captura ----------
    def _find_device(self):
        pa, pyaudio = self.pa, self.pyaudio
        if self.device_name:
            for d in pa.get_loopback_device_info_generator():
                if d["name"] == self.device_name:
                    return d
        wasapi = pa.get_host_api_info_by_type(pyaudio.paWASAPI)
        spk = pa.get_device_info_by_index(wasapi["defaultOutputDevice"])
        if not spk.get("isLoopbackDevice"):
            for lb in pa.get_loopback_device_info_generator():
                if spk["name"] in lb["name"]:
                    return lb
            raise RuntimeError("No se encontro dispositivo loopback")
        return spk

    def _write_log(self, lines):
        import os
        import tempfile
        base = os.path.dirname(sys.executable if getattr(sys, "frozen", False) else os.path.abspath(__file__))
        for folder in (base, tempfile.gettempdir()):
            try:
                path = os.path.join(folder, "audiolink_log.txt")
                with open(path, "w", encoding="utf-8") as f:
                    f.write("\n".join(lines))
                return path
            except Exception:
                continue
        return "(no se pudo guardar el log)"

    def _open_stream(self):
        dev = self._find_device()
        dev_rate = int(dev["defaultSampleRate"])
        max_ch = int(dev["maxInputChannels"])
        pa = self.pyaudio
        formats = [("int16", pa.paInt16), ("float32", pa.paFloat32), ("int32", pa.paInt32)]
        chans = [max_ch] + ([2] if max_ch != 2 else [])
        rates = [dev_rate] + [r for r in (48000, 44100) if r != dev_rate]
        auto_flag = getattr(pa, "paWinWasapiAutoConvert", None)
        info_cls = getattr(pa, "PaWasapiStreamInfo", None)
        flag_opts = [False] + ([True] if auto_flag is not None and info_cls is not None else [])
        log = [f"Dispositivo: {dev['name']} | rate={dev_rate} | maxInputChannels={max_ch}"]
        for auto in flag_opts:
            for rate in rates:
                for fpb in (rate // 200, 0):
                    for ch in chans:
                        for name, fmt in formats:
                            kw = {}
                            if auto:
                                try:
                                    kw["input_host_api_specific_stream_info"] = info_cls(flags=auto_flag)
                                except Exception as e:
                                    log.append(f"autoconvert no disponible: {e}")
                                    continue
                            desc = f"{name} {ch}ch {rate}Hz fpb={fpb} autoconvert={auto}"
                            try:
                                self.src_rate, self.src_ch, self.src_fmt = rate, ch, name
                                self.stream = self.pa.open(
                                    format=fmt,
                                    channels=ch,
                                    rate=rate,
                                    frames_per_buffer=fpb,
                                    input=True,
                                    input_device_index=dev["index"],
                                    stream_callback=self._callback,
                                    **kw,
                                )
                                log.append("OK: " + desc)
                                self._write_log(log)
                                return
                            except Exception as e:
                                log.append(f"FALLO {desc}: {e}")
        path = self._write_log(log)
        raise RuntimeError(
            f"{dev['name']} ({dev_rate} Hz, {max_ch} ch): fallaron {len(log) - 1} intentos. "
            f"Detalle en {path}"
        )

    def _close_stream(self):
        st, self.stream = self.stream, None
        if st is not None:
            try:
                st.stop_stream()
                st.close()
            except Exception:
                pass

    def _callback(self, in_data, frame_count, time_info, status):
        c = self.client
        if c is not None:
            try:
                if self.src_fmt == "float32":
                    x = np.frombuffer(in_data, dtype=np.float32).reshape(-1, self.src_ch)
                elif self.src_fmt == "int32":
                    x = np.frombuffer(in_data, dtype=np.int32).reshape(-1, self.src_ch)
                    x = x.astype(np.float32) / 2147483648.0
                else:
                    x = np.frombuffer(in_data, dtype=np.int16).reshape(-1, self.src_ch)
                    x = x.astype(np.float32) / 32768.0
                m = x if self.src_ch == 1 else x[:, :2]
                if c["ch"] == 1:
                    m = m.mean(axis=1, keepdims=True)
                elif m.shape[1] == 1:
                    m = np.repeat(m, 2, axis=1)
                if c["rs"] is not None:
                    m = c["rs"].process(m)
                pcm = (np.clip(m, -1.0, 1.0) * 32767.0).astype("<i2").tobytes()
                acc = c["acc"]
                acc += pcm
                size = c["pkt"]
                while len(acc) >= size:
                    chunk = bytes(acc[:size])
                    del acc[:size]
                    self.sock.sendto(b"\x01" + struct.pack(">I", c["seq"] & 0xFFFFFFFF) + chunk, c["addr"])
                    c["seq"] += 1
            except Exception as e:  # nunca romper el callback
                self.status = f"Error de envio: {e}"
        return (None, self.pyaudio.paContinue)

    # ---------- red ----------
    def _net_loop(self):
        while self.running:
            try:
                data, addr = self.sock.recvfrom(2048)
            except socket.timeout:
                self._check_timeout()
                continue
            except ConnectionResetError:
                continue
            except OSError:
                break
            self._check_timeout()
            if data.startswith(b"HELLO"):
                self._hello(data, addr)
            elif data.startswith(b"DISCOVER"):
                self.sock.sendto(b"HERE " + socket.gethostname().encode(errors="ignore"), addr)
            elif data.startswith(b"BYE"):
                c = self.client
                if c and c["addr"] == addr:
                    self._drop_client()

    def _check_timeout(self):
        c = self.client
        if c and time.time() - c["last"] > TIMEOUT:
            self._drop_client()

    def _drop_client(self):
        with self.lock:
            self.client = None
        self._close_stream()
        if self.running:
            self.status = f"Esperando al celular (puerto {PORT})"

    def _hello(self, data, addr):
        try:
            cfg = json.loads(data[5:].decode(errors="ignore").strip() or "{}")
        except Exception:
            cfg = {}
        rate = int(cfg.get("rate", 48000))
        rate = rate if rate in VALID_RATES else 48000
        ch = 1 if int(cfg.get("ch", 2)) == 1 else 2
        ms = min(40, max(2, int(cfg.get("ms", 10))))
        key = (rate, ch, ms)
        c = self.client
        if c and c["addr"] == addr and c["key"] == key:
            c["last"] = time.time()
            self.sock.sendto(b"OK", addr)
            return
        try:
            if self.stream is None:
                self._open_stream()
        except Exception as e:
            self.status = f"Error de captura: {e}"
            self.sock.sendto(b"ERR", addr)
            return
        rs = Resampler(self.src_rate, rate, ch) if rate != self.src_rate else None
        new = dict(addr=addr, key=key, rate=rate, ch=ch, rs=rs, acc=bytearray(), seq=0,
                   pkt=rate * ms // 1000 * ch * 2, last=time.time())
        with self.lock:
            self.client = new
        self.status = f"Transmitiendo a {addr[0]} ({rate} Hz, {'mono' if ch == 1 else 'estereo'}, {ms} ms)"
        self.sock.sendto(b"OK", addr)


def local_ips():
    ips = set()
    try:
        s = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
        s.connect(("8.8.8.8", 80))
        ips.add(s.getsockname()[0])
        s.close()
    except Exception:
        pass
    try:
        for r in socket.getaddrinfo(socket.gethostname(), None, socket.AF_INET):
            ips.add(r[4][0])
    except Exception:
        pass
    return sorted(i for i in ips if not i.startswith("127."))


def run_gui():
    import tkinter as tk
    from tkinter import ttk

    srv = Server()
    root = tk.Tk()
    root.title("AudioLink PC")
    root.geometry("440x250")
    root.resizable(False, False)
    pad = dict(padx=12, pady=5, anchor="w")

    ttk.Label(root, text="AudioLink PC", font=("Segoe UI", 14, "bold")).pack(**pad)
    ttk.Label(root, text="IP de esta PC (ponla en el celular):  " + ", ".join(local_ips() or ["?"])).pack(**pad)

    ttk.Label(root, text="Audio a transmitir:").pack(**pad)
    try:
        devices = ["(Salida predeterminada)"] + list_loopbacks()
    except Exception:
        devices = ["(Salida predeterminada)"]
    combo = ttk.Combobox(root, values=devices, state="readonly", width=58)
    combo.current(0)
    combo.pack(padx=12, anchor="w")

    status = tk.StringVar(value="Detenido")
    ttk.Label(root, textvariable=status, wraplength=410).pack(**pad)
    btn = ttk.Button(root, text="Iniciar")
    btn.pack(**pad)

    def toggle():
        if srv.running:
            srv.stop()
            btn.config(text="Iniciar")
        else:
            srv.device_name = None if combo.current() <= 0 else combo.get()
            try:
                srv.start()
                btn.config(text="Detener")
            except Exception as e:
                status.set(f"No se pudo iniciar: {e}")

    def tick():
        if srv.running or srv.status != "Detenido":
            status.set(srv.status)
        root.after(400, tick)

    btn.config(command=toggle)

    def on_close():
        if srv.running:
            srv.stop()
        root.destroy()

    root.protocol("WM_DELETE_WINDOW", on_close)
    toggle()  # arranca solo
    tick()
    root.mainloop()


if __name__ == "__main__":
    run_gui()
