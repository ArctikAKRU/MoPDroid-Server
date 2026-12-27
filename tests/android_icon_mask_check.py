#!/usr/bin/env python3
"""Host-only adaptive icon layer, safe-zone and launcher-mask checks."""
import hashlib
import math
import re
import sys
import tempfile
from pathlib import Path

REPO = Path(__file__).resolve().parent.parent
sys.path.insert(0, str(REPO / "tools"))
import android_icon_mask as icon  # noqa: E402

RES_DIR = REPO / "contrib/android/app/src/main/res"
ICON_PATH = RES_DIR / "mipmap-anydpi-v26/ic_launcher.xml"
# The owner's artwork as supplied. The app holds the same picture, smaller.
ARTWORK = REPO / "contrib/android/branding/MoPDroid-Server.png"
ARTWORK_SHA256 = ("47b855255afab654ebfca8421bf987a7"
                  "5d205a4bd7dbcbd0ad950bfea2ea4ed1")
VECTOR_HEADER = (
    '<?xml version="1.0" encoding="utf-8"?>\n'
    '<vector xmlns:android="http://schemas.android.com/apk/res/android" '
    'android:width="108dp" android:height="108dp" '
    'android:viewportWidth="108" android:viewportHeight="108">\n'
)
ADAPTIVE_HEADER = (
    '<?xml version="1.0" encoding="utf-8"?>\n'
    '<adaptive-icon xmlns:android="http://schemas.android.com/apk/res/android">\n'
)


class CheckFailure(Exception):
    pass


def check(condition, message):
    if not condition:
        raise CheckFailure(message)


def expect_error(action, prefix):
    try:
        action()
    except icon.IconError as exc:
        check(str(exc).startswith(prefix),
              f"expected {prefix} got {exc}")
        return
    raise CheckFailure(f"expected error {prefix}")


def render_synthetic(body):
    svg = (
        '<svg xmlns="http://www.w3.org/2000/svg" width="432" height="432" '
        'viewBox="0 0 108 108">' + body + '</svg>'
    )
    return icon.render_svg(svg.encode("utf-8"))


def write_vector(path, body):
    path.write_text(VECTOR_HEADER + body + "\n</vector>\n", encoding="utf-8")


def write_temp_res(root, fg_body, mono_body=None, mono_ref=None,
                   include_mono=True, bg="#0B3D2E"):
    res = root / "res"
    (res / "drawable").mkdir(parents=True)
    (res / "values").mkdir(parents=True)
    (res / "mipmap-anydpi-v26").mkdir(parents=True)
    (res / "values/colors.xml").write_text(
        '<?xml version="1.0" encoding="utf-8"?>\n<resources>\n'
        f'    <color name="ic_launcher_background">{bg}</color>\n'
        '</resources>\n', encoding="utf-8")
    write_vector(res / "drawable/ic_launcher_foreground.xml", fg_body)
    if mono_body is not None:
        write_vector(res / "drawable/ic_launcher_mono.xml", mono_body)
    icon_xml = ADAPTIVE_HEADER + (
        '    <background android:drawable="@color/ic_launcher_background" />\n'
        '    <foreground android:drawable="@drawable/ic_launcher_foreground" />\n'
    )
    if include_mono:
        reference = mono_ref or "@drawable/ic_launcher_mono"
        icon_xml += f'    <monochrome android:drawable="{reference}" />\n'
    icon_xml += "</adaptive-icon>\n"
    icon_path = res / "mipmap-anydpi-v26/ic_launcher.xml"
    icon_path.write_text(icon_xml, encoding="utf-8")
    return res, icon_path


def check_geometry():
    # Every representative launcher mask must contain the 66dp safe circle
    # and stay inside the 72dp visible viewport.
    for name in icon.masks():
        for step in range(0, 360, 5):
            angle = math.radians(step)
            dx = math.cos(angle) * icon.SAFE_RADIUS_DP
            dy = math.sin(angle) * icon.SAFE_RADIUS_DP
            check(icon.mask_contains(name, dx, dy),
                  f"MASK_SAFE_CIRCLE {name} angle={step}")
        for dx, dy in ((36.5, 36.5), (-36.5, -36.5),
                       (36.5, -36.5), (-36.5, 36.5)):
            check(not icon.mask_contains(name, dx, dy),
                  f"MASK_OUTSIDE_VIEWPORT {name} {dx} {dy}")
    check(icon.mask_contains("circle", 0, 35.9), "MASK_CIRCLE_IN")
    check(not icon.mask_contains("circle", 25.5, 25.5),
          "MASK_CIRCLE_OUT")
    check(icon.mask_contains("square", 35.9, 35.9), "MASK_SQUARE_IN")
    check(not icon.mask_contains("square", 36.1, 0), "MASK_SQUARE_OUT")
    check(icon.mask_contains("rounded_square", 35.9, 0),
          "MASK_ROUNDED_IN")
    check(not icon.mask_contains("rounded_square", 35.9, 35.9),
          "MASK_ROUNDED_CORNER")
    check(icon.mask_contains("squircle", 25, 25), "MASK_SQUIRCLE_IN")
    check(not icon.mask_contains("squircle", 35.5, 35.5),
          "MASK_SQUIRCLE_OUT")
    expect_error(lambda: icon.mask_contains("unknown", 0, 0),
                 "ICON_MASK_UNKNOWN")


def check_colors():
    check(icon.parse_color("#fff") == (255, 255, 255, 255),
          "COLOR_RGB_SHORT")
    check(icon.parse_color("#81234567") == (0x23, 0x45, 0x67, 0x81),
          "COLOR_ARGB")
    for value in ("", "red", "#12", "#12345", "#gggggg", "#123456789",
                  "@color/missing"):
        expect_error(lambda value=value: icon.parse_color(
            value, {"known": "#000000"}), "ICON_COLOR")
    check(icon.parse_color("@color/accent", {"accent": "#34D399"}) ==
          (0x34, 0xD3, 0x99, 255), "COLOR_RESOURCE")


def check_boundaries():
    def circle(radius):
        return render_synthetic(
            f'<circle cx="54" cy="54" r="{radius}" fill="#ffffff"/>')

    for radius in (32.5, 33.0):
        analysis = icon.require_safe(circle(radius), f"circle{radius}")
        check(0.93 <= analysis["safe_fraction"] <= 1.01,
              f"CIRCLE_COVERAGE {radius} {analysis['safe_fraction']}")
    expect_error(lambda: icon.require_safe(circle(33.5), "circle33.5"),
                 "ICON_SAFE_ZONE")
    expect_error(lambda: icon.analyze(render_synthetic("")),
                 "ICON_EMPTY")


def check_asymmetry():
    tl = icon.analyze(render_synthetic(
        '<rect x="32" y="32" width="6" height="6" fill="#ffffff"/>'))
    br = icon.analyze(render_synthetic(
        '<rect x="64" y="64" width="6" height="6" fill="#ffffff"/>'))
    for analysis, expected in ((tl, 32), (br, 64)):
        left, top, right, bottom = analysis["bbox_dp"]
        check(abs(left - expected) <= 0.5 and
              abs(top - expected) <= 0.5,
              f"ASYMMETRY_ORIGIN {expected} {analysis['bbox_dp']}")
        check(abs(right - (expected + 6)) <= 0.5 and
              abs(bottom - (expected + 6)) <= 0.5,
              f"ASYMMETRY_EXTENT {expected} {analysis['bbox_dp']}")


def check_conversion(tmp_dir):
    vector = tmp_dir / "vector.xml"
    write_vector(vector, (
        '    <group android:translateX="10" android:translateY="5" '
        'android:scaleX="2" android:scaleY="2" '
        'android:pivotX="54" android:pivotY="54">\n'
        '        <path android:fillColor="#FFFFFF" '
        'android:pathData="M52,52h4v4h-4z" />\n'
        '    </group>'
    ))
    analysis = icon.analyze(icon.render_vector(vector))
    left, top, right, bottom = analysis["bbox_dp"]
    check(abs(left - 60) <= 0.75 and abs(top - 55) <= 0.75 and
          abs(right - 68) <= 0.75 and abs(bottom - 63) <= 0.75,
          f"TRANSFORM_POSITION {analysis['bbox_dp']}")
    write_vector(vector, (
        '<path android:fillColor="#80FFFFFF" android:fillAlpha="0.5" '
        'android:fillType="evenOdd" '
        'android:pathData="M30,30h48v48h-48z"/>'
    ))
    svg = icon.vector_svg(vector).decode("utf-8")
    expected_opacity = f"{128 / 255.0 * 0.5:.6f}"
    check(f'fill-opacity="{expected_opacity}"' in svg,
          "FILL_ALPHA_PRODUCT")
    check('fill-rule="evenodd"' in svg, "FILL_TYPE_EVENODD")
    write_vector(vector, (
        '<path android:strokeColor="#FFFFFFFF" android:strokeWidth="2" '
        'android:strokeAlpha="0.5" android:pathData="M30,30h48v48h-48z"/>'
    ))
    svg = icon.vector_svg(vector).decode("utf-8")
    check('fill="none"' in svg and
          'stroke-opacity="0.500000"' in svg, "STROKE_ONLY")
    write_vector(vector, (
        '<path android:pathData="M30,30h48v48h-48z"/>'
    ))
    svg = icon.vector_svg(vector).decode("utf-8")
    check('fill="none"' in svg and "stroke=" not in svg, "MISSING_FILL")
    write_vector(vector, (
        '<path android:fillColor="#fff" android:pathData="M110,50h10v10h-10z"/>'
    ))
    expect_error(lambda: icon.check_off_canvas(vector), "ICON_OFF_CANVAS")
    # A visible path outside the viewport is caught by the padded render.
    write_vector(vector, (
        '<path android:fillColor="#fff" android:pathData="M-10,50h10v10h-10z"/>'
    ))
    expect_error(lambda: icon.check_off_canvas(vector), "ICON_OFF_CANVAS")


def check_actual_icon():
    variants = sorted(
        path.relative_to(RES_DIR).as_posix()
        for path in RES_DIR.rglob("*ic_launcher*") if path.is_file())
    check(variants == ["drawable/ic_launcher_foreground.xml",
                       "mipmap-anydpi-v26/ic_launcher.xml"],
          f"ICON_VARIANTS {variants}")
    result = icon.inspect_adaptive(ICON_PATH, RES_DIR)
    foreground = result["foreground"]
    check(result["monochrome"] is None, "ARTWORK_IN_ONE_COLOUR")
    # The visible window is 18 to 90. At 54 and at 69 wide the owner saw a
    # dark border; now no side leaves a gap, and hardly anything is cut.
    left, top, right, bottom = foreground["bbox_dp"]
    check(17.25 <= left < 18.2 and 17.25 <= top < 18.2 and
          89.8 < right <= 90.75 and 89.8 < bottom <= 90.75,
          f"ARTWORK_SIZE {foreground['bbox_dp']}")
    # Behind it: nothing in round shapes and wherever the corners are as round
    # as the picture's own, a little of the frame's colour in others.
    gaps = foreground["gaps"]
    check(gaps["circle"] == 0 and gaps["squircle"] < 0.001 and
          gaps["rounded_square"] < 0.03 and gaps["square"] < 0.05,
          f"GAPS {gaps}")
    check(result["best_contrast"] >= icon.MIN_CONTRAST,
          f"ICON_CONTRAST {result['best_contrast']}")
    check(set(result["masks"]) == set(icon.masks()),
          f"MASK_SET {sorted(result['masks'])}")
    for name, details in result["masks"].items():
        # A circle takes corners of the frame, any other shape next to nothing.
        lost = 1 - (details["foreground_visible"] /
                    details["foreground_total"])
        check(lost < {"circle": 0.20, "squircle": 0.05}.get(name, 0.02),
              f"MASK_CLIPPED {name} {details}")
        check(details["opaque_pixels"] > 0,
              f"MASK_OPAQUE {name}")
    check(result["background"][3] == 255, "BACKGROUND_OPAQUE")
    check(isinstance(result["renderer"], str) and result["renderer"],
          "RENDERER_VERSION")


def check_artwork(tmp_dir):
    check(hashlib.sha256(ARTWORK.read_bytes()).hexdigest() ==
          ARTWORK_SHA256, "ARTWORK_CHANGED")
    packed, insets = icon.artwork(
        RES_DIR / "drawable/ic_launcher_foreground.xml", RES_DIR)
    original = icon.render_png(ARTWORK, size=128)
    small = icon.render_png(packed, size=128)
    worst = total = 0
    for y in range(128):
        for x in range(128):
            for one, other in zip(original.pixel(x, y), small.pixel(x, y)):
                difference = abs(one - other)
                worst = max(worst, difference)
                total += difference
    check(total / 128 / 128 / 4 < 2.0, f"ARTWORK_DIFFERS {total} {worst}")
    check(original.pixel(1, 1)[3] == 0 and original.pixel(64, 64)[3] == 255,
          "ARTWORK_CORNER")
    check_round_shape_keeps_the_picture(packed)
    # Larger, the edges are cut; smaller, there is a border around it.
    res = tmp_dir / "artwork/res"
    for name in ("drawable", "drawable-nodpi", "values",
                 "mipmap-anydpi-v26"):
        (res / name).mkdir(parents=True)
    for item in ("values/colors.xml", "mipmap-anydpi-v26/ic_launcher.xml",
                 "drawable-nodpi/" + packed.name):
        (res / item).write_bytes((RES_DIR / item).read_bytes())
    layer = res / "drawable/ic_launcher_foreground.xml"
    text = (RES_DIR / "drawable/ic_launcher_foreground.xml").read_text(
        encoding="utf-8")
    where = res / "mipmap-anydpi-v26/ic_launcher.xml"
    sides = ("Left", "Top", "Right", "Bottom")
    values = {side: re.search(rf'inset{side}="([0-9.]+)%"', text)[1]
              for side in sides}
    all_of = {side: side for side in sides}
    for change, code in (
            (dict.fromkeys(all_of, "0%"), "ICON_ARTWORK_CUT"),
            (dict.fromkeys(all_of, "15%"), "ICON_ARTWORK_CUT"),
            # As if the picture had no empty lines: a gap below.
            (dict.fromkeys(all_of, "16.6%"), "ICON_ARTWORK_GAP"),
            (dict.fromkeys(all_of, "18%"), "ICON_ARTWORK_GAP"),
            (dict.fromkeys(all_of, "25%"), "ICON_ARTWORK_GAP"),
            ({"Left": "14%"}, "ICON_ARTWORK_STRETCHED"),
            ({"Top": "17dp"}, "ICON_INSET_INVALID"),
            ({"Right": "50%"}, "ICON_INSET_INVALID")):
        changed = text
        for side, value in change.items():
            changed = changed.replace(f'inset{side}="{values[side]}%"',
                                      f'inset{side}="{value}"')
        layer.write_text(changed, encoding="utf-8")
        expect_error(lambda: icon.inspect_adaptive(where, res), code)
    layer.write_text(text, encoding="utf-8")
    colors = res / "values/colors.xml"
    bronze = colors.read_text(encoding="utf-8")
    colors.write_text(bronze.replace("#965607", "#11151B"), encoding="utf-8")
    expect_error(lambda: icon.inspect_adaptive(where, res),
                 "ICON_ARTWORK_DARK_EDGE")
    colors.write_text(bronze, encoding="utf-8")
    where.write_text(where.read_text(encoding="utf-8").replace(
        "</adaptive-icon>", '<monochrome android:drawable='
        '"@drawable/ic_launcher_foreground" /></adaptive-icon>'),
        encoding="utf-8")
    expect_error(lambda: icon.inspect_adaptive(where, res),
                 "ADAPTIVE_ICON_MONOCHROME")


def check_round_shape_keeps_the_picture(packed):
    """At its corners the gold frame lies outside the circle that touches the
    four sides of the artwork. A round launcher shows that whole circle."""
    surface = icon.render_png(packed, size=256)
    for turn in (45, 135, 225, 315):
        across, down = (math.cos(math.radians(turn)),
                        math.sin(math.radians(turn)))
        ring = [surface.pixel(int(128 + across * 128 * part / 100),
                              int(128 + down * 128 * part / 100))
                for part in range(100, 122)]
        gold = sum(red > 130 and red > green > blue and red - blue > 60
                   for red, green, blue, alpha in ring if alpha > 200)
        check(gold >= 6, f"FRAME_AT_THE_CORNER {turn} {gold} {ring}")


def check_monochrome_contract(tmp_dir):
    fg = '<path android:fillColor="#FFFFFF" android:pathData="M42,42h24v24h-24z"/>'
    mono = '<path android:fillColor="#FFFFFF" android:pathData="M45,45h18v18h-18z"/>'
    root = tmp_dir / "missing"
    root.mkdir()
    _, icon_path = write_temp_res(root, fg, mono, include_mono=False)
    expect_error(lambda: icon.inspect_adaptive(icon_path, root / "res"),
                 "ADAPTIVE_ICON_MONOCHROME")
    root = tmp_dir / "unresolved"
    root.mkdir()
    _, icon_path = write_temp_res(root, fg, mono,
                                  mono_ref="@drawable/not_there")
    expect_error(lambda: icon.inspect_adaptive(icon_path, root / "res"),
                 "ICON_MONOCHROME_MISSING")
    root = tmp_dir / "empty"
    root.mkdir()
    _, icon_path = write_temp_res(root, fg, "")
    expect_error(lambda: icon.inspect_adaptive(icon_path, root / "res"),
                 "ICON_VECTOR_EMPTY")
    root = tmp_dir / "full"
    root.mkdir()
    _, icon_path = write_temp_res(
        root, fg, '<path android:fillColor="#FFFFFF" '
        'android:pathData="M0,0h108v108h-108z"/>')
    expect_error(lambda: icon.inspect_adaptive(icon_path, root / "res"),
                 "ICON_SAFE_ZONE")
    root = tmp_dir / "distinct"
    root.mkdir()
    res, icon_path = write_temp_res(root, fg, mono)
    result = icon.inspect_adaptive(icon_path, res)
    check(not result["monochrome_shared"] and result["warnings"] == [],
          "MONOCHROME_DISTINCT_CONTRACT")
    check(result["monochrome"]["foreground_pixels"] <
          result["foreground"]["foreground_pixels"],
          "MONOCHROME_DISTINCT_COVERAGE")


def check_negative_fixtures():
    outside_svg = (
        b'<svg xmlns="http://www.w3.org/2000/svg" width="432" height="432" '
        b'viewBox="0 0 108 108"><rect x="20" y="20" width="10" height="10" '
        b'fill="#ffffff"/></svg>'
    )
    outside = icon.render_svg(outside_svg)
    expect_error(lambda: icon.require_safe(outside, "outside"),
                 "ICON_SAFE_ZONE")
    full_svg = (
        b'<svg xmlns="http://www.w3.org/2000/svg" width="432" height="432" '
        b'viewBox="0 0 108 108"><rect x="18" y="18" width="72" height="72" '
        b'fill="#ffffff"/></svg>'
    )
    full = icon.render_svg(full_svg)
    analysis = icon.analyze(full)
    check(analysis["clipped"]["circle"] > 0, "MASK_CIRCLE_CLIPS_CORNER")
    check(analysis["clipped"]["square"] == 0, "MASK_SQUARE_FULL_BLEED")
    expect_error(lambda: icon.require_safe(full, "full"),
                 "ICON_SAFE_ZONE")
    empty_svg = (
        b'<svg xmlns="http://www.w3.org/2000/svg" width="432" height="432" '
        b'viewBox="0 0 108 108"></svg>'
    )
    empty = icon.render_svg(empty_svg)
    expect_error(lambda: icon.analyze(empty), "ICON_EMPTY")
    expect_error(lambda: icon.render_composite(empty, (0, 0, 0, 128)),
                 "ICON_BACKGROUND_OPAQUE")


def check_xml_rejections(tmp_dir):
    vector = tmp_dir / "bad.xml"
    vector.write_text(
        '<?xml version="1.0" encoding="utf-8"?>\n'
        '<vector xmlns:android="http://schemas.android.com/apk/res/android" '
        'android:width="108dp" android:height="108dp" '
        'android:viewportWidth="108" android:viewportHeight="100">'
        '<path android:fillColor="#fff" android:pathData="M0,0h1v1z"/>'
        '</vector>', encoding="utf-8")
    expect_error(lambda: icon.vector_svg(vector), "ICON_VECTOR_SQUARE")
    vector.write_text(
        '<?xml version="1.0" encoding="utf-8"?>\n'
        '<vector xmlns:android="http://schemas.android.com/apk/res/android" '
        'android:width="108dp" android:height="108dp" '
        'android:viewportWidth="108" android:viewportHeight="108">'
        '<clip-path android:pathData="M0,0h1v1z"/>'
        '</vector>', encoding="utf-8")
    expect_error(lambda: icon.vector_svg(vector),
                 "ICON_CLIP_PATH_UNSUPPORTED")
    vector.write_text(
        '<?xml version="1.0" encoding="utf-8"?>\n'
        '<vector xmlns:android="http://schemas.android.com/apk/res/android" '
        'android:width="108dp" android:height="108dp" '
        'android:viewportWidth="108" android:viewportHeight="108">'
        '<path android:fillColor="#fff" android:pathData="M0,0h1v1z" '
        'android:trimPathEnd="0.5"/></vector>', encoding="utf-8")
    expect_error(lambda: icon.vector_svg(vector),
                 "ICON_TRIM_PATH_UNSUPPORTED")
    vector.write_text(
        '<?xml version="1.0" encoding="utf-8"?>\n'
        '<vector xmlns:android="http://schemas.android.com/apk/res/android" '
        'android:width="108dp" android:height="108dp" '
        'android:viewportWidth="108" android:viewportHeight="108" '
        'android:alpha="0.5">'
        '<path android:fillColor="#fff" android:pathData="M0,0h1v1z"/>'
        '</vector>', encoding="utf-8")
    expect_error(lambda: icon.vector_svg(vector),
                 "ICON_VECTOR_ATTR_UNSUPPORTED")


def main():
    check_geometry()
    check_colors()
    check_boundaries()
    check_asymmetry()
    with tempfile.TemporaryDirectory(prefix="icon-mask-") as name:
        tmp_dir = Path(name)
        check_conversion(tmp_dir)
        check_artwork(tmp_dir)
        check_monochrome_contract(tmp_dir)
        check_xml_rejections(tmp_dir)
    check_actual_icon()
    check_negative_fixtures()
    print("ANDROID_ICON_MASK_CHECK_PASS host_only=yes masks=4 "
          "safe_zone=yes artwork=yes fixture_only=no")


if __name__ == "__main__":
    try:
        main()
    except (CheckFailure, icon.IconError) as exc:
        print(f"ANDROID_ICON_MASK_CHECK_FAIL: {exc}", file=sys.stderr)
        sys.exit(1)
