#!/usr/bin/env python3
from PIL import Image, ImageDraw, ImageFont
import json
import os
import sys

BG = "#07080D"

DENSITIES = {
    "hdpi": (72, 162, 36),
    "xhdpi": (96, 216, 48),
    "xxhdpi": (144, 324, 72),
    "xxxhdpi": (192, 432, 96),
}

ADAPTIVE_XML = """<?xml version="1.0" encoding="utf-8"?>
<adaptive-icon xmlns:android="http://schemas.android.com/apk/res/android">
    <background android:drawable="@mipmap/ic_launcher_background" />
    <foreground android:drawable="@mipmap/ic_launcher_foreground" />
</adaptive-icon>
"""

ADAPTIVE_SAFE_RADIUS = (36.0 / 108.0) * 0.92
MARK_MAX_NORM_RADIUS = 0.7044
ADAPTIVE_INK_FRACTION = ADAPTIVE_SAFE_RADIUS / MARK_MAX_NORM_RADIUS


def _load_mark() -> Image.Image:
    here = os.path.dirname(os.path.abspath(__file__))
    return Image.open(os.path.join(here, "appicon-mark.png")).convert("RGBA")


def _fit_mark(mark: Image.Image, target_w: int, target_h: int) -> Image.Image:
    scale = min(target_w / mark.width, target_h / mark.height)
    w = max(1, round(mark.width * scale))
    h = max(1, round(mark.height * scale))
    return mark.resize((w, h), Image.LANCZOS)


def _paste_mark(canvas: Image.Image, mark: Image.Image, cx: float, cy: float, span: float, mono: bool) -> None:
    fitted = _fit_mark(mark, round(span), round(span))
    if mono:
        alpha = fitted.getchannel("A")
        solid = Image.new("RGBA", fitted.size, (255, 255, 255, 255))
        solid.putalpha(alpha)
        fitted = solid
    x = round(cx - fitted.width / 2.0)
    y = round(cy - fitted.height / 2.0)
    canvas.alpha_composite(fitted, (x, y))


def tile(size: int, mark: Image.Image) -> Image.Image:
    ss = 4
    s = size * ss
    img = Image.new("RGBA", (s, s), (0, 0, 0, 0))
    d = ImageDraw.Draw(img)
    u = s / 32.0
    d.rounded_rectangle([0, 0, s - 1, s - 1], radius=7 * u, fill=BG)
    d.rounded_rectangle(
        [0.6 * u, 0.6 * u, s - 1 - 0.6 * u, s - 1 - 0.6 * u],
        radius=6.5 * u,
        outline=(34, 211, 238, 32),
        width=max(1, round(0.35 * u)),
    )
    _paste_mark(img, mark, s / 2.0, s / 2.0, s * 0.56, mono=False)
    return img.resize((size, size), Image.LANCZOS)


def adaptive_background(size: int) -> Image.Image:
    return Image.new("RGBA", (size, size), BG)


def adaptive_foreground(size: int, mark: Image.Image) -> Image.Image:
    img = Image.new("RGBA", (size, size), (0, 0, 0, 0))
    _paste_mark(img, mark, size / 2.0, size / 2.0, size * ADAPTIVE_INK_FRACTION, mono=False)
    return img


def qs_tile(size: int, mark: Image.Image) -> Image.Image:
    img = Image.new("RGBA", (size, size), (0, 0, 0, 0))
    _paste_mark(img, mark, size / 2.0, size / 2.0, size * 0.72, mono=True)
    return img


def ios_icon(size: int, mark: Image.Image) -> Image.Image:
    img = Image.new("RGBA", (size, size), BG)
    _paste_mark(img, mark, size / 2.0, size / 2.0, size * 0.58, mono=False)
    return img.convert("RGB")


def tv_banner(mark: Image.Image) -> Image.Image:
    w, h = 320, 180
    ss = 4
    img = Image.new("RGBA", (w * ss, h * ss), BG)
    _paste_mark(img, mark, 68 * ss, h * ss / 2.0, h * ss * 0.44, mono=False)

    d = ImageDraw.Draw(img)
    font = None
    for path in (
        "/usr/share/fonts/TTF/DejaVuSans-Bold.ttf",
        "/usr/share/fonts/truetype/dejavu/DejaVuSans-Bold.ttf",
    ):
        if os.path.exists(path):
            font = ImageFont.truetype(path, 34 * ss)
            break
    if font is None:
        font = ImageFont.load_default()
    bbox = d.textbbox((0, 0), "MultiLane", font=font)
    th = bbox[3] - bbox[1]
    ty = (h * ss - th) / 2.0 - bbox[1]
    d.text((120 * ss, ty), "MultiLane", fill="#F1F5F9", font=font)
    return img.convert("RGB").resize((w, h), Image.LANCZOS)


def save(img: Image.Image, path: str) -> None:
    os.makedirs(os.path.dirname(path), exist_ok=True)
    img.save(path)
    print(f"wrote {path} {img.size}")


def main(root: str) -> None:
    mark = _load_mark()
    res = os.path.join(root, "androidApp/src/main/res")

    for dpi, (legacy_px, adaptive_px, tile_px) in DENSITIES.items():
        base = os.path.join(res, f"mipmap-{dpi}")
        save(tile(legacy_px, mark), os.path.join(base, "ic_launcher.png"))
        save(adaptive_background(adaptive_px), os.path.join(base, "ic_launcher_background.png"))
        save(adaptive_foreground(adaptive_px, mark), os.path.join(base, "ic_launcher_foreground.png"))
        save(qs_tile(tile_px, mark), os.path.join(base, "ic_qs_tile.png"))

    xml_dir = os.path.join(res, "mipmap-anydpi-v26")
    os.makedirs(xml_dir, exist_ok=True)
    xml_path = os.path.join(xml_dir, "ic_launcher.xml")
    with open(xml_path, "w") as fh:
        fh.write(ADAPTIVE_XML)
    print(f"wrote {xml_path}")

    play_icon = tile(512, mark)
    save(play_icon, os.path.join(res, "playstore_icon.png"))
    flat_play = Image.new("RGB", play_icon.size, BG)
    flat_play.paste(play_icon, (0, 0), play_icon)
    save(flat_play, os.path.join(root, "docs/play/icon-512.png"))

    save(tv_banner(mark), os.path.join(res, "drawable-xhdpi/tv_banner.png"))

    icons = os.path.join(root, "desktopApp/appIcons")
    save(tile(512, mark), os.path.join(icons, "LinuxIcon.png"))

    master = tile(1024, mark)
    ico_path = os.path.join(icons, "WindowsIcon.ico")
    master.save(
        ico_path,
        sizes=[(16, 16), (24, 24), (32, 32), (48, 48), (64, 64), (128, 128), (256, 256)],
    )
    print(f"wrote {ico_path}")

    icns_path = os.path.join(icons, "MacosIcon.icns")
    master.save(icns_path)
    print(f"wrote {icns_path}")

    appiconset = os.path.join(root, "iosApp/iosApp/Assets.xcassets/AppIcon.appiconset")
    save(ios_icon(1024, mark), os.path.join(appiconset, "AppIcon1024.png"))

    with open(os.path.join(root, "iosApp/iosApp/Assets.xcassets/Contents.json"), "w") as fh:
        json.dump({"info": {"author": "xcode", "version": 1}}, fh, indent=2)
        fh.write("\n")
    with open(os.path.join(appiconset, "Contents.json"), "w") as fh:
        json.dump(
            {
                "images": [
                    {
                        "filename": "AppIcon1024.png",
                        "idiom": "universal",
                        "platform": "ios",
                        "size": "1024x1024",
                    }
                ],
                "info": {"author": "xcode", "version": 1},
            },
            fh,
            indent=2,
        )
        fh.write("\n")
    print("wrote iOS asset catalog")


if __name__ == "__main__":
    main(sys.argv[1] if len(sys.argv) > 1 else ".")
