"""Ubah .index (FAISS) milik RVC menjadi .index.bin yang bisa dibaca aplikasi.
Format: 'RVCI', int32 jumlah, int32 dimensi, lalu float32 little-endian."""
import glob, os, struct, sys
import faiss
import numpy as np

MAX_VECTORS = 10000  # dibatasi agar HP tetap ringan
os.makedirs("out", exist_ok=True)
for path in glob.glob("models/*.index"):
    index = faiss.read_index(path)
    try:
        faiss.extract_index_ivf(index).make_direct_map()
    except RuntimeError:
        pass  # bukan index IVF
    vecs = index.reconstruct_n(0, index.ntotal).astype("<f4")
    if len(vecs) > MAX_VECTORS:
        pick = np.random.default_rng(0).choice(len(vecs), MAX_VECTORS, replace=False)
        vecs = vecs[np.sort(pick)]
    dest = os.path.join("out", os.path.splitext(os.path.basename(path))[0] + ".index.bin")
    with open(dest, "wb") as f:
        f.write(b"RVCI" + struct.pack("<ii", *vecs.shape))
        f.write(vecs.tobytes())
    print(f"{path} -> {dest}: {vecs.shape[0]} vektor, dimensi {vecs.shape[1]}")
