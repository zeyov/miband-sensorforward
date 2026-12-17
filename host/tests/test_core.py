"""Core (non-GUI) tests for the host application. Run with:
    python -m unittest discover -s host/tests -v
"""
from __future__ import annotations

import json
import socket
import sys
import tempfile
import time
import unittest
from pathlib import Path

import numpy as np

HERE = Path(__file__).resolve().parent
HOST_ROOT = HERE.parent
if str(HOST_ROOT) not in sys.path:
    sys.path.insert(0, str(HOST_ROOT))

from sensor_host.labels import LabelStore  # noqa: E402
from sensor_host.protocol import Sample, StreamParser, parse_row  # noqa: E402
from sensor_host.receiver import NetworkReceiver  # noqa: E402
from sensor_host.session import (  # noqa: E402
    Annotation, SessionRecorder, build_full_annotations, compute_default_gaps,
    full_annotation_rows, list_sessions, load_annotations_csv, load_session_csv,
    save_annotations_csv, save_annotations_json,
)

HEADER = "# sensor-forward stream v1.1, format=csv, fields=device_time_ms,seq,x_g,y_g,z_g,|a|_g,lin_x,lin_y,lin_z,steps,activity\n"


def row(t: int, seq: int, x: float, y: float, z: float) -> str:
    mag = (x * x + y * y + z * z) ** 0.5
    return f"{t},{seq},{x:.4f},{y:.4f},{z:.4f},{mag:.4f},0.0000,0.0000,0.0000,0,静止\n"


class ProtocolTests(unittest.TestCase):
    def test_parse_row_phone_format(self):
        s = parse_row("1700000000000,42,1.0000,-0.5000,0.2500,1.1456,0.1,-0.2,0.3,7,步行")
        self.assertIsNotNone(s)
        self.assertEqual(s.device_time_ms, 1700000000000)
        self.assertEqual(s.seq, 42)
        self.assertAlmostEqual(s.x, 1.0)
        self.assertAlmostEqual(s.y, -0.5)
        self.assertAlmostEqual(s.z, 0.25)
        self.assertAlmostEqual(s.magnitude, 1.1456, places=3)

    def test_parse_row_invalid(self):
        self.assertIsNone(parse_row(""))
        self.assertIsNone(parse_row("a,b,c,d,e"))
        self.assertIsNone(parse_row("1,2,3"))

    def test_parser_handles_split_chunks_and_headers(self):
        p = StreamParser()
        payload = (HEADER + row(1000, 1, 0.1, 0.2, 1.0) + row(1060, 2, 0.2, 0.1, 0.99)).encode("utf-8")
        # split at arbitrary byte boundaries (mid-line, mid-header)
        out = []
        for i in range(0, len(payload), 7):
            out.extend(p.feed(payload[i:i + 7]))
        self.assertEqual(len(out), 2)
        self.assertEqual([s.seq for s in out], [1, 2])
        self.assertEqual(p.stats.samples, 2)
        self.assertEqual(p.stats.invalid, 0)
        self.assertEqual(p.stats.lost_frames, 0)

    def test_parser_seq_gaps_and_invalid_lines(self):
        p = StreamParser()
        text = HEADER + row(1000, 10, 0, 0, 1) + "garbage line\n" + row(1060, 13, 0, 0, 1) + row(1120, 12, 0, 0, 1)
        samples = p.feed(text.encode())
        self.assertEqual(len(samples), 3)
        self.assertEqual(p.stats.invalid, 1)
        self.assertEqual(p.stats.seq_gaps, 1)
        self.assertEqual(p.stats.lost_frames, 2)  # 10 -> 13 missing 11, 12
        self.assertEqual(p.stats.last_seq, 13)
        p.reset()
        self.assertEqual(p.stats.samples, 0)
        self.assertIsNone(p.stats.last_seq)


class SessionTests(unittest.TestCase):
    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory()
        self.root = Path(self.tmp.name)
        self.sessions = self.root / "sessions"

    def tearDown(self):
        self.tmp.cleanup()

    def _samples(self):
        return [
            Sample(1700000000000, 1, 0.1, 0.2, 1.0, 1700000000100),
            Sample(1700000000060, 2, 0.15, 0.18, 0.98, 1700000000160),
            Sample(1700000000120, 3, 0.12, 0.21, 1.01, 1700000000220),
        ]

    def test_recorder_roundtrip_and_meta(self):
        rec = SessionRecorder(self.sessions, "UDP", "0.0.0.0", 9000)
        folder = rec.start()
        self.assertTrue(rec.active)
        rec.write(self._samples())
        self.assertEqual(rec.sample_count, 3)
        out = rec.stop()
        self.assertEqual(out, folder)
        self.assertFalse(rec.active)
        raw = (folder / "raw.csv").read_text(encoding="utf-8")
        self.assertIn("# device_time_ms,seq,x_g,y_g,z_g,host_time_ms", raw)
        self.assertIn("1700000000000,1,0.1000,0.2000,1.0000,1700000000100", raw)
        meta = json.loads((folder / "meta.json").read_text(encoding="utf-8"))
        self.assertEqual(meta["sample_count"], 3)
        self.assertEqual(meta["duration_ms"], 120)
        self.assertEqual(meta["mode"], "UDP")
        self.assertAlmostEqual(meta["estimated_hz"], 16.667, places=2)
        self.assertEqual(meta["lost_frames"], 0)

        loaded = load_session_csv(folder / "raw.csv")
        self.assertEqual(loaded.sample_count, 3)
        self.assertEqual(loaded.name, folder.name)
        self.assertEqual(loaded.t0_ms, 1700000000000)
        self.assertAlmostEqual(loaded.t[0], 0.0)
        self.assertAlmostEqual(loaded.t[-1], 0.12, places=6)
        self.assertAlmostEqual(loaded.x[1], 0.15)
        self.assertAlmostEqual(loaded.sample_rate_hz, 2 / 0.12, places=2)
        self.assertEqual(loaded.dir, folder)
        self.assertEqual(list_sessions(self.sessions), [folder])
        # point count in a time range (inclusive bounds, order-insensitive)
        self.assertEqual(loaded.count_points(0.0, 0.0), 1)
        self.assertEqual(loaded.count_points(0.0, 0.06), 2)
        self.assertEqual(loaded.count_points(0.05, 0.12), 2)
        self.assertEqual(loaded.count_points(0.12, 0.0), 3)
        self.assertEqual(loaded.count_points(0.2, 1.0), 0)

    def test_recorder_seq_gap_and_phone_csv_import(self):
        rec = SessionRecorder(self.sessions, "TCP", "0.0.0.0", 9000)
        folder = rec.start()
        rec.write([
            Sample(2000, 1, 0.0, 0.0, 1.0, 10),
            Sample(2060, 4, 0.0, 0.0, 1.0, 20),
        ])
        rec.stop()
        loaded = load_session_csv(folder / "raw.csv")
        self.assertEqual(loaded.lost_frames, 2)
        self.assertEqual(loaded.seq_gaps, 1)

        # phone exported CSV (11 columns) can also be loaded directly
        phone = self.root / "sensor-20261217-120000.csv"
        phone.write_text(
            "# sensor-forward session, protocol v1\n"
            "# device_time_ms,seq,x_g,y_g,z_g,|a|_g,lin_x,lin_y,lin_z,steps,activity\n"
            + row(5000, 1, 0.0, 0.0, 1.0) + row(5060, 2, 0.1, 0.0, 0.99),
            encoding="utf-8",
        )
        data = load_session_csv(phone)
        self.assertEqual(data.sample_count, 2)
        self.assertIsNone(data.dir)
        self.assertEqual(data.annotations_path(), self.root / "sensor-20261217-120000_annotations.csv")

    def test_recorder_events_are_stored_separately_and_loaded(self):
        rec = SessionRecorder(self.sessions, "UDP", "0.0.0.0", 9000)
        folder = rec.start()
        self.assertTrue((folder / "events.csv").exists())
        rec.write(self._samples())
        m1 = rec.add_event(1700000000025, 0, "事件")
        m2 = rec.add_event(1700000000090, 1, "事件")
        self.assertIsNotNone(m1)
        self.assertIsNotNone(m2)
        self.assertEqual(rec.event_count, 2)
        rec.stop()

        ev_text = (folder / "events.csv").read_text(encoding="utf-8")
        self.assertIn("0,1700000000025,事件", ev_text)
        self.assertIn("1,1700000000090,事件", ev_text)
        meta = json.loads((folder / "meta.json").read_text(encoding="utf-8"))
        self.assertEqual(meta["event_count"], 2)
        self.assertEqual(meta["events_file"], "events.csv")

        loaded = load_session_csv(folder / "raw.csv")
        self.assertEqual(len(loaded.events), 2)
        self.assertEqual(loaded.events[0].index, 0)
        self.assertEqual(loaded.events[0].time_ms, 1700000000025)
        self.assertAlmostEqual(loaded.events[1].time_s(loaded.t0_ms), 0.09, places=6)
        # events are auxiliary only: no annotations are created from them
        self.assertEqual(loaded.annotations, [])
        rows = full_annotation_rows(loaded.raw_time_ms, loaded.annotations, "其他")
        self.assertEqual(len(rows), 1)
        self.assertEqual(rows[0]["label"], "其他")
        self.assertEqual(rows[0]["length"], 3)

        # session without events.csv still loads (events empty)
        folder2 = rec.start()
        rec.write(self._samples())
        rec.stop()
        (folder2 / "events.csv").unlink()
        self.assertEqual(load_session_csv(folder2 / "raw.csv").events, [])

    def test_annotations_csv_and_json_use_sample_indices_and_length(self):
        t0 = 1700000000000
        raw = t0 + np.arange(0, 6000, 100)  # 60 samples, 100 ms apart (0.0 .. 5.9 s)
        anns = [
            Annotation(t0 + 1000, t0 + 2500, "静止", "站着"),   # samples 10..25 -> [10, 26), 16 points
            Annotation(t0 + 3000, t0 + 4200, "顺时针", ""),     # samples 30..42 -> [30, 43), 13 points
        ]
        csv_path = self.root / "annotations.csv"
        save_annotations_csv(csv_path, anns, t0, raw)
        text = csv_path.read_text(encoding="utf-8-sig")
        self.assertIn("start_ms,end_ms,start_index,length,label,note", text)
        self.assertNotIn("start_s", text)
        self.assertNotIn("end_index", text)
        self.assertIn("1700000001000,1700000002500,10,16,静止,站着", text)
        self.assertIn("1700000003000,1700000004200,30,13,顺时针,", text)
        loaded = load_annotations_csv(csv_path)
        self.assertEqual(len(loaded), 2)
        self.assertEqual(loaded[0].label, "静止")
        self.assertEqual(loaded[0].duration_s(), 1.5)
        self.assertAlmostEqual(loaded[1].start_s(t0), 3.0)

        json_path = self.root / "annotations.json"
        save_annotations_json(json_path, anns, "session_demo", t0, 5.9, raw)
        payload = json.loads(json_path.read_text(encoding="utf-8"))
        self.assertEqual(payload["session"], "session_demo")
        self.assertEqual(payload["columns"], ["start_ms", "end_ms", "start_index", "length", "label", "note"])
        self.assertEqual(len(payload["annotations"]), 2)
        first = payload["annotations"][0]
        self.assertEqual((first["start_index"], first["length"]), (10, 16))
        for removed in ("start_s", "end_s", "duration_s", "end_index"):
            self.assertNotIn(removed, first)
        second = payload["annotations"][1]
        self.assertEqual(second["label"], "顺时针")
        self.assertEqual((second["start_index"], second["length"]), (30, 13))

    def test_full_annotation_rows_partition_samples_with_indices(self):
        t0 = 100000
        raw = t0 + np.arange(0, 7000, 1000)  # 7 samples at 0..6 s
        manuals = [
            Annotation(t0 + 1000, t0 + 2000, "静止", ""),      # samples 1..2
            Annotation(t0 + 3000, t0 + 4000, "顺时针", ""),    # samples 3..4
        ]
        rows = full_annotation_rows(raw, manuals)
        self.assertEqual(
            [(r["start_index"], r["length"], r["label"]) for r in rows],
            [
                (0, 1, "其他"),
                (1, 2, "静止"),
                (3, 2, "顺时针"),
                (5, 2, "其他"),
            ],
        )
        self.assertTrue(all("end_index" not in r for r in rows))
        self.assertEqual(sum(r["length"] for r in rows), 7)
        self.assertEqual((rows[0]["start_ms"], rows[0]["end_ms"]), (t0, t0))
        self.assertEqual((rows[3]["start_ms"], rows[3]["end_ms"]), (t0 + 5000, t0 + 6000))

        # no manual annotations -> one 其他 row covering every sample
        rows0 = full_annotation_rows(raw, [])
        self.assertEqual(len(rows0), 1)
        self.assertEqual((rows0[0]["start_index"], rows0[0]["length"], rows0[0]["label"]),
                         (0, 7, "其他"))

        # empty data
        self.assertEqual(full_annotation_rows(np.asarray([], dtype=np.int64), []), [])

        # manual annotation that contains no sample keeps length 0; 其他 still covers all samples
        raw2 = t0 + np.arange(0, 400, 100)  # samples at 0, 100, 200, 300 ms
        rows2 = full_annotation_rows(raw2, [Annotation(t0 + 40, t0 + 60, "静止", "")])
        zero = [r for r in rows2 if r["label"] == "静止"]
        self.assertEqual(len(zero), 1)
        self.assertEqual((zero[0]["start_index"], zero[0]["length"]), (1, 0))
        auto = [r for r in rows2 if r["label"] == "其他"]
        self.assertEqual(len(auto), 1)
        self.assertEqual((auto[0]["start_index"], auto[0]["length"]), (0, 4))

    def test_label_store_defaults_are_still_and_other(self):
        path = self.root / "labels.json"
        store = LabelStore(path)
        self.assertEqual(store.labels, ["静止", "其他"])
        self.assertTrue(path.exists())
        self.assertTrue(store.add("跳绳"))
        self.assertFalse(store.add("跳绳"))
        self.assertFalse(store.add("  "))
        store2 = LabelStore(path)
        self.assertEqual(store2.labels, ["静止", "其他", "跳绳"])
        self.assertTrue(store2.color("跳绳").startswith("#"))

    def test_label_store_drops_legacy_defaults_and_adds_other(self):
        path = self.root / "labels.json"
        path.write_text(json.dumps({
            "labels": [
                {"name": "静止", "color": "#DB2777"},
                {"name": "步行", "color": "#DB2777"},
                {"name": "跑步", "color": "#10B981"},
                {"name": "上下楼", "color": "#0284C7"},
                {"name": "其他", "color": "#0EA5E9"},
                {"name": "顺时针", "color": "#059669"},
            ]
        }, ensure_ascii=False), encoding="utf-8")
        store = LabelStore(path)
        self.assertEqual(store.labels, ["静止", "其他", "顺时针"])
        saved = json.loads(path.read_text(encoding="utf-8"))
        self.assertEqual([item["name"] for item in saved["labels"]], ["静止", "其他", "顺时针"])

        # file from the previous build without 其他 -> default 其他 is added, custom kept
        path.write_text(json.dumps({"labels": [
            {"name": "静止", "color": "#DB2777"},
            {"name": "顺时针", "color": "#059669"},
        ]}, ensure_ascii=False), encoding="utf-8")
        store2 = LabelStore(path)
        self.assertEqual(store2.labels, ["静止", "其他", "顺时针"])

    def test_full_annotations_fill_unannotated_time_with_other(self):
        t0 = 100000
        dur_s = 6.0
        # no manual annotations -> entire session is default 其他
        full = build_full_annotations([], t0, dur_s)
        self.assertEqual(len(full), 1)
        self.assertEqual(full[0].label, "其他")
        self.assertEqual(full[0].start_ms, t0)
        self.assertEqual(full[0].end_ms, t0 + 6000)

        manuals = [
            Annotation(t0 + 1000, t0 + 2500, "静止", "站着"),
            Annotation(t0 + 3000, t0 + 4000, "顺时针", ""),
        ]
        full = build_full_annotations(manuals, t0, dur_s)
        self.assertEqual(
            [(a.start_s(t0), a.end_s(t0), a.label) for a in full],
            [
                (0.0, 1.0, "其他"),
                (1.0, 2.5, "静止"),
                (2.5, 3.0, "其他"),
                (3.0, 4.0, "顺时针"),
                (4.0, 6.0, "其他"),
            ],
        )
        # overlapping annotations are unioned for gap computation
        gaps = compute_default_gaps([
            Annotation(t0 + 1000, t0 + 3000, "静止", ""),
            Annotation(t0 + 2000, t0 + 4000, "顺时针", ""),
        ], t0, dur_s)
        self.assertEqual(
            [(g.start_s(t0), g.end_s(t0)) for g in gaps],
            [(0.0, 1.0), (4.0, 6.0)],
        )
        # annotations partially outside the session are clipped when exporting
        full = build_full_annotations([Annotation(t0 - 500, t0 + 2000, "静止", "")], t0, dur_s)
        self.assertEqual([(a.start_s(t0), a.end_s(t0), a.label) for a in full],
                         [(0.0, 2.0, "静止"), (2.0, 6.0, "其他")])


class ReceiverTests(unittest.TestCase):
    def _wait_drain(self, rx: NetworkReceiver, timeout: float = 3.0):
        chunks = []
        deadline = time.time() + timeout
        while time.time() < deadline:
            chunks.extend(rx.drain())
            if chunks:
                break
            time.sleep(0.02)
        return chunks

    def test_udp_receive_and_parse(self):
        rx = NetworkReceiver()
        rx.configure("UDP", "127.0.0.1", 0)
        self.assertTrue(rx.start())
        try:
            host, port = rx.bound_address()
            self.assertGreater(port, 0)
            sock = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
            p = StreamParser()
            sock.sendto(HEADER.encode(), ("127.0.0.1", port))
            sock.sendto(row(1000, 1, 0.1, 0.2, 1.0).encode(), ("127.0.0.1", port))
            sock.sendto(row(1060, 2, 0.2, 0.1, 0.9).encode(), ("127.0.0.1", port))
            sock.close()
            chunks = []
            deadline = time.time() + 3.0
            while time.time() < deadline and rx.packets < 3:
                time.sleep(0.02)
            for data, _addr in rx.drain():
                chunks.extend(p.feed(data))
            self.assertEqual([s.seq for s in chunks], [1, 2])
            self.assertEqual(rx.packets, 3)
        finally:
            rx.stop()

    def test_tcp_receive_split_chunks(self):
        rx = NetworkReceiver()
        rx.configure("TCP", "127.0.0.1", 0)
        self.assertTrue(rx.start())
        try:
            host, port = rx.bound_address()
            sock = socket.create_connection(("127.0.0.1", port), timeout=2.0)
            payload = (HEADER + row(1000, 1, 0.1, 0.2, 1.0) + row(1060, 2, 0.2, 0.1, 0.9)).encode()
            sock.sendall(payload[:20])
            time.sleep(0.05)
            sock.sendall(payload[20:])
            p = StreamParser()
            samples = []
            deadline = time.time() + 3.0
            while time.time() < deadline and len(samples) < 2:
                for data, _addr in rx.drain():
                    samples.extend(p.feed(data))
                time.sleep(0.02)
            self.assertEqual([s.seq for s in samples], [1, 2])
            self.assertTrue(rx.tcp_connected)
            sock.close()
            deadline = time.time() + 2.0
            while time.time() < deadline and rx.tcp_connected:
                time.sleep(0.03)
            self.assertFalse(rx.tcp_connected)
        finally:
            rx.stop()


if __name__ == "__main__":
    unittest.main()
