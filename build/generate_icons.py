#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""生成「手机同屏」统一应用图标：Windows ICO + Android mipmap PNG。"""
from PIL import Image, ImageDraw
import os

ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
BLUE_TOP = (37, 99, 235)     # #2563EB
BLUE_BOTTOM = (29, 78, 216)  # #1D4ED8
WHITE = (255, 255, 255)


def _gradient(S, c1, c2):
    g = Image.new("RGB", (S, S))
    d = ImageDraw.Draw(g)
    for y in range(S):
        t = y / max(1, S - 1)
        col = tuple(int(c1[i] * (1 - t) + c2[i] * t) for i in range(3))
        d.line([(0, y), (S, y)], fill=col)
    return g


def render(size, round_mask=False):
    """渲染图标：圆角方形蓝底渐变 + 白色显示器外形。"""
    SS = max(size * 4, 512)  # 超采样保证小尺寸清晰
    grad = _gradient(SS, BLUE_TOP, BLUE_BOTTOM)
    mask = Image.new("L", (SS, SS), 0)
    md = ImageDraw.Draw(mask)
    if round_mask:
        md.ellipse([0, 0, SS - 1, SS - 1], fill=255)
    else:
        md.rounded_rectangle([0, 0, SS - 1, SS - 1], radius=int(SS * 0.22), fill=255)

    img = Image.new("RGBA", (SS, SS), (0, 0, 0, 0))
    img.paste(grad, (0, 0), mask)
    d = ImageDraw.Draw(img)

    def P(v):
        return v / 1024 * SS

    sw = max(1, int(P(58)))  # 描边宽度，保证小尺寸依然清晰

    # 显示器屏幕轮廓（整体图形包围盒 y:205~820，中心 512.5，水平中心 512，严格居中）
    d.rounded_rectangle([P(210), P(205), P(814), P(645)], radius=int(P(48)),
                        outline=WHITE, width=sw)

    # 显示器支架与底座
    d.rounded_rectangle([P(470), P(640), P(554), P(770)], radius=int(P(18)), fill=WHITE)
    d.rounded_rectangle([P(350), P(760), P(674), P(820)], radius=int(P(24)), fill=WHITE)

    return img.resize((size, size), Image.LANCZOS)


def main():
    build = os.path.join(ROOT, "build")
    os.makedirs(build, exist_ok=True)

    # Windows ICO：多尺寸
    sizes = [16, 24, 32, 48, 64, 128, 256]
    render(256).save(os.path.join(build, "icon.ico"), format="ICO",
                     sizes=[(s, s) for s in sizes])

    # 预览（供人工检查）
    render(512).save(os.path.join(build, "icon_preview.png"))

    # Android mipmap：方形 + 圆形
    res = os.path.join(ROOT, "android", "app", "src", "main", "res")
    densities = {"mdpi": 48, "hdpi": 72, "xhdpi": 96, "xxhdpi": 144, "xxxhdpi": 192}
    for name, sz in densities.items():
        folder = os.path.join(res, "mipmap-" + name)
        os.makedirs(folder, exist_ok=True)
        render(sz).save(os.path.join(folder, "ic_launcher.png"))
        render(sz, round_mask=True).save(os.path.join(folder, "ic_launcher_round.png"))

    print("icons generated")


if __name__ == "__main__":
    main()
