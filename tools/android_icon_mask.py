#!/usr/bin/env python3
"""Render and inspect Android adaptive icon layers against launcher masks.

Reads the companion adaptive icon XML and its layers: vector drawables, or one
bitmap artwork with an inset. Converts the supported Android VectorDrawable
subset to SVG, rasterizes it with the host
SVG loader, and checks the 66dp safe zone plus representative launcher masks.
This is host-only geometry/render verification; it does not establish device
launcher appearance until the owner's approved artwork and physical devices are
available.
"""

from __future__ import annotations

import base64
import html
import math
import re
import sys
import xml.etree.ElementTree as ET
from pathlib import Path

ANDROID = "{http://schemas.android.com/apk/res/android}"
VIEWPORT_DP = 108.0
VISIBLE_INSET_DP = 18.0
VISIBLE_SIZE_DP = 72.0
SAFE_RADIUS_DP = 33.0
SAFE_RADIUS_TOLERANCE_DP = 0.20
ALPHA_VISIBLE = 8
RENDER_SCALE = 4
MIN_FOREGROUND_FRACTION = 0.03
MAX_FOREGROUND_FRACTION = 1.05
MIN_FOREGROUND_BBOX_DP = 12.0
MIN_CONTRAST = 3.0
MIN_CONTRAST_SHARE = 0.60
# A picture that brings its own frame has to fill the visible window, or the
# launcher shows a second, empty frame around it. What lies outside the window
# is cut: a little of the outermost line, or a rough edge would stay visible.
MAX_ARTWORK_CUT_DP = 0.75
# What a shape may leave of the layer behind: the corners outside the round
# ones of the picture. A circle leaves nothing.
MAX_ARTWORK_GAP = {"circle": 0.0, "squircle": 0.005, "rounded_square": 0.03,
                   "square": 0.05}
OFF_CANVAS_PADDING_DP = 18.0


class IconError(Exception):
    pass


def fail(code):
    raise IconError(code)


class Surface:
    def __init__(self, width, height, stride, channels, pixels):
        self.width = width
        self.height = height
        self.stride = stride
        self.channels = channels
        self.pixels = pixels

    def pixel(self, x, y):
        offset = y * self.stride + x * self.channels
        if self.channels == 4:
            return tuple(self.pixels[offset + i] for i in range(4))
        return (self.pixels[offset], self.pixels[offset + 1],
                self.pixels[offset + 2], 255)


def parse_color(value, colors=None, code="ICON_COLOR_INVALID"):
    if not isinstance(value, str) or not value:
        fail(code)
    value = value.strip()
    if value.startswith("@color/"):
        name = value[len("@color/"):]
        if colors is None or name not in colors:
            fail("ICON_COLOR_MISSING")
        return parse_color(colors[name], None, code)
    if value == "@android:color/transparent":
        return (0, 0, 0, 0)
    if not value.startswith("#"):
        fail(f"{code}")
    digits = value[1:]
    if len(digits) == 3:
        digits = "ff" + "".join(ch * 2 for ch in digits)
    elif len(digits) == 4:
        digits = "".join(ch * 2 for ch in digits)
    elif len(digits) == 6:
        digits = "ff" + digits
    elif len(digits) == 8:
        pass
    else:
        fail(code)
    try:
        alpha = int(digits[0:2], 16)
        red = int(digits[2:4], 16)
        green = int(digits[4:6], 16)
        blue = int(digits[6:8], 16)
    except ValueError:
        fail(code)
    return (red, green, blue, alpha)


def load_colors(path):
    colors = {}
    if not path.is_file():
        return colors
    root = ET.parse(path).getroot()
    if root.tag != "resources":
        fail("ICON_COLORS_TAG")
    for element in root:
        if element.tag != "color":
            fail("ICON_COLORS_UNSUPPORTED")
        name = element.get("name")
        if not name or not (element.text or "").strip():
            fail("ICON_COLOR_INVALID")
        if name in colors:
            fail("ICON_COLOR_DUPLICATE")
        colors[name] = (element.text or "").strip()
    return colors


def android_float(value, default=0.0, code="ICON_ATTR_INVALID"):
    if value is None:
        return default
    if not isinstance(value, str) or not value.strip():
        fail(code)
    text = value.strip()
    if text.endswith("dp") or text.endswith("px"):
        text = text[:-2]
    try:
        number = float(text)
    except ValueError:
        fail(code)
    if not math.isfinite(number):
        fail(code)
    return number


def _svg_transform(element):
    tx = android_float(element.get(ANDROID + "translateX"))
    ty = android_float(element.get(ANDROID + "translateY"))
    sx = android_float(element.get(ANDROID + "scaleX"), 1.0)
    sy = android_float(element.get(ANDROID + "scaleY"), 1.0)
    rotation = android_float(element.get(ANDROID + "rotation"))
    px = android_float(element.get(ANDROID + "pivotX"))
    py = android_float(element.get(ANDROID + "pivotY"))
    if sx == 0 or sy == 0:
        fail("ICON_GROUP_SCALE")
    if (tx == 0 and ty == 0 and sx == 1 and sy == 1 and rotation == 0):
        return ""
    parts = [f"translate({tx + px:.4f} {ty + py:.4f})"]
    if rotation:
        parts.append(f"rotate({rotation:.4f})")
    if sx != 1 or sy != 1:
        parts.append(f"scale({sx:.4f} {sy:.4f})")
    if px or py:
        parts.append(f"translate({-px:.4f} {-py:.4f})")
    return " ".join(parts)


def _path_attrs(element, colors):
    path_data = element.get(ANDROID + "pathData")
    if not path_data or not path_data.strip():
        fail("ICON_PATH_DATA")
    attrs = [f'd="{html.escape(path_data.strip(), quote=True)}"']
    allowed = {
        ANDROID + "pathData", ANDROID + "fillColor", ANDROID + "strokeColor",
        ANDROID + "strokeWidth", ANDROID + "fillAlpha", ANDROID + "strokeAlpha",
        ANDROID + "fillType", ANDROID + "strokeLineCap",
        ANDROID + "strokeLineJoin", ANDROID + "strokeMiterLimit",
        ANDROID + "trimPathStart", ANDROID + "trimPathEnd",
        ANDROID + "trimPathOffset",
    }
    if set(element.attrib) - allowed:
        fail("ICON_PATH_ATTR_UNSUPPORTED")
    if (element.get(ANDROID + "trimPathStart") not in (None, "0") or
            element.get(ANDROID + "trimPathEnd") not in (None, "1")):
        fail("ICON_TRIM_PATH_UNSUPPORTED")
    fill_value = element.get(ANDROID + "fillColor")
    fill_alpha = android_float(element.get(ANDROID + "fillAlpha"), 1.0)
    if fill_value is None:
        attrs.append('fill="none"')
    else:
        red, green, blue, alpha = parse_color(fill_value, colors)
        fill_opacity = (alpha / 255.0) * fill_alpha
        if fill_opacity <= 0:
            attrs.append('fill="none"')
        else:
            attrs.append(f'fill="#{red:02x}{green:02x}{blue:02x}"')
            if fill_opacity < 1:
                attrs.append(f'fill-opacity="{fill_opacity:.6f}"')
    fill_type = element.get(ANDROID + "fillType")
    if fill_type is not None:
        if fill_type not in ("nonZero", "evenOdd"):
            fail("ICON_FILL_TYPE")
        attrs.append('fill-rule="' + ("evenodd" if fill_type == "evenOdd"
                                      else "nonzero") + '"')
    stroke_value = element.get(ANDROID + "strokeColor")
    stroke_width = android_float(element.get(ANDROID + "strokeWidth"))
    stroke_alpha = android_float(element.get(ANDROID + "strokeAlpha"), 1.0)
    if stroke_value is not None and stroke_width > 0:
        red, green, blue, alpha = parse_color(stroke_value, colors)
        stroke_opacity = (alpha / 255.0) * stroke_alpha
        if stroke_opacity > 0:
            attrs.append(f'stroke="#{red:02x}{green:02x}{blue:02x}"')
            attrs.append(f'stroke-width="{stroke_width:.4f}"')
            if stroke_opacity < 1:
                attrs.append(f'stroke-opacity="{stroke_opacity:.6f}"')
            cap = element.get(ANDROID + "strokeLineCap", "butt")
            if cap not in ("butt", "round", "square"):
                fail("ICON_STROKE_CAP")
            attrs.append(f'stroke-linecap="{cap}"')
            join = element.get(ANDROID + "strokeLineJoin", "miter")
            if join not in ("miter", "round", "bevel"):
                fail("ICON_STROKE_JOIN")
            attrs.append(f'stroke-linejoin="{join}"')
            miter = element.get(ANDROID + "strokeMiterLimit")
            if miter is not None:
                attrs.append(f'stroke-miterlimit="{android_float(miter):.4f}"')
    return attrs


def _walk_vector(element, colors, output):
    if element.tag in ("clip-path", ANDROID + "clip-path"):
        fail("ICON_CLIP_PATH_UNSUPPORTED")
    if element.tag == "path":
        attrs = _path_attrs(element, colors)
        output.append("<path " + " ".join(attrs) + "/>")
        return
    if element.tag == "group":
        allowed = {
            ANDROID + "translateX", ANDROID + "translateY",
            ANDROID + "scaleX", ANDROID + "scaleY", ANDROID + "rotation",
            ANDROID + "pivotX", ANDROID + "pivotY", ANDROID + "name",
        }
        if set(element.attrib) - allowed:
            fail("ICON_GROUP_ATTR_UNSUPPORTED")
        children = list(element)
        if any(child.tag not in ("path", "group") for child in children):
            if any(child.tag in ("clip-path", ANDROID + "clip-path")
                   for child in children):
                fail("ICON_CLIP_PATH_UNSUPPORTED")
            fail("ICON_CHILD_UNSUPPORTED")
        transform = _svg_transform(element)
        attr = f' transform="{html.escape(transform, quote=True)}"' if transform else ""
        output.append(f"<g{attr}>")
        for child in children:
            _walk_vector(child, colors, output)
        output.append("</g>")
        return
    fail("ICON_CHILD_UNSUPPORTED")


def vector_svg(path, colors=None, render_size=None, padded=False):
    root = ET.parse(path).getroot()
    if root.tag != "vector":
        fail("ICON_VECTOR_TAG")
    width = android_float(root.get(ANDROID + "width"), code="ICON_VECTOR_SIZE")
    height = android_float(root.get(ANDROID + "height"), code="ICON_VECTOR_SIZE")
    viewport_width = android_float(root.get(ANDROID + "viewportWidth"),
                                   code="ICON_VECTOR_SIZE")
    viewport_height = android_float(root.get(ANDROID + "viewportHeight"),
                                    code="ICON_VECTOR_SIZE")
    allowed_root = {
        ANDROID + "width", ANDROID + "height", ANDROID + "viewportWidth",
        ANDROID + "viewportHeight",
    }
    if set(root.attrib) - allowed_root:
        fail("ICON_VECTOR_ATTR_UNSUPPORTED")
    if width <= 0 or height <= 0 or viewport_width <= 0 or viewport_height <= 0:
        fail("ICON_VECTOR_SIZE")
    if width != height or viewport_width != viewport_height:
        fail("ICON_VECTOR_SQUARE")
    if viewport_width != VIEWPORT_DP:
        fail("ICON_VECTOR_VIEWPORT")
    if render_size is None:
        render_size = int((viewport_width +
                           2 * OFF_CANVAS_PADDING_DP) * RENDER_SCALE
                           if padded else viewport_width * RENDER_SCALE)
    if padded:
        view_box = (f"{-OFF_CANVAS_PADDING_DP:g} {-OFF_CANVAS_PADDING_DP:g} "
                    f"{viewport_width + 2 * OFF_CANVAS_PADDING_DP:g} "
                    f"{viewport_height + 2 * OFF_CANVAS_PADDING_DP:g}")
    else:
        view_box = f"0 0 {viewport_width:g} {viewport_height:g}"
    output = []
    for child in root:
        _walk_vector(child, colors, output)
    if not output:
        fail("ICON_VECTOR_EMPTY")
    body = "\n".join(output)
    svg = (
        f'<svg xmlns="http://www.w3.org/2000/svg" width="{render_size}" '
        f'height="{render_size}" viewBox="{view_box}" '
        f'preserveAspectRatio="none">\n{body}\n</svg>'
    )
    return svg.encode("utf-8")


def renderer_version():
    try:
        import gi
        gi.require_version("GdkPixbuf", "2.0")
        from gi.repository import GdkPixbuf
        return f"gdk-pixbuf {GdkPixbuf.PIXBUF_VERSION}"
    except Exception:
        return "unavailable"


def render_svg(svg_bytes):
    try:
        import gi
        gi.require_version("GdkPixbuf", "2.0")
        from gi.repository import GdkPixbuf, GLib
    except Exception:
        fail("ICON_RENDER_UNAVAILABLE")
    try:
        loader = GdkPixbuf.PixbufLoader.new_with_type("svg")
        loader.write(svg_bytes)
        loader.close()
        pixbuf = loader.get_pixbuf()
    except GLib.Error:
        fail("ICON_RENDER_FAILED")
    if pixbuf is None:
        fail("ICON_RENDER_FAILED")
    channels = pixbuf.get_n_channels()
    if channels not in (3, 4):
        fail("ICON_RENDER_CHANNELS")
    return Surface(pixbuf.get_width(), pixbuf.get_height(),
                   pixbuf.get_rowstride(), channels,
                   bytes(pixbuf.get_pixels()))


def render_vector(path, colors=None):
    return render_svg(vector_svg(path, colors))


def artwork(path, res_dir):
    """(bitmap file, insets as parts of the layer: left, top, right, bottom),
    or None for a vector."""
    try:
        root = ET.parse(path).getroot()
    except ET.ParseError:
        fail("ICON_XML_INVALID")
    if root.tag != "inset":
        return None
    sides = [ANDROID + "inset" + side for side in (
        "Left", "Top", "Right", "Bottom")]
    if set(root.attrib) != {ANDROID + "drawable", *sides} or len(root):
        fail("ICON_INSET_ATTR_UNSUPPORTED")
    # Only a part scales with the size a launcher draws the icon in.
    insets = [re.fullmatch(r"([0-9]{1,2}(?:\.[0-9]+)?)%", root.get(side))
              for side in sides]
    name = re.fullmatch(r"@drawable/([a-z0-9_]+)",
                        root.get(ANDROID + "drawable"))
    if name is None or None in insets or any(
            float(inset.group(1)) >= 50 for inset in insets):
        fail("ICON_INSET_INVALID")
    left, top, right, bottom = (float(inset.group(1)) / 100
                                for inset in insets)
    if abs((1 - left - right) - (1 - top - bottom)) > 0.0005:
        fail("ICON_ARTWORK_STRETCHED")
    files = sorted(Path(res_dir).glob("drawable*/" + name.group(1) + ".*"))
    if [str(item.relative_to(res_dir)) for item in files] != [
            f"drawable-nodpi/{name.group(1)}.png"]:
        fail("ICON_ARTWORK_FILES")
    return files[0], (left, top, right, bottom)


def render_png(path, insets=(0.0, 0.0, 0.0, 0.0), size=None):
    size = size or int(VIEWPORT_DP * RENDER_SCALE)
    data = base64.b64encode(Path(path).read_bytes()).decode("ascii")
    left, top, right, bottom = insets
    return render_svg((
        '<svg xmlns="http://www.w3.org/2000/svg" '
        f'width="{size}" height="{size}" viewBox="0 0 1 1">'
        f'<image x="{left}" y="{top}" width="{1 - left - right}" '
        f'height="{1 - top - bottom}" preserveAspectRatio="none" '
        f'href="data:image/png;base64,{data}"/></svg>').encode("ascii"))


def check_off_canvas(path, colors=None):
    surface = render_svg(vector_svg(path, colors, padded=True))
    scale = surface.width / (VIEWPORT_DP + 2 * OFF_CANVAS_PADDING_DP)
    for y in range(surface.height):
        y_dp = (y + 0.5) / scale - OFF_CANVAS_PADDING_DP
        for x in range(surface.width):
            if surface.pixel(x, y)[3] < ALPHA_VISIBLE:
                continue
            x_dp = (x + 0.5) / scale - OFF_CANVAS_PADDING_DP
            if (x_dp < 0 or x_dp > VIEWPORT_DP or
                    y_dp < 0 or y_dp > VIEWPORT_DP):
                fail(f"ICON_OFF_CANVAS x={x_dp:.2f} y={y_dp:.2f}")


def srgb_luminance(red, green, blue):
    def linear(channel):
        value = channel / 255.0
        if value <= 0.04045:
            return value / 12.92
        return ((value + 0.055) / 1.055) ** 2.4
    return (0.2126 * linear(red) + 0.7152 * linear(green) +
            0.0722 * linear(blue))


def contrast_ratio(first, second):
    lum_a = srgb_luminance(*first[:3])
    lum_b = srgb_luminance(*second[:3])
    high = max(lum_a, lum_b)
    low = min(lum_a, lum_b)
    return (high + 0.05) / (low + 0.05)


def masks():
    return ("circle", "square", "rounded_square", "squircle")


def mask_contains(name, dx, dy):
    half = VISIBLE_SIZE_DP / 2.0
    if name == "circle":
        return dx * dx + dy * dy <= half * half
    if name == "square":
        return abs(dx) <= half and abs(dy) <= half
    if name == "rounded_square":
        radius = 12.0
        qx = max(abs(dx) - half + radius, 0.0)
        qy = max(abs(dy) - half + radius, 0.0)
        return qx * qx + qy * qy <= radius * radius
    if name == "squircle":
        return (abs(dx) / half) ** 4 + (abs(dy) / half) ** 4 <= 1.0
    fail("ICON_MASK_UNKNOWN")


def analyze(surface, label="foreground", masks_to_check=masks()):
    if surface.width != surface.height or surface.width <= 0:
        fail("ICON_SURFACE_SQUARE")
    scale = surface.width / VIEWPORT_DP
    center = VIEWPORT_DP / 2.0
    safe_area_dp = math.pi * SAFE_RADIUS_DP * SAFE_RADIUS_DP
    result = {
        "width": surface.width,
        "scale": scale,
        "foreground_pixels": 0,
        "foreground_area_dp2": 0.0,
        "safe_fraction": 0.0,
        "max_radius_dp": 0.0,
        "bbox_dp": None,
        "clipped": {name: 0 for name in masks_to_check},
        "mask_area_fraction": {name: 0.0 for name in masks_to_check},
        "alpha_values": {},
    }
    min_x = min_y = None
    max_x = max_y = None
    max_radius = 0.0
    mask_counts = {name: 0 for name in masks_to_check}
    pixel_area_dp2 = (scale ** -2)
    fg_pixels = 0
    alpha_weight = 0.0
    opaque_hist = 0
    partial_hist = 0
    for y in range(surface.height):
        dy = (y + 0.5) / scale - center
        for x in range(surface.width):
            dx = (x + 0.5) / scale - center
            mask_membership = {name: mask_contains(name, dx, dy)
                               for name in masks_to_check}
            for name, inside in mask_membership.items():
                if inside:
                    mask_counts[name] += 1
            alpha = surface.pixel(x, y)[3]
            if alpha < ALPHA_VISIBLE:
                continue
            fg_pixels += 1
            alpha_weight += alpha / 255.0
            if alpha == 255:
                opaque_hist += 1
            else:
                partial_hist += 1
            x_dp = (x + 0.5) / scale
            y_dp = (y + 0.5) / scale
            radius = math.hypot(dx, dy)
            if radius > max_radius:
                max_radius = radius
            if min_x is None or x_dp < min_x:
                min_x = x_dp
            if min_y is None or y_dp < min_y:
                min_y = y_dp
            if max_x is None or x_dp > max_x:
                max_x = x_dp
            if max_y is None or y_dp > max_y:
                max_y = y_dp
            for name, inside in mask_membership.items():
                if not inside:
                    result["clipped"][name] += 1
    if fg_pixels == 0:
        fail(f"ICON_EMPTY_{label.upper()}")
    result["foreground_pixels"] = fg_pixels
    result["foreground_area_dp2"] = alpha_weight * pixel_area_dp2
    result["safe_fraction"] = alpha_weight * pixel_area_dp2 / safe_area_dp
    result["max_radius_dp"] = max_radius
    result["bbox_dp"] = (min_x, min_y, max_x, max_y)
    total_pixels = surface.width * surface.height
    for name, count in mask_counts.items():
        if count <= 0:
            fail("ICON_MASK_EMPTY")
        result["mask_area_fraction"][name] = count / total_pixels
    result["alpha_values"] = {
        "opaque": opaque_hist,
        "partial": partial_hist,
    }
    return result

def require_safe(surface, label):
    analysis = analyze(surface)
    if analysis["max_radius_dp"] > (
            SAFE_RADIUS_DP + SAFE_RADIUS_TOLERANCE_DP):
        fail(f"ICON_SAFE_ZONE {label} "
             f"max_radius={analysis['max_radius_dp']:.3f}")
    left, top, right, bottom = analysis["bbox_dp"]
    if (right - left < MIN_FOREGROUND_BBOX_DP or
            bottom - top < MIN_FOREGROUND_BBOX_DP):
        fail(f"ICON_EXTENT {label} bbox={analysis['bbox_dp']}")
    if not (MIN_FOREGROUND_FRACTION <= analysis["safe_fraction"] <=
            MAX_FOREGROUND_FRACTION):
        fail(f"ICON_COVERAGE {label} "
             f"fraction={analysis['safe_fraction']:.3f}")
    for name, clipped in analysis["clipped"].items():
        if clipped:
            fail(f"ICON_MASK_CLIPPED {label} {name} pixels={clipped}")
    return analysis


def require_artwork(surface, background, label):
    """A square picture with round corners and its own frame, from edge to
    edge: no side leaves a gap in any shape, hardly more than the edge is cut,
    and what shows behind the round corners continues the frame."""
    analysis = analyze(surface)
    low, high = VISIBLE_INSET_DP, VIEWPORT_DP - VISIBLE_INSET_DP
    left, top, right, bottom = analysis["bbox_dp"]
    half = 0.5 / analysis["scale"]
    left, top, right, bottom = left - half, top - half, right + half, \
        bottom + half
    if left > low or top > low or right < high or bottom < high:
        fail(f"ICON_ARTWORK_GAP {label} bbox={analysis['bbox_dp']}")
    if min(left, top) < low - MAX_ARTWORK_CUT_DP or \
            max(right, bottom) > high + MAX_ARTWORK_CUT_DP:
        fail(f"ICON_ARTWORK_CUT {label} bbox={analysis['bbox_dp']}")
    gaps = {}
    for name in masks():
        inside = open_pixels = 0
        for y in range(surface.height):
            dy = (y + 0.5) / analysis["scale"] - VIEWPORT_DP / 2
            for x in range(surface.width):
                dx = (x + 0.5) / analysis["scale"] - VIEWPORT_DP / 2
                if mask_contains(name, dx, dy):
                    inside += 1
                    open_pixels += surface.pixel(x, y)[3] < 128
        gaps[name] = open_pixels / inside
        if gaps[name] > MAX_ARTWORK_GAP[name]:
            fail(f"ICON_ARTWORK_GAP {label} {name} part={gaps[name]:.4f}")
    analysis["gaps"] = gaps
    # The colour behind it: one of the frame, never a dark edge.
    if contrast_ratio(background, (0, 0, 0)) < MIN_CONTRAST:
        fail("ICON_ARTWORK_DARK_EDGE")
    return analysis


def render_composite(surface, background):
    if surface.width != surface.height:
        fail("ICON_SURFACE_SQUARE")
    channels = surface.channels
    output = bytearray(surface.width * surface.height * 4)
    bg_r, bg_g, bg_b, bg_a = background
    if bg_a != 255:
        fail("ICON_BACKGROUND_OPAQUE")
    target = 0
    for y in range(surface.height):
        row = y * surface.stride
        for x in range(surface.width):
            src = row + x * channels
            if channels == 4:
                red, green, blue, alpha = surface.pixels[src:src + 4]
            else:
                red, green, blue = surface.pixels[src:src + 3]
                alpha = 255
            inv = 255 - alpha
            out_r = (red * alpha + bg_r * inv + 127) // 255
            out_g = (green * alpha + bg_g * inv + 127) // 255
            out_b = (blue * alpha + bg_b * inv + 127) // 255
            output[target] = out_r
            output[target + 1] = out_g
            output[target + 2] = out_b
            output[target + 3] = 255
            target += 4
    return Surface(surface.width, surface.height, surface.width * 4, 4,
                   bytes(output))


def masked_foreground(surface, background, mask_name):
    composite = render_composite(surface, background)
    scale = surface.width / VIEWPORT_DP
    center = VIEWPORT_DP / 2.0
    fg_visible = 0
    fg_total = 0
    opaque = 0
    for y in range(surface.height):
        dy = (y + 0.5) / scale - center
        for x in range(surface.width):
            dx = (x + 0.5) / scale - center
            if not mask_contains(mask_name, dx, dy):
                continue
            if composite.pixel(x, y)[3] != 255:
                fail("ICON_MASK_BACKGROUND")
            opaque += 1
            if surface.pixel(x, y)[3] >= ALPHA_VISIBLE:
                fg_visible += 1
    return opaque, fg_visible


def inspect_adaptive(icon_path, res_dir=None):
    icon_path = Path(icon_path)
    if res_dir is None:
        res_dir = icon_path.parent.parent
    res_dir = Path(res_dir)
    colors_path = res_dir / "values/colors.xml"
    colors = load_colors(colors_path)
    try:
        root = ET.parse(icon_path).getroot()
    except ET.ParseError:
        fail("ICON_XML_INVALID")
    if root.tag != "adaptive-icon":
        fail("ADAPTIVE_ICON_TAG")
    if root.attrib:
        fail("ADAPTIVE_ICON_ATTR_UNSUPPORTED")
    children = list(root)
    tags = [child.tag for child in children]
    if any(tag not in ("background", "foreground", "monochrome")
           for tag in tags):
        fail("ADAPTIVE_ICON_CHILD_UNSUPPORTED")
    if tags.count("background") != 1 or tags.count("foreground") != 1:
        fail("ADAPTIVE_ICON_PARTS")
    layers = {}
    for child in children:
        drawable = child.get(ANDROID + "drawable")
        if not drawable:
            fail("ADAPTIVE_ICON_DRAWABLE")
        if any(key != ANDROID + "drawable" for key in child.attrib):
            fail("ADAPTIVE_ICON_ATTR_UNSUPPORTED")
        layers[child.tag] = drawable
    background_value = layers["background"]
    if not background_value.startswith("@color/"):
        fail("ICON_BACKGROUND_COLOR_ONLY")
    background = parse_color(background_value, colors)
    if background[3] != 255:
        fail("ICON_BACKGROUND_OPAQUE")
    fg_drawable = layers["foreground"]
    if not fg_drawable.startswith("@drawable/"):
        fail("ICON_FOREGROUND_DRAWABLE")
    fg_path = res_dir / "drawable" / (fg_drawable[len("@drawable/"):] + ".xml")
    if not fg_path.is_file():
        fail("ICON_FOREGROUND_MISSING")
    picture = artwork(fg_path, res_dir)
    # A picture has no sensible form in one colour, so it goes without; the
    # launcher then shows the picture itself.
    if tags.count("monochrome") != (0 if picture else 1):
        fail("ADAPTIVE_ICON_MONOCHROME")
    fg_surface = render_png(*picture) if picture else \
        render_vector(fg_path, colors)
    fg_analysis = (
        require_artwork(fg_surface, background, "foreground") if picture else
        require_safe(fg_surface, "foreground"))
    if picture:
        return inspect_layers(fg_surface, fg_analysis, None, background,
                              0.0, False, [],
                              [fg_path, picture[0]])
    mono_drawable = layers["monochrome"]
    if not mono_drawable.startswith("@drawable/"):
        fail("ICON_MONOCHROME_DRAWABLE")
    mono_path = res_dir / "drawable" / (
        mono_drawable[len("@drawable/"):] + ".xml")
    if not mono_path.is_file():
        fail("ICON_MONOCHROME_MISSING")
    mono_surface = render_vector(mono_path, colors)
    if (mono_surface.width != fg_surface.width or
            mono_surface.height != fg_surface.height):
        fail("ICON_MONOCHROME_SIZE")
    mono_analysis = require_safe(mono_surface, "monochrome")
    check_off_canvas(fg_path, colors)
    if mono_path != fg_path:
        check_off_canvas(mono_path, colors)
    elif mono_drawable != fg_drawable:
        fail("ICON_MONOCHROME_REF")
    warnings = []
    if mono_drawable == fg_drawable:
        for y in range(fg_surface.height):
            for x in range(fg_surface.width):
                if ((fg_surface.pixel(x, y)[3] >= ALPHA_VISIBLE) !=
                        (mono_surface.pixel(x, y)[3] >= ALPHA_VISIBLE)):
                    fail("ICON_MONOCHROME_ALPHA_MISMATCH")
        colors_seen = set()
        for y in range(fg_surface.height):
            for x in range(fg_surface.width):
                red, green, blue, alpha = fg_surface.pixel(x, y)
                if alpha >= ALPHA_VISIBLE:
                    colors_seen.add((red, green, blue))
                    if len(colors_seen) > 1:
                        break
            if len(colors_seen) > 1:
                break
        if len(colors_seen) > 1:
            warnings.append("monochrome_shared_layer_loses_internal_detail")
    return inspect_layers(fg_surface, fg_analysis, mono_analysis, background,
                          MIN_CONTRAST_SHARE, mono_drawable == fg_drawable,
                          warnings, [fg_path, mono_path])


def inspect_layers(fg_surface, fg_analysis, mono_analysis, background,
                   min_share, mono_shared, warnings, paths):
    mask_results = {}
    fg_total = fg_analysis["foreground_pixels"]
    for name in masks():
        opaque, visible = masked_foreground(fg_surface, background, name)
        if visible != fg_total - fg_analysis["clipped"][name]:
            fail(f"ICON_MASK_CLIPPED foreground {name} "
                 f"lost={fg_total - visible}")
        if opaque <= 0:
            fail("ICON_MASK_EMPTY")
        mask_results[name] = {
            "opaque_pixels": opaque,
            "foreground_visible": visible,
            "foreground_total": fg_total,
        }
    # Contrast: require a part of the visible foreground area to meet
    # the legibility threshold against the opaque background.
    composite = render_composite(fg_surface, background)
    best_contrast = 0.0
    visible_weight = 0.0
    contrast_weight = 0.0
    for y in range(fg_surface.height):
        for x in range(fg_surface.width):
            alpha = fg_surface.pixel(x, y)[3]
            if alpha < ALPHA_VISIBLE:
                continue
            weight = alpha / 255.0
            visible_weight += weight
            pixel = composite.pixel(x, y)
            ratio = contrast_ratio(pixel[:3], background[:3])
            if ratio > best_contrast:
                best_contrast = ratio
            if ratio >= MIN_CONTRAST:
                contrast_weight += weight
    contrast_share = contrast_weight / visible_weight if visible_weight else 0.0
    if contrast_share < min_share:
        fail(f"ICON_CONTRAST {best_contrast:.3f} "
             f"share={contrast_share:.3f}")
    return {
        "background": background,
        "foreground": fg_analysis,
        "monochrome": mono_analysis,
        "masks": mask_results,
        "best_contrast": best_contrast,
        "contrast_share": contrast_share,
        "monochrome_shared": mono_shared,
        "warnings": warnings,
        "renderer": renderer_version(),
        "paths": paths,
    }


def main(argv):
    if len(argv) != 1:
        print("usage: android_icon_mask.py <res-dir>", file=sys.stderr)
        return 2
    res_dir = Path(argv[0])
    result = inspect_adaptive(
        res_dir / "mipmap-anydpi-v26/ic_launcher.xml", res_dir)
    fg = result["foreground"]
    print("ANDROID_ICON_MASK_CHECK_PASS host_only=yes masks=4 "
          f"safe_radius={fg['max_radius_dp']:.3f} "
          f"width={fg['bbox_dp'][2] - fg['bbox_dp'][0]:.1f}/72 "
          f"gaps={','.join(f'{name}:{part:.4f}' for name, part in sorted(fg.get('gaps', {}).items()))} "
          f"safe_fraction={fg['safe_fraction']:.3f} "
          f"contrast={result['best_contrast']:.2f} "
          f"contrast_share={result['contrast_share']:.3f} "
          f"warnings={len(result['warnings'])} "
          f"monochrome={'yes' if result['monochrome'] else 'no'}")
    return 0


if __name__ == "__main__":
    try:
        sys.exit(main(sys.argv[1:]))
    except IconError as exc:
        print(f"ANDROID_ICON_MASK_CHECK_FAIL: {exc}", file=sys.stderr)
        sys.exit(1)
