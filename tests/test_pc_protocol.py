"""Protocol tests without the optional Qt GUI dependency."""
import importlib.util
import json
import os
import socket
import sys
import tempfile
import threading
import time
import types
import unittest
from pathlib import Path
from unittest.mock import patch

SOURCE = Path(__file__).resolve().parents[1] / "PC" / "satlink_share_pc.py"

for module_name in ("PySide6", "PySide6.QtCore", "PySide6.QtGui", "PySide6.QtWidgets"):
    sys.modules[module_name] = types.ModuleType(module_name)
core, gui, widgets = (sys.modules[f"PySide6.{name}"] for name in ("QtCore", "QtGui", "QtWidgets"))
core.Qt = type("Qt", (), {})
core.QObject = object
core.Signal = lambda *args: None
core.QTimer = object
core.QSize = object
core.QUrl = object
gui.QIcon = object
gui.QAction = object
gui.QPixmap = object
gui.QDesktopServices = object
gui.QMovie = object
for name in ("QApplication QMainWindow QWidget QVBoxLayout QHBoxLayout QLabel QPushButton QFileDialog "
             "QTextEdit QLineEdit QListWidget QListWidgetItem QMessageBox QProgressBar QFrame QCheckBox "
             "QSystemTrayIcon QMenu QTableWidget QTableWidgetItem QAbstractItemView QHeaderView QStackedWidget").split():
    setattr(widgets, name, type(name, (), {}))

spec = importlib.util.spec_from_file_location("satlink", SOURCE)
satlink = importlib.util.module_from_spec(spec)
spec.loader.exec_module(satlink)
REAL_DOWNLOADS_RECEIVED_DIR = satlink.downloads_received_dir

class Event:
    def __init__(self): self.values = []
    def emit(self, *values): self.values.append(values[0] if len(values) == 1 else values)

class Bus:
    def __init__(self):
        self.log = Event(); self.progress = Event(); self.devices = Event(); self.receiving_state = Event(); self.transfer = Event()

try:
    import cryptography  # noqa: F401
    HAVE_CRYPTO = True
except ImportError:
    HAVE_CRYPTO = False
needs_crypto = unittest.skipUnless(HAVE_CRYPTO, "encryption tests need the 'cryptography' package")

class ProtocolTests(unittest.TestCase):
    def test_drive_disconnect_rejects_new_transfer(self):
        with tempfile.TemporaryDirectory() as temp:
            root = Path(temp)
            drive = root / "external-drive"
            drive.mkdir()
            with patch.object(satlink, "settings_path", return_value=root / "settings.json"):
                satlink.set_receive_base(drive)
                with socket.socket() as probe:
                    probe.bind(("127.0.0.1", 0))
                    satlink.ANDROID_TCP_PORT = probe.getsockname()[1]
                bus = Bus()
                receiver = satlink.ReceiverServer(bus)
                receiver.start()
                try:
                    time.sleep(0.15)
                    drive.rename(root / "removed-drive")
                    with socket.create_connection(("127.0.0.1", satlink.ANDROID_TCP_PORT), timeout=2) as s:
                        satlink.write_utf(s, satlink.ANDROID_PROTOCOL)
                        satlink.write_utf(s, "Android")
                        satlink.write_int(s, 1)
                        satlink.write_long(s, 4)
                        self.assertFalse(satlink.read_bool(s))
                    self.assertTrue(any("مكان الحفظ غير متوفر" in msg for msg in bus.log.values))
                finally:
                    receiver.stop()

    def test_receive_destination_persists_and_rejects_missing_drive(self):
        with tempfile.TemporaryDirectory() as temp:
            root = Path(temp)
            config = root / "settings" / "settings.json"
            drive = root / "D-drive"
            drive.mkdir()
            with patch.object(satlink, "settings_path", return_value=config), patch.object(satlink, "downloads_received_dir", REAL_DOWNLOADS_RECEIVED_DIR):
                selected = satlink.set_receive_base(drive)
                self.assertEqual(selected, drive / "SatLink Share PRO" / "Received")
                self.assertEqual(satlink.downloads_received_dir(), selected)
                self.assertEqual(satlink.receive_base(), drive)
                self.assertEqual(satlink.receive_destination_path(), selected)
                self.assertEqual(json.loads(config.read_text(encoding="utf-8"))["receive_base"], str(drive))
                drive.rename(root / "disconnected-drive")
                with self.assertRaises(OSError):
                    satlink.downloads_received_dir()
                self.assertFalse(selected.exists())

    def test_qt5_import_for_windows_32_bit(self):
        original = {name: sys.modules.pop(name) for name in
                    ("PySide6", "PySide6.QtCore", "PySide6.QtGui", "PySide6.QtWidgets")}
        try:
            for name in ("PyQt5", "PyQt5.QtCore", "PyQt5.QtGui", "PyQt5.QtWidgets"):
                sys.modules[name] = types.ModuleType(name)
            core5, gui5, widgets5 = (sys.modules[f"PyQt5.{name}"] for name in ("QtCore", "QtGui", "QtWidgets"))
            core5.Qt = core.Qt; core5.QObject = object; core5.pyqtSignal = core.Signal; core5.QTimer = object
            core5.QSize = object; core5.QUrl = object
            gui5.QIcon = object; gui5.QPixmap = object; gui5.QDesktopServices = object; gui5.QMovie = object
            for name in ("QApplication QMainWindow QWidget QVBoxLayout QHBoxLayout QLabel QPushButton QFileDialog "
                         "QTextEdit QLineEdit QListWidget QListWidgetItem QMessageBox QProgressBar QFrame QCheckBox "
                         "QSystemTrayIcon QMenu QTableWidget QTableWidgetItem QAbstractItemView QHeaderView QAction QStackedWidget").split():
                setattr(widgets5, name, type(name, (), {}))
            spec5 = importlib.util.spec_from_file_location("satlink_qt5", SOURCE)
            satlink5 = importlib.util.module_from_spec(spec5)
            spec5.loader.exec_module(satlink5)
            self.assertEqual(satlink5.QT_BINDING, "PyQt5")
        finally:
            for name in ("PyQt5", "PyQt5.QtCore", "PyQt5.QtGui", "PyQt5.QtWidgets"):
                sys.modules.pop(name, None)
            sys.modules.update(original)

    def test_transfer_display_for_large_file(self):
        bus = Bus()
        size = 41 * 1024**3
        satlink.transfer_update(bus, "إرسال", "film.mkv", 40 * 1024**3, size,
                                time.monotonic() - 10, "جاري", 40 * 1024**3)
        direction, filename, percent, speed, eta, state = bus.transfer.values[-1]
        self.assertEqual((direction, filename, state), ("إرسال", "film.mkv", "جاري"))
        self.assertEqual(percent, 97)
        self.assertEqual(speed, "—")
        self.assertEqual(eta, "—")

    def test_windows_startup_toggle(self):
        original_platform = satlink.sys.platform
        registry = {}
        fake = types.ModuleType("winreg")
        fake.HKEY_CURRENT_USER = object()
        fake.REG_SZ = 1
        class Key:
            def __enter__(self): return self
            def __exit__(self, *args): return False
        fake.CreateKey = lambda *_: Key()
        fake.OpenKey = lambda *_: Key()
        fake.SetValueEx = lambda _, name, __, ___, value: registry.__setitem__(name, value)
        def query(_, name):
            if name not in registry: raise FileNotFoundError(name)
            return registry[name], fake.REG_SZ
        fake.QueryValueEx = query
        fake.DeleteValue = lambda _, name: registry.pop(name)
        sys.modules["winreg"] = fake
        try:
            satlink.sys.platform = "win32"
            self.assertFalse(satlink.startup_enabled())
            satlink.set_startup_enabled(True)
            self.assertTrue(satlink.startup_enabled())
            self.assertIn("satlink_share_pc.py", registry[satlink.STARTUP_NAME])
            self.assertTrue(registry[satlink.STARTUP_NAME].endswith(" --tray"))
            registry[satlink.STARTUP_NAME] = satlink.legacy_startup_command()
            self.assertTrue(satlink.startup_enabled())
            self.assertEqual(registry[satlink.STARTUP_NAME], satlink.startup_command())
            registry[satlink.STARTUP_NAME] = r'"C:\Old\SatLink Share PRO PC.exe"'
            self.assertTrue(satlink.startup_enabled())
            self.assertEqual(registry[satlink.STARTUP_NAME], satlink.startup_command())
            satlink.set_startup_enabled(False)
            self.assertFalse(satlink.startup_enabled())
        finally:
            satlink.sys.platform = original_platform
            del sys.modules["winreg"]

    def test_java_modified_utf(self):
        left, right = socket.socketpair()
        with left, right:
            satlink.write_utf(left, "عربي\0😀")
            self.assertEqual(satlink.read_utf(right), "عربي\0😀")
        self.assertEqual(satlink.safe_filename("..\\CON.txt"), "_CON.txt")

    def test_folder_paths_reject_traversal(self):
        for name in ("../escape", "/absolute/file", "C:/file", "folder/../escape", "folder//file", "folder/./file"):
            with self.subTest(name=name), self.assertRaises(ValueError):
                satlink.safe_relative_path(name)

    def test_nested_folder_transfer(self):
        with tempfile.TemporaryDirectory() as temp:
            root = Path(temp)
            folder = root / "صور وفيديو"
            (folder / "رحلة" / "اليوم الأول").mkdir(parents=True)
            (folder / "رحلة" / "اليوم الأول" / "صورة.jpg").write_bytes(b"PHOTO" * 1000)
            (folder / "رحلة" / "فيديو.mp4").write_bytes(b"VIDEO" * 10000)
            entries = satlink.selected_entries([folder])
            self.assertEqual(len(entries), 2)
            self.assertTrue(all(name.startswith("صور وفيديو/") for _, name, _ in entries))
            received = root / "out"
            received.mkdir()
            satlink.downloads_received_dir = lambda: received
            with socket.socket() as probe:
                probe.bind(("127.0.0.1", 0))
                satlink.ANDROID_TCP_PORT = probe.getsockname()[1]
            receiver = satlink.ReceiverServer(Bus())
            receiver.start()
            try:
                time.sleep(0.15)
                sender_bus = Bus()
                satlink.Sender(sender_bus)._send_android_protocol("127.0.0.1", satlink.ANDROID_TCP_PORT, [folder])
                destination = received / "صور وفيديو" / "رحلة"
                self._wait_for(lambda: (destination / "فيديو.mp4").exists() and (destination / "اليوم الأول" / "صورة.jpg").exists())
                self.assertEqual((destination / "فيديو.mp4").read_bytes(), (folder / "رحلة" / "فيديو.mp4").read_bytes())
                self.assertEqual((destination / "اليوم الأول" / "صورة.jpg").read_bytes(), (folder / "رحلة" / "اليوم الأول" / "صورة.jpg").read_bytes())
                self.assertFalse(any("فشل الإرسال" in msg for msg in sender_bus.log.values))
            finally:
                receiver.stop()

    def test_multi_file_transfer_and_resume(self):
        with tempfile.TemporaryDirectory() as temp:
            save = Path(temp)
            satlink.downloads_received_dir = lambda: save
            with socket.socket() as probe:
                probe.bind(("127.0.0.1", 0))
                satlink.ANDROID_TCP_PORT = probe.getsockname()[1]
            receiver_bus, sender_bus = Bus(), Bus()
            receiver = satlink.ReceiverServer(receiver_bus)
            receiver.start()
            try:
                time.sleep(0.15)
                with socket.socket(socket.AF_INET, socket.SOCK_DGRAM) as udp:
                    udp.settimeout(2)
                    udp.sendto(satlink.DISCOVER.encode(), ("127.0.0.1", satlink.ANDROID_UDP_PORT))
                    response, _ = udp.recvfrom(2048)
                    self.assertTrue(response.decode().startswith(satlink.RESPONSE_PREFIX))
                first = save / "input-one.bin"
                second = save / "input-two.bin"
                first.write_bytes(b"A" * (satlink.BUFFER + 21))
                second.write_bytes(b"B" * 1307)
                sender = satlink.Sender(sender_bus)
                sender._send_android_protocol("127.0.0.1", satlink.ANDROID_TCP_PORT, [str(first), str(second)])
                self._wait_for(lambda: (save / "input-one_1.bin").exists() and (save / "input-two_1.bin").exists())
                self.assertEqual((save / "input-one_1.bin").read_bytes(), first.read_bytes())
                self.assertEqual((save / "input-two_1.bin").read_bytes(), second.read_bytes())

                payload = b"Z" * (satlink.BUFFER + 59)
                source = save / "resume.bin"
                source.write_bytes(payload)
                with socket.create_connection(("127.0.0.1", satlink.ANDROID_TCP_PORT)) as s:
                    satlink.write_utf(s, satlink.ANDROID_PROTOCOL)
                    satlink.write_utf(s, satlink.pc_name())
                    satlink.write_int(s, 1)
                    satlink.write_long(s, len(payload))
                    self.assertTrue(satlink.read_bool(s))
                    satlink.write_utf(s, source.name)
                    satlink.write_long(s, len(payload))
                    self.assertEqual(satlink.read_long(s), 0)
                    s.sendall(payload[:3000])
                part = satlink.partial_path(save, satlink.pc_name(), source.name, len(payload))
                self._wait_for(lambda: part.exists() and part.stat().st_size == 3000)
                sender._send_android_protocol("127.0.0.1", satlink.ANDROID_TCP_PORT, [str(source)])
                self._wait_for(lambda: (save / "resume_1.bin").exists())
                self.assertEqual((save / "resume_1.bin").read_bytes(), payload)
                self.assertFalse(part.exists())

                # Exercise the >40 GiB 64-bit length and offset path via a sparse file.
                huge_size = 40 * 1024**3 + 17
                huge = save / "forty_gib.bin"
                with open(huge, "wb") as f:
                    f.seek(huge_size - 1)
                    f.write(b"Q")
                huge_part = satlink.partial_path(save, satlink.pc_name(), huge.name, huge_size)
                with open(huge_part, "wb") as f:
                    f.seek(huge_size - 4096 - 1)
                    f.write(b"\0")
                sender._send_android_protocol("127.0.0.1", satlink.ANDROID_TCP_PORT, [str(huge)])
                completed = save / "forty_gib_1.bin"
                self._wait_for(completed.exists)
                self.assertEqual(completed.stat().st_size, huge_size)
                with open(completed, "rb") as f:
                    f.seek(huge_size - 1)
                    self.assertEqual(f.read(1), b"Q")
                self.assertFalse(any("فشل الإرسال" in msg for msg in sender_bus.log.values))
                self.assertTrue(any(x[0] == "إرسال" and x[1] == huge.name and x[-1] == "مكتمل" for x in sender_bus.transfer.values))
            finally:
                receiver.stop()

    def _free_port(self):
        with socket.socket() as probe:
            probe.bind(("127.0.0.1", 0))
            return probe.getsockname()[1]

    def test_sender_waits_for_receiver_confirmation(self):
        """A file is 'مكتمل' on the sender only after the receiver saved it (V5)."""
        with tempfile.TemporaryDirectory() as temp:
            root = Path(temp); source = root / "game.apk"; source.write_bytes(b"G" * 200000)
            port = self._free_port(); saved = threading.Event(); events = []
            server = socket.socket(); server.bind(("127.0.0.1", port)); server.listen(1)
            def slow_receiver():
                while True:
                    conn, _ = server.accept()
                    if satlink.read_utf(conn) == satlink.ACK_PROTOCOL: break
                    conn.close()  # behaves like an older receiver for the encrypted V6 header
                with conn:
                    satlink.read_utf(conn); satlink.read_int(conn); satlink.read_long(conn)
                    satlink.write_bool(conn, True)
                    satlink.read_utf(conn); size = satlink.read_long(conn); satlink.write_long(conn, 0)
                    satlink.read_exact(conn, size)
                    time.sleep(0.5)  # still writing the file to disk
                    events.append("saved"); saved.set()
                    satlink.write_long(conn, size)
            t = threading.Thread(target=slow_receiver, daemon=True); t.start()
            bus = Bus()
            original = bus.transfer.emit
            def record(*values):
                if values[-1] == "مكتمل": events.append("sender-complete")
                original(*values)
            bus.transfer.emit = record
            satlink.Sender(bus)._send_android_protocol("127.0.0.1", port, [str(source)])
            t.join(5); server.close()
            self.assertEqual(events, ["saved", "sender-complete"])

    def test_legacy_receiver_fallback(self):
        """An old receiver that closes on the V5 header still gets the files via V3."""
        with tempfile.TemporaryDirectory() as temp:
            root = Path(temp); source = root / "video.mp4"; source.write_bytes(b"V" * 5000)
            port = self._free_port(); got = {}
            server = socket.socket(); server.bind(("127.0.0.1", port)); server.listen(4)
            def old_receiver():
                for _ in range(3):
                    conn, _ = server.accept()
                    with conn:
                        header = satlink.read_utf(conn)
                        if header != satlink.ANDROID_PROTOCOL: continue  # old versions just hang up
                        satlink.read_utf(conn); satlink.read_int(conn); satlink.read_long(conn)
                        satlink.write_bool(conn, True)
                        name = satlink.read_utf(conn); size = satlink.read_long(conn); satlink.write_long(conn, 0)
                        got[name] = satlink.read_exact(conn, size)
                        return
            t = threading.Thread(target=old_receiver, daemon=True); t.start()
            bus = Bus()
            satlink.Sender(bus)._send_android_protocol("127.0.0.1", port, [str(source)])
            t.join(5); server.close()
            self.assertEqual(got.get("video.mp4"), source.read_bytes())
            self.assertFalse(any("فشل الإرسال" in m for m in bus.log.values))

    def _proxy(self, target_port, cut_after):
        """TCP proxy; the first connection is cut after cut_after bytes from the sender."""
        srv = socket.socket(); srv.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
        srv.bind(("127.0.0.1", 0)); srv.listen(16); state = {"first": True, "cut": False}
        def pipe(a, b, limit):
            n = 0
            try:
                while True:
                    d = a.recv(65536)
                    if not d: break
                    if limit is not None and n + len(d) > limit:
                        b.sendall(d[:limit - n]); state["cut"] = True; break
                    b.sendall(d); n += len(d)
            except OSError: pass
            for x in (a, b):
                try: x.shutdown(socket.SHUT_RDWR)
                except OSError: pass
        def loop():
            while True:
                try: client, _ = srv.accept()
                except OSError: return
                upstream = socket.create_connection(("127.0.0.1", target_port))
                limit = cut_after if state["first"] else None; state["first"] = False
                threading.Thread(target=pipe, args=(client, upstream, limit), daemon=True).start()
                threading.Thread(target=pipe, args=(upstream, client, None), daemon=True).start()
        threading.Thread(target=loop, daemon=True).start()
        return srv, state

    def _start_receiver(self, save, decide=None):
        satlink.downloads_received_dir = lambda: save
        satlink.ANDROID_TCP_PORT = self._free_port()
        bus = Bus(); receiver = satlink.ReceiverServer(bus); receiver.decide = decide; receiver.start()
        time.sleep(0.15)
        return receiver, bus

    def _make_files(self, root, sizes):
        out = []
        for name, size in sizes:
            p = root / name; p.write_bytes(os.urandom(size)); out.append(p)
        return out

    def _assert_saved(self, save, sources):
        for p in sources: self._wait_for(lambda p=p: (save / p.name).exists())
        self.assertEqual(sorted(x.name for x in save.iterdir() if x.is_file()), sorted(p.name for p in sources))
        for p in sources: self.assertEqual((save / p.name).read_bytes(), p.read_bytes())

    def test_multi_file_batch_resumes_after_drop(self):
        """Video + app + game: the connection drops in the middle of the 2nd file and
        the sender reconnects, skips the confirmed file and finishes the rest."""
        with tempfile.TemporaryDirectory() as temp:
            root = Path(temp); save = root / "save"; save.mkdir()
            sources = self._make_files(root, (("film.mp4", 900000), ("app.apk", 700000), ("game.obb", 400000)))
            receiver, _ = self._start_receiver(save)
            proxy, state = self._proxy(satlink.ANDROID_TCP_PORT, 900000 + 300000)
            try:
                bus = Bus()
                with patch.object(satlink.time, "sleep", lambda *_: None):
                    satlink.Sender(bus)._send_android_protocol("127.0.0.1", proxy.getsockname()[1], [str(p) for p in sources])
                self.assertTrue(state["cut"])
                self._assert_saved(save, sources)
                self.assertTrue(any("إعادة المحاولة" in m for m in bus.log.values))
            finally:
                proxy.close(); receiver.stop()

    @needs_crypto
    def test_encrypted_transfer_and_matching_code(self):
        with tempfile.TemporaryDirectory() as temp:
            root = Path(temp); save = root / "save"; save.mkdir()
            sources = self._make_files(root, (("a.bin", 5000), ("b.bin", 0), ("c.bin", 70000)))
            seen = []
            receiver, _ = self._start_receiver(save, lambda req: seen.append(req) or satlink.DECISION_ACCEPT)
            try:
                bus = Bus(); bus.verify = Event()
                satlink.Sender(bus)._send_android_protocol("127.0.0.1", satlink.ANDROID_TCP_PORT, [str(p) for p in sources])
                self._assert_saved(save, sources)
                self.assertEqual(len(seen), 1)
                self.assertFalse(seen[0]["legacy"])
                self.assertRegex(seen[0]["code"], r"^\d{4}$")
                self.assertEqual(bus.verify.values[-1][1], seen[0]["code"])
            finally:
                receiver.stop()

    @needs_crypto
    def test_reject_and_trusted_device(self):
        with tempfile.TemporaryDirectory() as temp:
            root = Path(temp); save = root / "save"; save.mkdir()
            with patch.object(satlink, "settings_path", return_value=root / "cfg" / "settings.json"):
                satlink._identity.clear()
                a, = self._make_files(root, (("one.bin", 1000),))
                answers = [satlink.DECISION_REJECT, satlink.DECISION_TRUST]; asked = []
                receiver, _ = self._start_receiver(save, lambda req: asked.append(req) or answers.pop(0))
                try:
                    bus = Bus(); satlink.Sender(bus)._send_android_protocol("127.0.0.1", satlink.ANDROID_TCP_PORT, [str(a)])
                    self.assertTrue(any("رفض" in m for m in bus.log.values)); self.assertFalse((save / "one.bin").exists())
                    satlink.Sender(Bus())._send_android_protocol("127.0.0.1", satlink.ANDROID_TCP_PORT, [str(a)])
                    self._wait_for(lambda: (save / "one.bin").exists())
                    self.assertEqual(len(satlink.trusted_devices()), 1)
                    # third time: trusted, no question asked
                    satlink.Sender(Bus())._send_android_protocol("127.0.0.1", satlink.ANDROID_TCP_PORT, [str(a)])
                    self._wait_for(lambda: (save / "one_1.bin").exists())
                    self.assertEqual(len(asked), 2)
                finally:
                    receiver.stop(); satlink._identity.clear()

    @needs_crypto
    def test_parallel_big_file_with_drop(self):
        with tempfile.TemporaryDirectory() as temp:
            root = Path(temp); save = root / "save"; save.mkdir()
            sources = self._make_files(root, (("small.txt", 3000), ("movie.mkv", 3_000_000), ("tail.bin", 9000)))
            receiver, _ = self._start_receiver(save)
            try:
                with patch.object(satlink, "PARALLEL_MIN", 1_000_000), patch.object(satlink, "BIG_FILE", 2_000_000):
                    bus = Bus(); satlink.Sender(bus)._send_android_protocol("127.0.0.1", satlink.ANDROID_TCP_PORT, [str(p) for p in sources])
                    self._assert_saved(save, sources)
                    self.assertFalse(any("فشل" in m for m in bus.log.values))
                    # now cut one range connection mid-way: must resume and still be identical
                    for p in sources: (save / p.name).unlink()
                    receiver.recent.clear()
                    proxy, state = self._proxy(satlink.ANDROID_TCP_PORT, 3000 + 600)  # the main stream survives; first conn is main
                    proxy.close()
                    real_open = satlink.Sender._open_tls; calls = {"n": 0}
                    def flaky_open(sender, host, port, header):
                        s = real_open(sender, host, port, header)
                        if header == satlink.RANGE_PROTOCOL:
                            calls["n"] += 1
                            if calls["n"] == 2:
                                real_sendall = s.sendall; sent = {"n": 0}
                                def cut(data, *args):
                                    sent["n"] += len(data)
                                    if sent["n"] > 400_000: s.shutdown(socket.SHUT_RDWR); raise ConnectionResetError("cut")
                                    return real_sendall(data, *args)
                                s.sendall = cut
                        return s
                    bus2 = Bus()
                    with patch.object(satlink.Sender, "_open_tls", flaky_open), patch.object(satlink.time, "sleep", lambda *_: None):
                        satlink.Sender(bus2)._send_android_protocol("127.0.0.1", satlink.ANDROID_TCP_PORT, [str(p) for p in sources])
                    self.assertTrue(any("إعادة المحاولة" in m for m in bus2.log.values), bus2.log.values)
                    self._assert_saved(save, sources)
                    self.assertFalse(list(save.glob(".satlink_parts/*.json")))
            finally:
                receiver.stop()

    def test_discovery_finds_slow_phone_and_remembers_it(self):
        """A phone on Wi-Fi power saving that answers after 0.7 s is still found, and
        devices found (or typed) before are checked first on the next search."""
        with tempfile.TemporaryDirectory() as temp:
            with patch.object(satlink, "settings_path", return_value=Path(temp) / "settings.json"):
                srv = socket.socket(); srv.bind(("127.0.0.1", 0)); srv.listen(4); port = srv.getsockname()[1]
                def slow_phone():
                    while True:
                        try: conn, _ = srv.accept()
                        except OSError: return
                        with conn:
                            if satlink.read_utf(conn) == satlink.PING_PROTOCOL:
                                time.sleep(0.7)
                                satlink.write_utf(conn, "SatLink - Slow Phone"); satlink.write_int(conn, port)
                threading.Thread(target=slow_phone, daemon=True).start()
                try:
                    self.assertEqual(satlink.Discovery.probe("127.0.0.1", port)["name"], "SatLink - Slow Phone")
                    satlink.remember_device("SatLink - Slow Phone", "127.0.0.1", port)
                    bus = Bus(); d = satlink.Discovery(bus)
                    with patch.object(satlink, "local_ipv4_addresses", return_value=["10.255.255.1"]), \
                         patch.object(satlink.Discovery, "_udp_scan", lambda self: None), \
                         patch.object(satlink.Discovery, "_subnet_ping_scan", lambda self, stop=None: None):
                        d.start()
                        self._wait_for(lambda: bool(bus.devices.values))
                    d.stop()
                    self.assertEqual(bus.devices.values[-1][0]["name"], "SatLink - Slow Phone")
                finally:
                    srv.close()

    def _wait_for(self, predicate):
        deadline = time.monotonic() + 5
        while time.monotonic() < deadline:
            if predicate(): return
            time.sleep(0.02)
        self.fail("Timed out waiting for transfer")


@needs_crypto
class UpdateTests(unittest.TestCase):
    """Signed update.json: accepted with the right key, refused when forged or when the EXE differs."""
    def setUp(self):
        import base64, hashlib, http.server, functools
        from cryptography.hazmat.primitives import hashes, serialization
        from cryptography.hazmat.primitives.asymmetric import ec
        self.key = ec.generate_private_key(ec.SECP256R1())
        der = self.key.public_key().public_bytes(serialization.Encoding.DER, serialization.PublicFormat.SubjectPublicKeyInfo)
        self.pub = patch.object(satlink, "UPDATE_PUBLIC_KEY", base64.b64encode(der).decode()); self.pub.start()
        self.ver = patch.object(satlink, "APP_VERSION", "5.3"); self.ver.start()
        self.root = Path(tempfile.mkdtemp())
        exe = os.urandom(300000); name = f"SatLink-Share-PRO-PC-{satlink.update_arch()}.exe"
        (self.root / name).write_bytes(exe)
        self.manifest = {"tag": "v9", "android": {}, "pc": {"version": "5.4",
                         satlink.update_arch(): {"file": name, "size": len(exe), "sha256": hashlib.sha256(exe).hexdigest()}}}
        self.publish(self.manifest)
        handler = functools.partial(http.server.SimpleHTTPRequestHandler, directory=str(self.root))
        handler.log_message = lambda *a: None
        self.httpd = http.server.ThreadingHTTPServer(("127.0.0.1", 0), handler)
        threading.Thread(target=self.httpd.serve_forever, daemon=True).start()
        self.base = f"http://127.0.0.1:{self.httpd.server_address[1]}/"

    def publish(self, manifest, sign=True):
        from cryptography.hazmat.primitives import hashes
        from cryptography.hazmat.primitives.asymmetric import ec
        data = json.dumps(manifest).encode()
        (self.root / "update.json").write_bytes(data)
        if sign: (self.root / "update.json.sig").write_bytes(self.key.sign(data, ec.ECDSA(hashes.SHA256())))

    def tearDown(self):
        self.httpd.shutdown(); self.httpd.server_close(); self.pub.stop(); self.ver.stop()

    def test_newer_signed_update_downloads_and_verifies(self):
        info = satlink.check_for_update(self.base)
        self.assertEqual(info["version"], "5.4")
        path = satlink.download_update(info)
        self.assertEqual(path.stat().st_size, info["size"]); path.unlink()

    def test_same_version_is_up_to_date(self):
        with patch.object(satlink, "APP_VERSION", "5.4"):
            self.assertIsNone(satlink.check_for_update(self.base))

    def test_forged_manifest_is_refused(self):
        signature = (self.root / "update.json.sig").read_bytes()
        forged = dict(self.manifest, pc=dict(self.manifest["pc"], version="9.9"))
        self.publish(forged, sign=False)
        (self.root / "update.json.sig").write_bytes(signature)
        with self.assertRaises(satlink.UpdateError): satlink.check_for_update(self.base)

    def test_unsigned_manifest_is_refused(self):
        (self.root / "update.json.sig").unlink()
        with self.assertRaises(satlink.UpdateError): satlink.check_for_update(self.base)

    def test_tampered_exe_is_refused(self):
        info = satlink.check_for_update(self.base)
        info["sha256"] = "0" * 64
        with self.assertRaises(satlink.UpdateError): satlink.download_update(info)

    def test_version_compare(self):
        self.assertGreater(satlink.version_tuple("5.10"), satlink.version_tuple("5.9"))

if __name__ == "__main__": unittest.main()
