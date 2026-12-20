"""Desktop test harness: runs the app's exact beauty shader + MediaPipe models on a photo.

Usage: python render_test.py input.jpg out_prefix
Writes <out_prefix>_compare.jpg (before | after) and <out_prefix>_masks.jpg.
Ports FaceGeometry.kt 1:1 so geometry/shader bugs show up here before the APK is built.
"""
import math
import sys
from pathlib import Path

import mediapipe as mp
import moderngl
import numpy as np
from mediapipe.tasks.python import BaseOptions, vision
from PIL import Image

ROOT = Path(__file__).resolve().parents[1]
ASSETS = ROOT / "app/src/main/assets"

OVAL = [10, 338, 297, 332, 284, 251, 389, 356, 454, 323, 361, 288, 397, 365, 379, 378, 400, 377,
        152, 148, 176, 149, 150, 136, 172, 58, 132, 93, 234, 127, 162, 21, 54, 103, 67, 109]
BROW_A = [70, 63, 105, 66, 107]
BROW_B = [300, 293, 334, 296, 336]
SLIM = [132, 361, 172, 397, 149, 378]
SLIM_GAIN = [0.040, 0.040, 0.065, 0.065, 0.050, 0.050]


def face_params(lm, w, h):
    X = lambda i: lm[i][0] * w
    Y = lambda i: lm[i][1] * h
    dist = lambda a, b: math.hypot(X(a) - X(b), Y(a) - Y(b))
    face_w = max(dist(234, 454), 1)
    oval = [(X(i), Y(i)) for i in OVAL]
    eyes, eye_mask = [], []
    for a, b, iris in [(33, 133, 468), (362, 263, 473)]:
        ew = dist(a, b)
        mx, my = (X(a) + X(b)) / 2, (Y(a) + Y(b)) / 2
        cx, cy = (X(iris), Y(iris)) if len(lm) > iris else (mx, my)
        eyes.append((cx, cy, ew * 1.05, 0))
        eye_mask.append((mx, my, ew * 0.75, ew * 0.48))
    brow = []
    for ids in (BROW_A, BROW_B):
        brow.append((sum(X(i) for i in ids) / len(ids), sum(Y(i) for i in ids) / len(ids),
                     dist(ids[0], ids[-1]) * 0.62, face_w * 0.055))
    lip = ((X(61) + X(291)) / 2, (Y(0) + Y(17)) / 2, dist(61, 291) * 0.62, dist(0, 17) * 0.72)
    nx, ny = X(4), Y(4)
    slim = []
    for i, g in zip(SLIM, SLIM_GAIN):
        dx, dy = nx - X(i), ny - Y(i)
        ln = max(math.hypot(dx, dy), 1)
        m = face_w * g
        slim.append((X(i), Y(i), dx / ln * m, dy / ln * m))
    return dict(uOval=oval, uEyes=eyes, uEyeMask=eye_mask, uBrow=brow, uLip=[lip], uSlim=slim,
                uSlimR=face_w * 0.30, uFeather=face_w * 0.07, uSmoothR=face_w * 0.028)


def detect(img: Image.Image):
    w, h = img.size
    s = min(1, 1280 / max(w, h))
    det = img.resize((round(w * s), round(h * s))) if s < 1 else img
    mpimg = mp.Image(image_format=mp.ImageFormat.SRGB, data=np.asarray(det.convert("RGB")))
    fl = vision.FaceLandmarker.create_from_options(vision.FaceLandmarkerOptions(
        base_options=BaseOptions(model_asset_path=str(ASSETS / "face_landmarker.task")), num_faces=1))
    res = fl.detect(mpimg)
    lm = [(p.x, p.y) for p in res.face_landmarks[0]] if res.face_landmarks else None
    ss = 512 / max(w, h)
    small = img.resize((round(w * ss), round(h * ss)))
    seg = vision.ImageSegmenter.create_from_options(vision.ImageSegmenterOptions(
        base_options=BaseOptions(model_asset_path=str(ASSETS / "selfie_segmenter.tflite")),
        output_confidence_masks=True, output_category_mask=False))
    sr = seg.segment(mp.Image(image_format=mp.ImageFormat.SRGB, data=np.asarray(small.convert("RGB"))))
    masks = sr.confidence_masks
    print("segmenter masks:", len(masks), masks[0].numpy_view().shape)
    m = masks[1] if len(masks) > 1 else masks[0]
    mask = (np.clip(m.numpy_view(), 0, 1) * 255).astype(np.uint8)
    return lm, mask


def render(img: Image.Image, lm, mask, values, debug=False):
    w, h = img.size
    ctx = moderngl.create_context(standalone=True, backend="egl")
    hdr = "#version 330 core\n"
    vs = (ASSETS / "shaders/beauty.vert").read_text().replace("#version 300 es\n", hdr)
    fs = (ASSETS / "shaders/beauty.frag").read_text().replace("#version 300 es\n", hdr)
    prog = ctx.program(vertex_shader=vs, fragment_shader=fs)
    tex = ctx.texture((w, h), 3, np.asarray(img.convert("RGB")).tobytes())
    tex.build_mipmaps()
    tex.filter = (moderngl.LINEAR_MIPMAP_LINEAR, moderngl.LINEAR)
    tex.repeat_x = tex.repeat_y = False
    mtex = ctx.texture((mask.shape[1], mask.shape[0]), 1, mask.tobytes(), alignment=1)
    mtex.repeat_x = mtex.repeat_y = False
    tex.use(0); mtex.use(1)

    def setu(name, val):
        if name not in prog:
            return
        if isinstance(val, list):
            prog[name].write(np.array(val, dtype="f4").tobytes())
        else:
            prog[name].value = val

    setu("uTex", 0); setu("uSeg", 1)
    setu("uScale", (1.0, -1.0)); setu("uSize", (float(w), float(h)))
    setu("uHasSeg", 1); setu("uBypass", 0); setu("uHasFace", 1 if lm else 0)
    for k in ("smooth", "whiten", "slim", "eye"):
        pass
    setu("uSmooth", values["smooth"]); setu("uWhiten", values["whiten"])
    setu("uSlimAmt", values["slim"]); setu("uEyeAmt", values["eye"]); setu("uFilter", values.get("filter", 0))
    if lm:
        for k, v in face_params(lm, w, h).items():
            setu(k, v)
    quad = np.array([-1, -1, 0, 1, 1, -1, 1, 1, -1, 1, 0, 0, 1, 1, 1, 0], dtype="f4")
    vao = ctx.vertex_array(prog, [(ctx.buffer(quad.tobytes()), "2f 2f", "aPos", "aUv")])
    fbo = ctx.simple_framebuffer((w, h))
    fbo.use()
    vao.render(moderngl.TRIANGLE_STRIP)
    out = Image.frombytes("RGB", (w, h), fbo.read(components=3))
    ctx.release()
    return out


def main():
    src, prefix = sys.argv[1], sys.argv[2]
    img = Image.open(src).convert("RGB")
    lm, mask = detect(img)
    print("face found:", lm is not None, "landmarks:", len(lm) if lm else 0)
    vals = dict(smooth=0.6, whiten=0.3, slim=0.35, eye=0.3)
    out = render(img, lm, mask, vals)
    strong = render(img, lm, mask, dict(smooth=1.0, whiten=0.6, slim=1.0, eye=1.0))
    w, h = img.size
    combo = Image.new("RGB", (w * 3, h))
    combo.paste(img, (0, 0)); combo.paste(out, (w, 0)); combo.paste(strong, (w * 2, 0))
    combo.save(prefix + "_compare.jpg", quality=92)
    # Difference map: shows exactly which pixels changed (background should stay black).
    diff = np.abs(np.asarray(strong, dtype=np.int16) - np.asarray(img, dtype=np.int16)).sum(axis=2)
    diff_img = Image.fromarray(np.clip(diff * 4, 0, 255).astype(np.uint8))
    seg_img = Image.fromarray(mask).resize((w, h))
    dm = Image.new("L", (w * 2, h)); dm.paste(seg_img, (0, 0)); dm.paste(diff_img, (w, 0))
    dm.save(prefix + "_masks.jpg", quality=90)


if __name__ == "__main__":
    main()
