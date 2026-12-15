"""Loopback-only JPEG moderation worker for the campus marketplace."""

import logging
import os
from http.server import BaseHTTPRequestHandler, HTTPServer

# Bound decoded image size before OpenCV allocates pixel buffers.
os.environ["OPENCV_IO_MAX_IMAGE_WIDTH"] = "1600"
os.environ["OPENCV_IO_MAX_IMAGE_HEIGHT"] = "1600"

import cv2
import numpy as np
from nudenet import NudeDetector


THRESHOLD = 0.70
EXPLICIT_LABELS = frozenset({
    "FEMALE_BREAST_EXPOSED",
    "FEMALE_GENITALIA_EXPOSED",
    "MALE_GENITALIA_EXPOSED",
    "BUTTOCKS_EXPOSED",
    "ANUS_EXPOSED",
})


class Handler(BaseHTTPRequestHandler):
    def do_GET(self):
        self.respond(204 if self.path == "/healthz" else 404)

    def do_POST(self):
        if self.path != "/review":
            self.respond(404)
            return
        try:
            size = int(self.headers.get("Content-Length", "0"))
        except ValueError:
            self.respond(400)
            return
        if self.headers.get_content_type() != "image/jpeg" or not 3 <= size <= 240_000:
            self.respond(400)
            return
        try:
            jpeg = self.rfile.read(size)
        except TimeoutError:
            self.respond(400)
            return
        if len(jpeg) != size or not jpeg.startswith(b"\xff\xd8\xff"):
            self.respond(400)
            return
        try:
            image = cv2.imdecode(np.frombuffer(jpeg, dtype=np.uint8), cv2.IMREAD_COLOR)
        except cv2.error:
            image = None
        if image is None:
            self.respond(400)
            return
        try:
            detections = self.server.detector.detect(image)
            blocked = any(
                part["class"] in EXPLICIT_LABELS and part["score"] >= THRESHOLD
                for part in detections
            )
        except Exception:
            logging.exception("Image moderation inference failed")
            self.respond(503)
            return
        self.respond(422 if blocked else 204)

    def setup(self):
        self.request.settimeout(5)
        super().setup()

    def respond(self, status):
        self.send_response(status)
        self.send_header("Content-Length", "0")
        self.end_headers()


if __name__ == "__main__":
    logging.basicConfig(level=logging.INFO)
    cv2.setNumThreads(1)
    detector = NudeDetector()
    with HTTPServer(("127.0.0.1", 18764), Handler) as server:
        server.detector = detector
        logging.info("NudeNet 320n ready on 127.0.0.1:18764")
        server.serve_forever()
