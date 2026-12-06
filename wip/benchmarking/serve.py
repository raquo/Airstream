# Serves a directory on 127.0.0.1 with cross-origin isolation headers, so that
# performance.now() gets its fine resolution (20 µs in Firefox, 5 µs in Chrome).
#
# Usage: python3 -I wip/benchmarking/serve.py [port]   (serves wip/benchmarking/web, default port 8766)
import functools
import http.server
import os
import sys

directory = os.path.join(os.path.dirname(os.path.abspath(__file__)), "web")
port = int(sys.argv[1]) if len(sys.argv) > 1 else 8766


class Handler(http.server.SimpleHTTPRequestHandler):
    def end_headers(self):
        self.send_header("Cross-Origin-Opener-Policy", "same-origin")
        self.send_header("Cross-Origin-Embedder-Policy", "require-corp")
        self.send_header("Cache-Control", "no-store")
        super().end_headers()


server = http.server.ThreadingHTTPServer(
    ("127.0.0.1", port), functools.partial(Handler, directory=directory)
)
print(f"Serving {directory} on http://127.0.0.1:{port}/", flush=True)
server.serve_forever()
