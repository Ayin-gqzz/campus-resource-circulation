"""Local sherpa-onnx transcription worker. Input: mono 16 kHz PCM16."""
import json
from http.server import BaseHTTPRequestHandler, HTTPServer
from pathlib import Path

import numpy as np
import sherpa_onnx

root = Path(__file__).resolve().parent
recognizer = sherpa_onnx.OfflineRecognizer.from_sense_voice(
    model=str(root / "model.int8.onnx"), tokens=str(root / "tokens.txt"),
    num_threads=2, language="zh", use_itn=True,
)


class Handler(BaseHTTPRequestHandler):
    def do_POST(self):
        size = int(self.headers.get("Content-Length", "0"))
        if self.path != "/transcribe" or not 0 < size <= 960000 or size % 2:
            self.send_error(400)
            return
        samples = np.frombuffer(self.rfile.read(size), dtype="<i2")
        stream = recognizer.create_stream()
        stream.accept_waveform(16000, samples.astype("float32") / 32768)
        recognizer.decode_stream(stream)
        body = json.dumps({"text": stream.result.text.strip()}).encode()
        self.send_response(200)
        self.send_header("Content-Type", "application/json")
        self.send_header("Content-Length", str(len(body)))
        self.end_headers()
        self.wfile.write(body)


HTTPServer(("127.0.0.1", 18763), Handler).serve_forever()
