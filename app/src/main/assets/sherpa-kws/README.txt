Offline wake model files go here (not in repo yet). See WAKE-OFFLINE.md
at the repo root, sections 2-3: download a sherpa-onnx KWS Zipformer
model, copy encoder/decoder/joiner .onnx + tokens.txt + bpe.model here,
generate keywords.txt from keywords.input.txt.template with
sherpa-onnx-cli text2token. Never hand-write BPE tokens.
