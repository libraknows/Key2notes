"""Prints I/O details of the TFLite models and runs a synthetic piano test (CI only)."""
import numpy as np, tensorflow as tf, sys

def piano_tone(midi, sr, dur):
    f = 440 * 2 ** ((midi - 69) / 12)
    t = np.arange(int(sr * dur)) / sr
    y = sum((0.6 ** (h - 1)) * np.sin(2 * np.pi * f * h * t) for h in range(1, 7))
    return (y * np.exp(-t * 2.5) * np.minimum(1, t * 400)).astype(np.float32)

def synth(sr, total=6.0):
    a = np.zeros(int(sr * total), np.float32)
    for midi, start, dur in [(60, 1.00, 1.0), (67, 2.50, 0.5), (48, 2.50, 1.5), (72, 4.20, 0.3)]:
        y = piano_tone(midi, sr, dur); s = int(start * sr); a[s:s + len(y)] += y
    return a * 0.3

def details(interp):
    print("SIGNATURES:", interp.get_signature_list())
    for d in interp.get_input_details():
        print("IN ", d["index"], d["name"], d["shape"], d["shape_signature"], d["dtype"])
    for d in interp.get_output_details():
        print("OUT", d["index"], d["name"], d["shape"], d["shape_signature"], d["dtype"])

print("===== Onsets and Frames =====")
oaf = tf.lite.Interpreter(model_path="oaf.tflite"); oaf.allocate_tensors(); details(oaf)
ind = oaf.get_input_details()[0]; outs = oaf.get_output_details()
n_in = int(np.prod(ind["shape"]))
audio = synth(16000)
step = n_in // 4
print("window", n_in, "step", step)
for start in range(0, len(audio) - n_in + 1, step):
    w = audio[start:start + n_in].reshape(ind["shape"])
    oaf.set_tensor(ind["index"], w); oaf.invoke()
    print(f"--- window start {start/16000:.3f}s")
    for o in outs:
        v = oaf.get_tensor(o["index"])[0]
        cols = {m: v[:, m - 21] for m in (48, 60, 67, 72)}
        print(f" out{o['index']} {o['name']} min {v.min():.2f} max {v.max():.2f}")
        for m, c in cols.items():
            print(f"   midi{m}: " + " ".join(f"{x:5.1f}" for x in c))
