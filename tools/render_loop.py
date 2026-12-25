#!/usr/bin/env python3
"""Renders a motion dump (BOKEH_DUMP, see MotionTest) to video with the same maths as BokehScene.kt (Twilight palette).
Usage: render_loop.py motion.txt wallpaper.mp4 [preview.mp4]   (needs numpy and ffmpeg)"""
import os
os.environ.setdefault('OPENBLAS_NUM_THREADS', '1')
import math, subprocess, sys
from multiprocessing import Pool
from threading import Semaphore
import numpy as np

W, H, FPS, N = 960, 540, 30, 720               # soft content: scaled up to 1080p by ffmpeg
A = W / H
BG, C1, C2 = (np.array([int(h[i:i+2], 16) / 255 for i in (0, 2, 4)], np.float32) for h in ("14122B", "7A5CFF", "FF6FB5"))
def axes(w, h): return ((np.arange(w) + .5) / w * A).astype(np.float32), (1 - (np.arange(h) + .5) / h).astype(np.float32)
X, Y = axes(W, H)
S = 6; GX, GY = axes(W // S, H // S)            # the glows are so soft that a small grid is enough
def up(n):
    p = np.clip((np.arange(n * S) + .5) / S - .5, 0, n - 1); i = np.minimum(p.astype(int), n - 2); m = np.zeros((n * S, n), np.float32)
    m[np.arange(n * S), i] = 1 - (p - i); m[np.arange(n * S), i + 1] = p - i; return m
UX, UY = up(W // S).T, up(H // S)
VIG = (1 - .55 * ((X[None] / A - .5) ** 2 + (Y[:, None] - .5) ** 2))[..., None]

def smooth(a, b, x):
    t = np.clip((x - a) / (b - a), 0, 1); return t * t * (3 - 2 * t)

def shape(img, x, y, r, soft, alpha, mix, kind, rot, axis, stretch):
    m = r * 1.3
    x0, x1 = np.searchsorted(X, [x - m, x + m]); y0, y1 = np.searchsorted(-Y, [-(y + m), -(y - m)])
    if x0 >= x1 or y0 >= y1: return
    px, py = (X[None, x0:x1] - x) / r, (Y[y0:y1, None] - y) / r
    c, s = math.cos(axis), math.sin(axis)
    u, v = (px * c + py * s) / stretch, (py * c - px * s) * stretch
    px, py = u * c - v * s, u * s + v * c
    d = np.sqrt(px * px + py * py)
    if kind == 1:
        c, s = math.cos(rot), math.sin(rot)
        hx, hy = abs(px * c + py * s), abs(py * c - px * s)
        d = .75 * np.maximum(hy, hx * .866 + hy * .5) / .866 + .25 * d
    a = (1 - smooth(1 - soft, 1, d)) * (.75 + .45 * smooth(.35, 1 - .5 * soft, d))
    if kind == 2: a = a * (.12 + 1.1 * smooth(.45, .85, d))
    img[y0:y1, x0:x1] += (a * alpha).astype(np.float32)[..., None] * (C1 + (C2 - C1) * np.float32(mix))

LX, LY = axes(W // 2, H // 2)                  # the fields are smooth: sum them at half size
def up2(n):
    p = np.clip((np.arange(n * 2) + .5) / 2 - .5, 0, n - 1); i = np.minimum(p.astype(int), n - 2); m = np.zeros((n * 2, n), np.float32)
    m[np.arange(n * 2), i] = 1 - (p - i); m[np.arange(n * 2), i + 1] = p - i; return m
VX, VY = up2(W // 2).T, up2(H // 2)

def lava(img, blobs, T):
    sx, sy = LX[None], LY[:, None]
    px = sx + .030 * np.sin(sy * 6 + T) + .014 * np.sin(sy * 13 - 2 * T + 1)
    py = sy + .030 * np.sin(sx * 5 - T) + .014 * np.sin(sx * 11 + 2 * T + 2)
    F = np.zeros((2, H // 2, W // 2), np.float32); M = F.copy()
    for x, y, r, layer, _, mix, _, _, _, st in blobs:
        f = np.maximum(0, 1 - (((px - x) * st) ** 2 + ((py - y) / st) ** 2) / (4 * r * r)) ** 2
        F[int(layer)] += f; M[int(layer)] += f * mix
    pool = lambda d: (1 - np.clip(.5 - d / .28, 0, 1) ** 2) ** 2
    low, high = pool(.035 + .025 * np.sin(sx * 2.6 + T) - py), pool(py - .985 + .020 * np.sin(sx * 3.1 - T))
    F[0] += low + high; M[0] += low * .15 + high * .85
    M /= np.maximum(F, 1e-4)
    f0, f1, m0, m1 = (VY @ v.astype(np.float32) @ VX for v in (F[0], F[1], M[0], M[1]))
    body = smooth(.42, .72, f0)
    front = body * (.13 + .13 * (1 - Y[:, None])) + body * (1 - smooth(.55, 2.40, f0)) * .17 + smooth(0, .56, f0) * .07
    back = smooth(.10, 1., f1) * .16
    for m, a in ((m0, front), (m1, back)): img += (C1 + (C2 - C1) * m[..., None]) * a[..., None].astype(np.float32)

def frame(job):
    i, sprites = job
    T = 2 * math.pi * i / N; s, c = math.sin(T), math.cos(T)
    g = np.zeros((H // S, W // S, 3), np.float32)
    for x, y, r, col in ((.22*A + .10*c, .75 + .08*s, .95, C1*.26), (.80*A + .12*s, .25 + .08*c, 1., C2*.20), (.55*A - .10*s, .55 - .10*c, .70, (C1+C2)/2*.12)):
        g += (np.maximum(0, 1 - ((GX[None] - x) ** 2 + (GY[:, None] - y) ** 2) / r ** 2) ** 2)[..., None] * col.astype(np.float32)
    img = np.stack([UY @ g[..., k] @ UX for k in range(3)], -1) + BG
    if sprites[0][6] == 3: lava(img, sprites, T)
    else:
        for p in sprites: shape(img, *p)
    return (np.clip(img * VIG, 0, 1) * 65535).astype('<u2').tobytes()

if __name__ == '__main__':
    frames = [[] for _ in range(N)]
    for line in open(sys.argv[1]):
        f = line.split(); frames[int(f[0])].append([float(v) for v in f[1:]])
    tags = ['-colorspace', 'bt709', '-color_primaries', 'bt709', '-color_trc', 'bt709', '-movflags', '+faststart', '-an']
    conv = 'flags=bicubic:out_color_matrix=bt709:out_range=tv:sws_dither=bayer,format=yuv420p'
    cmd = ['ffmpeg', '-v', 'error', '-y', '-f', 'rawvideo', '-pix_fmt', 'rgb48le', '-s', f'{W}x{H}', '-r', str(FPS), '-i', '-',
           '-vf', 'scale=1920:1080:' + conv, '-c:v', 'libx265', '-preset', 'veryfast', '-crf', '20', '-x265-params', 'log-level=error:keyint=120', '-tag:v', 'hvc1', *tags, sys.argv[2]]
    if len(sys.argv) > 3:
        cmd += ['-vf', 'scale=1280:720:' + conv, '-c:v', 'libx264', '-preset', 'veryfast', '-crf', '20', *tags, sys.argv[3]]
    ff = subprocess.Popen(cmd, stdin=subprocess.PIPE)
    with Pool(2) as pool:
        waiting = Semaphore(12)                 # frames are 3 MB each: don't let them pile up
        def jobs():
            for job in enumerate(frames): waiting.acquire(); yield job
        for data in pool.imap(frame, jobs()): ff.stdin.write(data); waiting.release()
    ff.stdin.close(); sys.exit(ff.wait())
