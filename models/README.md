Your RVC voice model is usually ~55 MB, but the GitHub website only accepts files up to 25 MB.
Pick ONE of these ways:

A) Link (easiest, no size limit)
   Upload the .pth to a GitHub Release (up to 2 GB) or Hugging Face, copy the direct link,
   then: Actions -> "Convert RVC model to ONNX" -> Run workflow -> paste the link in "model_url".
   - GitHub Release link looks like: https://github.com/USER/REPO/releases/download/TAG/model.pth
     (the repo must be public)
   - Hugging Face link must use /resolve/ (not /blob/)
   - Google Drive "anyone with the link" also works

B) Split into parts under 25 MB and upload them here
   Linux/Mac/Termux:  split -b 20M -d -a 3 model.pth model.pth.part
   This makes model.pth.part000, model.pth.part001 ... Upload all of them into this folder,
   then run the workflow manually (Actions -> Run workflow, leave model_url empty).

C) Push with git (limit 100 MB) instead of the website: it works from a PC, GitHub Desktop or Termux.

Use the small final model from assets/weights/, NOT the big G_xxxx.pth training checkpoint.
