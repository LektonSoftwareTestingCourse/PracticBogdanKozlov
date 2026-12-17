import http.client
import json
import time
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer


class GatewayObserver(BaseHTTPRequestHandler):
    protocol_version = 'HTTP/1.1'

    def read_body(self):
        if self.headers.get('Transfer-Encoding', '').lower() != 'chunked':
            return self.rfile.read(int(self.headers['Content-Length']))
        chunks = []
        while True:
            line = self.rfile.readline()
            size = int(line.split(b';', 1)[0].strip(), 16)
            if size == 0:
                while self.rfile.readline() not in (b'\r\n', b''):
                    pass
                return b''.join(chunks)
            chunks.append(self.rfile.read(size))
            self.rfile.read(2)

    def do_POST(self):
        if self.path != '/api/transactions':
            self.send_error(404)
            return
        raw = self.read_body()
        request = json.loads(raw)
        sent_at = time.time()
        started = time.monotonic()
        upstream = http.client.HTTPConnection('gateway', 8080, timeout=20)
        try:
            upstream.request('POST', self.path, body=raw, headers={'Content-Type': 'application/json'})
            response = upstream.getresponse()
            status, body = response.status, response.read()
        except (OSError, http.client.HTTPException):
            status, body = 502, b'{}'
        finally:
            upstream.close()
        received_at = time.time()
        try:
            code = json.loads(body).get('responseCode')
        except (ValueError, AttributeError):
            code = None
        print(json.dumps({
            'sent_at': sent_at, 'received_at': received_at,
            'latency_ms': round((time.monotonic() - started) * 1000, 3),
            'stan': request['stan'], 'terminal': request['terminalId'], 'amount': request['amount'],
            'pan': request['pan'], 'http': status, 'code': code,
        }), flush=True)
        self.send_response(status)
        self.send_header('Content-Type', 'application/json')
        self.send_header('Content-Length', str(len(body)))
        self.end_headers()
        self.wfile.write(body)

    def log_message(self, *_):
        pass


ThreadingHTTPServer(('0.0.0.0', 8080), GatewayObserver).serve_forever()
