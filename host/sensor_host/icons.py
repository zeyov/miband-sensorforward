"""Procedurally drawn toolbar/sidebar icons (PIL, transparent RGBA)."""
from __future__ import annotations

from PIL import Image, ImageDraw

_W = 128
_S = _W / 100.0


def _px(points):
    return [(x * _S, y * _S) for x, y in points]


def make_icon(name: str, color: str = "#14213A", size: int = 64) -> Image.Image:
    img = Image.new("RGBA", (_W, _W), (0, 0, 0, 0))
    d = ImageDraw.Draw(img)
    w = lambda v: max(1, int(round(v * _S)))

    def line(points, width=10, fill=None):
        d.line(_px(points), fill=fill or color, width=w(width), joint="curve")

    def box(bounds, radius=0, outline=None, width=10, fill=None):
        x0, y0, x1, y1 = [v * _S for v in bounds]
        if radius:
            d.rounded_rectangle([x0, y0, x1, y1], radius=radius * _S, outline=outline or color,
                                width=w(width) if outline else 0, fill=fill)
        else:
            d.rectangle([x0, y0, x1, y1], outline=outline or color, width=w(width), fill=fill)

    def circle(cx, cy, r, fill=None, outline=None, width=10):
        d.ellipse([(cx - r) * _S, (cy - r) * _S, (cx + r) * _S, (cy + r) * _S],
                  fill=fill, outline=outline or color, width=w(width))

    def poly(points, fill=None):
        d.polygon(_px(points), fill=fill or color)

    def arc(cx, cy, r, start, end, width=10):
        d.arc([(cx - r) * _S, (cy - r) * _S, (cx + r) * _S, (cy + r) * _S],
              start=start, end=end, fill=color, width=w(width))

    if name == "broadcast":
        circle(50, 76, 9, fill=color)
        arc(50, 76, 26, 225, 315, 11)
        arc(50, 76, 46, 225, 315, 11)
    elif name == "stop":
        box((26, 26, 74, 74), radius=8, fill=color)
    elif name == "record":
        circle(50, 50, 24, fill=color)
    elif name == "flag":
        line([(30, 16), (30, 86)], 11)
        poly([(34, 18), (82, 32), (34, 50)])
        line([(18, 86), (46, 86)], 10)
    elif name == "keyboard":
        box((8, 24, 92, 78), radius=9, outline=color, width=9)
        for x in (24, 40, 56, 72):
            circle(x, 42, 5, fill=color)
        line([(34, 61), (66, 61)], 9)
        circle(18, 61, 3.5, fill=color)
        circle(80, 61, 3.5, fill=color)
    elif name == "refresh":
        arc(50, 52, 32, 35, 325, 11)
        poly([(78, 14), (88, 38), (62, 36)])
    elif name == "folder":
        poly([(12, 26), (40, 26), (50, 38), (88, 38), (88, 84), (12, 84)])
    elif name == "trash":
        line([(18, 30), (82, 30)], 10)
        line([(38, 30), (38, 18), (62, 18), (62, 30)], 9)
        line([(28, 34), (34, 86), (66, 86), (72, 34)], 10)
        line([(43, 46), (45, 74)], 8)
        line([(57, 46), (55, 74)], 8)
    elif name == "file":
        line([(26, 14), (60, 14), (78, 34), (78, 86), (26, 86), (26, 14)], 9)
        line([(60, 14), (60, 34), (78, 34)], 8)
        line([(40, 52), (64, 52)], 8)
        line([(40, 66), (64, 66)], 8)
    elif name == "fit":
        for pts in ([(14, 34), (14, 14), (34, 14)], [(66, 14), (86, 14), (86, 34)],
                    [(86, 66), (86, 86), (66, 86)], [(34, 86), (14, 86), (14, 66)]):
            line(pts, 11)
    elif name == "undo":
        # arrow head + curved return path
        poly([(14, 44), (42, 24), (42, 64)])
        line([(38, 44), (58, 44), (74, 50), (82, 64), (78, 78), (64, 86), (42, 86)], 11)
    elif name == "clear_all":
        box((16, 16, 84, 84), radius=10, outline=color, width=9)
        line([(34, 34), (66, 66)], 11)
        line([(66, 34), (34, 66)], 11)
    elif name == "download":
        line([(50, 14), (50, 64)], 11)
        line([(30, 44), (50, 66), (70, 44)], 11)
        line([(18, 74), (18, 86), (82, 86), (82, 74)], 10)
    elif name == "plus":
        line([(50, 18), (50, 82)], 13)
        line([(18, 50), (82, 50)], 13)
    elif name == "shield":
        line([(50, 12), (82, 24), (82, 52), (50, 88), (18, 52), (18, 24), (50, 12)], 9)
        line([(34, 50), (46, 63), (68, 37)], 10)
    elif name == "check":
        line([(18, 52), (41, 76), (84, 26)], 13)
    elif name == "activity":
        line([(8, 54), (30, 54), (40, 26), (53, 78), (64, 42), (74, 54), (92, 54)], 10)
    elif name == "dot":
        circle(50, 50, 18, fill=color)
    else:
        circle(50, 50, 30, outline=color, width=9)
    return img.resize((size, size), Image.LANCZOS)
