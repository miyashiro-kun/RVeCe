#!/usr/bin/env python3
"""
Convert RVC .pth voice models to ONNX for the RVC Voice Android app.
Auto-detects v1 / v2 from the weights (and checks the declared version).

Usage:
  python tools/convert_rvc.py --rvc rvc_repo --input models --output out [--download-base]
"""
import argparse
import glob
import json
import os
import sys
import urllib.request

import numpy as np
import torch

BASE_URLS = {
    "v1": "https://huggingface.co/NaruseMioShirakana/MoeSS-SUBModel/resolve/main/vec-256-layer-9.onnx",
    "v2": "https://huggingface.co/NaruseMioShirakana/MoeSS-SUBModel/resolve/main/vec-768-layer-12.onnx",
}
RMVPE_URL = "https://huggingface.co/Scicom-intl/rmvpe-onnx/resolve/main/rmvpe.onnx"
SR_MAP = {"32k": 32000, "40k": 40000, "48k": 48000}


def relax_traced_ints(rvc_root):
    """attentions.py casts the sequence length with int(), which freezes it to the dummy
    export length (200 frames) inside the ONNX graph. Drop the casts so the length stays
    dynamic. Only edits the throw-away RVC clone."""
    import re
    for path in glob.glob(os.path.join(rvc_root, "**", "infer_pack", "attentions.py"), recursive=True):
        with open(path, newline="") as f:
            src = f.read()
        new = src.replace("int(length * (length - 1))", "(length * (length - 1))")
        new = new.replace("int(length**2)", "(length**2)")
        new = re.sub(r"\bint\(length\)", "length", new)
        if new != src:
            with open(path, "w", newline="") as f:
                f.write(new)
            print(f"  patched {path} (dynamic sequence length)")


def import_synth(rvc_root):
    relax_traced_ints(rvc_root)
    sys.path.insert(0, rvc_root)
    try:
        from infer.lib.infer_pack.models_onnx import SynthesizerTrnMsNSFsidM
    except ImportError:
        from infer_pack.models_onnx import SynthesizerTrnMsNSFsidM  # older RVC layout
    patch_flow(sys.modules[SynthesizerTrnMsNSFsidM.__module__])
    return SynthesizerTrnMsNSFsidM


def patch_flow(mod):
    """Some RVC tags changed modules.py to return (x, logdet) tuples in reverse mode while
    models_onnx.py still expects a plain tensor ("'tuple' object has no attribute 'split'").
    This makes the flow accept both."""
    def forward(self, x, x_mask, g=None, reverse=False):
        if not reverse:
            for flow in self.flows:
                x, _ = flow(x, x_mask, g=g, reverse=reverse)
        else:
            for flow in reversed(self.flows):
                out = flow(x, x_mask, g=g, reverse=reverse)
                x = out[0] if isinstance(out, tuple) else out
        return x

    mod.ResidualCouplingBlock.forward = forward


def load_checkpoint(path):
    try:
        return torch.load(path, map_location="cpu", weights_only=False)
    except TypeError:
        return torch.load(path, map_location="cpu")


def detect(cpt):
    weight = cpt["weight"]
    emb = weight.get("enc_p.emb_phone.weight")
    declared = cpt.get("version", "v1")
    if emb is not None:
        version = "v2" if emb.shape[1] == 768 else "v1"
    else:
        version = declared
    if version != declared:
        print(f"  note: file says '{declared}' but weights are '{version}'. Using '{version}'.")
    has_pitch = "enc_p.emb_pitch.weight" in weight
    return version, has_pitch


def convert(pth, out_dir, synth_cls):
    stem = os.path.splitext(os.path.basename(pth))[0]
    print(f"\n=== {pth} ===")
    cpt = load_checkpoint(pth)
    if "weight" not in cpt or "config" not in cpt:
        raise SystemExit(
            f"{pth} is not a final RVC voice model. If this is a training checkpoint "
            "(G_xxxx.pth), use the small model from assets/weights/ instead."
        )

    version, has_pitch = detect(cpt)
    if not has_pitch:
        raise SystemExit(
            "This model was trained without pitch (f0 = 0). The app needs a pitch model, "
            "so it cannot be converted for use here."
        )
    vec_channels = 768 if version == "v2" else 256
    print(f"  detected: RVC {version} (content features: {vec_channels})")

    config = list(cpt["config"])
    config[-3] = cpt["weight"]["emb_g.weight"].shape[0]  # number of speakers
    sr = config[-1]
    sr = SR_MAP.get(sr, sr) if isinstance(sr, str) else int(sr)
    print(f"  sample rate: {sr}")

    try:
        net_g = synth_cls(*config, is_half=False, version=version)
    except TypeError:
        net_g = synth_cls(*config, is_half=False)
    res = net_g.load_state_dict(cpt["weight"], strict=False)
    # enc_q hanya dipakai saat training, jadi boleh tidak ada di model final.
    missing = [k for k in res.missing_keys if not k.startswith("enc_q.")]
    if res.unexpected_keys:
        print(f"  unexpected keys: {res.unexpected_keys}")
    if missing:
        raise SystemExit(f"{len(missing)} weights missing from {pth}, e.g. {missing[:10]}")
    net_g.eval()

    frames = 200
    phone = torch.rand(1, frames, vec_channels)
    phone_lengths = torch.tensor([frames]).long()
    pitch = torch.randint(size=(1, frames), low=5, high=255)
    pitchf = torch.rand(1, frames)
    ds = torch.LongTensor([0])
    rnd = torch.rand(1, 192, frames)

    os.makedirs(out_dir, exist_ok=True)
    onnx_path = os.path.join(out_dir, stem + ".onnx")
    with torch.no_grad():
        torch.onnx.export(
            net_g,
            (phone, phone_lengths, pitch, pitchf, ds, rnd),
            onnx_path,
            dynamic_axes={"phone": [1], "pitch": [1], "pitchf": [1], "rnd": [2]},
            do_constant_folding=False,
            opset_version=17,
            verbose=False,
            input_names=["phone", "phone_lengths", "pitch", "pitchf", "ds", "rnd"],
            output_names=["audio"],
        )
    print(f"  exported: {onnx_path} ({os.path.getsize(onnx_path) / 1e6:.1f} MB)")

    # Sanity check with a different length than the export dummy
    import onnxruntime as ort
    sess = ort.InferenceSession(onnx_path, providers=["CPUExecutionProvider"])
    n = 321
    out = sess.run(None, {
        "phone": np.random.rand(1, n, vec_channels).astype(np.float32),
        "phone_lengths": np.array([n], dtype=np.int64),
        "pitch": np.random.randint(5, 255, size=(1, n)).astype(np.int64),
        "pitchf": (np.random.rand(1, n) * 300 + 100).astype(np.float32),
        "ds": np.array([0], dtype=np.int64),
        "rnd": np.random.rand(1, 192, n).astype(np.float32),
    })[0]
    assert np.isfinite(out).all(), "model produced NaN/Inf"
    print(f"  check OK: {n} frames -> {out.size} samples ({out.size / sr:.2f} s at {sr} Hz)")

    info = {"model": stem + ".onnx", "rvc_version": version, "sample_rate": sr, "content_dim": vec_channels}
    with open(os.path.join(out_dir, stem + ".json"), "w") as f:
        json.dump(info, f, indent=2)
    return version, sr


def download(url, dest):
    if os.path.exists(dest):
        return
    print(f"  downloading {url}")
    req = urllib.request.Request(url, headers={"User-Agent": "Mozilla/5.0"})
    with urllib.request.urlopen(req) as r, open(dest, "wb") as f:
        while True:
            chunk = r.read(1 << 20)
            if not chunk:
                break
            f.write(chunk)
    print(f"  saved {dest} ({os.path.getsize(dest) / 1e6:.1f} MB)")


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--rvc", required=True, help="path to cloned RVC WebUI repo")
    ap.add_argument("--input", default="models", help="folder with .pth files (or a single .pth)")
    ap.add_argument("--output", default="out")
    ap.add_argument("--download-base", action="store_true", help="also fetch HuBERT + RMVPE ONNX")
    args = ap.parse_args()

    files = [args.input] if args.input.endswith(".pth") else sorted(glob.glob(os.path.join(args.input, "*.pth")))
    if not files:
        raise SystemExit(f"No .pth files found in {args.input}")

    synth_cls = import_synth(args.rvc)
    versions = set()
    failed = []
    for f in files:
        try:
            v, _ = convert(f, args.output, synth_cls)
            versions.add(v)
        except SystemExit as e:
            failed.append((f, str(e)))
            print(f"  FAILED: {e}")
        except Exception as e:  # noqa: BLE001
            failed.append((f, repr(e)))
            print(f"  FAILED: {e!r}")

    if args.download_base and versions:
        print("\n=== base models ===")
        for v in sorted(versions):
            try:
                download(BASE_URLS[v], os.path.join(args.output, os.path.basename(BASE_URLS[v])))
            except Exception as e:  # noqa: BLE001
                print(f"  could not download HuBERT for {v}: {e!r}")
        try:
            download(RMVPE_URL, os.path.join(args.output, "rmvpe.onnx"))
        except Exception as e:  # noqa: BLE001
            print(f"  could not download rmvpe.onnx: {e!r}")

    if failed:
        print("\nSummary of failures:")
        for f, msg in failed:
            print(f" - {f}: {msg}")
        if len(failed) == len(files):
            sys.exit(1)


if __name__ == "__main__":
    main()
