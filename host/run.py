"""Launch the Sensor Forward PC host application (CustomTkinter GUI).

Usage:
    python host/run.py
    python host/run.py --data-dir D:/my_sessions
    python host/run.py --smoke        # start UI, auto-close shortly (self-test)
"""
from __future__ import annotations

import argparse
import os
import sys
from pathlib import Path

HERE = Path(__file__).resolve().parent
if str(HERE) not in sys.path:
    sys.path.insert(0, str(HERE))


def main() -> int:
    parser = argparse.ArgumentParser(description="Sensor Forward 上位机")
    parser.add_argument("--data-dir", default=None, help="覆盖默认的 host/data 目录")
    parser.add_argument("--smoke", action="store_true", help="启动后 1.5 秒自动关闭（用于自检）")
    parser.add_argument("--no-firewall", action="store_true", help="不自动检测/申请放行 Windows 防火墙")
    args = parser.parse_args()
    if args.data_dir:
        os.environ["SENSOR_HOST_DATA"] = str(Path(args.data_dir).resolve())

    from sensor_host.app import HostApp

    auto_fw = not (args.no_firewall or args.smoke)
    app = HostApp(auto_firewall=auto_fw)
    if args.smoke:
        app.after(1500, app._on_close)
    app.mainloop()
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
