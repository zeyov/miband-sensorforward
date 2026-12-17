"""Background UDP / TCP receiver threads. Only pushes raw bytes into a queue;
the Tk main thread drains it, so no Tk calls happen from worker threads."""
from __future__ import annotations

import queue
import socket
import threading
from typing import List, Optional, Tuple


class NetworkReceiver:
    def __init__(self) -> None:
        self.mode = "UDP"
        self.host = "0.0.0.0"
        self.port = 9000
        self._running = False
        self._stop_evt = threading.Event()
        self._thread: Optional[threading.Thread] = None
        self._sock: Optional[socket.socket] = None
        self._client: Optional[socket.socket] = None
        self._q: "queue.Queue[Tuple[bytes, tuple]]" = queue.Queue(maxsize=4000)
        self.packets = 0
        self.bytes_total = 0
        self.connections = 0
        self.tcp_connected = False
        self.last_client: Optional[tuple] = None
        self.last_error = ""
        self._lock = threading.Lock()

    @property
    def running(self) -> bool:
        return self._running

    def configure(self, mode: str, host: str, port: int) -> None:
        if self._running:
            return
        self.mode = "TCP" if str(mode).upper() == "TCP" else "UDP"
        self.host = host.strip() or "0.0.0.0"
        self.port = int(port)

    def bound_address(self) -> Tuple[str, int]:
        sock = self._sock
        if sock is not None:
            try:
                addr = sock.getsockname()
                return str(addr[0]), int(addr[1])
            except OSError:
                pass
        return self.host, self.port

    def start(self) -> bool:
        if self._running:
            return True
        self.last_error = ""
        self.packets = 0
        self.bytes_total = 0
        self.connections = 0
        self.tcp_connected = False
        self.last_client = None
        self._clear_queue()
        self._stop_evt.clear()
        try:
            if self.mode == "UDP":
                sock = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
                sock.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
                sock.bind((self.host, self.port))
                sock.settimeout(0.4)
            else:
                sock = socket.socket(socket.AF_INET, socket.SOCK_STREAM)
                sock.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
                sock.bind((self.host, self.port))
                sock.listen(4)
                sock.settimeout(0.4)
            self._sock = sock
        except OSError as exc:
            self.last_error = str(exc)
            try:
                sock.close()  # type: ignore[possibly-undefined]
            except Exception:
                pass
            return False
        self._running = True
        target = self._run_udp if self.mode == "UDP" else self._run_tcp
        self._thread = threading.Thread(target=target, daemon=True, name="sensor-forward-receiver")
        self._thread.start()
        return True

    def stop(self) -> None:
        self._running = False
        self._stop_evt.set()
        with self._lock:
            for s in (self._client, self._sock):
                if s is not None:
                    try:
                        s.close()
                    except OSError:
                        pass
            self._client = None
            self._sock = None
        thread = self._thread
        self._thread = None
        if thread is not None and thread is not threading.current_thread():
            thread.join(timeout=1.5)
        self.tcp_connected = False

    def drain(self, max_items: int = 400) -> List[Tuple[bytes, tuple]]:
        items: List[Tuple[bytes, tuple]] = []
        for _ in range(max_items):
            try:
                items.append(self._q.get_nowait())
            except queue.Empty:
                break
        return items

    def _clear_queue(self) -> None:
        while True:
            try:
                self._q.get_nowait()
            except queue.Empty:
                break

    def _enqueue(self, data: bytes, addr: tuple) -> None:
        self.packets += 1
        self.bytes_total += len(data)
        try:
            if self._q.full():
                self._q.get_nowait()
            self._q.put_nowait((data, addr))
        except queue.Empty:
            pass
        except queue.Full:
            pass

    def _run_udp(self) -> None:
        while self._running and not self._stop_evt.is_set():
            sock = self._sock
            if sock is None:
                break
            try:
                data, addr = sock.recvfrom(65535)
            except socket.timeout:
                continue
            except OSError:
                break
            self.last_client = addr
            self._enqueue(data, addr)

    def _run_tcp(self) -> None:
        while self._running and not self._stop_evt.is_set():
            server = self._sock
            if server is None:
                break
            try:
                conn, addr = server.accept()
            except socket.timeout:
                continue
            except OSError:
                break
            conn.settimeout(0.4)
            with self._lock:
                self._client = conn
            self.tcp_connected = True
            self.connections += 1
            self.last_client = addr
            try:
                while self._running and not self._stop_evt.is_set():
                    try:
                        data = conn.recv(65535)
                    except socket.timeout:
                        continue
                    except OSError:
                        break
                    if not data:
                        break
                    self._enqueue(data, addr)
            finally:
                self.tcp_connected = False
                with self._lock:
                    self._client = None
                try:
                    conn.close()
                except OSError:
                    pass
